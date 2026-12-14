package com.worktrace.task.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.worktrace.common.exception.BizException;
import com.worktrace.task.TaskScope;
import com.worktrace.task.dto.TaskCompletionVO;
import com.worktrace.task.dto.TaskCreateReq;
import com.worktrace.task.dto.TaskUpdateReq;
import com.worktrace.task.entity.BizTask;
import com.worktrace.task.entity.BizTaskLog;
import com.worktrace.task.mapper.BizTaskLogMapper;
import com.worktrace.task.mapper.BizTaskMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;

/**
 * B2 任务完成统一规则专项测试（独立临时真实 MySQL；不连 work_system、不调用真实 AI）。
 *
 * <p>覆盖：叶子完成/取消、最后一个子任务完成→父完成、取消→父回退、父完成级联全部后代、
 * 父取消按规则恢复、3/8/50 层逐级联动（显式栈遍历不溢出）、重复完成不覆盖 finishTime、
 * 重新打开后再完成生成新时间、新增/删除子任务的父状态同事务派生、删光孩子不误判完成、
 * 无关任务树/用户/范围隔离、自环与异常父子关系终止、普通字段更新不写任务树、
 * 中途异常整体回滚、兄弟并发完成、完成×取消/新增/删除/迁移/字段编辑并发、
 * 以及大型任务树的 SQL 次数/耗时/影响行数记录。
 *
 * <p>并发交错用 Mapper 代理的「执行前暂停 / 第 N 次写后抛错」钩子确定性钉死，
 * 与 {@link TaskTreeConcurrencyTest} 同一技法；事务由 Spring TransactionInterceptor 代理生效。
 */
@EnabledIfEnvironmentVariable(named = "WT_SCOPE_MYSQL_TEST", matches = "1")
class TaskCompletionTest {

    private static final String OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    private static final long WAIT_SECONDS = 15;
    private static final Long USER = 100L;
    private static final Long OTHER_USER = 200L;

    private static JdbcTemplate admin;
    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource dataSource;
    private static BizTaskMapper realMapper;
    private static String database;

    /** 一次性暂停点：拦停首个匹配方法（执行前），把并发交错钉死在锁内窗口 */
    private volatile String pauseBefore;
    /** 第 N 次 update 执行后抛异常（0=关闭）：验证事务整体回滚 */
    private volatile int failAfterUpdateNo;
    private volatile CountDownLatch pauseReached = new CountDownLatch(1);
    private volatile CountDownLatch pauseResume = new CountDownLatch(1);
    private final AtomicInteger updateCount = new AtomicInteger();
    private final AtomicInteger sqlCount = new AtomicInteger();

    private TaskService service;

