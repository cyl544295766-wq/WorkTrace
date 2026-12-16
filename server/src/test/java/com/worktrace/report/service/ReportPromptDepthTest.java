package com.worktrace.report.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.worktrace.report.mapper.BizReportMapper;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * A5 深层报告链路测试（可选真实 MySQL，默认跳过）：通过反射调用 {@code buildPrompt}
 * ——同步与 SSE 共用的数据准备+渲染全链路（骨架 → 容器 → 决策遍历 → 明细 → 跟进 → 渲染），
 * 不是独立遍历工具的单测。设置 WT_SCOPE_MYSQL_TEST=1、WT_SCOPE_MYSQL_PORT、
 * WT_SCOPE_MYSQL_PASSWORD 后运行；随机库 {@code worktrace_prompt_test_<UUID>} 结束即删，
 * 不连接 work_system，不调用真实付费模型（只到 Prompt 为止）。
 */
@EnabledIfEnvironmentVariable(named = "WT_SCOPE_MYSQL_TEST", matches = "1")
class ReportPromptDepthTest {

    private static final String OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    private static final LocalDate START = LocalDate.of(2026, 12, 1);
    private static final LocalDate END = LocalDate.of(2026, 12, 7);

    private static JdbcTemplate admin;
    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource plainDataSource;
    private static CountingDataSource countingDataSource;
    private static BizTaskMapper countingTaskMapper;
    private static BizTaskLogMapper countingLogMapper;
    private static BizTaskMapper realTaskMapper;
    private static BizTaskLogMapper realLogMapper;
    private static String database;
    private static Method buildPrompt;

