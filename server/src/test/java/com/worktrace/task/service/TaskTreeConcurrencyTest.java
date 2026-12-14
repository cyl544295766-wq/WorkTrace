package com.worktrace.task.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.worktrace.common.exception.BizException;
import com.worktrace.task.TaskScope;
import com.worktrace.task.dto.TaskCreateReq;
import com.worktrace.task.entity.BizTask;
import com.worktrace.task.mapper.BizTaskLogMapper;
import com.worktrace.task.mapper.BizTaskMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 任务树并发一致性验收测试：真实 MySQL + Spring 事务代理 + 多独立连接 + CountDownLatch 确定性交错。
 *
 * <p>复用 {@link TaskScopeTransactionTest} 的临时库方案：设置 WT_SCOPE_MYSQL_TEST=1、
 * WT_SCOPE_MYSQL_PORT（非 3306）、WT_SCOPE_MYSQL_PASSWORD 后运行；创建随机
 * {@code worktrace_tree_test_<UUID>} 库并在结束时删除，绝不连接 work_system 或生产库。
 *
 * <p>交错手法：用代理拦截真实 Mapper 的调用点，在<b>已持有顶层行锁</b>的关键位置用
 * CountDownLatch 把线程钉住，再启动对手操作——对手要么阻塞在同一把锁上（等待由
 * {@code performance_schema.data_lock_waits} 条件轮询确认，不是固定 sleep 碰运气），
 * 要么按设计直接完成（隔离场景）。每个场景结束都断言全局不变量：
 * <b>无父子范围不一致、无跨用户父子关联、无孤儿任务</b>，外加锁等待超时的显式 429
 * 与删除中途失败的整树回滚。
 */
@EnabledIfEnvironmentVariable(named = "WT_SCOPE_MYSQL_TEST", matches = "1")
class TaskTreeConcurrencyTest {

    private static final String OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    private static final long WAIT_SECONDS = 15;
    private static final Long USER_A = 100L;
    private static final Long USER_B = 200L;

    private static JdbcTemplate admin;
    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource dataSource;
    private static BizTaskMapper realMapper;
    private static String database;

