package com.worktrace.report.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A6（第八节）：真实 HTTP/SSE 集成测试——本机随机端口起完整 Spring 应用，真实登录、
 * 真实 POST /api/reports/stream-generate、真实 SSE 读取；上游大模型用本机 mock 服务器
 * （JDK HttpServer，绝不调用付费 API）。覆盖：
 * <ul>
 *   <li>正常路径：connected 注释 → data 增量 → done 事件 → 恰好落库 1 条；</li>
 *   <li>准备阶段断开：查询停止（计数不再增长）、mock AI 调用数 0、线程池/进行中集合释放、
 *       同用户下一次生成不受影响、无任何落库；</li>
 *   <li>SSE 超时：连接被服务端关闭、无 done、无落库、资源释放、可再次生成；</li>
 *   <li>上游异常：error 事件带业务文案、无落库、资源释放、可再次生成；</li>
 *   <li>三种路径均无重复落库（每用户生成次数与行数一致）。</li>
 * </ul>
 * 设置 WT_SCOPE_MYSQL_TEST=1、WT_SCOPE_MYSQL_PORT、WT_SCOPE_MYSQL_PASSWORD 后运行；
 * 随机独立测试库结束即删，不连接 work_system、不调用真实付费模型。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "WT_SCOPE_MYSQL_TEST", matches = "1")
@Timeout(value = 120)
class ReportSseFlowTest {

    private static final String OPTIONS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8&useUnicode=true"
                    + "&connectionTimeZone=Asia/Shanghai&forceConnectionTimeZoneToSession=true"
                    + "&rewriteBatchedStatements=true&serverTimezone=Asia/Shanghai";
    private static final String GEN_BODY =
            "{\"reportType\":\"DAILY\",\"startDate\":\"2026-12-01\",\"endDate\":\"2026-12-07\","
                    + "\"taskScope\":\"COMPANY\"}";

    private static JdbcTemplate admin;
    private static JdbcTemplate jdbc;
    private static String database;
    private static HttpServer mockAi;
    private static int mockAiPort;
    private static final AtomicInteger aiCalls = new AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicReference<String> aiMode =
            new java.util.concurrent.atomic.AtomicReference<>("NORMAL");
    /** 最近一次 mock AI 收到的请求体（A6r3 第七节：核对实际发送的 max_tokens / system 消息） */
    private static final java.util.concurrent.atomic.AtomicReference<String> lastAiRequest =
            new java.util.concurrent.atomic.AtomicReference<>("");
    private static final AtomicLong taskIdSeq = new AtomicLong(910_000);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Autowired
    private Environment env;

    @Autowired
    private ReportService reportService;

    /* ── 全链路 SQL 计数 + 可控延迟（DataSource 级代理，覆盖任务/聚合/会话全部语句） ── */

    @TestConfiguration
    static class CountingDataSourceConfig {
        static final AtomicBoolean DELAY = new AtomicBoolean(false);
        static final AtomicInteger DELAY_MS = new AtomicInteger(100);
        static final AtomicInteger SQL_COUNT = new AtomicInteger();