    private ReportService service;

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
        database = "worktrace_prompt_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE `" + database + "`");
        plainDataSource = new DriverManagerDataSource(mysql + database + OPTIONS, user, password);
        jdbc = new JdbcTemplate(plainDataSource);
        countingDataSource = new CountingDataSource(mysql + database + OPTIONS, user, password);
        jdbc.execute("""
                CREATE TABLE biz_task (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT, user_id BIGINT NOT NULL, title VARCHAR(255), content TEXT,
                  status INT NOT NULL, progress INT, priority INT, plan_date DATE, actual_hours DECIMAL(10,2),
                  parent_id BIGINT, category VARCHAR(32), is_key INT, task_scope VARCHAR(16) NOT NULL,
                  finish_time DATETIME(3), create_time DATETIME(3), update_time DATETIME(3)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE biz_task_log (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT, task_id BIGINT NOT NULL, user_id BIGINT NOT NULL,
                  log_type VARCHAR(16), content TEXT, create_time DATETIME(3)
                ) ENGINE=InnoDB
                """);
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(plainDataSource);
        factory.setConfiguration(configuration);
        SqlSessionFactory sessions = factory.getObject();
        assertNotNull(sessions);
        sessions.getConfiguration().addMapper(BizTaskMapper.class);
        sessions.getConfiguration().addMapper(BizTaskLogMapper.class);
        SqlSessionTemplate template = new SqlSessionTemplate(sessions);
        realTaskMapper = template.getMapper(BizTaskMapper.class);
        realLogMapper = template.getMapper(BizTaskLogMapper.class);
        // A6(IX)：DataSource 代理统计报告准备期间真实执行的全部 SQL（含任务与跟进、按语句分类）
        MybatisConfiguration cfg2 = new MybatisConfiguration();
        cfg2.setMapUnderscoreToCamelCase(true);
        MybatisSqlSessionFactoryBean factory2 = new MybatisSqlSessionFactoryBean();
        factory2.setDataSource(countingDataSource);
        factory2.setConfiguration(cfg2);
        SqlSessionFactory sessions2 = factory2.getObject();
        assertNotNull(sessions2);
        sessions2.getConfiguration().addMapper(BizTaskMapper.class);
        sessions2.getConfiguration().addMapper(BizTaskLogMapper.class);
        SqlSessionTemplate template2 = new SqlSessionTemplate(sessions2);
        countingTaskMapper = template2.getMapper(BizTaskMapper.class);
        countingLogMapper = template2.getMapper(BizTaskLogMapper.class);
        buildPrompt = ReportService.class.getDeclaredMethod("buildPrompt",
                Long.class, String.class, String.class, LocalDate.class, LocalDate.class);
        buildPrompt.setAccessible(true);
    }

    @AfterAll
    static void dropIsolatedDatabase() {
        if (database != null) {
            assertTrue(database.matches("worktrace_prompt_test_[0-9a-f]{32}"));
            admin.execute("DROP DATABASE IF EXISTS `" + database + "`");
        }
    }

    @BeforeEach
    void resetDataAndService() {
        jdbc.update("DELETE FROM biz_task_log");
        jdbc.update("DELETE FROM biz_task");
        service = newService(realTaskMapper, realLogMapper);
    }

    private static ReportService newService(BizTaskMapper taskMapper, BizTaskLogMapper logMapper) {
        return new ReportService(taskMapper, logMapper, mock(BizReportMapper.class),
                new ObjectMapper(), 1, 1);
    }

    /** 反射走真实 buildPrompt（同步/SSE 共用入口），只到 Prompt 为止——不触发模型调用 */
    private static String prompt(ReportService target, Long userId, String scope, String type,
                                 LocalDate start, LocalDate end) {
        try {
            return (String) buildPrompt.invoke(target, userId, scope, type, start, end);
        } catch (InvocationTargetException e) {
            throw new AssertionError("buildPrompt 执行失败: " + e.getCause(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private void task(long id, long user, Long parent, String title, int status,
                      LocalDate activityDay, String scope, String content) {
        jdbc.update("""
                INSERT INTO biz_task
                  (id,user_id,title,content,status,progress,priority,finish_time,parent_id,category,is_key,task_scope,create_time,update_time)
                VALUES (?,?,?,?,?,?,?,?,?, 'OTHER',1,?,?,NOW(3))
                """,
                id, user, title, content, status, status == 2 ? 100 : 0, 2, status == 2 ? activityDay : null, parent, scope, activityDay);
    }

    private void log(long id, long taskId, long user, String type, String content, LocalDateTime time) {
        jdbc.update("INSERT INTO biz_task_log (id,task_id,user_id,log_type,content,create_time) VALUES (?,?,?,?,?,?)",
                id, taskId, user, type, content, time);
    }

    /** A6：反射调 6 参 buildPrompt（带取消信号的 SSE 入口；5 参入口与之等价） */
    private static Method buildPromptWithCancel;

    /** A6：反射设置输入预算字段（测试各预算配置/临界值/非法回退） */
    private static void setBudget(ReportService svc, String field, int value) throws Exception {
        Field f = ReportService.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setInt(svc, value);
    }

    private static String promptCancelling(ReportService svc, BooleanSupplier cancelled) throws Exception {
        if (buildPromptWithCancel == null) {
            buildPromptWithCancel = ReportService.class.getDeclaredMethod("buildPrompt",
                    Long.class, String.class, String.class, LocalDate.class, LocalDate.class,
                    BooleanSupplier.class);
            buildPromptWithCancel.setAccessible(true);
        }
        return (String) buildPromptWithCancel.invoke(svc, 100L, "COMPANY", "DAILY", START, END, cancelled);
    }

    /** A6：层级引用有效性——所有 [父级:T#] 必须指向本 Prompt 中实际写出的 [T#][第… 层] 定义 */
    private static void assertParentRefsValid(String prompt) {
        Set<String> defined = new HashSet<>();
        Matcher def = Pattern.compile("\\[(T\\d+)\\]\\[第").matcher(prompt);
        while (def.find()) {
            defined.add(def.group(1));
        }
        Matcher ref = Pattern.compile("\\[父级:(T\\d+)\\]").matcher(prompt);
        int refs = 0;
        while (ref.find()) {
            refs++;
            assertTrue(defined.contains(ref.group(1)),
                    "父级引用 " + ref.group(1) + " 必须指向已写出的任务编号: " + excerpt(prompt));
        }
        Matcher compressed = Pattern.compile("\\[上级路径已压缩\\]").matcher(prompt);
        if (compressed.find()) {
            assertTrue(prompt.contains("已压缩"), "出现上级路径压缩标记时必须有压缩说明行");
        }
    }

    /** A6：批量插入一条连续父链（首节点父为空，逐个相接；末节点状态可指定，is_key=0 普通任务） */
    private void insertChain(long firstId, int nodes, String prefix, int lastStatus) {
        StringBuilder sql = new StringBuilder("INSERT INTO biz_task "
                + "(id,user_id,title,content,status,progress,priority,finish_time,parent_id,category,is_key,task_scope,create_time,update_time) VALUES ");
        for (int i = 0; i < nodes; i++) {
            if (i > 0) {
                sql.append(',');
            }
            long id = firstId + i;
            Long parent = i == 0 ? null : firstId + i - 1;
            int status = i == nodes - 1 ? lastStatus : 2;
            sql.append('(').append(id).append(",100,'").append(prefix).append("-").append(String.format("%04d", i + 1))
                    .append("',NULL,").append(status).append(',').append(status == 2 ? 100 : 0)
                    .append(",2,'2026-12-03',")
                    .append(parent == null ? "NULL" : parent)
                    .append(",'OTHER',0,'COMPANY','2026-12-03',NOW(3))");
        }
        jdbc.update(sql.toString());
    }

    /**
     * A6(IX)：DataSource 代理——在 enabled 期间统计 prepareStatement 的 SQL 文本
     * （只记语句文本，不记参数值；测试数据初始化/建表/清理不计入，因默认 disabled）。
     */
    private static final class CountingDataSource extends DriverManagerDataSource {
        final java.util.concurrent.atomic.AtomicBoolean enabled = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicInteger selectCount = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.List<String> sqlLog = java.util.Collections.synchronizedList(new ArrayList<>());

        CountingDataSource(String url, String user, String password) {
            super(url, user, password);
        }

        @Override
        public java.sql.Connection getConnection() throws java.sql.SQLException {
            java.sql.Connection delegate = super.getConnection();
            return (java.sql.Connection) Proxy.newProxyInstance(
                    java.sql.Connection.class.getClassLoader(), new Class<?>[]{java.sql.Connection.class},
                    (proxy, method, args) -> {
                        Object result;
                        try {
                            result = method.invoke(delegate, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                        if (enabled.get() && "prepareStatement".equals(method.getName())
                                && args != null && args.length > 0 && args[0] instanceof String sql) {
                            selectCount.incrementAndGet();
                            sqlLog.add(sql);
                        }
                        return result;
                    });
        }

        void reset() {
            selectCount.set(0);
            sqlLog.clear();
        }
    }

    /** 全链路 SQL 计数服务（任务 + 跟进 + 聚合等全部经该 DS 执行的语句） */
    private static ReportService newCountingService() {
        return newService(countingTaskMapper, countingLogMapper);
    }

    /** SQL 分类（IX.2）：log=跟进 / aggregate=聚合 / skeleton=骨架(种子与轮询) / structure=结构分页 / detail=明细与正文 / other */
    static String categorizeSql(String sql) {
        String u = sql.toUpperCase(java.util.Locale.ROOT);
        if (u.contains("BIZ_TASK_LOG")) {
            return "log";
        }
        if (u.contains("COUNT(") || u.contains("SUM(")) {
            return "aggregate";
        }
        if (u.contains("DISTINCT PARENT_ID")) {
            return "skeleton";
        }
        if (u.contains("LIMIT 500")) {
            return "structure";
        }
        if (u.contains("TITLE") || u.contains("CONTENT")) {
            return "detail";
        }
        if (u.contains(" IN (")) {
            return "skeleton-round";
        }
        return "other";
    }

    /** 分类汇总（只含语句文本分类计数，不含参数） */
    static java.util.Map<String, Integer> sqlCategories() {
        java.util.Map<String, Integer> byCat = new java.util.LinkedHashMap<>();
        synchronized (countingDataSource.sqlLog) {
            for (String sql : countingDataSource.sqlLog) {
                byCat.merge(categorizeSql(sql), 1, Integer::sum);
            }
        }
        return byCat;
    }

    private static int occurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    /** 无省略/异常/压缩说明（预算充足且无环时的真实状态） */
    private static void assertNoOmissionNotes(String prompt) {
        assertFalse(prompt.contains("未逐条展开"), "不应出现预算省略说明: " + excerpt(prompt));
        assertFalse(prompt.contains("超出上限未展开"), "不应出现未完成上限说明: " + excerpt(prompt));
        assertFalse(prompt.contains("数据异常"), "不应出现重复/成环说明: " + excerpt(prompt));
        assertFalse(prompt.contains("层级异常"), "不应出现层级异常说明: " + excerpt(prompt));
        assertFalse(prompt.contains("已压缩"), "预算充足时不得触发祖先压缩: " + excerpt(prompt));
        assertFalse(prompt.contains("未完整展示"), "预算充足时不得出现输入预算省略: " + excerpt(prompt));
    }

    private static String excerpt(String prompt) {
        return prompt.length() > 400 ? prompt.substring(0, 400) + "…" : prompt;
    }

    /* ── 1. 八层正常任务树：最深层任务、详情、跟进全部进入最终提示词且不重复 ── */

    @Test
    @Timeout(20)
    void eightLevelChainRendersDeepestWithDetailsAndLogsExactlyOnce() {
        // L1..L7 已完成（都是 L8 的祖先 → 容器恒展开），L8 未完成 + 详情 + 两条跟进
        for (int i = 1; i <= 7; i++) {
            task(100 + i, 100L, i == 1 ? null : 100L + i - 1, "八层-T" + i, 2,
                    LocalDate.of(2026, 12, 3), "COMPANY", null);
        }
        task(108, 100L, 107L, "八层-T8", 1, LocalDate.of(2026, 12, 3), "COMPANY", "第八层详情内容标记");
        log(1, 108, 100L, "DEV", "第八层跟进A标记", LocalDateTime.of(2026, 12, 3, 10, 0));
        log(2, 108, 100L, "NOTE", "第八层跟进B标记", LocalDateTime.of(2026, 12, 3, 11, 0));

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        int prev = -1;
        for (int i = 1; i <= 8; i++) {
            String title = "八层-T" + i;
            int at = p.indexOf(title);
            assertTrue(at >= 0, "第 " + i + " 层任务必须出现在提示词: " + excerpt(p));
            assertTrue(at > prev, "前序渲染顺序必须父先子后: " + title);
            prev = at;
            assertEquals(1, occurrences(p, title), title + " 只能出现一次");
        }
        assertTrue(p.contains("第八层详情内容标记"), "最深层详情必须进入提示词");
        assertTrue(p.contains("第八层跟进A标记"), "最深层跟进 A 必须进入提示词");
        assertTrue(p.contains("第八层跟进B标记"), "最深层跟进 B 必须进入提示词");
        assertTrue(p.contains("共 8 条"), "统计仍是完整口径");
        assertNoOmissionNotes(p);
    }

    /* ── 2. 日期范围：周期外任务不进清单，周期外祖先经骨架补拉仍成链，最深层照常渲染 ── */

    @Test
    @Timeout(20)
    void dateRangeKeepsAncestorsViaSkeletonAndExcludesUnrelatedOutOfPeriodTasks() {
        // A1..A4 周期外（祖先），A5..A8 周期内；最深层带详情
        for (int i = 1; i <= 4; i++) {
            task(110 + i, 100L, i == 1 ? null : 110L + i - 1, "骨架-A" + i, 1,
                    LocalDate.of(2026, 11, 20), "COMPANY", null);
        }
        for (int i = 5; i <= 8; i++) {
            task(110 + i, 100L, 110L + i - 1, "骨架-A" + i, i == 8 ? 1 : 2,
                    LocalDate.of(2026, 12, 3), "COMPANY", i == 8 ? "骨架深层详情标记" : null);
        }
        // 周期外且非祖先：不得进清单
        task(199, 100L, null, "期外-O", 1, LocalDate.of(2026, 11, 20), "COMPANY", null);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        for (int i = 1; i <= 8; i++) {
            assertTrue(p.contains("骨架-A" + i),
                    "第 " + i + " 层（含周期外祖先）必须成链出现: " + excerpt(p));
        }
        assertFalse(p.contains("期外-O"), "周期外非祖先任务不得进入提示词");
        assertTrue(p.contains("骨架深层详情标记"), "骨架链末端的深层详情必须渲染");
        assertNoOmissionNotes(p);
    }

    /* ── 3. 公司/个人范围与跨用户隔离（含跨用户父子 → 孤儿根说明） ── */

    @Test
    @Timeout(20)
    void scopeAndCrossUserIsolationHoldInPrompt() {
        task(201, 100L, null, "公司-T1", 2, LocalDate.of(2026, 12, 3), "COMPANY", null);
        task(202, 100L, 201L, "公司-T2", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);
        task(203, 100L, 202L, "公司-T3", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);
        task(211, 100L, null, "个人-T1", 1, LocalDate.of(2026, 12, 3), "PERSONAL", null);
        task(212, 100L, 211L, "个人-T2", 1, LocalDate.of(2026, 12, 3), "PERSONAL", null);
        task(231, 200L, null, "他人-T1", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);
        log(11, 231, 200L, "DEV", "他人跟进标记", LocalDateTime.of(2026, 12, 3, 9, 0));
        // 跨用户父子：user200 的任务父级指向 user100 的任务 → 查不到 → 孤儿根
        task(241, 200L, 201L, "跨挂-T", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);

        String company = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertTrue(company.contains("公司-T3"), "公司范围深层任务必须出现");
        assertFalse(company.contains("个人-T1"), "个人任务不得混入公司报告");
        assertFalse(company.contains("他人-T1"), "他人任务不得混入");
        assertFalse(company.contains("他人跟进标记"), "他人跟进不得混入");

        String personal = prompt(service, 100L, "PERSONAL", "DAILY", START, END);
        assertTrue(personal.contains("个人-T2"), "个人范围任务必须出现");
        assertFalse(personal.contains("公司-T1"), "公司任务不得混入个人报告");

        String other = prompt(service, 200L, "COMPANY", "DAILY", START, END);
        assertTrue(other.contains("跨挂-T"), "他人自己的任务正常出现");
        assertTrue(other.contains("父任务不在本范围"), "父级跨用户查不到 → 孤儿根说明");
        assertFalse(other.contains("公司-T1"), "父级（他人任务）不得进入清单");
    }

    /* ── 4. 自环 + 祖先环：必须终止、不栈溢出，正常内容不受污染 ── */

    @Test
    @Timeout(15)
    void selfLoopAndAncestorCycleTerminateWithoutHanging() {
        task(301, 100L, null, "常-T1", 2, LocalDate.of(2026, 12, 3), "COMPANY", null);
        task(302, 100L, 301L, "常-T2", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);
        task(310, 100L, 310L, "环-S", 1, LocalDate.of(2026, 12, 3), "COMPANY", null); // 自环
        task(311, 100L, 312L, "环-A", 1, LocalDate.of(2026, 12, 3), "COMPANY", null); // 祖先环 A↔B
        task(312, 100L, 311L, "环-B", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertTrue(p.contains("常-T1") && p.contains("常-T2"), "正常树不受异常数据影响");
        assertEquals(1, occurrences(p, "常-T2"));
        // 单父指向使环节点从任何根都不可达：不进清单、更不能拖死遍历
        assertFalse(p.contains("《环-S"), "自环任务不得进入清单");
        assertFalse(p.contains("《环-A"), "祖先环任务不得进入清单");
        // A5 四修正：环任务从根不可达、清单确有遗漏——必须披露（旧断言 assertFalse(数据异常) 不合理，已替换）
        assertTrue(p.contains("层级异常") && p.contains("请勿推测缺失内容"),
                "成环导致的清单遗漏必须如实披露: " + excerpt(p));
        assertFalse(p.contains("另有 "), "层级异常不得伪装成预算省略: " + excerpt(p));
    }

    /* ── 5. 重复节点（分页期间数据变动导致同 id 重复到达）：访问集去重 + 异常如实说明 ── */

    @Test
    @Timeout(15)
    void duplicateChildRowsAreProcessedOnceWithHonestAnomalyNote() {
        task(401, 100L, null, "重复-R", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);
        task(402, 100L, 401L, "重复-C1", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);
        task(403, 100L, 401L, "重复-C2", 1, LocalDate.of(2026, 12, 3), "COMPANY", null);

        // A6：逐展开节点子级查询已改为批量结构索引——重复行改注入结构扫描分页（LIMIT 500 页），
        // 模拟分页游标期间的并发写导致同 id 出现两次。索引按 id 合并即天然去重，
        // 遍历根本看不到重复（A5 的 visited 分支在此机制下不可达），业务断言保持：
        // 同 id 只渲染一次、统计与预算不被打穿。
        AtomicInteger injected = new AtomicInteger();
        BizTaskMapper dupMapper = (BizTaskMapper) Proxy.newProxyInstance(
                BizTaskMapper.class.getClassLoader(), new Class<?>[]{BizTaskMapper.class},
                (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(realTaskMapper, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("selectList") && args != null && args.length > 0
                            && args[0] instanceof AbstractWrapper<?, ?, ?> w
                            && w.getSqlSegment().contains("LIMIT " + 500)
                            && injected.get() == 0) {
                        @SuppressWarnings("unchecked")
                        List<BizTask> rows = (List<BizTask>) result;
                        if (!rows.isEmpty()) {
                            injected.incrementAndGet();
                            List<BizTask> copy = new ArrayList<>(rows);
                            copy.add(copy.get(0)); // 结构页内出现同一 id 两次
                            return copy;
                        }
                    }
                    return result;
                });
        ReportService dupService = newService(dupMapper, realLogMapper);

        String p = prompt(dupService, 100L, "COMPANY", "DAILY", START, END);

        assertEquals(1, injected.get(), "重复行注入必须实际发生（测试非空跑）");
        assertEquals(1, occurrences(p, "重复-R"), "同 id 只渲染一次（索引按 id 合并去重）");
        assertEquals(1, occurrences(p, "重复-C1"));
        assertEquals(1, occurrences(p, "重复-C2"));
        assertTrue(p.contains("共 3 条"), "统计不因重复行翻倍");
        assertFalse(p.contains("另有 "), "重复行不得造成预算/省略计数错乱: " + excerptTail(p));
        assertFalse(p.contains("未完成任务超出上限"), "重复到达不得把预算计数打穿");
        assertParentRefsValid(p);
    }

    /* ── 6. 50 层更深任务链：终止、不栈溢出、最深层照常渲染 ── */

    @Test
    @Timeout(20)
    void fiftyLevelChainTerminatesAndRendersDeepest() {
        for (int i = 1; i <= 50; i++) {
            task(500 + i, 100L, i == 1 ? null : 500L + i - 1,
                    String.format("深-T%02d", i), i == 50 ? 1 : 2,
                    LocalDate.of(2026, 12, 3), "COMPANY",
                    i == 50 ? "第五十层详情标记" : null);
        }

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertTrue(p.contains("深-T01") && p.contains("深-T50"),
                "链首尾都必须出现，实际提示词: " + excerpt(p));
        assertTrue(p.indexOf("深-T01") < p.indexOf("深-T50"), "前序顺序父先子后");
        assertEquals(1, occurrences(p, "深-T50"), "最深层只出现一次");
        assertTrue(p.contains("第五十层详情标记"), "最深层详情进入提示词");
        assertNoOmissionNotes(p);
        // 层级标注：父子关系可区分——最深层行必须带 [第50层] 与父级编号（前序编号 T49）
        int deepAt = p.indexOf("深-T50");
        String deepLine = p.substring(p.lastIndexOf('\n', deepAt) + 1, p.indexOf('\n', deepAt));
        assertTrue(deepLine.contains("[第50层]") && deepLine.contains("[父级:T49]"),
                "最深层行必须带层级与父级编号: " + deepLine);
        int topAt = p.indexOf("深-T01");
        String topLine = p.substring(p.lastIndexOf('\n', topAt) + 1, p.indexOf('\n', topAt));
        assertTrue(topLine.contains("[第1层]") && !topLine.contains("[父级:"),
                "首层行带层级且不引用父级: " + topLine);
        // 缩进封顶：详情行 = 空白缩进 + "详情："，49 层深度下若不封顶应有 98+2 空格
        int at = p.indexOf("第五十层详情标记");
        int lineStart = p.lastIndexOf('\n', at) + 1;
        String line = p.substring(lineStart, p.indexOf('\n', at));
        assertTrue(line.matches(" {1,14}详情：第五十层详情标记"),
                "详情行缩进必须封顶（≤14 空格），实际: [" + line + "]");
    }

    /* ── 7. 预算耗尽：省略说明数量精确、输出与查询量仍受约束 ── */

    @Test
    @Timeout(30)
    void completedBudgetExhaustionKeepsPreciseNoteAndBoundsQueries() {
        // 600 条已完成顶层任务（超过 NODE_PAGE_SIZE=500 → 根分页必然两页），DAILY 已完成预算 30
        StringBuilder insert = new StringBuilder("INSERT INTO biz_task "
                + "(id,user_id,title,content,status,progress,priority,finish_time,parent_id,category,is_key,task_scope,create_time,update_time) VALUES ");
        for (int i = 1; i <= 600; i++) {
            if (i > 1) {
                insert.append(',');
            }
            insert.append('(').append(400 + i).append(",100,'完成-C")
                    .append(String.format("%03d", i)).append("',NULL,2,100,2,'2026-12-03',NULL,'OTHER',1,'COMPANY','2026-12-03',NOW(3))");
        }
        jdbc.update(insert.toString());

        // A6(IX/X)：DataSource 代理统计报告准备期间全部 SQL（任务+跟进+聚合，按语句分类）；
        // 预热 1 次 + 重复 3 次，记录中位数与最大耗时（避免单次偶然结果）
        countingDataSource.reset();
        countingDataSource.enabled.set(true);
        ReportService countingService = newCountingService();
        long[] runMs = new long[3];
        int[] runSql = new int[3];
        String p = null;
        for (int i = 0; i < 4; i++) {
            countingDataSource.reset(); // 每轮独立计数；最后一轮日志保留供分类统计
            long t0 = System.nanoTime();
            p = prompt(countingService, 100L, "COMPANY", "DAILY", START, END);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (i > 0) {
                runMs[i - 1] = ms;
                runSql[i - 1] = countingDataSource.selectCount.get();
            }
        }
        countingDataSource.enabled.set(false);
        long medianMs = java.util.Arrays.stream(runMs).sorted().toArray()[1];
        long maxMs = java.util.Arrays.stream(runMs).max().orElse(0);
        int maxSql = java.util.Arrays.stream(runSql).max().orElse(0);
        ReportService.PrepMetrics m = countingService.lastPrepMetrics;
        System.out.println("A6_METRICS bulk600 fullSql(max)=" + maxSql
                + " medianMs=" + medianMs + " maxMs=" + maxMs + " promptLen=" + p.length()
                + " structBatches=" + (m == null ? -1 : m.structureBatches)
                + " detailBatches=" + (m == null ? -1 : m.detailBatches)
                + " logBatches=" + (m == null ? -1 : m.logBatches)
                + " prepMs=" + (m == null ? -1 : m.prepMs) + " buildMs=" + (m == null ? -1 : m.buildMs)
                + " sqlByCat=" + sqlCategories());


        // 省略说明：数量必须是真实决策遍历计数（600 - 展开 30）
        assertTrue(p.contains("（另有 570 条已完成任务未逐条展开，仅计入上方统计）"),
                "预算省略说明必须数量精确: " + excerpt(p.substring(Math.max(0, p.length() - 300))));
        // 展开的 30 条按 id 顺序在内，第 31 条起不在
        assertTrue(p.contains("完成-C001") && p.contains("完成-C030"));
        assertFalse(p.contains("完成-C031"), "超额任务不得进入清单");
        assertFalse(p.contains("完成-C600"));
        // 统计不受明细截断影响
        assertTrue(p.contains("共 600 条"), "统计必须是完整口径");
        assertFalse(p.contains("已压缩") || p.contains("未完整展示"),
                "30 条展开量级不得触发输入预算压缩: " + excerptTail(p));
        assertParentRefsValid(p);
        // 输出量受约束（30 条明细 + 统计 + 说明，远低于无预算展开的规模）
        assertTrue(p.length() < 60_000, "提示词长度必须受约束，实际 " + p.length());
        // A6 场景一：查询次数 ≤20（批量结构替代逐节点 N+1 后从 39 降下来）
        assertTrue(maxSql <= 20,
                "600 条场景全链路 SQL 必须 ≤20（结构分批 + 明细/跟进分批），实际 " + maxSql);
        assertNotNull(m);
        assertTrue(m.structureBatches <= 6, "结构批次应随分页增长而非节点数: " + m.structureBatches);
        assertTrue(m.detailBatches <= 2 && m.logBatches <= 2,
                "30 条展开的明细/跟进各 1 批: detail=" + m.detailBatches + " log=" + m.logBatches);
        assertTrue(m.estTokens <= m.effectiveBudget, "Prompt 必须在输入预算内");
        assertTrue(medianMs < 3000, "600 条中位耗时应 <3000ms，实际 " + medianMs + "ms（max=" + maxMs + "）");
    }

    /* ══ A5 复核修复场景（独立验收5用例 + 验收清单补全） ══ */

    /** 验收1/二：32 条已完成（31 根 + 第31根下1子），预算30 —— 实省略2条，禁止报成1条 */
    @Test
    @Timeout(20)
    void completedBudgetOmissionCountsPrunedDescendantTasksExactly() {
        for (long id = 1; id <= 31; id++) {
            task(id, 100L, null, "预算根-" + id, 2, START, "COMPANY", null);
        }
        task(32, 100L, 31L, "预算子-32", 2, START, "COMPANY", null);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertEquals(1, occurrences(p, "另有 2 条已完成任务未逐条展开"),
                "32 条展开30条 → 必须精确报省略2条（根31+其子32）: " + excerptTail(p));
        assertFalse(p.contains("另有 1 条已完成"), "剪枝分支数(1)不得冒充省略任务数: " + excerptTail(p));
        assertFalse(p.contains("另有 3 条已完成"), "不得多报: " + excerptTail(p));
        assertTrue(p.contains("预算根-30"), "预算内根任务照常展开");
        assertFalse(p.contains("预算根-31"), "超额根任务不得进入清单");
        assertFalse(p.contains("预算子-32"), "被剪枝根的后代不得进入清单");
        assertTrue(p.contains("共 32 条"), "统计仍是完整口径");
        assertFalse(p.contains("层级异常"), "结构全部可达，不得误报层级异常");
    }

    /** 验收2/三：82 条未完成（81 根 + 第81根下1子），上限80 —— 实省略2条，禁止报成1条 */
    @Test
    @Timeout(20)
    void unfinishedBudgetOmissionCountsPrunedDescendantTasksExactly() {
        for (long id = 1; id <= 81; id++) {
            task(id, 100L, null, "上限根-" + id, 1, START, "COMPANY", null);
        }
        task(82, 100L, 81L, "上限子-82", 1, START, "COMPANY", null);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertEquals(1, occurrences(p, "另有 2 条未完成任务超出上限未展开"),
                "82 条展开80条 → 必须精确报省略2条（根81+其子82）: " + excerptTail(p));
        assertFalse(p.contains("另有 1 条未完成"), "剪枝分支数(1)不得冒充省略任务数: " + excerptTail(p));
        assertTrue(p.contains("上限根-80"), "上限内根任务照常展开");
        assertFalse(p.contains("上限根-81"), "超限根任务不得进入清单");
        assertFalse(p.contains("上限子-82"), "被剪枝根的后代不得进入清单");
        assertTrue(p.contains("共 82 条"), "统计仍是完整口径");
        assertFalse(p.contains("层级异常"), "结构全部可达，不得误报层级异常");
    }

    /** 验收3/三.3：已完成与未完成混合的多层被剪子树——两个预算桶各自精确、不重不漏 */
    @Test
    @Timeout(20)
    void mixedStatusMultiLevelSubtreeCountsBothBucketsExactly() {
        // U1..U80 填满未完成上限；U81 超限被剪，其下多层混合子树 C82(已完成)→C83(已完成)
        for (long id = 1; id <= 81; id++) {
            task(id, 100L, null, String.format("混-U%02d", id), 1, START, "COMPANY", null);
        }
        task(82, 100L, 81L, "混-C82", 2, START, "COMPANY", null);
        task(83, 100L, 82L, "混-C83", 2, START, "COMPANY", null);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertEquals(1, occurrences(p, "另有 1 条未完成任务超出上限未展开"),
                "未完成桶只算 U81: " + excerptTail(p));
        assertEquals(1, occurrences(p, "另有 2 条已完成任务未逐条展开"),
                "已完成桶只算 C82+C83（多层被剪子树）: " + excerptTail(p));
        assertFalse(p.contains("另有 1 条已完成"), "已完成不得与未完成重复/错计: " + excerptTail(p));
        assertTrue(p.contains("混-U80"), "上限内任务照常展开");
        assertFalse(p.contains("混-U81"), "超限根不得进入清单");
        assertFalse(p.contains("混-C82") || p.contains("混-C83"), "被剪混合子树不得进入清单");
        assertTrue(p.contains("共 83 条"), "统计完整（81未完成+2已完成）");
        assertFalse(p.contains("层级异常"), "结构全部可达，不得误报层级异常");
    }

    /** 验收4/五.5（场景5）：仅一个自循环任务——清单遗漏必须披露，且不得伪装成预算省略 */
    @Test
    @Timeout(15)
    void singleSelfCycleOnlyTaskStillDisclosed() {
        task(310, 100L, 310L, "单环-自", 1, START, "COMPANY", null);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertTrue(p.contains("层级异常") && p.contains("请勿推测缺失内容"),
                "唯一任务是自环、清单全空也必须披露: " + excerptTail(p));
        assertFalse(p.contains("《单环-自"), "环任务不进清单（无根可达）");
        assertFalse(p.contains("另有 "), "该遗漏来自层级异常而非预算，不得写预算省略: " + excerptTail(p));
        assertTrue(p.contains("共 1 条"), "统计仍如实计数");
    }

    /** 验收4/五（场景6、7、8）：三节点环 + 正常树并存——正常照常生成、环被披露 */
    @Test
    @Timeout(15)
    void threeNodeCycleDisclosedWhileNormalTreeStillRenders() {
        task(401, 100L, null, "常三-T1", 2, START, "COMPANY", null);
        task(402, 100L, 401L, "常三-T2", 1, START, "COMPANY", null);
        // 三节点环 A→B→C→A
        task(411, 100L, 413L, "三环-A", 1, START, "COMPANY", null);
        task(412, 100L, 411L, "三环-B", 1, START, "COMPANY", null);
        task(413, 100L, 412L, "三环-C", 1, START, "COMPANY", null);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertTrue(p.contains("常三-T1") && p.contains("常三-T2"), "正常任务必须继续正常生成: " + excerpt(p));
        assertEquals(1, occurrences(p, "常三-T2"));
        assertFalse(p.contains("《三环-A") && p.contains("《三环-B") && p.contains("《三环-C"),
                "三节点环任务不得进入清单");
        assertTrue(p.contains("层级异常") && p.contains("请勿推测缺失内容"),
                "三节点环导致的遗漏必须披露: " + excerptTail(p));
        assertFalse(p.contains("另有 "), "环遗漏不得写成预算省略: " + excerptTail(p));
    }

    /** 验收5（场景12）：四层链式结构 vs 兄弟结构必须生成可区分的 Prompt（层级编号+父级编号） */
    @Test
    @Timeout(20)
    void chainAndSiblingStructuresProduceDifferentPrompts() {
        // 结构A：1→2→3→4（四层链）
        for (long i = 1; i <= 4; i++) {
            task(i, 100L, i == 1 ? null : i - 1, "形-title-" + i, 1, START, "COMPANY", null);
        }
        String chainPrompt = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        // 结构B：1→2，2→3，2→4（3、4 为兄弟）
        jdbc.update("UPDATE biz_task SET parent_id = 2 WHERE id = 4");
        String siblingPrompt = prompt(service, 100L, "COMPANY", "DAILY", START, END);

        assertNotEquals(chainPrompt, siblingPrompt,
                "链式与兄弟结构必须生成不同的 Prompt（旧实现第三层起同符号同缩进 → 完全相同）");
        // 结构差异必须体现在层级/父级编号上
        assertTrue(chainPrompt.contains("[父级:T3]"), "链式结构中4的父级是3: " + excerptTail(chainPrompt));
        assertTrue(chainPrompt.contains("[第4层]"), "链式结构中4在第4层");
        assertTrue(siblingPrompt.contains("[父级:T2]"), "兄弟结构中4的父级是2: " + excerptTail(siblingPrompt));
        assertFalse(siblingPrompt.contains("[第4层]"), "兄弟结构最深只有第3层");
        // 内部编号不得缺失
        assertTrue(chainPrompt.contains("[T1][第1层]") && chainPrompt.contains("[T4][第4层][父级:T3]"),
                "层级标注格式完整: " + excerpt(chainPrompt));
    }

    /** 验收6（场景15）：1,032 层连续链——最深层进行中任务必须完整渲染（容器判定不得截断） */
    @Test
    @Timeout(90)
    void thousandLevelChainRendersDeepestWithoutSilentLoss() throws Exception {
        // 1..1032 连续链（前1031已完成、第1032进行中，全部在周期内），递归 CTE 一次写入
        jdbc.update("INSERT INTO biz_task (id,user_id,title,status,progress,priority,finish_time,parent_id,category,is_key,task_scope,create_time,update_time) "
                        + "WITH RECURSIVE chain(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM chain WHERE n<516) "
                        + "SELECT i,100,concat('node-',i),if(i=1032,1,2),0,2,?,nullif(i-1,0),'OTHER',1,'COMPANY','2026-12-03',NOW(3) "
                        + "FROM (SELECT n i FROM chain UNION ALL SELECT n+516 FROM chain) t",
                START);

        // 计数代理：量化深层链的 SQL 次数（子级游标分批为既有逐展开节点查询，扫描/容器不新增 N+1）
        // A6(IX/X)：DataSource 代理统计全链路 SQL；预热1次 + 重复3次（中位数/最大）
        countingDataSource.reset();
        countingDataSource.enabled.set(true);
        ReportService countingService = newCountingService();
        // A6 场景二「预算充足」口径：显式抬高输入预算 → 全量渲染路径（零压缩完整展示）
        setBudget(countingService, "promptInputBudgetDaily", 200_000);
        long[] runMs = new long[3];
        int[] runSql = new int[3];
        String p = null;
        for (int i = 0; i < 4; i++) {
            countingDataSource.reset(); // 每轮独立计数；最后一轮日志保留供分类统计
            long t0 = System.nanoTime();
            p = prompt(countingService, 100L, "COMPANY", "DAILY", START, END);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (i > 0) {
                runMs[i - 1] = ms;
                runSql[i - 1] = countingDataSource.selectCount.get();
            }
        }
        countingDataSource.enabled.set(false);
        long medianMs = java.util.Arrays.stream(runMs).sorted().toArray()[1];
        long maxMs = java.util.Arrays.stream(runMs).max().orElse(0);
        int maxSql = java.util.Arrays.stream(runSql).max().orElse(0);
        ReportService.PrepMetrics m = countingService.lastPrepMetrics;
        System.out.println("A6_METRICS deep1032 fullSql(max)=" + maxSql
                + " medianMs=" + medianMs + " maxMs=" + maxMs + " promptLen=" + p.length()
                + " structBatches=" + (m == null ? -1 : m.structureBatches)
                + " detailBatches=" + (m == null ? -1 : m.detailBatches)
                + " logBatches=" + (m == null ? -1 : m.logBatches)
                + " prepMs=" + (m == null ? -1 : m.prepMs) + " buildMs=" + (m == null ? -1 : m.buildMs)
                + " sqlByCat=" + sqlCategories());


        assertTrue(p.contains("node-1032"), "最深层进行中任务必须出现（禁止静默丢失）: " + excerptTail(p));
        assertTrue(p.contains("共 1032 条"), "统计完整: " + excerpt(p));
        assertNoOmissionNotes(p); // 预算充足：全量展开，无预算省略、无压缩、无层级异常
        int deepAt = p.indexOf("node-1032");
        String deepLine = p.substring(p.lastIndexOf('\n', deepAt) + 1, p.indexOf('\n', deepAt));
        assertTrue(deepLine.contains("[第1032层]") && deepLine.contains("[父级:T1031]"),
                "最深层带层级与父级编号: " + deepLine);
        assertParentRefsValid(p);
        assertTrue(p.length() < 300_000, "Prompt 长度线性受控，实际 " + p.length());
        // A6 场景二：查询 ≤30（结构/明细/跟进全部分批，无逐节点 N+1）
        assertTrue(maxSql <= 30,
                "1032 层链全链路 SQL 必须 ≤30（含跟进），实际 " + maxSql);
        assertNotNull(m);
        assertTrue(m.structureBatches <= 8, "结构批次随分页增长: " + m.structureBatches);
        assertTrue(m.detailBatches <= 6, "明细分批: " + m.detailBatches);
        assertTrue(m.logBatches <= 6, "跟进分批: " + m.logBatches);
        // A6 场景二：数据准备耗时目标 ≤3s（批量结构替代 1032 次逐节点往返）
        assertTrue(medianMs < 3000, "数据准备+构建中位耗时应 ≤3000ms，实际 " + medianMs + "ms（max=" + maxMs + "）");
        assertTrue(m.estTokens <= m.effectiveBudget, "Prompt 必须在输入预算内");
    }

    /* ══ A6：批量结构 / 输入预算 / 祖先压缩 / 取消 / 配置 ══ */

    /** A6 场景：700 层链——结构/明细/跟进全部分批，查询随分页批次而非节点数增长 */
    @Test
    @Timeout(60)
    void structureAndDetailBatchingEliminatesNPlusOneQueries() {
        insertChain(6001, 700, "批链", 1); // 699 已完成 + 末层进行中（全部普通任务 is_key=0）
        // 三个不同批次深度的节点各带一条跟进（验证分批后归属仍正确）
        log(901, 6005, 100L, "DEV", "批链跟进A", LocalDateTime.of(2026, 12, 3, 9, 0));
        log(902, 6350, 100L, "NOTE", "批链跟进B", LocalDateTime.of(2026, 12, 3, 10, 0));
        log(903, 6700, 100L, "NOTE", "批链跟进C", LocalDateTime.of(2026, 12, 3, 11, 0));

        // A6(IX/X)：DataSource 代理统计报告准备期间全部 SQL（任务+跟进+聚合，按语句分类）；
        // 预热 1 次 + 重复 3 次，记录中位数与最大耗时（避免单次偶然结果）
        countingDataSource.reset();
        countingDataSource.enabled.set(true);
        ReportService svc = newCountingService();
        long[] runMs = new long[3];
        int[] runSql = new int[3];
        String p = null;
        for (int i = 0; i < 4; i++) {
            countingDataSource.reset(); // 每轮独立计数；最后一轮日志保留供分类统计
            long t0 = System.nanoTime();
            p = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (i > 0) {
                runMs[i - 1] = ms;
                runSql[i - 1] = countingDataSource.selectCount.get();
            }
        }
        countingDataSource.enabled.set(false);
        long medianMs = java.util.Arrays.stream(runMs).sorted().toArray()[1];
        long maxMs = java.util.Arrays.stream(runMs).max().orElse(0);
        int maxSql = java.util.Arrays.stream(runSql).max().orElse(0);
        ReportService.PrepMetrics m = svc.lastPrepMetrics;
        System.out.println("A6_METRICS chain700 fullSql(max)=" + maxSql
                + " medianMs=" + medianMs + " maxMs=" + maxMs + " promptLen=" + p.length()
                + " structBatches=" + (m == null ? -1 : m.structureBatches)
                + " detailBatches=" + (m == null ? -1 : m.detailBatches)
                + " logBatches=" + (m == null ? -1 : m.logBatches)
                + " prepMs=" + (m == null ? -1 : m.prepMs) + " buildMs=" + (m == null ? -1 : m.buildMs)
                + " sqlByCat=" + sqlCategories());


        // 查询随分页批次增长，而非 700 个节点：结构≈2页+骨架、明细3批(700/300)、跟进3批
        assertTrue(maxSql <= 20, "700 层链全链路 SQL 必须 ≤20（无逐节点 N+1），实际 " + maxSql);
        assertTrue(m.structureBatches <= 6, "结构批次: " + m.structureBatches);
        assertTrue(m.detailBatches >= 2 && m.detailBatches <= 4,
                "700 展开的明细必须分批（300/批）: " + m.detailBatches);
        assertTrue(m.logBatches >= 2 && m.logBatches <= 4, "跟进必须分批: " + m.logBatches);
        assertTrue(m.estTokens <= m.effectiveBudget);
        // 业务：全链完整、分批详情归属正确（首/中/末跟进各在其任务下）
        assertTrue(p.contains("批链-0001") && p.contains("批链-0700"), "链首尾完整");
        assertTrue(p.contains("批链跟进A") && p.contains("批链跟进B") && p.contains("批链跟进C"),
                "三个批次深度的跟进都归属正确");
        int deepAt = p.indexOf("批链-0700");
        String deepLine = p.substring(p.lastIndexOf('\n', deepAt) + 1, p.indexOf('\n', deepAt));
        assertTrue(deepLine.contains("[第700层]") && deepLine.contains("[父级:T699]"),
                "最深层父子关系正确: " + deepLine);
        assertNoOmissionNotes(p);
        assertParentRefsValid(p);
        assertTrue(p.length() < 200_000, "长度受控: " + p.length());
    }

    /** A6 场景三：10000 条任务——游标分页读取、查询随批次增长、统计准确、输出受控 */
    @Test
    @Timeout(120)
    void tenThousandTasksPaginateWithBoundedQueriesAndPrompt() {
        // 分块批量插入（每块2000行），10000 条已完成顶层任务
        for (int block = 0; block < 5; block++) {
            StringBuilder sql = new StringBuilder("INSERT INTO biz_task "
                    + "(id,user_id,title,content,status,progress,priority,finish_time,parent_id,category,is_key,task_scope,create_time,update_time) VALUES ");
            for (int i = 0; i < 2000; i++) {
                if (i > 0) {
                    sql.append(',');
                }
                int n = block * 2000 + i + 1;
                sql.append('(').append(10000 + n).append(",100,'万-C").append(String.format("%04d", n))
                        .append("',NULL,2,100,2,'2026-12-03',NULL,'OTHER',0,'COMPANY','2026-12-03',NOW(3))");
            }
            jdbc.update(sql.toString());
        }

        // A6(IX/X)：DataSource 代理统计报告准备期间全部 SQL（任务+跟进+聚合，按语句分类）；
        // 预热 1 次 + 重复 3 次，记录中位数与最大耗时（避免单次偶然结果）
        countingDataSource.reset();
        countingDataSource.enabled.set(true);
        ReportService svc = newCountingService();
        long[] runMs = new long[3];
        int[] runSql = new int[3];
        String p = null;
        for (int i = 0; i < 4; i++) {
            countingDataSource.reset(); // 每轮独立计数；最后一轮日志保留供分类统计
            long t0 = System.nanoTime();
            p = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (i > 0) {
                runMs[i - 1] = ms;
                runSql[i - 1] = countingDataSource.selectCount.get();
            }
        }
        countingDataSource.enabled.set(false);
        long medianMs = java.util.Arrays.stream(runMs).sorted().toArray()[1];
        long maxMs = java.util.Arrays.stream(runMs).max().orElse(0);
        int maxSql = java.util.Arrays.stream(runSql).max().orElse(0);
        ReportService.PrepMetrics m = svc.lastPrepMetrics;
        System.out.println("A6_METRICS tasks10000 fullSql(max)=" + maxSql
                + " medianMs=" + medianMs + " maxMs=" + maxMs + " promptLen=" + p.length()
                + " structBatches=" + (m == null ? -1 : m.structureBatches)
                + " detailBatches=" + (m == null ? -1 : m.detailBatches)
                + " logBatches=" + (m == null ? -1 : m.logBatches)
                + " prepMs=" + (m == null ? -1 : m.prepMs) + " buildMs=" + (m == null ? -1 : m.buildMs)
                + " sqlByCat=" + sqlCategories());


        assertTrue(p.contains("共 10000 条"), "统计必须准确: " + excerpt(p));
        assertTrue(p.contains("（另有 9970 条已完成任务未逐条展开，仅计入上方统计）"),
                "省略数精确（10000-30）: " + excerptTail(p));
        assertTrue(p.contains("万-C0001") && p.contains("万-C0030"), "前30条展开");
        assertFalse(p.contains("万-C0031"), "超额不进清单");
        // 结构查询随分页批次增长：10000/500=20页(+末尾探测/骨架)，而非10000次
        assertTrue(m.structureBatches >= 20 && m.structureBatches <= 25,
                "结构批次应≈页数: " + m.structureBatches);
        assertTrue(maxSql <= 30, "总 SQL≈分页批次+少量固定查询，实际 " + maxSql);
        assertTrue(m.detailBatches <= 2 && m.logBatches <= 2);
        assertTrue(p.length() < 60_000, "输出受控: " + p.length());
        assertTrue(m.estTokens <= m.effectiveBudget);
        assertTrue(medianMs < 5000, "万条中位耗时应 <5000ms，实际 " + medianMs + "ms（max=" + maxMs + "）");
        // 本场景合法携带「另有 9970 条」预算省略说明——只断言不触发输入预算压缩
        assertFalse(p.contains("已压缩") || p.contains("未完整展示"),
                "30 条展开量级不得触发输入预算压缩: " + excerptTail(p));
        assertParentRefsValid(p);
    }

    /** A6 场景四：大量跟进——分批查询、单任务条数限制、同刻稳定排序、全局预算、归属 */
    @Test
    @Timeout(60)
    void logsBatchingPerTaskCapStableOrderAndGlobalBudget() {
        insertChain(7001, 400, "日志链", 1); // 400 展开 → 跟进 300/批 必然两批
        // 节点#5（批1）：6 条跟进，其中 5 条同一时间戳 → 单任务只留3条且同刻按 id 降序
        for (int i = 1; i <= 5; i++) {
            log(950 + i, 7005, 100L, "NOTE", "同刻-" + i,
                    LocalDateTime.of(2026, 12, 3, 12, 0));
        }
        log(960, 7005, 100L, "NOTE", "更早一条", LocalDateTime.of(2026, 12, 2, 9, 0));
        // 节点#200（批1）与#350（批2）各一条：跨批归属
        log(970, 7200, 100L, "DEV", "批一任务跟进", LocalDateTime.of(2026, 12, 3, 10, 0));
        log(971, 7350, 100L, "DEV", "批二任务跟进", LocalDateTime.of(2026, 12, 3, 11, 0));

        ReportService svc = newService(realTaskMapper, realLogMapper);
        String p = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = svc.lastPrepMetrics;
        System.out.println("A6_METRICS logs400struct logBatches=" + m.logBatches
                + " promptLen=" + p.length());

        assertTrue(m.logBatches >= 2, "400 展开任务的跟进必须分批: " + m.logBatches);
        // 单任务限制：6 条只展示3条（最新的3个同刻id：5,4,3），且同刻按 id 降序稳定
        assertEquals(1, occurrences(p, "同刻-5"));
        assertEquals(1, occurrences(p, "同刻-4"));
        assertEquals(1, occurrences(p, "同刻-3"));
        assertFalse(p.contains("同刻-2") || p.contains("同刻-1"), "超出单任务3条上限不得展示");
        assertFalse(p.contains("更早一条"), "更早的第4条不得展示");
        assertTrue(p.indexOf("同刻-5") < p.indexOf("同刻-4")
                        && p.indexOf("同刻-4") < p.indexOf("同刻-3"),
                "同时间戳必须按 id 降序稳定排列");
        // 跨批归属 + 全局预算（DAILY 跟进总量30，本数据共5条 → 远低于预算但断言上限口径）
        assertTrue(p.contains("批一任务跟进") && p.contains("批二任务跟进"), "跨批任务归属正确");
        int logLines = occurrences(p, "· 跟进(");
        assertTrue(logLines >= 5 && logLines <= 30,
                "跟进行数在单任务与全局预算内: " + logLines);
        assertParentRefsValid(p);
        assertTrue(m.estTokens <= m.effectiveBudget);
    }

    /**
     * A6（第六节/十二）：跟进跨任务全局公平——候选总数（44）超过全局预算（DAILY 30）时：
     * ① 重要任务（重点）即使日志更旧也优先保 1 条；② 末批（第 2 个跟进查询批次）、树序靠后
     * 任务持有的全局最新日志不丢；③ 单任务多条旧日志不挤占他人名额；④ 重复执行结果确定一致。
     */
    @Test
    @Timeout(60)
    void logsGlobalFairSelectionBeyondBudgetDeterministic() {
        insertChain(7501, 400, "公平链", 1); // 400 展开 → 跟进 300/批 必然 ≥2 批
        // 贪多任务：6 条最旧日志（单任务窗口只留 3 条，全局选择中也不得挤占他人）
        for (int i = 0; i < 6; i++) {
            log(9400 + i, 7510, 100L, "NOTE", "贪多旧-" + i,
                    LocalDateTime.of(2026, 12, 1, 7, i));
        }
        // 两个重点任务只带旧日志：重要性优先于时间新旧
        jdbc.update("UPDATE biz_task SET is_key=1 WHERE id IN (7520,7820)");
        log(9410, 7520, 100L, "NOTE", "旧重点甲", LocalDateTime.of(2026, 12, 1, 9, 0));
        log(9411, 7820, 100L, "NOTE", "旧重点乙", LocalDateTime.of(2026, 12, 1, 10, 0));
        // 末批（id≥7801）+ 树序靠后任务持有全局最新日志
        log(9412, 7850, 100L, "DEV", "晚批最新", LocalDateTime.of(2026, 12, 3, 23, 0));
        // 38 个普通任务各 1 条：候选总数 = 3(贪多窗口) + 2 + 1 + 38 = 44 > 30 预算
        for (int i = 0; i < 38; i++) {
            log(9420 + i, 7530 + i, 100L, "NOTE", String.format("常旧-%02d", i),
                    LocalDateTime.of(2026, 12, 2, 8, i));
        }

        ReportService svc = newService(realTaskMapper, realLogMapper);
        String p1 = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        String p2 = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = svc.lastPrepMetrics;

        assertTrue(m.logBatches >= 2, "400 展开任务跟进必须分批: " + m.logBatches);
        int logLines = occurrences(p1, "· 跟进(");
        assertEquals(30, logLines, "候选 44 > 预算 30：必须恰好用满全局预算不超发");
        // ① 重要任务旧日志优先
        assertTrue(p1.contains("旧重点甲") && p1.contains("旧重点乙"),
                "重点任务即使日志旧也必须保 1 条: " + excerptTail(p1));
        // ② 末批 + 树序靠后的最新日志不丢
        assertTrue(p1.contains("晚批最新"),
                "末批树序靠后的全局最新日志不得丢失: " + excerptTail(p1));
        // ③ 贪多旧日志整体落选（比 38 条常旧更旧），不挤占他人
        assertFalse(p1.contains("贪多旧"),
                "单任务多条旧日志不得挤占其他任务名额: " + excerptTail(p1));
        // 38 条常旧中仅时间最新的 27 条入选（30 − 2 重点 − 1 晚批），最旧 11 条落选
        assertTrue(p1.contains("常旧-37") && p1.contains("常旧-11"),
                "较新的普通日志必须入选: " + excerptTail(p1));
        assertFalse(p1.contains("常旧-10"),
                "预算耗尽后第 28 新的普通日志落选: " + excerptTail(p1));
        assertFalse(p1.contains("常旧-00"), "最旧的普通日志必须落选: " + excerptTail(p1));
        // ④ 确定性：同数据重复执行逐字节一致
        assertEquals(p1, p2, "全局公平选择必须确定性（重复执行一致）");
        assertParentRefsValid(p1);
        assertTrue(m.estTokens <= m.effectiveBudget);
    }

    /**
     * A6（第二节/十二）：多个关键任务公平分配——预算充足时全部关键任务行+跟进齐保
     * （criticalSkipped=0）；预算紧张时第二轮补发不让额度白留，被跳过的如实计数并明示披露。
     */
    @Test
    @Timeout(30)
    void multiKeyTasksFairAllocationWithHonestSkipCount() throws Exception {
        // ① 充足预算：6 个重点任务各带 1 条跟进 + 40 个普通已完成陪衬
        for (long i = 1; i <= 6; i++) {
            task(8600 + i, 100L, null, "多键-" + i, 1, START, "COMPANY", null);
            log(9900 + i, 8600 + i, 100L, "DEV", "多键跟进-" + i,
                    LocalDateTime.of(2026, 12, 3, 9, (int) i));
        }
        insertChain(8700, 40, "陪衬", 2);
        ReportService svc = newService(realTaskMapper, realLogMapper);
        setBudget(svc, "promptInputBudgetDaily", 4000);
        String p = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = svc.lastPrepMetrics;
        for (int i = 1; i <= 6; i++) {
            assertTrue(p.contains("多键-" + i), "充足预算下重点任务 " + i + " 必须展示");
            assertTrue(p.contains("多键跟进-" + i), "充足预算下重点任务 " + i + " 的跟进必须展示");
        }
        assertEquals(0, m.criticalSkipped, "充足预算不得跳过关键任务");
        assertTrue(m.estTokens <= m.effectiveBudget);
        assertParentRefsValid(p);

        // ② 紧张预算：30 个重点任务（Σ身份 > 预留上限）→ 等额 + 补发两轮后如实披露
        jdbc.update("DELETE FROM biz_task_log");
        jdbc.update("DELETE FROM biz_task");
        for (long i = 1; i <= 30; i++) {
            task(8650 + i, 100L, null, "压键-" + i, 1, START, "COMPANY", null);
            log(9930 + i, 8650 + i, 100L, "DEV", "压键跟进-" + i,
                    LocalDateTime.of(2026, 12, 3, 8, (int) (i % 60)));
        }
        setBudget(svc, "promptInputBudgetDaily", 2000);
        String low = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics lm = svc.lastPrepMetrics;
        int shown = occurrences(low, "《压键-");
        assertTrue(lm.criticalSkipped >= 1 && lm.criticalSkipped <= 29,
                "紧张预算必须跳过部分关键任务并如实计数: " + lm.criticalSkipped);
        assertTrue(shown >= 5,
                "第二轮补发不得让额度白留（至少展示 5 个），实际 " + shown + ": " + excerptTail(low));
        assertEquals(30, shown + lm.criticalSkipped,
                "展示数 + 跳过数必须恰好等于关键任务总数（无静默丢失）");
        assertTrue(low.contains("有 " + lm.criticalSkipped + " 个重点或进行中任务因输入预算不足未能展示"),
                "跳过数量必须明示披露: " + excerptTail(low));
        assertTrue(lm.estTokens <= lm.effectiveBudget, "紧张预算下仍在预算内");
        assertTrue(low.contains("输出要求"), "尾部完整（禁整段截断）");
        assertParentRefsValid(low);
        // 确定性：重复执行跳过数一致
        String low2 = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        assertEquals(low, low2, "关键任务分配必须确定性");
    }

    /** A6（十.10/11）：日/周/月分别配置输入预算；中英数 Emoji 混合文本在预算内 */
    @Test
    @Timeout(30)
    void inputBudgetPerReportTypeWithMixedScriptText() throws Exception {
        // 混合文本任务（中文/English/数字/Emoji）
        task(8001, 100L, null, "混合-中文任务🎉完成", 2, START, "COMPANY",
                "详情 mixed content 12345 🚀🚀 以及更多中文说明文字用来增加估算复杂度");
        task(8002, 100L, 8001L, "Mixed-English-Task-2026", 1, START, "COMPANY",
                "English details with 中文夹杂 and numbers 9876543210 + emoji 😀");
        task(8003, 100L, 8002L, "数字任务42与🚀火箭", 3, START, "COMPANY", null);
        log(980, 8001, 100L, "NOTE", "跟进 mixed 跟进内容🎉 emoji test", LocalDateTime.of(2026, 12, 3, 9, 0));

        ReportService svc = newService(realTaskMapper, realLogMapper);
        String[] fields = {"promptInputBudgetDaily", "promptInputBudgetWeekly", "promptInputBudgetMonthly"};
        int[] budgets = {6000, 9000, 12000};
        String[] types = {"DAILY", "WEEKLY", "MONTHLY"};
        for (int i = 0; i < fields.length; i++) {
            setBudget(svc, fields[i], budgets[i]);
            String p = prompt(svc, 100L, "COMPANY", types[i], START, END);
            ReportService.PrepMetrics m = svc.lastPrepMetrics;
            assertEquals(budgets[i], m.effectiveBudget, types[i] + " 必须使用配置预算");
            assertTrue(m.estTokens <= m.effectiveBudget,
                    types[i] + " 混合文本估算必须在预算内: " + m.estTokens + ">" + m.effectiveBudget);
            assertTrue(p.contains("混合-中文任务🎉完成") && p.contains("Mixed-English-Task-2026"),
                    types[i] + " 混合文本任务完整展示");
            assertTrue(p.contains("输出要求"), types[i] + " 尾部完整（无 substring 截断）");
            assertParentRefsValid(p);
        }
    }

    /** A6（十.12）：超长标题/详情/跟进按字段截断，且整体仍在预算内 */
    @Test
    @Timeout(30)
    void longFieldsAreClippedAndBudgetHolds() {
        String longTitle = "超".repeat(200) + "TITLE_END_MARKER";
        String longContent = "详".repeat(300) + "CONTENT_END_MARKER";
        String longLog = "跟".repeat(250) + "LOG_END_MARKER";
        task(8101, 100L, null, longTitle, 1, START, "COMPANY", longContent);
        log(985, 8101, 100L, "NOTE", longLog, LocalDateTime.of(2026, 12, 3, 9, 0));

        ReportService svc = newService(realTaskMapper, realLogMapper);
        String p = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = svc.lastPrepMetrics;

        assertTrue(p.contains(longTitle.substring(0, 40) + "…"), "标题按40字截断");
        assertFalse(p.contains(longTitle), "超长标题全文不得进入 Prompt");
        assertTrue(p.contains(longContent.substring(0, 60) + "…"), "详情按60字截断");
        assertFalse(p.contains(longContent));
        assertTrue(p.contains(longLog.substring(0, 40) + "…"), "跟进按40字截断");
        assertFalse(p.contains(longLog));
        assertTrue(p.contains("TITLE_END_MARKER") == false, "截断后不得残留尾部标记");
        assertTrue(m.estTokens <= m.effectiveBudget, "截断后必须在预算内");
        assertTrue(p.contains("输出要求"), "尾部完整");
    }

    /** A6（十.13/14/15/16/17）：预算临界——充足零压缩；减半触发祖先压缩且深层关键任务与跟进保留、父级引用有效 */
    @Test
    @Timeout(30)
    void budgetBoundaryTriggersCompressionButKeepsDeepKeyTask() throws Exception {
        // 40 个普通已完成祖先（可压缩） + 末层进行中（优先保留，带跟进）
        insertChain(8201, 41, "压链", 1);
        log(990, 8241, 100L, "DEV", "压链深层跟进标记", LocalDateTime.of(2026, 12, 3, 10, 0));

        ReportService svc = newService(realTaskMapper, realLogMapper);

        // ① 预算充足：全量展示、零压缩
        setBudget(svc, "promptInputBudgetDaily", 1_000_000);
        String full = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        int fullEst = svc.lastPrepMetrics.estTokens;
        assertNoOmissionNotes(full);
        assertTrue(full.contains("压链-0041"), "充足预算全量展示");
        assertTrue(full.contains("压链深层跟进标记"));
        assertParentRefsValid(full);

        // ② 精确边界：预算 = 完整 Prompt 估算 + 说明预留（500）→ 恰好容纳、零压缩
        // （预留本身要占预算：直接给 fullEst 会因预留挤占正文而误触发压缩）
        setBudget(svc, "promptInputBudgetDaily", fullEst + 500);
        String exact = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        assertTrue(svc.lastPrepMetrics.estTokens <= fullEst + 500, "边界预算内不超发");
        assertFalse(exact.contains("已压缩"), "恰好容纳时不得触发压缩");
        assertParentRefsValid(exact);

        // ③ 预算减半：触发祖先压缩，深层关键任务与其跟进必须保留
        setBudget(svc, "promptInputBudgetDaily", Math.max(fullEst / 2, 2000));
        String low = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics lm = svc.lastPrepMetrics;
        System.out.println("A6_METRICS compressBoundary fullEst=" + fullEst
                + " lowBudget=" + lm.effectiveBudget + " compressed=" + lm.compressed
                + " inputSkipped=" + lm.inputSkipped + " lowLen=" + low.length());
        System.out.println("A6_COMPRESSED_PROMPT_BEGIN\n" + low + "\nA6_COMPRESSED_PROMPT_END");
        assertTrue(low.contains("已压缩"), "预算不足必须触发祖先压缩说明: " + excerptTail(low));
        assertTrue(lm.compressed > 0, "压缩计数必须>0");
        assertTrue(low.contains("压链-0041"), "最深层进行中任务必须保留");
        assertTrue(low.contains("压链深层跟进标记"), "深层关键跟进必须保留");
        assertTrue(lm.estTokens <= lm.effectiveBudget, "压缩后仍在预算内");
        assertTrue(low.contains("输出要求"), "尾部完整（禁整段截断）");
        assertParentRefsValid(low);
        // 压缩不混入预算省略口径
        assertFalse(low.contains("未逐条展开") || low.contains("超出上限未展开"),
                "压缩不得误记为预算省略: " + excerptTail(low));
    }

    /** A6（十.20）：数据准备阶段取消——尽快中止，不发散查询 */
    @Test
    @Timeout(30)
    void cancellationAbortsPromptPreparationEarly() throws Exception {
        for (long id = 1; id <= 50; id++) {
            task(id, 100L, null, "取消-" + id, 1, START, "COMPANY", null);
        }
        countingDataSource.reset();
        countingDataSource.enabled.set(true);
        ReportService svc = newCountingService();

        int[] checks = {0};
        BooleanSupplier cancelling = () -> ++checks[0] >= 2; // 第2次检查时取消
        InvocationTargetException ex = assertThrows(InvocationTargetException.class,
                () -> promptCancelling(svc, cancelling));
        assertTrue(ex.getCause().getClass().getSimpleName().contains("Cancelled"),
                "必须以取消异常中止，实际: " + ex.getCause());
        assertTrue(countingDataSource.selectCount.get() <= 5,
                "取消后不得继续发散全链路 SQL，实际 " + countingDataSource.selectCount.get());
        assertTrue(checks[0] >= 2, "取消信号必须被检查到");
        // 取消后同一服务仍可正常生成（无残留状态）
        String p = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        assertTrue(p.contains("取消-1"), "取消后可正常再生成");
        countingDataSource.enabled.set(false);
        countingDataSource.reset();
    }

    /** A6（十.21）：同步入口（5参）与 SSE 入口（6参，未取消）数据准备完全一致 */
    @Test
    @Timeout(30)
    void syncAndSsePreparationProduceIdenticalPrompt() throws Exception {
        insertChain(8301, 12, "一致性", 1);
        log(995, 8312, 100L, "NOTE", "一致性跟进", LocalDateTime.of(2026, 12, 3, 9, 0));
        ReportService svc = newService(realTaskMapper, realLogMapper);

        String syncPrompt = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
        String ssePrompt = promptCancelling(svc, () -> false);
        assertEquals(syncPrompt, ssePrompt, "同步与 SSE 数据准备必须产出相同 Prompt");
    }

    /**
     * A6（十.22）+ A6r4：非法配置安全回退 / 正数过小明确拒绝——
     * 0 与负数 → 回退安全默认并正常生成完整 Prompt；正数 50（原「钳制为 2000」的错误行为）
     * → 改为断言业务异常 400 + 预算过小文案，且异常发生在 buildPrompt 入口
     * （budgetFor 首行校验，先于一切数据准备与查询）。
     */
    @Test
    @Timeout(30)
    void invalidBudgetConfigFallsBackSafely() throws Exception {
        task(8401, 100L, null, "配置-常规任务", 1, START, "COMPANY", null);
        ReportService svc = newService(realTaskMapper, realLogMapper);

        int[][] bad = {{0, 48000}, {-5, 48000}}; // {配置值, 期望生效值}——0/负数回退默认
        for (int[] c : bad) {
            setBudget(svc, "promptInputBudgetDaily", c[0]);
            String p = prompt(svc, 100L, "COMPANY", "DAILY", START, END);
            ReportService.PrepMetrics m = svc.lastPrepMetrics;
            assertEquals(c[1], m.effectiveBudget, "配置 " + c[0] + " 的生效预算");
            assertTrue(m.estTokens <= m.effectiveBudget);
            assertTrue(p.contains("配置-常规任务") && p.contains("输出要求"),
                    "配置 " + c[0] + " 必须生成完整 Prompt: " + excerpt(p));
        }

        // A6r4：正数低于最低业务要求 → 拒绝（绝不自动放大为 2000）
        setBudget(svc, "promptInputBudgetDaily", 50);
        InvocationTargetException ite = assertThrows(InvocationTargetException.class,
                () -> buildPrompt.invoke(svc, 100L, "COMPANY", "DAILY", START, END));
        assertTrue(ite.getCause() instanceof com.worktrace.common.exception.BizException,
                "必须是业务异常，实际: " + ite.getCause());
        com.worktrace.common.exception.BizException be =
                (com.worktrace.common.exception.BizException) ite.getCause();
        assertEquals(400, be.getCode());
        assertTrue(be.getMessage().contains("报告输入预算过小"), be.getMessage());
        assertTrue(be.getMessage().contains("2000"), be.getMessage());
    }

    /**
     * A6（独立评审 reviewKeyLeaf 移植）：80 层链、前 79 层已完成且各带 60 字中文正文、
     * 第 80 层为重点进行中任务并带关键跟进——低预算（2000）下正文预算被祖先吃掉时，
     * 深层重点任务的标题与跟进必须保留（禁止静默丢失）。
     */
    @Test
    @Timeout(30)
    void reviewKeyLeafDeepKeyTaskAndLogSurviveLowBudget() throws Exception {
        insertChain(100, 80, "deep", 1); // 79 已完成 + 第80层进行中
        jdbc.update("UPDATE biz_task SET content=repeat('文',60) WHERE id<179");
        jdbc.update("UPDATE biz_task SET is_key=1 WHERE id=179");
        log(77, 179, 100L, "DEV", "critical-log", START.atTime(11, 0));
        setBudget(service, "promptInputBudgetDaily", 2000);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = service.lastPrepMetrics;
        assertTrue(p.contains("deep-0080"), "深层重点任务标题必须保留: " + excerptTail(p));
        assertTrue(p.contains("critical-log"), "深层重点任务的关键跟进必须保留: " + excerptTail(p));
        assertTrue(m.estTokens <= m.effectiveBudget, "Prompt 必须在低预算内");
        assertParentRefsValid(p);
        assertTrue(p.contains("输出要求"), "尾部完整（禁整段截断）");
    }

    /**
     * A6（独立评审 reviewLeaves 移植）：1 父 + 29 个普通已完成叶子子任务——
     * 叶子没有后代，绝不能被计为「仅用于层级展示的已完成祖先」压缩（期望 compressed=0）。
     */
    @Test
    @Timeout(30)
    void reviewLeavesNeverCountedAsAncestorCompression() throws Exception {
        insertChain(100, 2, "root", 1);
        for (long i = 1; i <= 29; i++) {
            task(500 + i, 100L, 100L, "普通叶子".repeat(9) + i, 2, START, "COMPANY", null);
        }
        jdbc.update("UPDATE biz_task SET is_key=0");
        setBudget(service, "promptInputBudgetDaily", 2000);

        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = service.lastPrepMetrics;
        assertEquals(0, m.compressed,
                "叶子任务不得计入祖先压缩，实际 compressed=" + m.compressed + ": " + excerptTail(p));
        assertTrue(p.contains("root-0001"), "父任务必须展示: " + excerptTail(p));
        assertTrue(p.contains("普通叶子"), "叶子作为工作结果应正常展示: " + excerptTail(p));
        assertFalse(p.contains("已压缩"), "不得出现祖先压缩说明: " + excerptTail(p));
        assertParentRefsValid(p);
    }

    /* ══ A6r3：独立验收 4 个失败用例移植 + 边界强化 ══ */

    /**
     * 独立验收 auditBlankLogs 移植：1 条有效跟进 + 3 条时间更新的空白跟进（单任务上限 3）——
     * 空白过滤必须发生在窗口函数排名之前，否则空白会把有效记录挤出最近 3 条。
     */
    @Test
    @Timeout(30)
    void auditBlankLogsBlankFilteredBeforeWindowRanking() {
        task(1, 100L, null, "空白过滤任务", 1, START, "COMPANY", null);
        log(1, 1, 100L, "DEV", "valid-marker", START.atTime(9, 0));
        for (int i = 2; i <= 4; i++) {
            log(i, 1, 100L, "DEV", "   ", START.atTime(9, i)); // 更新的纯空格记录
        }
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertTrue(p.contains("valid-marker"),
                "空白不得挤掉有效跟进（窗口排名前过滤）: " + excerptTail(p));
        assertEquals(1, occurrences(p, "· 跟进("),
                "只输出 1 条有效跟进，空白全部过滤: " + excerptTail(p));
    }

    /** A6r3 第5项：多种纯空白字符全部过滤；内部夹杂空白的有效记录不得被误判 */
    @Test
    @Timeout(30)
    void blankLogWhitespaceVariantsAllFilteredValidKept() {
        task(1, 100L, null, "空白变体任务", 1, START, "COMPANY", null);
        String[] blanks = {"", " ", "\t", "\n", "\r\n", " \t\r\n ", "\u00A0", "\u3000"};
        // 有效记录在前，空白变体时间更新（若过滤失效则有效记录必然被挤出）
        log(1, 1, 100L, "DEV", "有效-内部空白保留", START.atTime(8, 0));
        for (int i = 0; i < blanks.length; i++) {
            log(10 + i, 1, 100L, "DEV", blanks[i], START.atTime(9, i));
        }
        // 内容内部含空格/换行/制表符但有可见文字 → 必须保留（clip 时压平展示）
        log(30, 1, 100L, "DEV", "有效 \n\t 夹杂", START.atTime(7, 0));
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertTrue(p.contains("有效-内部空白保留"), "有效记录必须保留: " + excerptTail(p));
        assertTrue(p.contains("有效 夹杂"),
                "内部夹杂空白的有效记录必须保留（展示时压平）: " + excerptTail(p));
        assertEquals(2, occurrences(p, "· 跟进("),
                "8 种纯空白变体全部过滤，只输出 2 条有效跟进: " + excerptTail(p));
    }

    /** A6r3 第6项：3 条有效 + 100 条更新的空白 → 3 条有效全部保留（空白不占名额） */
    @Test
    @Timeout(30)
    void hundredNewerBlankLogsDoNotCrowdOutThreeValid() {
        task(1, 100L, null, "百空白任务", 1, START, "COMPANY", null);
        for (int i = 1; i <= 3; i++) {
            log(i, 1, 100L, "DEV", "有效-" + i, START.atTime(9, i));
        }
        for (int i = 0; i < 100; i++) {
            log(100 + i, 1, 100L, "DEV", "   ", START.atTime(10, i % 60).plusSeconds(i / 60));
        }
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        for (int i = 1; i <= 3; i++) {
            assertTrue(p.contains("有效-" + i), "3 条有效跟进必须全部保留: " + excerptTail(p));
        }
        assertEquals(3, occurrences(p, "· 跟进("),
                "100 条空白不占单任务 3 条窗口名额: " + excerptTail(p));
    }

    /**
     * 独立验收 auditTiedLogs 移植 + 强化：31 个同优先级任务各 1 条同刻跟进、
     * log id 101..131、全局预算 30——必须按【跟进记录 id 降序】决胜（保留 102..131、排除 101），
     * 不得用任务 id 升序（否则会保留 101..130、错误排除 131）。
     */
    @Test
    @Timeout(30)
    void auditTiedLogsSameTimeOrderedByLogIdDesc() {
        for (int i = 1; i <= 31; i++) {
            task(i, 100L, null, "同刻" + i, 1, START, "COMPANY", null);
            log(100 + i, i, 100L, "DEV", "marker-" + i + "!", START.atTime(9, 0));
        }
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertTrue(p.contains("marker-31!"), "log id 131（最大）必须保留: " + excerptTail(p));
        assertFalse(p.contains("marker-1!"), "log id 101（最小）必须排除: " + excerptTail(p));
        assertEquals(30, occurrences(p, "· 跟进("), "全局预算恰好 30 条: " + excerptTail(p));
        // 确定性：同数据重复生成逐字节一致
        String p2 = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertEquals(p, p2, "同刻跟进选择必须确定性可复现");
    }

    /** A6r3 第7项：任务 id 顺序与跟进 id 顺序完全反向 → 仍按跟进 id 决胜（与 auditTiedLogs 互为镜像） */
    @Test
    @Timeout(30)
    void tiedLogsFollowLogIdNotTaskIdWhenReversed() {
        for (int i = 1; i <= 31; i++) {
            task(i, 100L, null, "反向" + i, 1, START, "COMPANY", null);
            log(231 - i, i, 100L, "DEV", "rev-" + i + "!", START.atTime(9, 0)); // 任务1→log230 … 任务31→log200
        }
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertTrue(p.contains("rev-1!"), "任务1 持有最大 log id 230 → 必须保留: " + excerptTail(p));
        assertFalse(p.contains("rev-31!"), "任务31 持有最小 log id 200 → 必须排除: " + excerptTail(p));
        assertEquals(30, occurrences(p, "· 跟进("), "全局预算恰好 30 条: " + excerptTail(p));
    }

    /**
     * A6r3 第8项：≥400 任务、跨 2 个查询批次、全部同刻——log id 与任务 id 反向分配，
     * 仍按 log id 降序全局决胜（重要任务保底 + 其余按 log id），且重复执行结果一致。
     */
    @Test
    @Timeout(60)
    void tiedLogsAcrossBatchesStableAndDeterministic() {
        insertChain(7501, 400, "同刻链", 1); // 400 展开 → 跟进 300/批 → 2 批
        for (long t = 7501; t <= 7900; t++) {
            // log id 与任务 id 反向：任务 id 越小 log id 越大
            log(2000 + (7900 - t), t, 100L, "DEV", "同刻-" + t, START.atTime(12, 0));
        }
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = service.lastPrepMetrics;
        assertTrue(m.logBatches >= 2, "400 任务跟进必须跨 ≥2 批: " + m.logBatches);
        assertEquals(30, occurrences(p, "· 跟进("), "全局预算恰好 30 条");
        // 重要任务（末层未完成 7900）保底；其余按 log id 降序 = 任务 id 升序（7501 起）
        assertTrue(p.contains("同刻-7900"), "重要（未完成）任务保底 1 条: " + excerptTail(p));
        assertTrue(p.contains("同刻-7501") && p.contains("同刻-7529"),
                "log id 最大的 29 个非重要任务入选（跨批）: " + excerptTail(p));
        assertFalse(p.contains("同刻-7530"), "第 31 名（log id 第 30 小的非重要任务）必须排除: " + excerptTail(p));
        assertFalse(p.contains("同刻-7901"), "不存在的任务不得出现");
        // 确定性：同数据重复生成逐字节一致
        String p2 = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertEquals(p, p2, "跨批次同刻跟进选择必须确定性可复现");
    }

    /**
     * 独立验收 auditEmojiDetails 移植 + 强化（第三/四节核心）：12 个进行中任务、
     * 每个详情 30 个 Emoji、日报输入预算 2000——详情按实际渲染成本分配后：
     * Prompt 必须成功生成（不得抛预算超限异常）、最终估算 ≤ 2000、12 个标题全部保留、
     * 详情按剩余预算合理展示或省略（省略时只允许「详情从简」说明，绝不虚报任务数量省略）。
     */
    @Test
    @Timeout(30)
    void auditEmojiDetailsDynamicBudgetNoOverflow() throws Exception {
        for (int i = 1; i <= 12; i++) {
            task(i, 100L, null, "test" + i, 1, START, "COMPANY", "😀".repeat(30));
        }
        setBudget(service, "promptInputBudgetDaily", 2000);
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END); // 超限会抛 BizException
        ReportService.PrepMetrics m = service.lastPrepMetrics;
        assertTrue(m.estTokens <= m.effectiveBudget,
                "最终估算 " + m.estTokens + " 必须 ≤ 预算 " + m.effectiveBudget);
        for (int i = 1; i <= 12; i++) {
            assertTrue(p.contains("test" + i), "12 个任务标题必须全部保留: test" + i);
        }
        assertTrue(p.contains("输出要求"), "尾部输出要求完整（禁整段截断）");
        if (m.detailOmitted > 0) {
            // 详情属可选内容：只允许「详情从简」说明，不得虚报为任务数量省略
            assertTrue(p.contains("详情因输入预算从简"),
                    "详情被省略时必须有恰当说明: " + excerptTail(p));
            assertFalse(p.contains("未逐条展开") || p.contains("超出上限未展开"),
                    "详情省略不得混入任务数量省略口径: " + excerptTail(p));
        }
        assertParentRefsValid(p);
    }

    /** A6r3 第10项：混合 Unicode 详情（中英数/罕见汉字/组合字符/Emoji/超长）按实际成本不超预算 */
    @Test
    @Timeout(30)
    void mixedUnicodeDetailsActualCostWithinBudget() throws Exception {
        task(1, 100L, null, "混合-中文详情", 1, START, "COMPANY",
                "这是一段很长的中文详情内容".repeat(20));
        task(2, 100L, null, "混合-English", 1, START, "COMPANY",
                "Long English detail content with digits 1234567890 ".repeat(10));
        task(3, 100L, null, "混合-罕见汉字", 1, START, "COMPANY",
                "\uD840\uDC00".repeat(40)); // U+20000 代理对
        task(4, 100L, null, "混合-组合字符", 1, START, "COMPANY",
                "e\u0301".repeat(60)); // 组合变音符
        task(5, 100L, null, "混合-Emoji详情", 1, START, "COMPANY",
                "🚀🎉😀".repeat(20));
        task(6, 100L, null, "混合-超长", 1, START, "COMPANY",
                "超长详情".repeat(100));
        setBudget(service, "promptInputBudgetDaily", 4000);
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = service.lastPrepMetrics;
        assertTrue(m.estTokens <= m.effectiveBudget,
                "混合 Unicode 详情实际成本必须在预算内: " + m.estTokens + ">" + m.effectiveBudget);
        String[] titles = {"混合-中文详情", "混合-English", "混合-罕见汉字",
                "混合-组合字符", "混合-Emoji详情", "混合-超长"};
        for (String t : titles) {
            assertTrue(p.contains(t), "任务标题必须保留: " + t);
        }
        assertTrue(p.contains("超长详情") || p.contains("详情因输入预算从简"),
                "超长详情要么展示（截断）要么有从简说明: " + excerptTail(p));
        assertTrue(p.contains("输出要求"), "尾部完整");
        assertParentRefsValid(p);
    }

    /**
     * 独立验收 auditDailyContext 移植（第五节核心）：模型上下文 4100 Token、24 个进行中任务、
     * 日报输出 800——准备阶段有效预算 = 4100−64−32−800−1024 = 2180，Prompt 必须成功生成；
     * 发送终检必须按【本类型实际 max_tokens=800】而非月报 2200 计算，且系统提示/消息封装
     * 不重复扣减——旧实现按 2200 得 cap=780 误拒 1105 的正常日报（接口已适配为 reportType 双参）。
     */
    @Test
    @Timeout(30)
    void auditDailyContextPrepAndFinalCheckUseDailyOutput() throws Exception {
        java.lang.reflect.Field f = ReportService.class.getDeclaredField("modelContextTokens");
        f.setAccessible(true);
        f.setLong(service, 4_100L);
        for (int i = 1; i <= 24; i++) {
            task(i, 100L, null, "任务" + i, 1, START, "COMPANY", null);
        }
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        ReportService.PrepMetrics m = service.lastPrepMetrics;
        assertEquals(2_180, m.effectiveBudget,
                "有效预算 = 4100−max(64,system估算)−32−800−1024 = 2180");
        assertTrue(m.estTokens <= m.effectiveBudget,
                "准备阶段必须通过: est=" + m.estTokens + " budget=" + m.effectiveBudget);
        // 发送终检：按日报实际 800 输出 + 开销只扣一次 → 必须通过（旧实现按 2200 在此误拒）
        service.enforceFinalInputBudget("DAILY", p);
        assertTrue(p.contains("任务24"), "24 个任务标题完整: " + excerptTail(p));
        assertTrue(p.contains("输出要求"), "尾部完整");
    }

    /** A6r3 第二节验收：任务只有纯空白跟进 → 不输出任何无意义跟进行（全空白无垃圾输出） */
    @Test
    @Timeout(30)
    void allBlankLogsProduceNoLogLines() {
        task(1, 100L, null, "全空白任务", 1, START, "COMPANY", null);
        log(1, 1, 100L, "DEV", "   ", START.atTime(9, 0));
        log(2, 1, 100L, "DEV", "\t\n", START.atTime(9, 1));
        log(3, 1, 100L, "DEV", "", START.atTime(9, 2));
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END);
        assertEquals(0, occurrences(p, "· 跟进("),
                "全空白跟进不得产生任何跟进行: " + excerptTail(p));
        assertTrue(p.contains("全空白任务"), "任务标题本身照常输出: " + excerptTail(p));
        assertTrue(p.contains("输出要求"), "尾部完整");
    }

    /**
     * A6r3 第四节验收（确定性详情省略）：25 个已完成任务各带长详情、输入预算 2000——
     * 详情行总成本（25×≈70）必然超过剩余正文额度（bodyBudget = 2000−头部−尾部−500 储备 < 1500），
     * 必须省略部分详情并给出「详情从简」说明；25 个标题全部保留、无任务数量省略虚报、
     * 最终估算不超预算。
     */
    @Test
    @Timeout(30)
    void detailShortfallKeepsAllTitlesWithOmissionDisclosure() throws Exception {
        for (int i = 1; i <= 25; i++) {
            task(i, 100L, null, "省略标题" + i, 2, START, "COMPANY",
                    ("详情内容" + i + "这是一段用于触发详情预算省略的中文说明文字").repeat(3));
        }
        setBudget(service, "promptInputBudgetDaily", 2000);
        String p = prompt(service, 100L, "COMPANY", "DAILY", START, END); // 超限会抛 BizException
        ReportService.PrepMetrics m = service.lastPrepMetrics;
        assertTrue(m.estTokens <= m.effectiveBudget,
                "最终估算 " + m.estTokens + " 必须 ≤ 预算 " + m.effectiveBudget);
        assertTrue(m.detailOmitted > 0,
                "详情行总成本必超剩余额度，必须有省略（否则本用例无意义）");
        for (int i = 1; i <= 25; i++) {
            assertTrue(p.contains("省略标题" + i), "25 个任务标题必须全部保留: " + i);
        }
        assertTrue(p.contains("详情因输入预算从简"),
                "详情省略必须有恰当说明: " + excerptTail(p));
        assertFalse(p.contains("未逐条展开") || p.contains("超出上限未展开"),
                "详情省略不得混入任务数量省略口径: " + excerptTail(p));
        assertFalse(p.contains("部分任务未完整展示"),
                "25<已完成预算 30，任务本身一个都不能少: " + excerptTail(p));
        assertFalse(p.contains("重点或进行中任务因输入预算不足未能展示"),
                "无重点/进行中任务，不得虚报关键任务省略");
        assertTrue(p.contains("输出要求"), "尾部完整");
        assertParentRefsValid(p);
    }

    private static String excerptTail(String prompt) {
        return prompt.length() > 500 ? "…" + prompt.substring(prompt.length() - 500) : prompt;
    }

    @Test
    void completionOrUnfinishedActivityDeterminesReportPeriod() {
        LocalDate before = START.minusDays(1);
        task(1, 100L, null, "当期完成", 2, END, "COMPANY", null);
        task(2, 100L, null, "当期新增", 0, START, "COMPANY", null);
        task(3, 100L, null, "旧任务有跟进", 1, before, "COMPANY", null);
        task(4, 100L, null, "仅历史计划", 1, before, "COMPANY", null);
        task(5, 100L, null, "已在上期完成", 2, before, "COMPANY", null);
        task(6, 100L, null, "跨期完成", 2, END.plusDays(1), "COMPANY", null);
        jdbc.update("UPDATE biz_task SET plan_date=?,create_time=? WHERE id IN (1,4,5,6)", START, before);
        jdbc.update("UPDATE biz_task SET finish_time=? WHERE id=1", END.atTime(23,59,59,999000000));
        jdbc.update("UPDATE biz_task SET create_time=? WHERE id=6", START);
        log(1, 3, 100, "NOTE", "开头跟进", START.atStartOfDay());
        log(2, 3, 100, "NOTE", "末尾跟进", END.atTime(23,59));
        log(3, 4, 100, "NOTE", "跨期记录", END.plusDays(1).atStartOfDay());
        log(4, 4, 200, "NOTE", "他人记录", START.atStartOfDay());
        log(5, 5, 100, "NOTE", "旧任务补记", START.atStartOfDay());
        for (String type : List.of("DAILY", "WEEKLY", "MONTHLY")) {
            String result = prompt(service, 100L, "COMPANY", type, START, END);
            assertTrue(result.contains("共 3 条") && result.contains("已完成 1"), result);
            for (String name : List.of("当期完成", "当期新增", "旧任务有跟进", "末尾跟进"))
                assertTrue(result.contains(name), result);
            for (String name : List.of("仅历史计划", "已在上期完成", "跨期完成", "他人记录", "计划:"))
                assertFalse(result.contains(name), result);
        }
    }
}