    /** 一次性暂停点：拦停<b>首个</b>匹配方法的执行（执行前），用于把交错钉死在危险窗口 */
    private volatile String pauseBefore;
    /** 匹配方法真实执行后抛异常（验证事务回滚） */
    private volatile String failAfter;
    private final CountDownLatch pauseReached = new CountDownLatch(1);
    private final CountDownLatch pauseResume = new CountDownLatch(1);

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
        database = "worktrace_tree_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE `" + database + "`");
        dataSource = new DriverManagerDataSource(mysql + database + OPTIONS, user, password);
        jdbc = new JdbcTemplate(dataSource);
        // 与生产 11_biz_tables.sql 同构（含 parent_id 索引），id 用自增以支持新增子任务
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
        // 与生产 application.yml 一致：关闭会话级一级缓存（B2，杜绝同事务内陈旧读）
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
            // 清理只允许本测试生成的随机库名，绝不对业务库执行 DROP。
            assertTrue(database.matches("worktrace_tree_test_[0-9a-f]{32}"));
            admin.execute("DROP DATABASE IF EXISTS `" + database + "`");
        }
    }

    @BeforeEach
    void setUpServiceWithSpringTransactionProxy() {
        jdbc.execute("TRUNCATE TABLE biz_task");
        pauseBefore = null;
        failAfter = null;

        // 真实 Mapper 外再包一层代理：提供「执行前暂停」与「执行后抛错」两个确定性交错点
        BizTaskMapper mapper = (BizTaskMapper) Proxy.newProxyInstance(
                BizTaskMapper.class.getClassLoader(), new Class<?>[]{BizTaskMapper.class},
                (proxy, method, args) -> {
                    try {
                        String name = method.getName();
                        if (name.equals(pauseBefore)) {
                            pauseBefore = null; // 一次性：只拦首个匹配调用，后续调用放行
                            pauseReached.countDown();
                            if (!pauseResume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("暂停点未被测试释放（握手超时）");
                            }
                        }
                        Object result = method.invoke(realMapper, args);
                        if (name.equals(failAfter)) {
                            throw new IllegalStateException("fail after " + name);
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                });

        // Spring 事务代理（与 TaskScopeTransactionTest 同款）：@Transactional 由它生效，
        // 行锁随事务提交/回滚释放；每个操作各自走 DriverManagerDataSource 的独立连接。
        ProxyFactory proxyFactory = new ProxyFactory(
                new TaskService(mapper, mock(BizTaskLogMapper.class), new TaskTreeLocks(mapper)));
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
                new DataSourceTransactionManager(dataSource), new AnnotationTransactionAttributeSource()));
        service = (TaskService) proxyFactory.getProxy();
    }

    /* ── 场景 1：新增子任务 × 整树迁移 ── */

    @Test
    void createChildAndWholeTreeMigrateNeverLeaveScopeMismatch() throws Exception {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);

        // 把新增子任务钉在「已锁树、已复核父范围、INSERT 尚未执行」的窗口
        pauseBefore = "insert";
        Op<BizTask> created = Op.start(() -> service.create(USER_A, createReq(11L, null)));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "新增子任务未到达插入点");

        // 迁移随后启动：必须在顶层行锁上等待，直到新增子任务提交
        Op<Integer> migrated = Op.start(() -> service.migrateScope(USER_A, 10L, TaskScope.PERSONAL));
        awaitMutualExclusion("新增子任务持锁期间，整树迁移应在顶层行锁上等待");

        pauseResume.countDown();
        created.await("新增子任务未完成");
        migrated.await("迁移未在新增子任务提交后完成");

        BizTask child = created.resultOrThrow();
        assertEquals(11L, child.getParentId());
        assertEquals(TaskScope.COMPANY, child.getTaskScope(),
                "插入时父任务尚未迁移，子任务应继承当时的父范围");
        assertEquals(3, migrated.resultOrThrow(), "迁移必须把并发新增进来的子任务一并带走");
        assertEquals(List.of(TaskScope.PERSONAL, TaskScope.PERSONAL, TaskScope.PERSONAL),
                scopesOf(USER_A), "整棵树必须迁移到同一范围");
        assertTreeConsistent();
    }

    /* ── 场景 2：不同层级新增 × 迁移（迁移先持锁，深层新增等待后继承新范围） ── */

    @Test
    void deepCreateDuringMigrateInheritsMigratedScope() throws Exception {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);
        seed(12L, USER_A, 11L, TaskScope.COMPANY);

        // 迁移钉在「已锁树、已收集后代、UPDATE 尚未执行」的窗口
        pauseBefore = "update";
        Op<Integer> migrated = Op.start(() -> service.migrateScope(USER_A, 10L, TaskScope.PERSONAL));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "迁移未到达 UPDATE 暂停点");

        // 深层（第三代）新增子任务：必须在顶层行锁上等待
        Op<BizTask> created = Op.start(() -> service.create(USER_A, createReq(12L, null)));
        awaitMutualExclusion("整树迁移持锁期间，深层新增子任务应在顶层行锁上等待");

        pauseResume.countDown();
        migrated.await("迁移未完成");
        created.await("深层新增未在迁移提交后完成");

        assertEquals(3, migrated.resultOrThrow());
        assertEquals(TaskScope.PERSONAL, created.resultOrThrow().getTaskScope(),
                "子任务必须继承迁移完成后的父范围（而不是读到迁移前的旧范围）");
        assertEquals(List.of(TaskScope.PERSONAL, TaskScope.PERSONAL,
                TaskScope.PERSONAL, TaskScope.PERSONAL), scopesOf(USER_A));
        assertTreeConsistent();
    }

    /* ── 场景 3：同树两次迁移 ── */

    @Test
    void twoMigrationsOnSameTreeSerializeWithoutMixedScopes() throws Exception {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);
        seed(12L, USER_A, 11L, TaskScope.COMPANY);

        pauseBefore = "update";
        Op<Integer> first = Op.start(() -> service.migrateScope(USER_A, 10L, TaskScope.PERSONAL));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "第一次迁移未到达暂停点");

        // 第二次迁移目标为 COMPANY：锁内必须读到第一次的最新结果，而不是旧快照
        Op<Integer> second = Op.start(() -> service.migrateScope(USER_A, 10L, TaskScope.COMPANY));
        awaitMutualExclusion("同树第二次迁移应在第一次持锁期间等待");

        pauseResume.countDown();
        first.await("第一次迁移未完成");
        second.await("第二次迁移未完成");

        assertEquals(3, first.resultOrThrow(), "第一次迁移更新整棵树");
        assertEquals(3, second.resultOrThrow(),
                "第二次迁移在锁内读到最新范围后继续迁移（不得误判幂等返回 0）");
        assertEquals(List.of(TaskScope.COMPANY, TaskScope.COMPANY, TaskScope.COMPANY),
                scopesOf(USER_A), "两次迁移后整棵树必须仍为同一范围");
        assertTreeConsistent();
    }

    /* ── 场景 4：新增子任务 × 删父 ── */

    @Test
    void createChildUnderDeletedParentFailsWithoutOrphan() throws Exception {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);

        // 删除钉在「已锁树、已收集后代、DELETE 尚未执行」的窗口
        pauseBefore = "delete";
        Op<Boolean> deleted = Op.start(() -> service.delete(USER_A, 10L) != null); // B2: delete 返回受影响确认 VO
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "删除未到达 DELETE 暂停点");

        Op<BizTask> created = Op.start(() -> service.create(USER_A, createReq(11L, null)));
        awaitMutualExclusion("删父持锁期间，新增子任务应在顶层行锁上等待");

        pauseResume.countDown();
        deleted.await("删除未完成");
        created.await("新增子任务未得出结果");

        assertEquals(Boolean.TRUE, deleted.resultOrThrow());
        assertNotNull(created.error, "父任务已删除，新增子任务必须失败，不得静默插入");
        assertTrue(created.error instanceof BizException,
                "应返回业务错误而非系统异常：" + created.error);
        assertEquals(400, ((BizException) created.error).getCode());
        assertTrue(created.error.getMessage().contains("父任务"),
                "错误信息应说明父任务问题：" + created.error.getMessage());
        assertEquals(0, count("SELECT COUNT(*) FROM biz_task"),
                "父树已删除，不得残留任何孤儿任务");
        assertTreeConsistent();
    }

    /* ── 场景 5：不同用户 / 不同树隔离（互不阻塞） ── */

    @Test
    void differentUsersAndDifferentTreesDoNotBlockEachOther() throws Exception {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);
        seed(60L, USER_A, null, TaskScope.COMPANY);
        seed(50L, USER_B, null, TaskScope.COMPANY);

        // 用户 A 的树(10) 钉在「已持顶层锁、BFS 尚未执行」——此刻只持有该树顶层行锁
        pauseBefore = "selectList";
        Op<Integer> held = Op.start(() -> service.migrateScope(USER_A, 10L, TaskScope.PERSONAL));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "迁移未到达收集后代的暂停点");

        // 另一用户的树 + 同用户另一棵任务树：必须在不释放上面那把锁的情况下完成
        Op<Integer> otherUser = Op.start(() -> service.migrateScope(USER_B, 50L, TaskScope.PERSONAL));
        Op<BizTask> otherTree = Op.start(() -> service.create(USER_A, createReq(60L, null)));
        assertTrue(otherUser.done.await(WAIT_SECONDS, TimeUnit.SECONDS),
                "不同用户的迁移被无关任务树的锁阻塞（用户隔离失败）");
        assertTrue(otherTree.done.await(WAIT_SECONDS, TimeUnit.SECONDS),
                "同用户不同任务树的新增被无关任务树的锁阻塞（树间隔离失败）");

        // 上面两个操作完成时，被暂停的迁移还没写入
        assertEquals(TaskScope.COMPANY, scopeOf(10L), "被暂停的迁移尚未执行 UPDATE");
        assertEquals(1, otherUser.resultOrThrow());
        assertEquals(60L, otherTree.resultOrThrow().getParentId());
        assertEquals(TaskScope.COMPANY, otherTree.resultOrThrow().getTaskScope());

        pauseResume.countDown();
        held.await("被暂停的迁移未完成");
        assertEquals(2, held.resultOrThrow());

        assertEquals(List.of(TaskScope.PERSONAL, TaskScope.PERSONAL,
                TaskScope.COMPANY, TaskScope.COMPANY), scopesOf(USER_A));
        assertEquals(List.of(TaskScope.PERSONAL), scopesOf(USER_B));
        assertTreeConsistent();
    }

    /* ── 验收缺口 1：后代收集（已持锁、未 UPDATE）的锁不得泄漏到无关任务树 ── */

    @Test
    void sameUserOtherTreeCreateCompletesWhileSubtreeCollected() throws Exception {
        // 树 A 用高 id：让 B 的插入位置（父 id=50 或自增新行）落在 A 的 parent_id 索引扫描区间内，
        // 若锁泄漏（RR 间隙锁），B 必被卡住——本用例即验证该窗口
        seed(100L, USER_A, null, TaskScope.COMPANY);
        seed(101L, USER_A, 100L, TaskScope.COMPANY);
        seed(50L, USER_A, null, TaskScope.COMPANY);

        // A 钉在「后代收集完成（锁定读已持有）、UPDATE 尚未执行」的窗口
        pauseBefore = "update";
        Op<Integer> held = Op.start(() -> service.migrateScope(USER_A, 100L, TaskScope.PERSONAL));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "迁移未到达 UPDATE 暂停点");

        // 同用户另一棵树（锚点不同）新增子任务：A 未释放事务也必须正常完成
        Op<BizTask> other = Op.start(() -> service.create(USER_A, createReq(50L, null)));
        assertTrue(other.done.await(WAIT_SECONDS, TimeUnit.SECONDS),
                "同用户另一棵树的新增被无关任务树后代收集的锁阻塞（锁泄漏到无关树）");
        assertEquals(0, lockWaits(), "A 持锁暂停期间不应有任何连接还在等锁");
        BizTask created = other.resultOrThrow();
        assertEquals(50L, created.getParentId());
        assertEquals(TaskScope.COMPANY, created.getTaskScope());

        pauseResume.countDown();
        held.await("被暂停的迁移未完成");
        assertEquals(2, held.resultOrThrow());
        assertEquals(List.of(TaskScope.COMPANY, TaskScope.PERSONAL,
                TaskScope.PERSONAL, TaskScope.COMPANY), scopesOf(USER_A));
        assertTreeConsistent();
    }

    @Test
    void otherUserTreeCreateCompletesWhileSubtreeCollected() throws Exception {
        seed(100L, USER_A, null, TaskScope.COMPANY);
        seed(101L, USER_A, 100L, TaskScope.COMPANY);
        seed(60L, USER_B, null, TaskScope.COMPANY);

        pauseBefore = "update";
        Op<Integer> held = Op.start(() -> service.migrateScope(USER_A, 100L, TaskScope.PERSONAL));
        assertTrue(pauseReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "迁移未到达 UPDATE 暂停点");

        // 另一用户的顶层新增（parent_id=NULL 排在索引最前端，RR 下正落在 A 扫描出的间隙里）
        Op<BizTask> other = Op.start(() -> service.create(USER_B, createReq(null, null)));
        assertTrue(other.done.await(WAIT_SECONDS, TimeUnit.SECONDS),
                "不同用户的新增被无关任务树后代收集的锁阻塞（锁泄漏到无关树）");
        assertEquals(0, lockWaits(), "A 持锁暂停期间不应有任何连接还在等锁");
        BizTask created = other.resultOrThrow();
        assertNull(created.getParentId());
        assertEquals(TaskScope.COMPANY, created.getTaskScope());

        pauseResume.countDown();
        held.await("被暂停的迁移未完成");
        assertEquals(2, held.resultOrThrow());
        assertEquals(List.of(TaskScope.PERSONAL, TaskScope.PERSONAL), scopesOf(USER_A));
        assertEquals(List.of(TaskScope.COMPANY, TaskScope.COMPANY), scopesOf(USER_B));
        assertTreeConsistent();
    }

    /* ── 验收缺口 2：INSERT 阶段的锁冲突必须返回 429 且无残留 ── */

    @Test
    void insertLockWaitTimeoutReturns429WithoutResidualWrite() throws Exception {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);

        // 独立连接（不走 Spring，默认 RR）显式锁住 PK 尾部间隙：新行的插入意图必须在此排队。
        // 顶层新增不加树锁，唯一可能等待的语句就是 INSERT——等待点确定在 INSERT 阶段。
        Connection holder = dataSource.getConnection();
        holder.setAutoCommit(false);
        try (Statement statement = holder.createStatement()) {
            statement.execute("SELECT id FROM biz_task WHERE id >= 999999 FOR UPDATE");
        }
        try {
            long startNanos = System.nanoTime();
            Op<BizTask> created = Op.start(() -> service.create(USER_A, createReq(null, null)));
            awaitMutualExclusion("顶层新增的 INSERT 应在尾部间隙锁上等待");
            created.await("INSERT 未在锁等待超时后返回");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertNotNull(created.error, "INSERT 撞锁超时必须失败，不得静默成功");
            assertTrue(created.error instanceof BizException,
                    "应返回业务错误而非系统异常：" + created.error);
            assertEquals(429, ((BizException) created.error).getCode(),
                    "INSERT 锁冲突必须是明确的 429，而不是通用 500");
            assertTrue(created.error.getMessage().contains("稍后重试"),
                    "错误信息必须给出可重试提示：" + created.error.getMessage());
            assertTrue(elapsedMs >= 4_000,
                    "应等待锁超时（约 " + TaskTreeLocks.LOCK_WAIT_SECONDS + "s）后失败，实际 "
                            + elapsedMs + "ms");
            assertEquals(2, count("SELECT COUNT(*) FROM biz_task"),
                    "锁冲突失败必须整体回滚，不得残留任务");
            assertTreeConsistent();
        } finally {
            holder.rollback();
            holder.close();
        }
    }

    /* ── 补充 1：锁等待超时必须返回明确 429，绝不静默成功 ── */

    @Test
    void lockWaitTimeoutReturnsExplicitConflictError() throws Exception {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);

        // 独立连接抢先锁住整棵树的顶层行（模拟另一个长事务占锁）
        Connection holder = dataSource.getConnection();
        holder.setAutoCommit(false);
        try (Statement statement = holder.createStatement()) {
            statement.execute("SELECT id FROM biz_task WHERE id = 10 FOR UPDATE");
        }
        try {
            long start = System.nanoTime();
            BizException error = assertThrows(BizException.class,
                    () -> service.migrateScope(USER_A, 10L, TaskScope.PERSONAL));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertEquals(429, error.getCode(), "锁等待超时必须是明确的 429，而不是 500 或静默成功");
            assertTrue(error.getMessage().contains("稍后重试"),
                    "错误信息必须给出可操作提示：" + error.getMessage());
            assertTrue(elapsedMs >= 4_000,
                    "应等待行锁超时（约 " + TaskTreeLocks.LOCK_WAIT_SECONDS + "s）后失败，实际 "
                            + elapsedMs + "ms");
            assertTrue(elapsedMs < 20_000, "锁等待超时未按会话级上限触发，耗时 " + elapsedMs + "ms");
            assertEquals(List.of(TaskScope.COMPANY, TaskScope.COMPANY), scopesOf(USER_A),
                    "超时失败后数据必须保持原样");
            assertTreeConsistent();
        } finally {
            holder.rollback();
            holder.close();
        }
    }

    /* ── 补充 2：删除中途失败必须整树回滚 ── */

    @Test
    void deleteFailureAfterRealDeleteRollsBackWholeTree() {
        seed(10L, USER_A, null, TaskScope.COMPANY);
        seed(11L, USER_A, 10L, TaskScope.COMPANY);

        failAfter = "delete"; // 真实 DELETE 执行后再抛异常，验证 Spring 事务确实撤销写入
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.delete(USER_A, 10L));
        assertEquals("fail after delete", error.getMessage());

        assertEquals(List.of(TaskScope.COMPANY, TaskScope.COMPANY), scopesOf(USER_A),
                "删除中途失败必须整树回滚，不得出现删了一半的残树");
        assertTreeConsistent();
    }

    /* ── 断言与工具 ── */

    /**
     * 全局不变量：无孤儿任务、无跨用户父子、无父子范围不一致。
     * 任何并发交错破坏任务树一致性都会在这里被抓出来。
     */
    private void assertTreeConsistent() {
        assertEquals(0, count("""
                        SELECT COUNT(*) FROM biz_task t LEFT JOIN biz_task p ON p.id = t.parent_id
                        WHERE t.parent_id IS NOT NULL AND p.id IS NULL"""),
                "存在孤儿任务（父任务已被删除）");
        assertEquals(0, count("""
                        SELECT COUNT(*) FROM biz_task t JOIN biz_task p ON p.id = t.parent_id
                        WHERE p.user_id <> t.user_id"""),
                "存在跨用户父子关联");
        assertEquals(0, count("""
                        SELECT COUNT(*) FROM biz_task t JOIN biz_task p ON p.id = t.parent_id
                        WHERE p.task_scope <> t.task_scope"""),
                "存在父子任务范围不一致");
    }

    /**
     * 条件轮询（非固定 sleep）：直到出现「某连接在等另一连接的行锁」，
     * 证明互斥真实发生在顶层行锁上；等不到即测试失败。
     */
    private static void awaitMutualExclusion(String why) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (lockWaits() > 0) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待行锁状态被中断");
            }
        }
        fail("未观察到行锁等待（树操作之间没有互斥）：" + why);
    }

    /** 当前正在等待行锁的连接数——用来确认「等的是锁」，而不是靠固定 sleep 推测 */
    private static int lockWaits() {
        Integer waiting = jdbc.queryForObject(
                "SELECT COUNT(*) FROM performance_schema.data_lock_waits", Integer.class);
        return waiting == null ? 0 : waiting;
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    private String scopeOf(long id) {
        return jdbc.queryForObject("SELECT task_scope FROM biz_task WHERE id = ?", String.class, id);
    }

    /** 按 id 升序返回该用户的全部范围（顺带覆盖跨用户数据不混入的断言） */
    private List<String> scopesOf(Long userId) {
        return jdbc.queryForList(
                "SELECT task_scope FROM biz_task WHERE user_id = ? ORDER BY id", String.class, userId);
    }

    private void seed(Long id, Long userId, Long parentId, String scope) {
        jdbc.update("""
                INSERT INTO biz_task
                  (id,user_id,title,status,progress,priority,parent_id,is_key,task_scope,create_time,update_time)
                VALUES (?,?,?,0,0,2,?,1,?,NOW(3),NOW(3))
                """, id, userId, "task-" + id, parentId, scope);
    }

    private static TaskCreateReq createReq(Long parentId, String scope) {
        return new TaskCreateReq("并发子任务", null, null, null, null, null, null, parentId, null, null, scope);
    }

    /** 后台线程执行一次服务调用，记录结果/异常，供主线程确定性等待 */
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
            }, "tree-concurrency-op");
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
        }

        T resultOrThrow() {
            if (error != null) {
                throw new AssertionError("操作不应失败：" + error, error);
            }
            return result;
        }
    }
}