        /** 包装主数据源：prepareStatement 计数 + 可选逐语句延迟（让准备阶段断开可稳定复现） */
        @Bean
        static BeanPostProcessor countingDataSourcePostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (!(bean instanceof DataSource) || bean.getClass().getName().contains("Counting")) {
                        return bean;
                    }
                    DataSource target = (DataSource) bean;
                    return Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                            new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
                                try {
                                    if ("getConnection".equals(method.getName())) {
                                        return wrapConnection((Connection) method.invoke(target, args));
                                    }
                                    if ("unwrap".equals(method.getName())) {
                                        Class<?> type = (Class<?>) args[0];
                                        if (type.isInstance(proxy)) {
                                            return proxy;
                                        }
                                    }
                                    if ("isWrapperFor".equals(method.getName())) {
                                        Class<?> type = (Class<?>) args[0];
                                        if (type.isInstance(proxy)) {
                                            return true;
                                        }
                                    }
                                    return method.invoke(target, args);
                                } catch (InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            });
                }
            };
        }

        private static Connection wrapConnection(Connection c) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if (name.startsWith("prepareStatement")) {
                            if (DELAY.get()) {
                                try {
                                    Thread.sleep(DELAY_MS.get());
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            SQL_COUNT.incrementAndGet();
                        }
                        if ("unwrap".equals(name)) {
                            Class<?> type = (Class<?>) args[0];
                            if (type.isInstance(proxy)) {
                                return proxy;
                            }
                        }
                        if ("isWrapperFor".equals(name)) {
                            Class<?> type = (Class<?>) args[0];
                            if (type.isInstance(proxy)) {
                                return true;
                            }
                        }
                        try {
                            return method.invoke(c, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    /* ── 环境与 mock AI 上游 ── */

    @BeforeAll
    static void setUp() throws Exception {
        String password = System.getenv("WT_SCOPE_MYSQL_PASSWORD");
        assertNotNull(password, "请提供本机测试 MySQL 密码，不允许使用生产数据库");
        int port = Integer.parseInt(System.getenv("WT_SCOPE_MYSQL_PORT"));
        assertTrue(port >= 1024 && port <= 65535 && port != 3306,
                "必须显式提供临时 MySQL 端口，禁止连接现有 3306 业务数据库");
        String user = System.getenv().getOrDefault("WT_SCOPE_MYSQL_USER", "root");
        String mysql = "jdbc:mysql://127.0.0.1:" + port + "/";
        admin = new JdbcTemplate(new DriverManagerDataSource(mysql + OPTIONS, user, password));
        database = "worktrace_sse_flow_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE `" + database + "`");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(mysql + database + OPTIONS, user, password));
        createSchema(jdbc);

        startMockAi();
    }

    @AfterAll
    static void tearDown() {
        aiMode.set("NORMAL"); // 释放仍挂在 HANG 模式的处理线程
        if (mockAi != null) {
            mockAi.stop(0);
        }
        if (admin != null && database != null) {
            assertTrue(database.matches("worktrace_sse_flow_[0-9a-f]{32}"));
            admin.execute("DROP DATABASE IF EXISTS `" + database + "`");
        }
    }

    @BeforeEach
    void resetState() throws Exception {
        aiMode.set("NORMAL");
        aiCalls.set(0);
        lastAiRequest.set("");
        CountingDataSourceConfig.DELAY.set(false);
        CountingDataSourceConfig.SQL_COUNT.set(0);
        // 恢复可能被上一个用例反射修改的预算配置（A6r3 第七节）
        setServiceField("modelContextTokens", 65536L);
        setServiceField("promptInputBudgetDaily", 48_000);
    }

    /** 反射设置 ReportService 字段（测试脚手架；用例结束由 @BeforeEach 恢复默认） */
    private void setServiceField(String name, Object value) throws Exception {
        Field f = ReportService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(reportService, value);
    }

    /** 会话 + 业务表（与 db/*.sql 同结构；随机库无 USE/GRANT） */
    private static void createSchema(JdbcTemplate t) {
        t.execute("""
                CREATE TABLE sys_user (
                  id BIGINT NOT NULL AUTO_INCREMENT, username VARCHAR(64) NOT NULL,
                  password VARCHAR(100) NOT NULL, nickname VARCHAR(64) DEFAULT NULL,
                  status TINYINT(1) NOT NULL DEFAULT 1, last_login DATETIME(3) NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (id), UNIQUE KEY uk_sys_user_username (username)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        t.execute("""
                CREATE TABLE SPRING_SESSION (
                  PRIMARY_ID CHAR(36) NOT NULL, SESSION_ID CHAR(36) NOT NULL,
                  CREATION_TIME BIGINT NOT NULL, LAST_ACCESS_TIME BIGINT NOT NULL,
                  MAX_INACTIVE_INTERVAL INT NOT NULL, EXPIRY_TIME BIGINT NOT NULL,
                  PRINCIPAL_NAME VARCHAR(100) DEFAULT NULL,
                  CONSTRAINT SPRING_SESSION_PK PRIMARY KEY (PRIMARY_ID),
                  UNIQUE INDEX SPRING_SESSION_IX1 (SESSION_ID),
                  INDEX SPRING_SESSION_IX2 (EXPIRY_TIME)
                ) ENGINE=InnoDB
                """);
        t.execute("""
                CREATE TABLE SPRING_SESSION_ATTRIBUTES (
                  SESSION_PRIMARY_ID CHAR(36) NOT NULL, ATTRIBUTE_NAME VARCHAR(200) NOT NULL,
                  ATTRIBUTE_BYTES BLOB NOT NULL,
                  CONSTRAINT SPRING_SESSION_ATTRIBUTES_PK PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
                  CONSTRAINT SPRING_SESSION_ATTRIBUTES_FK
                    FOREIGN KEY (SESSION_PRIMARY_ID) REFERENCES SPRING_SESSION (PRIMARY_ID) ON DELETE CASCADE
                ) ENGINE=InnoDB
                """);
        t.execute("""
                CREATE TABLE biz_task (
                  id BIGINT NOT NULL AUTO_INCREMENT, user_id BIGINT NOT NULL,
                  title VARCHAR(100) NOT NULL, content TEXT,
                  status TINYINT NOT NULL DEFAULT 0, progress INT NOT NULL DEFAULT 0,
                  priority TINYINT NOT NULL DEFAULT 2, plan_date DATE DEFAULT NULL,
                  actual_hours DECIMAL(8,2) DEFAULT NULL, parent_id BIGINT DEFAULT NULL,
                  category VARCHAR(32) DEFAULT NULL, is_key TINYINT(1) NOT NULL DEFAULT 0,
                  task_scope VARCHAR(16) NOT NULL DEFAULT 'COMPANY',
                  finish_time DATETIME(3) DEFAULT NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (id), KEY idx_biz_task_user (user_id, status),
                  KEY idx_biz_task_plan (user_id, plan_date), KEY idx_biz_task_parent (parent_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        t.execute("""
                CREATE TABLE biz_task_log (
                  id BIGINT NOT NULL AUTO_INCREMENT, task_id BIGINT NOT NULL,
                  user_id BIGINT NOT NULL, log_type VARCHAR(16) NOT NULL,
                  content VARCHAR(500) NOT NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (id), KEY idx_biz_task_log_task (task_id, create_time)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        t.execute("""
                CREATE TABLE biz_report (
                  id BIGINT NOT NULL AUTO_INCREMENT, user_id BIGINT NOT NULL,
                  report_type VARCHAR(16) NOT NULL, task_scope VARCHAR(16) NOT NULL DEFAULT 'COMPANY',
                  start_date DATE NOT NULL, end_date DATE NOT NULL, content LONGTEXT,
                  ai_model VARCHAR(64) DEFAULT NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (id), KEY idx_biz_report_user (user_id, create_time)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    /**
     * mock 大模型上游（本机 HttpServer，绝不外呼）：
     * NORMAL=流式返回两段内容 + [DONE]；FAIL=HTTP 500；HANG=立即回响应头后挂起（模拟慢上游）。
     */
    private static void startMockAi() throws Exception {
        mockAi = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        mockAi.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mock-ai-" + r.hashCode());
            t.setDaemon(true);
            return t;
        }));
        mockAi.createContext("/v1/chat/completions", exchange -> {
            aiCalls.incrementAndGet();
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastAiRequest.set(reqBody); // A6r3：记录实际请求以核对 max_tokens / system 消息
            String mode = aiMode.get();
            boolean stream = reqBody.contains("\"stream\":true");
            try {
                if ("FAIL".equals(mode)) {
                    byte[] body = "{\"error\":\"mock upstream failure\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(500, body.length);
                    exchange.getResponseBody().write(body);
                } else if ("HANG".equals(mode)) {
                    // 立即回响应头（让服务端 send() 返回并登记上游流），随后挂起不发数据
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().flush();
                    long deadline = System.currentTimeMillis() + 60_000;
                    while (System.currentTimeMillis() < deadline && "HANG".equals(aiMode.get())) {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                } else if (!stream) {
                    // 同步路径（callChatModel，RestTemplate 非流式）→ 标准 JSON 响应
                    byte[] body = ("{\"choices\":[{\"message\":{\"content\":\"同步 Mock 报告内容\"}}]}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    java.io.OutputStream os = exchange.getResponseBody();
                    os.write(("data: {\"choices\":[{\"delta\":{\"content\":\"Mock报告内容-\"}}]}"
                            + "\n\n").getBytes(StandardCharsets.UTF_8));
                    os.write(("data: {\"choices\":[{\"delta\":{\"content\":\"第二段落\"}}]}"
                            + "\n\n").getBytes(StandardCharsets.UTF_8));
                    os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } finally {
                exchange.close();
            }
        });
        mockAi.start();
        mockAiPort = mockAi.getAddress().getPort();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        if (database == null || mockAiPort == 0) {
            throw new IllegalStateException("@BeforeAll 未完成即加载 Spring 上下文（初始化顺序异常）");
        }
        String password = System.getenv("WT_SCOPE_MYSQL_PASSWORD");
        String user = System.getenv().getOrDefault("WT_SCOPE_MYSQL_USER", "root");
        int port = Integer.parseInt(System.getenv("WT_SCOPE_MYSQL_PORT"));
        registry.add("spring.datasource.url", () ->
                "jdbc:mysql://127.0.0.1:" + port + "/" + database + OPTIONS);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("ai.base-url", () -> "http://127.0.0.1:" + mockAiPort + "/v1");
        registry.add("ai.api-key", () -> "test-key-not-real");
        // SSE 连接超时调小：超时路径 ~4s 可断言；正常路径远快于此
        registry.add("report.sse.timeout-ms", () -> 4000);
    }

    /* ── 测试场景 ── */

    /** 正常路径：connected → data 增量 → done；恰好落库 1 条；mock AI 恰好调用 1 次；资源释放 */
    @Test
    void normalStreamGenerationSavesReportExactlyOnce() throws Exception {
        User user = register();
        seedTasks(user.id, 5);
        long rowsBefore = reportRows(user.id);

        HttpResponse<InputStream> resp = startGeneration(user.cookie);
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("content-type").orElse("").contains("text/event-stream"),
                "SSE 响应必须是 text/event-stream: " + resp.headers().firstValue("content-type"));

        List<String> lines = readAllLines(resp.body(), 30);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith(":") && l.contains("connected")),
                "必须先收到 connected 注释: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("data:") && l.contains("Mock报告内容")),
                "必须收到 mock AI 的增量数据: " + lines);
        assertTrue(lines.contains("event:done"), "必须收到 done 事件: " + lines);
        assertFalse(lines.contains("event:error"), "正常路径不得出现 error 事件: " + lines);
        long reportId = parseReportId(lines);
        assertTrue(reportId > 0, "done 事件必须携带 reportId: " + lines);

        assertEquals(rowsBefore + 1, reportRows(user.id), "正常路径恰好落库 1 条");
        String content = jdbc.queryForObject(
                "SELECT content FROM biz_report WHERE id = ?", String.class, reportId);
        assertNotNull(content);
        assertTrue(content.contains("Mock报告内容") && content.contains("第二段落"),
                "落库内容 = mock AI 输出拼接: " + content);
        assertEquals(1, aiCalls.get(), "mock AI 恰好调用 1 次");

        // 迟到回调不得重复落库
        Thread.sleep(500);
        assertEquals(rowsBefore + 1, reportRows(user.id), "done 之后不得重复落库");
        assertResourcesFreed();
    }

    /**
     * 准备阶段断开（第八节核心验收）：查询在断开后停止（计数不再增长且少于完整一轮）、
     * mock AI 调用数为 0（取消后绝不调用付费模型）、进行中集合与线程池释放、
     * 无任何落库、同用户下一次生成不受影响（且仍只落 1 条）。
     */
    @Test
    void clientDisconnectDuringPrepStopsQueriesAndSkipsAi() throws Exception {
        User user = register();
        seedTasks(user.id, 8);
        CountingDataSourceConfig.DELAY.set(true); // 逐语句 100ms：准备阶段稳定可断开
        int base = CountingDataSourceConfig.SQL_COUNT.get();
        int aiBefore = aiCalls.get();

        HttpResponse<InputStream> resp = startGeneration(user.cookie);
        assertEquals(200, resp.statusCode());
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(resp.body(), StandardCharsets.UTF_8));
        String first = reader.readLine();
        assertNotNull(first, "必须先收到 connected 注释");
        assertTrue(first.startsWith(":") && first.contains("connected"), "首行应为 connected 注释: " + first);

        // 等到准备阶段确实已执行多条 SQL（会话语句 + 若干准备语句）再断开
        awaitTrue(() -> CountingDataSourceConfig.SQL_COUNT.get() - base >= 4, 10_000,
                "准备阶段应已执行多条 SQL");
        int atDisconnect = CountingDataSourceConfig.SQL_COUNT.get();

        reader.close(); // 客户端真实断开 TCP

        awaitTrue(this::inFlightEmpty, 10_000, "断开后进行中生成集合必须清空");
        awaitTrue(this::executorIdleSafe, 10_000, "断开后 SSE 线程池必须空闲");
        CountingDataSourceConfig.DELAY.set(false);

        // 查询停止：等待收尾语句落定后再取两次快照，必须不再增长
        Thread.sleep(800);
        int s1 = CountingDataSourceConfig.SQL_COUNT.get();
        Thread.sleep(600);
        int s2 = CountingDataSourceConfig.SQL_COUNT.get();
        assertEquals(s1, s2, "断开取消后查询必须停止（计数不再增长）: " + s1 + " -> " + s2);
        assertEquals(aiBefore, aiCalls.get(), "取消后绝不允许调用大模型（mock AI 调用数必须为 0）");
        assertEquals(0, reportRows(user.id), "准备阶段取消不得落库任何报告");

        // 同用户下一次生成不受影响（先清 30s 生成冷却，冷却与资源释放无关）
        clearGenerateCooldown();
        HttpResponse<InputStream> resp2 = startGeneration(user.cookie);
        List<String> lines2 = readAllLines(resp2.body(), 30);
        assertTrue(lines2.contains("event:done"), "取消后下一次生成必须正常完成: " + lines2);
        assertEquals(1, reportRows(user.id), "后续生成恰好落库 1 条（无重复保存）");
        assertEquals(aiBefore + 1, aiCalls.get(), "后续生成 mock AI 调用 1 次");
        assertResourcesFreed();
        assertTrue(atDisconnect >= 4, "断开前准备阶段已执行查询");
    }

    /** SSE 超时路径：服务端到时关闭连接、无 done、无落库、资源释放、可再次生成 */
    @Test
    void sseTimeoutCancelsGenerationAndFreesResources() throws Exception {
        User user = register();
        seedTasks(user.id, 5);
        aiMode.set("HANG"); // 上游挂起 → 超过 report.sse.timeout-ms(4s)

        HttpResponse<InputStream> resp = startGeneration(user.cookie);
        List<String> lines = readAllLines(resp.body(), 30);
        assertFalse(lines.contains("event:done"), "超时路径不得收到 done 事件: " + lines);
        assertEquals(0, reportRows(user.id), "超时取消不得落库（无部分内容）");
        assertTrue(aiCalls.get() >= 1, "超时发生在 AI 调用阶段，上游应已被调用");

        awaitTrue(this::inFlightEmpty, 10_000, "超时后进行中生成集合必须清空");
        awaitTrue(this::executorIdleSafe, 10_000, "超时后 SSE 线程池必须空闲");

        aiMode.set("NORMAL");
        clearGenerateCooldown();
        HttpResponse<InputStream> resp2 = startGeneration(user.cookie);
        List<String> lines2 = readAllLines(resp2.body(), 30);
        assertTrue(lines2.contains("event:done"), "超时后下一次生成必须正常完成: " + lines2);
        assertEquals(1, reportRows(user.id), "后续生成恰好落库 1 条（无重复保存）");
        assertResourcesFreed();
    }

    /** 上游异常路径：error 事件带业务文案（不泄露内部细节）、无落库、资源释放、可再次生成 */
    @Test
    void aiFailureEmitsErrorEventWithoutSavingReport() throws Exception {
        User user = register();
        seedTasks(user.id, 5);
        aiMode.set("FAIL");

        HttpResponse<InputStream> resp = startGeneration(user.cookie);
        List<String> lines = readAllLines(resp.body(), 30);
        int errIdx = lines.indexOf("event:error");
        assertTrue(errIdx >= 0, "必须收到 error 事件: " + lines);
        String dataLine = null;
        for (int i = errIdx + 1; i < lines.size(); i++) {
            if (lines.get(i).startsWith("data:")) {
                dataLine = lines.get(i);
                break;
            }
        }
        assertNotNull(dataLine, "error 事件必须携带 data: " + lines);
        assertTrue(dataLine.contains("报告生成失败") && dataLine.contains("HTTP 500"),
                "error 文案必须业务化且可定位: " + dataLine);
        assertFalse(lines.contains("event:done"), "失败路径不得收到 done 事件");
        assertEquals(0, reportRows(user.id), "失败且无部分内容时不得落库");
        assertEquals(1, aiCalls.get(), "mock AI 恰好调用 1 次");

        awaitTrue(this::inFlightEmpty, 10_000, "失败后进行中生成集合必须清空");
        awaitTrue(this::executorIdleSafe, 10_000, "失败后 SSE 线程池必须空闲");

        aiMode.set("NORMAL");
        clearGenerateCooldown();
        HttpResponse<InputStream> resp2 = startGeneration(user.cookie);
        List<String> lines2 = readAllLines(resp2.body(), 30);
        assertTrue(lines2.contains("event:done"), "失败后下一次生成必须正常完成: " + lines2);
        assertEquals(1, reportRows(user.id), "后续生成恰好落库 1 条（无重复保存）");
        assertResourcesFreed();
    }

    /* ── A6r3 第七节：真实请求链路（同步 + SSE，本机 mock AI，核对实际发送预算） ── */

    /** 同步生成（POST /api/reports/generate），返回完整响应体字符串 */
    private String syncGenerate(String cookie, String reportType) throws Exception {
        String body = "{\"reportType\":\"" + reportType + "\",\"startDate\":\"2026-12-01\","
                + "\"endDate\":\"2026-12-07\",\"taskScope\":\"COMPANY\"}";
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port() + "/api/reports/generate"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Cookie", cookie)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), "同步生成 HTTP 必须 200: " + resp.body());
        return resp.body();
    }

    /** 从 mock AI 记录的请求体解析实际发送的 max_tokens */
    private int lastSentMaxTokens() throws Exception {
        String body = lastAiRequest.get();
        assertFalse(body.isBlank(), "mock AI 必须收到过请求");
        return MAPPER.readTree(body).path("max_tokens").asInt(-1);
    }

    /** 从 mock AI 记录的请求体解析实际发送的 system 消息 */
    private String lastSentSystemMessage() throws Exception {
        String body = lastAiRequest.get();
        assertFalse(body.isBlank(), "mock AI 必须收到过请求");
        return MAPPER.readTree(body).path("messages").path(0).path("content").asText("");
    }

    /**
     * 第七节 1/3/6/10：4100 上下文正常日报——同步与 SSE 同数据同预算判断一致（都成功），
     * 实际发送 max_tokens=800、system 消息与预算所用 SYSTEM_PROMPT 完全一致、各落库 1 条。
     */
    @Test
    @Timeout(60)
    void dailyAt4100ContextSyncAndSseConsistentWithDailyMaxTokens() throws Exception {
        setServiceField("modelContextTokens", 4_100L);
        User user = register();
        seedTasks(user.id, 8);

        // 同步路径
        String syncBody = syncGenerate(user.cookie, "DAILY");
        JsonNode syncRoot = MAPPER.readTree(syncBody);
        assertEquals(200, syncRoot.path("code").asInt(), "4100 上下文日报同步必须成功: " + syncBody);
        assertEquals(800, lastSentMaxTokens(), "日报实际发送 max_tokens 必须为 800");
        assertEquals(ReportService.SYSTEM_PROMPT, lastSentSystemMessage(),
                "实际发送的 system 消息必须与预算所用 SYSTEM_PROMPT 一致");
        assertEquals(2_180, reportService.lastPrepMetrics.effectiveBudget,
                "4100 上下文日报有效预算 = 4100−64−32−800−1024 = 2180");
        assertEquals(1, reportRows(user.id), "同步生成恰好落库 1 条");

        // 同用户同数据同预算走 SSE → 判断一致（成功），max_tokens 同样 800
        clearGenerateCooldown();
        int aiBefore = aiCalls.get();
        HttpResponse<InputStream> resp = startGeneration(user.cookie);
        List<String> lines = readAllLines(resp.body(), 30);
        assertTrue(lines.contains("event:done"), "SSE 路径同样必须成功: " + lines);
        assertEquals(aiBefore + 1, aiCalls.get(), "SSE 路径 mock AI 调用 1 次");
        assertEquals(800, lastSentMaxTokens(), "SSE 实际发送 max_tokens 也必须为 800");
        assertEquals(ReportService.SYSTEM_PROMPT, lastSentSystemMessage(),
                "SSE 实际发送的 system 消息同样与 SYSTEM_PROMPT 一致");
        assertEquals(2, reportRows(user.id), "两条路径各落库 1 条（共 2 条，无重复）");
        assertResourcesFreed();
    }

    /**
     * 第七节 2/4/5：同一上下文（6000）下周报/月报预算差异——
     * 有效预算 4080/3280/2680（差值=输出差 800/600），实际发送 max_tokens 800/1600/2200，
     * 预算充足时 mock AI 均成功收到请求。
     */
    @Test
    @Timeout(90)
    void reportTypeBudgetAndActualMaxTokensAlignAtSameContext() throws Exception {
        setServiceField("modelContextTokens", 6_000L);
        String[] types = {"DAILY", "WEEKLY", "MONTHLY"};
        int[] expectBudget = {4_080, 3_280, 2_680};
        int[] expectMaxTokens = {800, 1_600, 2_200};
        for (int i = 0; i < types.length; i++) {
            User user = register();
            seedTasks(user.id, 5);
            String body = syncGenerate(user.cookie, types[i]);
            assertEquals(200, MAPPER.readTree(body).path("code").asInt(),
                    types[i] + " 同步必须成功: " + body);
            assertEquals(expectBudget[i], reportService.lastPrepMetrics.effectiveBudget,
                    types[i] + " 有效预算");
            assertEquals(expectMaxTokens[i], lastSentMaxTokens(),
                    types[i] + " 实际发送 max_tokens");
            assertEquals(ReportService.SYSTEM_PROMPT, lastSentSystemMessage(),
                    types[i] + " system 消息一致");
            assertEquals(1, reportRows(user.id), types[i] + " 恰好落库 1 条");
            assertTrue(aiCalls.get() >= i + 1, "mock AI 必须收到请求");
        }
        assertResourcesFreed();
    }

    /**
     * 第七节 6/8/11：超出上下文容量（4100 + 周报 → 可用 1380 < 2000 下限）——
     * 同步与 SSE 判断一致（都拒绝、同一业务文案），mock AI 调用数为 0（绝不访问上游），
     * 无落库、无残留进行中任务。
     */
    @Test
    @Timeout(60)
    void overContextRejectedByBothPathsWithoutCallingUpstream() throws Exception {
        setServiceField("modelContextTokens", 4_100L);
        User user = register();
        seedTasks(user.id, 5);
        int aiBefore = aiCalls.get();

        // 同步路径：Result.fail(400, 明确文案)
        String syncBody = syncGenerate(user.cookie, "WEEKLY");
        JsonNode syncRoot = MAPPER.readTree(syncBody);
        assertEquals(400, syncRoot.path("code").asInt(), "周报@4100 上下文同步必须被拒: " + syncBody);
        assertTrue(syncRoot.path("message").asText().contains("模型上下文配置过小"),
                "拒绝文案必须明确: " + syncRoot.path("message").asText());
        assertEquals(aiBefore, aiCalls.get(), "拒绝后 mock AI 调用数必须为 0");

        // SSE 路径：同类型（周报）同上下文 → 同文案 error 事件（判断一致）
        clearGenerateCooldown();
        HttpResponse<InputStream> resp = startGeneration(user.cookie, genBody("WEEKLY"));
        List<String> lines = readAllLines(resp.body(), 30);
        int errIdx = lines.indexOf("event:error");
        assertTrue(errIdx >= 0, "SSE 路径同样必须被拒: " + lines);
        String dataLine = null;
        for (int i = errIdx + 1; i < lines.size(); i++) {
            if (lines.get(i).startsWith("data:")) {
                dataLine = lines.get(i);
                break;
            }
        }
        assertNotNull(dataLine, "error 事件必须携带 data: " + lines);
        assertTrue(dataLine.contains("模型上下文配置过小"),
                "SSE 与同步拒绝文案一致: " + dataLine);
        assertEquals(aiBefore, aiCalls.get(), "SSE 拒绝后 mock AI 调用数必须为 0");
        assertEquals(0, reportRows(user.id), "拒绝路径不得落库");
        awaitTrue(this::inFlightEmpty, 10_000, "预算失败后不得残留进行中任务");
        awaitTrue(this::executorIdleSafe, 10_000, "预算失败后 SSE 线程池必须空闲");
        assertResourcesFreed();
    }

    /**
     * 第七节 7/9：Emoji 详情低预算（12 任务 ×30 Emoji、预算 2000）经真实 SSE 完成 mock AI 生成——
     * Prompt 成功（不抛超限）、最终估算 ≤2000、mock AI 正常收到请求、恰好落库 1 条。
     */
    @Test
    @Timeout(60)
    void emojiDetailLowBudgetCompletesThroughMockAi() throws Exception {
        setServiceField("promptInputBudgetDaily", 2_000);
        User user = register();
        for (int i = 1; i <= 12; i++) {
            long id = taskIdSeq.incrementAndGet();
            jdbc.update("INSERT INTO biz_task (id,user_id,title,content,status,progress,priority,"
                            + "create_time,parent_id,category,is_key,task_scope,finish_time,update_time) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,NULL,NOW(3))",
                    id, user.id, "emoji任务" + i, "😀".repeat(30), 1, 0, 2,
                    "2026-12-03", null, "OTHER", 0, "COMPANY");
        }

        HttpResponse<InputStream> resp = startGeneration(user.cookie);
        List<String> lines = readAllLines(resp.body(), 30);
        assertTrue(lines.contains("event:done"),
                "Emoji 低预算必须成功完成 mock AI 生成: " + lines);
        ReportService.PrepMetrics m = reportService.lastPrepMetrics;
        assertTrue(m.estTokens <= m.effectiveBudget,
                "最终估算 " + m.estTokens + " 必须 ≤ 预算 " + m.effectiveBudget);
        assertEquals(1, reportRows(user.id), "恰好落库 1 条");
        assertTrue(aiCalls.get() >= 1, "mock AI 必须收到请求");
        assertEquals(800, lastSentMaxTokens(), "实际发送 max_tokens 仍为 800");
        assertResourcesFreed();
    }

    /**
     * 第七节 3/6（同步聚焦）：默认 65536 上下文日报同步路径——mock AI 恰好收到 1 次请求，
     * 实际发送 max_tokens=800、system 消息逐字等于 SYSTEM_PROMPT、恰好落库 1 条。
     */
    @Test
    @Timeout(60)
    void syncMockAiRequestCarriesDailyMaxTokensAndSystemPrompt() throws Exception {
        User user = register();
        seedTasks(user.id, 3);

        String body = syncGenerate(user.cookie, "DAILY");
        assertEquals(200, MAPPER.readTree(body).path("code").asInt(), "同步必须成功: " + body);
        assertEquals(1, aiCalls.get(), "mock AI 恰好收到 1 次同步请求");
        assertEquals(800, lastSentMaxTokens(), "同步实际发送 max_tokens=800");
        assertEquals(ReportService.SYSTEM_PROMPT, lastSentSystemMessage(),
                "同步 system 消息与预算所用 SYSTEM_PROMPT 逐字一致");
        assertEquals(1, reportRows(user.id), "恰好落库 1 条");
        assertResourcesFreed();
    }

    /**
     * 第七节 5/6（SSE 聚焦）：默认上下文月报 SSE 路径——实际发送 max_tokens=2200、
     * system 消息一致、mock AI 收到流式请求、done 落库恰好 1 条。
     */
    @Test
    @Timeout(60)
    void sseMockAiRequestCarriesMonthlyMaxTokensAndSystemPrompt() throws Exception {
        User user = register();
        seedTasks(user.id, 3);

        HttpResponse<InputStream> resp = startGeneration(user.cookie, genBody("MONTHLY"));
        List<String> lines = readAllLines(resp.body(), 30);
        assertTrue(lines.contains("event:done"), "月报 SSE 必须成功: " + lines);
        assertEquals(1, aiCalls.get(), "mock AI 恰好收到 1 次流式请求");
        assertEquals(2_200, lastSentMaxTokens(), "SSE 实际发送 max_tokens=2200");
        assertEquals(ReportService.SYSTEM_PROMPT, lastSentSystemMessage(),
                "SSE system 消息与预算所用 SYSTEM_PROMPT 逐字一致");
        assertEquals(1, reportRows(user.id), "恰好落库 1 条");
        assertResourcesFreed();
    }

    /**
     * A6r4（独立验收 auditExplicitBudget 正式纳入，核心验收表）：promptInputBudgetDaily=100 ——
     * 预算不被自动放大；同步返回业务错误 400、SSE 返回同文案 error 事件；
     * mock AI 调用 0、报告新增 0、残留任务 0、未释放并发资源 0；
     * 预算校验发生在 buildPrompt 首行（lastPrepMetrics 不被置位 = 先于数据准备完成）。
     */
    @Test
    @Timeout(60)
    void auditExplicitBudgetRejectsSyncAndSseWithoutAiOrSave() throws Exception {
        setServiceField("promptInputBudgetDaily", 100);
        User user = register();
        seedTasks(user.id, 8);
        reportService.lastPrepMetrics = null; // 校验先于数据准备 → 拒绝后不得被置位
        int aiBefore = aiCalls.get();

        // ① 同步接口：业务错误 400，文案说明预算过低
        String syncBody = syncGenerate(user.cookie, "DAILY");
        JsonNode syncRoot = MAPPER.readTree(syncBody);
        assertEquals(400, syncRoot.path("code").asInt(),
                "100 Token 预算同步必须返回业务错误 400: " + syncBody);
        assertTrue(syncRoot.path("message").asText().contains("报告输入预算过小"),
                "同步错误文案必须说明输入预算过低: " + syncRoot.path("message").asText());
        assertTrue(syncRoot.path("message").asText().contains("2000"),
                "同步错误文案必须说明最低要求: " + syncRoot.path("message").asText());
        assertFalse(syncRoot.path("message").asText().contains("Exception")
                        || syncRoot.path("message").asText().contains("com.worktrace"),
                "不得暴露 Java 异常堆栈或内部类名: " + syncRoot.path("message").asText());
        assertEquals(aiBefore, aiCalls.get(), "同步拒绝后 mock AI 调用次数必须为 0");

        // ② SSE 接口：同文案 error 事件、无 done
        clearGenerateCooldown();
        HttpResponse<InputStream> resp = startGeneration(user.cookie, genBody("DAILY"));
        List<String> lines = readAllLines(resp.body(), 30);
        int errIdx = lines.indexOf("event:error");
        assertTrue(errIdx >= 0, "SSE 必须返回 error 事件: " + lines);
        String dataLine = null;
        for (int i = errIdx + 1; i < lines.size(); i++) {
            if (lines.get(i).startsWith("data:")) {
                dataLine = lines.get(i);
                break;
            }
        }
        assertNotNull(dataLine, "error 事件必须携带 data: " + lines);
        assertTrue(dataLine.contains("报告输入预算过小") && dataLine.contains("2000"),
                "SSE 与同步错误语义一致: " + dataLine);
        assertFalse(lines.contains("event:done"), "拒绝路径不得收到 done: " + lines);
        assertFalse(lines.stream().anyMatch(l -> l.startsWith("data:") && l.contains("Mock报告内容")),
                "拒绝路径不得收到任何 AI 增量内容: " + lines);
        assertEquals(aiBefore, aiCalls.get(), "SSE 拒绝后 mock AI 调用次数必须为 0");

        // ③ 验收表：报告新增 0、残留任务 0、未释放资源 0、数据准备未执行
        assertEquals(0, reportRows(user.id), "拒绝路径不得保存任何报告记录");
        assertNull(reportService.lastPrepMetrics,
                "预算校验必须先于数据准备（buildPrompt 入口即拒绝）");
        awaitTrue(this::inFlightEmpty, 10_000, "拒绝后不得残留正在执行的生成任务");
        awaitTrue(this::executorIdleSafe, 10_000, "拒绝后 SSE 线程池必须释放");
        assertResourcesFreed();
    }

    /**
     * A6r4（验收场景 18 + 核验收尾）：低预算拒绝后恢复正常预算——
     * 满足现有 30s 冷却规则（测试脚手架清冷却，不改生产规则）后，同步与 SSE 均恢复
     * 正常生成，各落库 1 条、mock AI 各调用 1 次。
     */
    @Test
    @Timeout(90)
    void restoredBudgetAllowsNormalGenerationAfterRejection() throws Exception {
        setServiceField("promptInputBudgetDaily", 100);
        User user = register();
        seedTasks(user.id, 5);
        int aiBefore = aiCalls.get();

        // 低预算先拒绝（同步 400 + AI=0 + 无落库）
        String rejected = syncGenerate(user.cookie, "DAILY");
        assertEquals(400, MAPPER.readTree(rejected).path("code").asInt(), "低预算必须先拒绝: " + rejected);
        assertEquals(aiBefore, aiCalls.get(), "拒绝阶段 AI=0");
        assertEquals(0, reportRows(user.id), "拒绝阶段落库 0");

        // 恢复正常预算 → 满足冷却规则后同步生成成功
        setServiceField("promptInputBudgetDaily", 48_000);
        clearGenerateCooldown();
        String okSync = syncGenerate(user.cookie, "DAILY");
        assertEquals(200, MAPPER.readTree(okSync).path("code").asInt(),
                "恢复预算后同步必须成功: " + okSync);
        assertEquals(aiBefore + 1, aiCalls.get(), "恢复后同步 mock AI 调用 1 次");
        assertEquals(1, reportRows(user.id), "恢复后同步恰好落库 1 条");

        // 满足冷却规则后 SSE 也恢复生成
        clearGenerateCooldown();
        HttpResponse<InputStream> resp = startGeneration(user.cookie, genBody("DAILY"));
        List<String> lines = readAllLines(resp.body(), 30);
        assertTrue(lines.contains("event:done"), "恢复预算后 SSE 必须成功: " + lines);
        assertEquals(aiBefore + 2, aiCalls.get(), "恢复后 SSE mock AI 调用 1 次");
        assertEquals(2, reportRows(user.id), "恢复后 SSE 再落库 1 条（共 2 条，无重复）");
        assertResourcesFreed();
    }

    /* ── HTTP / SSE 辅助 ── */

    private record User(long id, String cookie) {
    }

    /** 真实注册拿会话 Cookie（注册即登录；每测试独立用户，天然绕开 30s 生成冷却的跨用例影响） */
    private User register() throws Exception {
        String username = "sse_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String body = "{\"username\":\"" + username + "\",\"password\":\"passw0rd\","
                + "\"nickname\":\"sse\"}";
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port() + "/api/auth/register"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        JsonNode root = MAPPER.readTree(resp.body());
        assertEquals(200, root.path("code").asInt(), "注册必须成功: " + resp.body());
        long id = root.path("data").path("id").asLong();
        assertTrue(id > 0, "注册返回用户 id: " + resp.body());
        String setCookie = resp.headers().firstValue("set-cookie")
                .orElseThrow(() -> new AssertionError("注册必须下发 SESSION Cookie"));
        Matcher m = Pattern.compile("SESSION=([^;]+)").matcher(setCookie);
        assertTrue(m.find(), "Set-Cookie 必须含 SESSION: " + setCookie);
        return new User(id, "SESSION=" + m.group(1));
    }

    private void seedTasks(long userId, int n) {
        for (int i = 0; i < n; i++) {
            long id = taskIdSeq.incrementAndGet();
            jdbc.update("INSERT INTO biz_task (id,user_id,title,content,status,progress,priority,"
                            + "create_time,parent_id,category,is_key,task_scope,finish_time,update_time) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'2026-12-03',NOW(3))",
                    id, userId, "SSE任务" + i, "任务内容" + i, 2, 100, 2,
                    "2026-12-03", null, "OTHER", 0, "COMPANY");
        }
    }

    private HttpResponse<InputStream> startGeneration(String cookie) throws Exception {
        return startGeneration(cookie, GEN_BODY);
    }

    /** 指定请求体的 SSE 生成（第七节：非日报类型 / 自定义预算场景） */
    private HttpResponse<InputStream> startGeneration(String cookie, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port() + "/api/reports/stream-generate"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Cookie", cookie)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
    }

    /** 指定报告类型的 SSE 生成体（同日期范围 2026-12-01 ~ 12-07） */
    private static String genBody(String reportType) {
        return "{\"reportType\":\"" + reportType + "\",\"startDate\":\"2026-12-01\","
                + "\"endDate\":\"2026-12-07\",\"taskScope\":\"COMPANY\"}";
    }

    /** 读取 SSE 全部行直到服务端关闭；超时则关闭流并失败（防悬挂） */
    private static List<String> readAllLines(InputStream in, int timeoutSec) throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "sse-reader");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<List<String>> future = ex.submit(() -> {
                List<String> lines = new ArrayList<>();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        lines.add(line);
                    }
                } catch (java.io.IOException ignore) {
                    // 流被关闭：以已读行为准
                }
                return lines;
            });
            try {
                return future.get(timeoutSec, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                throw new AssertionError("SSE 流未在 " + timeoutSec + "s 内结束（服务端应主动关闭连接）");
            }
        } finally {
            ex.shutdownNow();
            try {
                in.close();
            } catch (Exception ignore) {
                // 已关闭
            }
        }
    }

    private static long parseReportId(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if ("event:done".equals(lines.get(i))) {
                for (int j = i + 1; j < lines.size(); j++) {
                    if (lines.get(j).startsWith("data:")) {
                        try {
                            return MAPPER.readTree(lines.get(j).substring(5).trim())
                                    .path("reportId").asLong();
                        } catch (Exception e) {
                            fail("done 事件 data 解析失败: " + lines.get(j));
                        }
                    }
                }
            }
        }
        return -1;
    }

    /* ── 资源 / 状态断言 ── */

    private int port() {
        return env.getProperty("local.server.port", Integer.class);
    }

    private long reportRows(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM biz_report WHERE user_id = ?",
                Long.class, userId);
    }

    private int inFlightSize() throws Exception {
        Field f = ReportService.class.getDeclaredField("inFlight");
        f.setAccessible(true);
        return ((java.util.Collection<?>) f.get(reportService)).size();
    }

    /** BooleanSupplier 形态：反射失败按未清空处理（awaitTrue 内重试直至超时报错） */
    private boolean inFlightEmpty() {
        try {
            return inFlightSize() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean executorIdle() throws Exception {
        Field f = ReportService.class.getDeclaredField("sseExecutor");
        f.setAccessible(true);
        ThreadPoolExecutor pool = (ThreadPoolExecutor) f.get(reportService);
        return pool.getActiveCount() == 0 && pool.getQueue().isEmpty();
    }

    /** BooleanSupplier 形态：反射失败按未空闲处理（awaitTrue 内重试直至超时报错） */
    private boolean executorIdleSafe() {
        try {
            return executorIdle();
        } catch (Exception e) {
            return false;
        }
    }

    /** 清 30s 同用户生成冷却（业务限频与资源释放无关；测试脚手架，不改生产代码） */
    private void clearGenerateCooldown() throws Exception {
        Field f = ReportService.class.getDeclaredField("generateCooldown");
        f.setAccessible(true);
        ((com.github.benmanes.caffeine.cache.Cache<?, ?>) f.get(reportService)).invalidateAll();
    }

    private void assertResourcesFreed() throws Exception {
        awaitTrue(() -> {
            try {
                return inFlightSize() == 0 && executorIdle();
            } catch (Exception e) {
                return false;
            }
        }, 10_000, "进行中集合与 SSE 线程池必须释放");
    }

    private static void awaitTrue(BooleanSupplier cond, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail(message + "（超时 " + timeoutMs + "ms）");
    }
}
