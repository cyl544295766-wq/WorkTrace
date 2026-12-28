package com.worktrace.task.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.worktrace.common.api.Result;
import com.worktrace.common.exception.BizException;
import com.worktrace.task.TaskScope;
import com.worktrace.task.dto.TaskUpdateReq;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 可选真实 MySQL 集成测试：只连接本机临时 MySQL 容器，创建随机独立测试库并在结束时删除。
 * 设置 WT_SCOPE_MYSQL_TEST=1、WT_SCOPE_MYSQL_PORT、WT_SCOPE_MYSQL_PASSWORD 后运行；不会连接 work_system。
 */
@EnabledIfEnvironmentVariable(named = "WT_SCOPE_MYSQL_TEST", matches = "1")
class TaskScopeTransactionTest {

    private static final String OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    private static JdbcTemplate admin;
    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource dataSource;
    private static BizTaskMapper realMapper;
    private static String database;
    private final AtomicBoolean failAfterUpdate = new AtomicBoolean();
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
        database = "worktrace_scope_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE `" + database + "`");
        dataSource = new DriverManagerDataSource(mysql + database + OPTIONS, user, password);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE biz_task (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT, user_id BIGINT NOT NULL, title VARCHAR(255), content TEXT,
                  status INT NOT NULL, progress INT, priority INT, plan_date DATE, actual_hours DECIMAL(10,2),
                  parent_id BIGINT, category VARCHAR(32), is_key INT, task_scope VARCHAR(16) NOT NULL,
                  finish_time DATETIME(3), create_time DATETIME(3), update_time DATETIME(3)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("CREATE TABLE sys_user(id BIGINT PRIMARY KEY)");
        jdbc.execute("INSERT INTO sys_user VALUES(100)");
        var sql = new org.springframework.core.io.FileSystemResource("db/17_portal_history.sql");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(sql).execute(dataSource);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(sql).execute(dataSource);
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
            assertTrue(database.matches("worktrace_scope_test_[0-9a-f]{32}"));
            admin.execute("DROP DATABASE IF EXISTS `" + database + "`");
        }
    }

    @BeforeEach
    void seedAndCreateTransactionalService() {
        jdbc.update("DELETE FROM biz_task");
        seed(10L, 100L, null);
        seed(11L, 100L, 10L);
        seed(12L, 100L, 11L);
        seed(50L, 200L, null);
        BizTaskMapper mapper = (BizTaskMapper) Proxy.newProxyInstance(
                BizTaskMapper.class.getClassLoader(), new Class<?>[]{BizTaskMapper.class}, (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(realMapper, args);
                        if (method.getName().equals("update") && failAfterUpdate.get()) {
                            // 先真实更新数据库，再抛出异常，验证 Spring 事务确实撤销已发生的写入。
                            throw new IllegalStateException("fail after database update");
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        ProxyFactory proxy = new ProxyFactory(
                new TaskService(mapper, mock(BizTaskLogMapper.class), new TaskTreeLocks(mapper)));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(dataSource),
                new AnnotationTransactionAttributeSource()));
        service = (TaskService) proxy.getProxy();
    }

    @Test
    void portalRetryAndHistoricalTransitions() throws Exception {
        var api = new com.worktrace.task.web.PortalTaskController(jdbc, service);
        var session = new org.springframework.mock.web.MockHttpSession();
        session.setAttribute("LOGIN_USER", new com.worktrace.auth.dto.LoginUser(100L,"test","test"));
        var command = new com.worktrace.task.web.PortalTaskController.Command(UUID.randomUUID(),"portal","","PERSONAL");
        var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var first = tx.execute(t -> api.create(command,session));
        var replay = tx.execute(t -> api.create(command,session));
        assertEquals(first.data(),replay.data());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM biz_task WHERE title='portal'",Integer.class));
        jdbc.update("UPDATE biz_task SET status=2 WHERE id=10");
        jdbc.update("UPDATE task_status_event SET changed_at='2026-12-18 11:00:00' WHERE task_id=10 AND status=2");
        jdbc.update("UPDATE biz_task SET status=1 WHERE id=10");
        jdbc.update("UPDATE task_status_event SET changed_at='2026-12-23 12:00:00' WHERE task_id=10 AND old_status=2");
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/api/tasks/status-events?from=2026-12-21&to=2026-12-27&page=1").session(session))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.records[0].oldStatus").value(2))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.records[0].taskId").value(10));
        var day = java.time.LocalDate.of(2026,12,18);
        assertTrue(api.events(day,day,1,session).data().toString().contains("status=2"));
        assertTrue(api.events(day.plusDays(5),day.plusDays(5),1,session).data().toString().contains("oldStatus=2"));
        session.setAttribute("LOGIN_USER", new com.worktrace.auth.dto.LoginUser(999L,"other","other"));
        assertTrue(api.events(day,day,1,session).data().toString().contains("total=0"));
    }

    private void seed(Long id, Long userId, Long parentId) {
        jdbc.update("""
                INSERT INTO biz_task
                  (id,user_id,title,status,progress,priority,parent_id,is_key,task_scope,create_time,update_time)
                VALUES (?,?,?,0,25,2,?,1,'COMPANY',NOW(3),NOW(3))
                """, id, userId, "scope test", parentId);
    }

    @Test
    void migratesWholeTreeWithoutChangingOtherUsersOrTaskFields() {
        List<?> before = jdbc.queryForList("SELECT id,parent_id,status,progress,is_key FROM biz_task ORDER BY id");
        assertEquals(3, service.migrateScope(100L, 10L, TaskScope.PERSONAL));
        assertEquals(List.of("PERSONAL", "PERSONAL", "PERSONAL"), ownedScopes());
        assertEquals("COMPANY", jdbc.queryForObject("SELECT task_scope FROM biz_task WHERE id=50", String.class));
        assertEquals(before, jdbc.queryForList("SELECT id,parent_id,status,progress,is_key FROM biz_task ORDER BY id"));
    }

    @Test
    void exceptionAfterRealUpdateRollsBackEntireTree() {
        failAfterUpdate.set(true);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.migrateScope(100L, 10L, TaskScope.PERSONAL));
        assertEquals("fail after database update", error.getMessage());
        assertEquals(List.of("COMPANY", "COMPANY", "COMPANY"), ownedScopes());
    }

    @Test
    void childMigrationIsRejectedAndLeavesDatabaseUnchanged() {
        BizException error = assertThrows(BizException.class,
                () -> service.migrateScope(100L, 11L, TaskScope.PERSONAL));
        assertEquals(Result.BAD_REQUEST, error.getCode());
        assertEquals(List.of("COMPANY", "COMPANY", "COMPANY"), ownedScopes());
    }

    /**
     * 普通更新的字段语义（真实 MySQL 回读）：
     * 未提交字段 = 保留原值；clearFields = 写成 NULL 且只动声明的列。
     * 这是前端「只提交变更字段 + 明确清空」能成立的服务端基础。
     */
    @Test
    void updateKeepsUnsentFieldsAndClearsOnlyExplicitlyClearedOnes() {
        jdbc.update("UPDATE biz_task SET plan_date='2026-12-10', actual_hours=5.50, priority=3 WHERE id=10");

        // 只提交 title：未提交的 plan_date/actual_hours/priority 必须原样保留
        BizTask afterTitle = service.update(100L, new TaskUpdateReq(10L, "新标题", null, null, null,
                null, null, null, null, null, null));
        assertNotNull(afterTitle);
        assertEquals("新标题", jdbc.queryForObject("SELECT title FROM biz_task WHERE id=10", String.class));
        assertEquals("2026-12-10",
                jdbc.queryForObject("SELECT DATE_FORMAT(plan_date,'%Y-%m-%d') FROM biz_task WHERE id=10", String.class),
                "未提交的计划日期必须保留");
        assertEquals("5.50",
                jdbc.queryForObject("SELECT CAST(actual_hours AS CHAR) FROM biz_task WHERE id=10", String.class),
                "未提交的实际工时必须保留");
        assertEquals(3, jdbc.queryForObject("SELECT priority FROM biz_task WHERE id=10", Integer.class).intValue());

        // 明确清空 actual_hours：只有它变 NULL，其余字段与值都不受影响
        BizTask afterClear = service.update(100L, new TaskUpdateReq(10L, null, null, null, null,
                null, null, null, null, null, List.of("actualHours")));
        assertNotNull(afterClear);
        assertNull(afterClear.getActualHours());
        assertNotNull(jdbc.queryForObject("SELECT plan_date FROM biz_task WHERE id=10", Object.class));
        assertEquals("新标题", jdbc.queryForObject("SELECT title FROM biz_task WHERE id=10", String.class),
                "清空不得波及未提交字段");
        assertEquals(3, jdbc.queryForObject("SELECT priority FROM biz_task WHERE id=10", Integer.class).intValue());
    }

    /** 清空语义的拒绝路径：白名单外字段与「既给值又清空」都必须 400，且不产生任何写入 */
    @Test
    void clearFieldsValidationRejectsWithoutWriting() {
        String titleBefore = jdbc.queryForObject("SELECT title FROM biz_task WHERE id=10", String.class);
        BizException unknown = assertThrows(BizException.class, () -> service.update(100L,
                new TaskUpdateReq(10L, null, null, null, null, null, null, null, null,
                        null, List.of("title"))));
        assertEquals(Result.BAD_REQUEST, unknown.getCode());
        BizException conflict = assertThrows(BizException.class, () -> service.update(100L,
                new TaskUpdateReq(10L, null, null, null, null, null, java.math.BigDecimal.ONE, null, null, null, List.of("actualHours"))));
        assertEquals(Result.BAD_REQUEST, conflict.getCode());
        assertEquals(titleBefore, jdbc.queryForObject("SELECT title FROM biz_task WHERE id=10", String.class),
                "校验失败不得写库");
    }

    /**
     * A4：创建即已完成 → finish_time 落库且与 create_time 同源（真实回读，不是内存断言）；
     * 待办/进行中/延期/缺省、仅传 progress=100 → finish_time 保持 NULL；子任务同样适用。
     */
    @Test
    void createDoneTaskPersistsFinishTimeAndOtherStatusesKeepItNull() {
        // 顶层直接建成已完成
        BizTask done = service.create(100L, createReq(null, 2, null));
        assertEquals(2, done.getStatus());
        assertEquals(100, done.getProgress());
        assertEquals(done.getCreateTime(), done.getFinishTime(), "返回实体：完成时间与创建同源");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM biz_task WHERE id=? AND status=2 AND progress=100 "
                        + "AND finish_time IS NOT NULL AND finish_time = create_time",
                Integer.class, done.getId()),
                "finish_time 必须落库且与 create_time 是同一时间值");

        // 缺省/进行中/延期 + 仅传 progress=100：finish_time 必须为 NULL
        BizTask pending = service.create(100L, createReq(null, null, null));
        assertEquals(0, pending.getStatus(), "缺省状态 = 待办");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM biz_task WHERE id=? AND finish_time IS NOT NULL",
                Integer.class, pending.getId()));
        BizTask progressOnly = service.create(100L, createReq(null, null, 100));
        assertEquals(0, progressOnly.getStatus(), "只传 progress=100 不得改变状态语义");
        assertEquals(100, progressOnly.getProgress());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM biz_task WHERE id=? AND finish_time IS NOT NULL",
                Integer.class, progressOnly.getId()));
        for (int status : new int[]{1, 3}) {
            BizTask other = service.create(100L, createReq(null, status, null));
            assertEquals(status, other.getStatus());
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM biz_task WHERE id=? AND finish_time IS NOT NULL",
                    Integer.class, other.getId()), "status=" + status + " 的 finish_time 必须为 NULL");
        }

        // 子任务创建即已完成：同样落库，范围继承 COMPANY
        BizTask child = service.create(100L, createReq(10L, 2, null));
        assertNotNull(child.getFinishTime());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM biz_task WHERE id=? AND finish_time = create_time AND task_scope='COMPANY'",
                Integer.class, child.getId()), "子任务 finish_time 落库且范围继承不受影响");
    }

    /**
     * A4 回归（真实 MySQL 回读）：首次转已完成打戳 → 重复保存不刷新 → 移出完成清成 NULL。
     */
    @Test
    void updateFinishTimeStampsOnceThenClearsWhenMovedOut() {
        assertNull(jdbc.queryForObject("SELECT finish_time FROM biz_task WHERE id=10", Object.class),
                "种子任务初始无完成时间");

        // 首次转已完成：落库打戳
        BizTask stamped = service.update(100L, statusReq(10L, 2));
        assertNotNull(stamped.getFinishTime(), "首次转已完成回读必须带完成时间");
        LocalDateTime first = jdbc.queryForObject(
                "SELECT finish_time FROM biz_task WHERE id=10", LocalDateTime.class);
        assertNotNull(first, "finish_time 必须真实落库");
        assertEquals(100, jdbc.queryForObject(
                "SELECT progress FROM biz_task WHERE id=10", Integer.class).intValue(), "已完成强制进度 100");

        // 重复保存已完成：不刷新
        service.update(100L, statusReq(10L, 2));
        LocalDateTime second = jdbc.queryForObject(
                "SELECT finish_time FROM biz_task WHERE id=10", LocalDateTime.class);
        assertEquals(first, second, "重复保存已完成不得刷新完成时间");

        // 移出完成：清成 NULL（回读实体与库一致）
        BizTask moved = service.update(100L, statusReq(10L, 0));
        assertNotNull(moved);
        assertNull(moved.getFinishTime(), "移出完成后回读实体的完成时间必须为空");
        assertNull(jdbc.queryForObject("SELECT finish_time FROM biz_task WHERE id=10", Object.class),
                "数据库中的 finish_time 必须被清成 NULL");
        // B2 统一取消完成规则：非完成态不得保留 100% 进度——父任务(10)移出完成时
        // 直接子任务(11)仍为已完成(100)，进度改为子任务均值并封顶 99（消除状态×进度矛盾）
        assertEquals(99, jdbc.queryForObject(
                "SELECT progress FROM biz_task WHERE id=10", Integer.class).intValue(),
                "移出完成后进度=子任务均值且封顶 99（不再保留 100）");
    }

    private static com.worktrace.task.dto.TaskCreateReq createReq(Long parentId, Integer status, Integer progress) {
        return new com.worktrace.task.dto.TaskCreateReq("A4 finish test", null, status, progress,
                null, null, parentId, null, null, null);
    }

    private static TaskUpdateReq statusReq(Long id, Integer status) {
        return new TaskUpdateReq(id, null, null, status, null, null, null, null, null, null, null);
    }

    private List<String> ownedScopes() {
        return jdbc.queryForList("SELECT task_scope FROM biz_task WHERE user_id=100 ORDER BY id", String.class);
    }
}