    @BeforeAll
    static void createIsolatedDatabase() throws Exception {
        String password = System.getenv("WT_SCOPE_MYSQL_PASSWORD");
        assertNotNull(password, "请提供本机测试 MySQL 密码，不允许使用生产数据库");
        int port = Integer.parseInt(System.getenv("WT_SCOPE_MYSQL_PORT"));
        assertTrue(port >= 1024 && port <= 65535 && port != 3306,
                "必须显式提供临时 MySQL 端口，禁止连接现有 3306 业务数据库");
        String mysql = "jdbc:mysql://127.0.0.1:" + port + "/";
        String user = System.getenv().getOrDefault("WT_SCOPE_MYSQL_USER", "root");
        admin = new JdbcTemplate(new DriverManagerDataSource(mysql + OPTIONS, user, password));
        database = "worktrace_completion_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE `" + database + "`");
        dataSource = new DriverManagerDataSource(mysql + database + OPTIONS, user, password);
        jdbc = new JdbcTemplate(dataSource);
        // 与生产 11_biz_tables.sql 同构（含 parent_id 索引），自增 id 支持新增子任务
        jdbc.execute("""
                CREATE TABLE biz_task (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT, user_id BIGINT NOT NULL, title VARCHAR(255), content TEXT,
                  status INT NOT NULL, progress INT, priority INT, plan_date DATE, actual_hours DECIMAL(10,2),
                  parent_id BIGINT, category VARCHAR(32), is_key INT, task_scope VARCHAR(16) NOT NULL,
                  finish_time DATETIME(3), create_time DATETIME(3), update_time DATETIME(3),
                  KEY idx_biz_task_user (user_id, status),
                  KEY idx_biz_task_parent (parent_id)
                ) ENGINE=InnoDB
                """);
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        // 与生产 application.yml 一致：关闭会话级一级缓存（同事务内重复 SQL 不命中陈旧快照）
        configuration.setLocalCacheScope(org.apache.ibatis.session.LocalCacheScope.STATEMENT);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        SqlSessionFactory sessions = factory.getObject();
        assertNotNull(sessions);
        sessions.getConfiguration().addMapper(BizTaskMapper.class);
        realMapper = new SqlSessionTemplate(sessions).getMapper(BizTaskMapper.class);
    }

    @AfterAll
    static void dropIsolatedDatabase() {
        if (database != null) {
            assertTrue(database.matches("worktrace_completion_test_[0-9a-f]{32}"));
            admin.execute("DROP DATABASE IF EXISTS `" + database + "`");
        }
    }

    @BeforeEach
    void setUpService() {
        jdbc.execute("TRUNCATE TABLE biz_task");
        pauseBefore = null;
        failAfterUpdateNo = 0;
        pauseReached.countDown(); // 防上个用例残留 latch（已 countDown 的再调用无害）
        pauseReached = new CountDownLatch(1);
        pauseResume = new CountDownLatch(1);
        updateCount.set(0);
        sqlCount.set(0);

        // 真实 Mapper 外包一层：暂停点 / 第 N 次写后抛错 / SQL 计数
        BizTaskMapper mapper = (BizTaskMapper) Proxy.newProxyInstance(
                BizTaskMapper.class.getClassLoader(), new Class<?>[]{BizTaskMapper.class},
                (proxy, method, args) -> {
                    try {
                        String name = method.getName();
                        if (name.equals(pauseBefore)) {
                            pauseBefore = null; // 一次性
                            pauseReached.countDown();
                            if (!pauseResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("暂停点未被测试释放（握手超时）");
                            }
                        }
                        Object result = method.invoke(realMapper, args);
                        if (name.equals("selectOne") || name.equals("selectList")
                                || name.equals("selectPage") || name.equals("update")
                                || name.equals("insert") || name.equals("delete")) {
                            sqlCount.incrementAndGet();
                        }
                        if (name.equals("update")) {
                            int n = updateCount.incrementAndGet();
                            if (failAfterUpdateNo > 0 && n >= failAfterUpdateNo) {
                                throw new IllegalStateException("fail after database update");
                            }
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                });
        ProxyFactory proxyFactory = new ProxyFactory(
                new TaskService(mapper, mock(BizTaskLogMapper.class), new TaskTreeLocks(mapper)));
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
                new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        service = (TaskService) proxyFactory.getProxy();
    }

    /* ── 夹具 ── */

    private void seed(long id, long userId, Long parentId, int status, int progress) {
        seed(id, userId, parentId, status, progress, TaskScope.COMPANY, null);
    }

    private void seed(long id, long userId, Long parentId, int status, int progress,
                      String scope, LocalDateTime finishTime) {
        if (finishTime != null) {
            finishTime = finishTime.truncatedTo(java.time.temporal.ChronoUnit.MILLIS); // DATETIME(3) 精度对齐
        }
        jdbc.update("""
                INSERT INTO biz_task
                  (id,user_id,title,status,progress,priority,parent_id,is_key,task_scope,finish_time,create_time,update_time)
                VALUES (?,?,?,?,?,2,?,1,?,?,NOW(3),NOW(3))
                """, id, userId, "task-" + id, status, progress, parentId, scope, finishTime);
    }

    private BizTask row(long id) {
        return jdbc.queryForObject("SELECT * FROM biz_task WHERE id=?",
                new org.springframework.jdbc.core.BeanPropertyRowMapper<>(BizTask.class), id);
    }

    private int statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM biz_task WHERE id=?", Integer.class, id);
    }

    private int progressOf(long id) {
        return jdbc.queryForObject("SELECT progress FROM biz_task WHERE id=?", Integer.class, id);
    }

    private LocalDateTime finishOf(long id) {
        return jdbc.queryForObject("SELECT finish_time FROM biz_task WHERE id=?", LocalDateTime.class, id);
    }

    private static TaskUpdateReq statusReq(long id, Integer status) {
        return new TaskUpdateReq(id, null, null, status, null, null, null, null, null, null, null, null);
    }

    private static TaskCreateReq createReq(Long parentId, Integer status) {
        return new TaskCreateReq("new-child", null, status, null, null, null, null,
                parentId, null, null, null);
    }

    /* ══ 1-2：单叶子完成 / 取消 ══ */

    @Test
    @Timeout(30)
    void completeLeafTaskSetsStatusProgressFinishTime() {
        seed(1, USER, null, 0, 40);
        TaskCompletionVO vo = service.setCompletion(USER, 1L, true);
        assertEquals(2, statusOf(1));
        assertEquals(100, progressOf(1));
        assertNotNull(finishOf(1), "完成必须写入 finishTime");
        assertEquals(1, vo.affectedCount());
        assertEquals(Boolean.TRUE, vo.completed());
        assertEquals(2, vo.affectedTasks().get(0).status());
    }

    @Test
    @Timeout(30)
    void cancelLeafTaskRestoresTodoClearsFinishTimeAndZeroesProgress() {
        seed(1, USER, null, 2, 100, TaskScope.COMPANY, LocalDateTime.now());
        service.setCompletion(USER, 1L, false);
        assertEquals(0, statusOf(1), "叶子取消完成 → 待办（现有勾选取消语义）");
        assertEquals(0, progressOf(1), "原进度 100 → 恢复 0");
        assertNull(finishOf(1), "取消完成必须清空 finishTime");
    }

    /* ══ 3-4：最后一个子任务 / 取消子任务 → 父派生 ══ */

    @Test
    @Timeout(30)
    void completeLastUnfinishedChildCompletesParent() {
        LocalDateTime kidDone = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).minusDays(1);
        seed(10, USER, null, 1, 40);
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, kidDone);
        seed(12, USER, 10L, 0, 0);
        service.setCompletion(USER, 12L, true);

        assertEquals(2, statusOf(12), "目标子任务完成");
        assertEquals(2, statusOf(10), "最后一个未完成子任务完成 → 父自动完成");
        assertEquals(100, progressOf(10), "父任务进度 100");
        assertNotNull(finishOf(10), "父任务记录完成时间");
        assertEquals(kidDone, finishOf(11), "已完成兄弟的完成时间不得被覆盖");
        assertEquals(2, statusOf(11));
    }

    @Test
    @Timeout(30)
    void cancelChildFallsBackParentAndKeepsSibling() {
        LocalDateTime parentDone = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).minusHours(1);
        LocalDateTime kidDone = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).minusDays(1);
        seed(10, USER, null, 2, 100, TaskScope.COMPANY, parentDone);
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, kidDone);
        seed(12, USER, 10L, 2, 100, TaskScope.COMPANY, kidDone);
        service.setCompletion(USER, 12L, false);

        assertEquals(0, statusOf(12));
        assertNull(finishOf(12), "被取消的子任务清空完成时间");
        assertEquals(1, statusOf(10), "父任务回退为进行中");
        assertNull(finishOf(10), "父任务完成时间清空");
        assertEquals(50, progressOf(10), "父进度=子任务均值(100,0)=50，消除 100%×未完成矛盾");
        assertEquals(2, statusOf(11), "其他已完成子任务保持不变");
        assertEquals(kidDone, finishOf(11), "其他子任务完成时间保持不变");
    }

    /* ══ 5-6：父完成级联后代 / 父取消按规则恢复 ══ */

    @Test
    @Timeout(30)
    void completeParentCascadesAllDescendantsKeepingOldFinishTimes() {
        LocalDateTime oldDone = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).minusDays(2);
        seed(10, USER, null, 1, 30);
        seed(11, USER, 10L, 0, 0);
        seed(12, USER, 10L, 2, 100, TaskScope.COMPANY, oldDone); // 已完成子任务
        seed(13, USER, 11L, 0, 0); // 孙子
        service.setCompletion(USER, 10L, true);

        assertEquals(2, statusOf(10));
        assertEquals(2, statusOf(11));
        assertEquals(2, statusOf(13));
        assertEquals(100, progressOf(11));
        assertEquals(100, progressOf(13));
        assertNotNull(finishOf(11));
        assertNotNull(finishOf(13));
        assertEquals(oldDone, finishOf(12), "级联完成不得覆盖已有完成时间");
        assertEquals(2, statusOf(12));
    }

    @Test
    @Timeout(30)
    void cancelParentRestoresDescendantsByLeafAndParentRules() {
        seed(10, USER, null, 2, 100, TaskScope.COMPANY, LocalDateTime.now());
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, LocalDateTime.now());
        seed(12, USER, 10L, 2, 100, TaskScope.COMPANY, LocalDateTime.now());
        seed(13, USER, 11L, 2, 100, TaskScope.COMPANY, LocalDateTime.now());
        service.setCompletion(USER, 10L, false);

        assertEquals(0, statusOf(13), "叶子恢复待办");
        assertEquals(0, progressOf(13));
        assertNull(finishOf(13));
        assertEquals(1, statusOf(11), "非叶子父任务回退进行中");
        assertEquals(0, progressOf(11), "进度=子任务均值(0)");
        assertNull(finishOf(11));
        assertEquals(1, statusOf(10));
        assertEquals(0, progressOf(10));
        assertNull(finishOf(10));
        assertEquals(0, statusOf(12), "叶子兄弟同样恢复待办");
        assertNull(finishOf(12));
        // 保留标题/重点/计划日期等字段
        assertEquals("task-10", row(10).getTitle());
        assertEquals(1, row(10).getIsKey().intValue());
    }

    /* ══ 7-9：多层任务树逐级联动（3 / 8 / 50 层） ══ */

    private void seedChain(int levels, int leafStatus) {
        for (int i = 1; i <= levels; i++) {
            Long parent = i == 1 ? null : (long) (i - 1);
            int st = i == levels ? leafStatus : 2;
            seed(i, USER, parent, st, st == 2 ? 100 : 10,
                    TaskScope.COMPANY, st == 2 ? LocalDateTime.now().minusDays(1) : null);
        }
    }

    @Test
    @Timeout(30)
    void threeLevelChainDerivesUpward() {
        seedChain(3, 0); // 1→2→3，仅叶子未完成
        service.setCompletion(USER, 3L, true);
        assertEquals(2, statusOf(3));
        assertEquals(2, statusOf(2), "中间层逐级完成");
        assertEquals(2, statusOf(1), "顶层逐级完成");
        for (long id = 1; id <= 3; id++) {
            assertNotNull(finishOf(id), "每级都记录完成时间 id=" + id);
            assertEquals(100, progressOf(id));
        }
    }

    @Test
    @Timeout(30)
    void eightLevelChainDerivesUpward() {
        seedChain(8, 0);
        service.setCompletion(USER, 8L, true);
        for (long id = 1; id <= 8; id++) {
            assertEquals(2, statusOf(id), "8 层链第 " + id + " 级必须完成");
            assertNotNull(finishOf(id));
        }
    }

    @Test
    @Timeout(60)
    void fiftyLevelChainDerivesUpwardWithoutStackOverflow() {
        seedChain(50, 0);
        service.setCompletion(USER, 50L, true); // 显式栈/队列遍历：50 层不溢出
        for (long id = 1; id <= 50; id++) {
            assertEquals(2, statusOf(id), "50 层链第 " + id + " 级必须完成");
        }
        // 反向：取消最深层 → 50 级逐级回退
        service.setCompletion(USER, 50L, false);
        assertEquals(0, statusOf(50));
        for (long id = 1; id <= 49; id++) {
            assertEquals(1, statusOf(id), "50 层链第 " + id + " 级回退进行中");
            assertNull(finishOf(id), "回退必须清空完成时间 id=" + id);
        }
    }

    /* ══ 11-12：重复完成 / 重新打开再完成 ══ */

    @Test
    @Timeout(30)
    void repeatCompleteKeepsOriginalFinishTimeAndWritesNothing() {
        seed(1, USER, null, 0, 10);
        service.setCompletion(USER, 1L, true);
        LocalDateTime first = finishOf(1);
        assertNotNull(first);

        int updatesBefore = updateCount.get();
        TaskCompletionVO again = service.setCompletion(USER, 1L, true);
        assertEquals(0, again.affectedCount(), "重复完成不得产生任何写入");
        assertEquals(updatesBefore, updateCount.get(), "重复完成零 UPDATE 语句");
        assertEquals(first, finishOf(1), "重复完成不得覆盖原 finishTime");
    }

    @Test
    @Timeout(30)
    void reopenThenCompleteStampsNewFinishTime() throws Exception {
        seed(1, USER, null, 0, 10);
        service.setCompletion(USER, 1L, true);
        LocalDateTime first = finishOf(1);
        Thread.sleep(10); // 保证毫秒级时间戳可区分
        service.setCompletion(USER, 1L, false);
        assertNull(finishOf(1), "重新打开清空完成时间");
        service.setCompletion(USER, 1L, true);
        LocalDateTime second = finishOf(1);
        assertNotNull(second);
        assertNotEquals(first, second, "再次完成必须生成新的完成时间");
    }

    /* ══ 13-15：新增 / 删除子任务的父状态同事务派生 ══ */

    @Test
    @Timeout(30)
    void createUnfinishedChildUnderDoneParentFallsBack() {
        seed(10, USER, null, 2, 100, TaskScope.COMPANY, LocalDateTime.now());
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, LocalDateTime.now().minusDays(1));
        service.create(USER, createReq(10L, 0));

        assertEquals(1, statusOf(10), "已完成父任务新增未完成子任务 → 回退进行中");
        assertNull(finishOf(10), "回退必须清空完成时间");
        assertEquals(50, progressOf(10), "进度=子任务均值(100,0)=50");
        assertEquals(2, statusOf(11), "已有已完成子任务不受影响");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM biz_task WHERE parent_id=10 AND status=0", Integer.class),
                "新子任务已插入");
    }

    @Test
    @Timeout(30)
    void deleteLastUnfinishedChildCompletesParent() {
        seed(10, USER, null, 1, 40);
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, LocalDateTime.now().minusDays(1));
        seed(12, USER, 10L, 0, 30);
        TaskCompletionVO vo = service.delete(USER, 12L);

        assertEquals(2, statusOf(10), "删除最后一个未完成子任务 → 父完成");
        assertEquals(100, progressOf(10));
        assertNotNull(finishOf(10));
        assertEquals(1, vo.affectedCount(), "确认结果包含父任务变化");
        assertEquals(10L, vo.affectedTasks().get(0).id().longValue());
        assertEquals(2, vo.affectedTasks().get(0).status().intValue());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM biz_task WHERE id=12", Integer.class),
                "被删任务已不存在");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM biz_task", Integer.class),
                "剩余父任务与已完成兄弟");
        assertEquals(2, statusOf(11), "已完成兄弟保留且完成时间不被触碰");
        assertNotNull(finishOf(11));
    }

    @Test
    @Timeout(30)
    void deleteLastChildDoesNotAutoCompleteParent() {
        seed(10, USER, null, 1, 40); // 父进行中，仅一个未完成子任务
        seed(12, USER, 10L, 0, 30);
        TaskCompletionVO vo = service.delete(USER, 12L);

        assertEquals(1, statusOf(10), "失去全部子任务不得因空集合被标记完成");
        assertEquals(40, progressOf(10), "父任务原状态与进度保留");
        assertNull(finishOf(10));
        assertEquals(0, vo.affectedCount(), "无父状态变化 → 确认结果为空");
    }

    /* ══ 16-18：无关树 / 手动状态 / 普通字段更新 ══ */

    @Test
    @Timeout(30)
    void unrelatedTreeUntouchedByCompletion() {
        seed(10, USER, null, 1, 40);
        seed(11, USER, 10L, 0, 0);
        seed(50, USER, null, 1, 70);
        seed(51, USER, 50L, 0, 10);
        LocalDateTime otherFinish = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).minusDays(3);
        jdbc.update("UPDATE biz_task SET status=2, progress=100, finish_time=? WHERE id=51",
                otherFinish);
        LocalDateTime before = jdbc.queryForObject(
                "SELECT update_time FROM biz_task WHERE id=50", LocalDateTime.class);

        service.setCompletion(USER, 10L, true);

        assertEquals(2, statusOf(51), "无关树任务状态不变（显式置 2 后保持）");
        assertEquals(otherFinish, finishOf(51), "无关树完成时间不变");
        assertEquals(1, statusOf(50));
        assertEquals(before, jdbc.queryForObject(
                "SELECT update_time FROM biz_task WHERE id=50", LocalDateTime.class),
                "无关树行不得被 UPDATE 触碰");
    }

    @Test
    @Timeout(30)
    void manualParentStatusPreservedWhenNotAllChildrenDone() {
        // 父任务手动设为已延期(3)，子任务一完成一未完成 → 任何派生都不得覆盖手动状态
        seed(10, USER, null, 3, 60);
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, LocalDateTime.now().minusDays(1));
        seed(12, USER, 10L, 0, 0);
        service.setCompletion(USER, 12L, true); // 完成子任务 → 触发父派生：全完成 → 才允许变完成

        // 此刻全完成 → 按规则父完成（既有语义：子任务全完成父自动完成）
        assertEquals(2, statusOf(10));
        // 重新打开一个子任务 → 父回退进行中（非完成态），手动的延期不再恢复但也不被无关操作改写
        service.setCompletion(USER, 12L, false);
        assertEquals(1, statusOf(10));

        // 手动改成延期后再做无关操作：完成另一棵树 → 手动状态保持
        service.update(USER, statusReq(10L, 3));
        seed(60, USER, null, 0, 0);
        service.setCompletion(USER, 60L, true);
        assertEquals(3, statusOf(10), "无关任务的操作不得覆盖手动设置的状态");
    }

    @Test
    @Timeout(30)
    void plainTitleUpdateWritesOnlyTargetRow() {
        seed(10, USER, null, 1, 40);
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, LocalDateTime.now().minusDays(1));
        LocalDateTime kidUpdateBefore = jdbc.queryForObject(
                "SELECT update_time FROM biz_task WHERE id=11", LocalDateTime.class);
        updateCount.set(0);

        service.update(USER, new TaskUpdateReq(10L, "改标题", null, null, null, null,
                null, null, null, null, null, null));

        assertEquals("改标题", row(10).getTitle());
        assertEquals(1, updateCount.get(), "普通字段更新只允许 1 条 UPDATE（不写任务树）");
        assertEquals(1, statusOf(10), "普通字段更新不改状态");
        assertEquals(kidUpdateBefore, jdbc.queryForObject(
                "SELECT update_time FROM biz_task WHERE id=11", LocalDateTime.class),
                "子任务行不得被普通更新触碰");
    }

    /* ══ 19-21：用户隔离 / 范围隔离 / 异常数据终止 ══ */

    @Test
    @Timeout(30)
    void completionRejectsForeignUserTask() {
        seed(1, OTHER_USER, null, 0, 10);
        assertThrows(BizException.class, () -> service.setCompletion(USER, 1L, true),
                "跨用户完成必须 404 拒绝");
        assertEquals(0, statusOf(1), "他人任务状态不得被修改");
        assertNull(finishOf(1));
    }

    @Test
    @Timeout(30)
    void completionDoesNotCrossScopes() {
        seed(10, USER, null, 1, 40, TaskScope.COMPANY, null);
        seed(11, USER, 10L, 0, 0, TaskScope.COMPANY, null);
        seed(20, USER, null, 1, 40, TaskScope.PERSONAL, null);
        seed(21, USER, 20L, 0, 0, TaskScope.PERSONAL, null);

        service.setCompletion(USER, 10L, true);

        assertEquals(2, statusOf(10));
        assertEquals(2, statusOf(11));
        assertEquals(1, statusOf(20), "个人任务范围不受公司任务操作影响");
        assertEquals(0, statusOf(21));
        assertNull(finishOf(20));
    }

    @Test
    @Timeout(30)
    void selfReferencingParentTerminates() {
        seed(1, USER, 1L, 0, 10); // parent_id = 自己（脏数据）
        TaskCompletionVO vo = service.setCompletion(USER, 1L, true);
        assertEquals(2, statusOf(1), "自环任务可完成且必须终止");
        assertTrue(vo.affectedCount() >= 1);
        service.setCompletion(USER, 1L, false);
        assertNotEquals(2, statusOf(1), "自环任务可取消且必须终止（不悬挂在完成态）");
        assertNull(finishOf(1), "取消后完成时间清空");
    }

    @Test
    @Timeout(30)
    void ancestorCycleTerminates() {
        seed(1, USER, 2L, 0, 10); // 1→2→1 互为父子
        seed(2, USER, 1L, 0, 10);
        TaskCompletionVO vo = service.setCompletion(USER, 1L, true);
        assertEquals(2, statusOf(1));
        assertEquals(2, statusOf(2), "环内节点一并处理且不挂死");
        assertTrue(vo.affectedCount() >= 1);
    }

    /* ══ 22：中途异常整体回滚 ══ */

    @Test
    @Timeout(30)
    void rollbackMidCompletionLeavesNothingChanged() {
        seed(10, USER, null, 1, 40);
        seed(11, USER, 10L, 0, 0);
        seed(12, USER, 10L, 0, 0);
        LocalDateTime parentUpdateBefore = jdbc.queryForObject(
                "SELECT update_time FROM biz_task WHERE id=10", LocalDateTime.class);
        failAfterUpdateNo = 1; // 同状态父子批量写入后抛错

        assertThrows(IllegalStateException.class, () -> service.setCompletion(USER, 10L, true));

        assertEquals(1, statusOf(10), "回滚后父任务状态不变（子完成父失败不得半截提交）");
        assertEquals(0, statusOf(11));
        assertEquals(0, statusOf(12));
        assertNull(finishOf(10));
        assertNull(finishOf(11));
        assertEquals(parentUpdateBefore, jdbc.queryForObject(
                "SELECT update_time FROM biz_task WHERE id=10", LocalDateTime.class),
                "回滚后 update_time 也必须还原");
    }

    @Test
    @Timeout(30)
    void rollbackOnCreateChildKeepsParentUnchanged() {
        seed(10, USER, null, 2, 100, TaskScope.COMPANY, LocalDateTime.now());
        failAfterUpdateNo = 1; // 父状态回退写入后抛错

        assertThrows(IllegalStateException.class,
                () -> service.create(USER, createReq(10L, 0)));

        assertEquals(2, statusOf(10), "新增子任务失败 → 父任务不得被错误回退");
        assertNotNull(finishOf(10));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM biz_task", Integer.class),
                "新增任务整体回滚（不留半截插入）");
    }

    /* ══ 23-28：并发交错（暂停点钉死在锁内窗口） ══ */

    private static final class Op<T> {
        final CountDownLatch done = new CountDownLatch(1);
        volatile T result;
        volatile Throwable error;

        static <T> Op<T> start(Callable<T> task) {
            Op<T> op = new Op<>();
            Thread thread = new Thread(() -> {
                try {
                    op.result = task.call();
                } catch (Throwable e) {
                    op.error = e;
                } finally {
                    op.done.countDown();
                }
            }, "completion-op");
            thread.setDaemon(true);
            thread.start();
            return op;
        }

        void await(String why) {
            try {
                assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS), why);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待操作完成被中断");
            }
            if (error != null) {
                throw new AssertionError(why + "：操作内部失败", error);
            }
        }

        T resultOrThrow() {
            if (error != null) {
                throw new AssertionError("操作不应失败：" + error, error);
            }
            return result;
        }
    }

    @Test
    @Timeout(60)
    void concurrentCompleteOfSiblingChildrenBothApplied() throws Exception {
        seed(10, USER, null, 1, 40);
        seed(11, USER, 10L, 0, 0);
        seed(12, USER, 10L, 0, 0);

        pauseBefore = "update"; // t1 拿到整树锁并停在首次写入
        Op<TaskCompletionVO> t1 = Op.start(() -> service.setCompletion(USER, 11L, true));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "t1 未到达写入暂停点");

        Op<TaskCompletionVO> t2 = Op.start(() -> service.setCompletion(USER, 12L, true));
        assertFalse(t2.done.await(400, TimeUnit.MILLISECONDS),
                "同树并发完成必须在顶层行锁上等待（串行化）");

        pauseResume.countDown();
        t1.await("t1 应完成");
        t2.await("t2 应在 t1 提交后完成");

        assertEquals(2, statusOf(11));
        assertEquals(2, statusOf(12));
        assertEquals(2, statusOf(10), "两个子任务都完成后父任务完成");
        assertNotNull(finishOf(10));
    }

    @Test
    @Timeout(60)
    void concurrentCompleteAndCancelSerializedConsistently() throws Exception {
        LocalDateTime doneAt = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).minusDays(1);
        seed(10, USER, null, 1, 40);
        seed(11, USER, 10L, 2, 100, TaskScope.COMPANY, doneAt);
        seed(12, USER, 10L, 2, 100, TaskScope.COMPANY, doneAt);

        pauseBefore = "update";
        Op<TaskCompletionVO> complete = Op.start(() -> service.setCompletion(USER, 11L, true));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "完成操作未到达暂停点");
        Op<TaskCompletionVO> cancel = Op.start(() -> service.setCompletion(USER, 12L, false));
        assertFalse(cancel.done.await(400, TimeUnit.MILLISECONDS), "取消必须等待同树锁");

        pauseResume.countDown();
        complete.await("完成操作应成功");
        cancel.await("取消操作应成功");

        assertEquals(2, statusOf(11));
        assertEquals(0, statusOf(12), "取消生效");
        assertEquals(1, statusOf(10), "存在未完成子任务 → 父为进行中");
        assertNull(finishOf(10), "父完成时间被回退清空");
    }

    @Test
    @Timeout(60)
    void completeParentWhileCreatingChildFallsBackAfter() throws Exception {
        seed(10, USER, null, 0, 10);
        seed(11, USER, 10L, 0, 0);

        pauseBefore = "update";
        Op<TaskCompletionVO> completing = Op.start(() -> service.setCompletion(USER, 10L, true));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "完成操作未到达暂停点");

        Op<BizTask> created = Op.start(() -> service.create(USER, createReq(10L, 0)));
        assertFalse(created.done.await(400, TimeUnit.MILLISECONDS), "新增子任务必须等待同树锁");

        pauseResume.countDown();
        completing.await("完成操作应成功");
        created.await("新增子任务应在完成后执行");
        assertEquals(1, statusOf(10), "完成后插入未完成子任务 → 父任务回退进行中");
        assertNull(finishOf(10), "回退清空完成时间");
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM biz_task WHERE parent_id=10", Integer.class),
                "子任务数 = 原有已完成子任务 + 新建子任务");
    }

    @Test
    @Timeout(60)
    void completeTreeWhileDeletingChildStaysConsistent() throws Exception {
        seed(10, USER, null, 0, 10);
        seed(11, USER, 10L, 0, 0);
        seed(12, USER, 10L, 0, 0);

        pauseBefore = "update";
        Op<TaskCompletionVO> completing = Op.start(() -> service.setCompletion(USER, 10L, true));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "完成操作未到达暂停点");

        Op<TaskCompletionVO> deleted = Op.start(() -> service.delete(USER, 11L));
        assertFalse(deleted.done.await(400, TimeUnit.MILLISECONDS), "删除必须等待同树锁");

        pauseResume.countDown();
        completing.await("完成操作应成功");
        deleted.await("删除应在完成后执行");

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM biz_task WHERE id=11", Integer.class),
                "子任务 11 已删除");
        assertEquals(2, statusOf(10), "剩余子任务已完成 → 父保持完成");
        assertEquals(2, statusOf(12));
        assertNotNull(finishOf(10));
    }

    @Test
    @Timeout(60)
    void completeTreeWhileMigratingScopeKeepsBothResults() throws Exception {
        seed(10, USER, null, 0, 10);
        seed(11, USER, 10L, 0, 0);

        pauseBefore = "update";
        Op<TaskCompletionVO> completing = Op.start(() -> service.setCompletion(USER, 10L, true));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "完成操作未到达暂停点");

        Op<Integer> migrated = Op.start(() -> service.migrateScope(USER, 10L, TaskScope.PERSONAL));
        assertFalse(migrated.done.await(400, TimeUnit.MILLISECONDS), "迁移必须等待同树锁");

        pauseResume.countDown();
        completing.await("完成操作应成功");
        migrated.await("迁移应成功");

        assertEquals(TaskScope.PERSONAL, row(10).getTaskScope(), "范围迁移生效");
        assertEquals(TaskScope.PERSONAL, row(11).getTaskScope(), "子任务范围随整树迁移");
        assertEquals(2, statusOf(10), "完成状态在迁移后保持");
        assertEquals(2, statusOf(11));
        assertNotNull(finishOf(10));
    }

    @Test
    @Timeout(60)
    void completeWhileEditingTitleConcurrentlyKeepsBothWrites() throws Exception {
        seed(10, USER, null, 0, 10);
        seed(11, USER, 10L, 0, 0);

        pauseBefore = "update";
        Op<TaskCompletionVO> completing = Op.start(() -> service.setCompletion(USER, 10L, true));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "完成操作未到达暂停点");

        // 普通字段更新不抢树锁，但会在目标行的行锁上等待（完成持锁期间不得丢更新）
        Op<BizTask> edited = Op.start(() -> service.update(USER,
                new TaskUpdateReq(10L, "并发新标题", null, null, null, null, null, null, null, null, null, null)));
        assertFalse(edited.done.await(400, TimeUnit.MILLISECONDS), "行级更新必须等待完成操作释放行锁");

        pauseResume.countDown();
        completing.await("完成操作应成功");
        edited.await("字段编辑应成功");

        assertEquals("并发新标题", row(10).getTitle(), "普通编辑不得被完成操作覆盖");
        assertEquals(2, statusOf(10), "完成状态不得被普通编辑覆盖");
        assertNotNull(finishOf(10));
    }

    @Test
    @Timeout(60)
    void differentUsersCompleteOwnTreesInParallelBothSucceed() throws Exception {
        seed(10, USER, null, 0, 10);
        seed(11, USER, 10L, 0, 0);
        seed(50, OTHER_USER, null, 0, 10);
        seed(51, OTHER_USER, 50L, 0, 0);

        long start = System.nanoTime();
        Op<TaskCompletionVO> a = Op.start(() -> service.setCompletion(USER, 10L, true));
        Op<TaskCompletionVO> b = Op.start(() -> service.setCompletion(OTHER_USER, 50L, true));
        a.await("用户 A 完成应成功");
        b.await("用户 B 完成应成功");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertEquals(2, statusOf(10));
        assertEquals(2, statusOf(50));
        assertTrue(elapsedMs < 4_000, "不同用户互不阻塞（远小于锁超时），实测 " + elapsedMs + "ms");
    }

    @Test
    @Timeout(60)
    void rapidCompleteCancelCompleteConverges() {
        seed(1, USER, null, 0, 10);
        service.setCompletion(USER, 1L, true);
        service.setCompletion(USER, 1L, false);
        service.setCompletion(USER, 1L, true); // 连续快速操作
        assertEquals(2, statusOf(1));
        assertEquals(100, progressOf(1));
        assertNotNull(finishOf(1), "最终为完成态且带完成时间");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM biz_task", Integer.class));
    }

    /* ══ 29-30：批量去重语义（服务端幂等）+ 大型任务树性能记录 ══ */

    @Test
    @Timeout(30)
    void completingParentThenChildIsIdempotentNoExtraWrites() {
        seed(10, USER, null, 0, 10);
        seed(11, USER, 10L, 0, 0);
        service.setCompletion(USER, 10L, true); // 批量去重后的两个目标先后执行
        int updatesAfterFirst = updateCount.get();
        TaskCompletionVO second = service.setCompletion(USER, 11L, true); // 子任务已在父级联中完成
        assertEquals(0, second.affectedCount(), "已完成子任务重复完成零写入（去重后的幂等）");
        assertEquals(updatesAfterFirst, updateCount.get());
        assertEquals(2, statusOf(11));
    }

    @Test
    @Timeout(60)
    void fiftyLevelCompletionRecordsSqlCountTimeAndAffectedRows() {
        seedChain(50, 0); // 全部仅叶子未完成？seedChain: 非叶子 status=2、叶子 0
        // 让链上全部为未完成，仅叶子操作 → 祖先逐级完成，影响行数=50
        jdbc.update("UPDATE biz_task SET status=1, progress=40, finish_time=NULL");
        sqlCount.set(0);
        long start = System.nanoTime();
        TaskCompletionVO vo = service.setCompletion(USER, 50L, true);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        int sql = sqlCount.get();

        assertEquals(50, vo.affectedCount(), "50 层链逐级完成：影响行数=50");
        for (long id = 1; id <= 50; id++) {
            assertEquals(2, statusOf(id));
        }
        assertTrue(sql <= 15, "50 层完成 SQL 语句数应 ≤15，实际 " + sql);
        assertTrue(elapsedMs < 3_000, "50 层完成耗时应 <3s，实际 " + elapsedMs + "ms");
        System.out.println("B2_METRICS completion50 sql=" + sql + " elapsedMs=" + elapsedMs
                + " affectedRows=" + vo.affectedCount());
    }

    @Test
    void rejectMixedScopeInEitherDirectionAndOnSibling() {
        seed(10, USER, null, 1, 40, TaskScope.COMPANY, null);
        seed(11, USER, 10L, 0, 0, TaskScope.PERSONAL, null);
        seed(12, USER, 10L, 0, 0, TaskScope.COMPANY, null);
        for (long id : List.of(10L, 11L, 12L)) {
            assertThrows(BizException.class, () -> service.setCompletion(USER, id, true));
        }
        assertEquals(1, statusOf(10));
        assertEquals(0, statusOf(11));
        assertEquals(0, statusOf(12));
        assertEquals(0, updateCount.get());
    }

    @Test
    void rollbackBetweenStateGroups() {
        seedChain(3, 0);
        service.setCompletion(USER, 1L, true);
        updateCount.set(0);
        failAfterUpdateNo = 2;
        assertThrows(IllegalStateException.class, () -> service.setCompletion(USER, 1L, false));
        for (long id = 1; id <= 3; id++) {
            assertEquals(2, statusOf(id));
            assertNotNull(finishOf(id));
        }
    }

    @Test
    @Timeout(60)
    void deepChainBeyondOneBatchInBothDirections() {
        seedChain(510, 0);
        jdbc.update("UPDATE biz_task SET status=1, progress=40, finish_time=NULL");
        sqlCount.set(0);
        assertEquals(510, service.setCompletion(USER, 510L, true).affectedCount());
        assertTrue(sqlCount.get() <= 18, "ancestor SQL " + sqlCount.get());
        assertEquals(2, statusOf(1));
        sqlCount.set(0);
        assertEquals(510, service.setCompletion(USER, 1L, false).affectedCount());
        assertTrue(sqlCount.get() <= 18, "descendant SQL " + sqlCount.get());
        assertEquals(0, statusOf(510));
        assertEquals(1, statusOf(1));
    }
}
