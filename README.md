# WorkTrace

> **2026-12-28 发布记录**　3290d10 已上线。17 号迁移已创建任务状态事件和请求去重表及两个触发器。现有账号具备所需库权限，未重复执行 18 号授权脚本。A02 重试不重复建任务，A04 可按周查看完成及重开时间。迁移前缺失的历史无法补回。

个人工作留痕系统。当前已实现：**登录会话、首页（设计图还原）、任务管理（多级树 / 进度 / 跟进记录 / 完成时间 / 重点标记 / 公司·个人双范围）、AI 工作洞察、AI 工作报告（SSE 流式）、统一响应与全局异常、防重复提交注解**。

页面：首页 `/`、登录 `/login`、任务管理 `/tasks`、AI 报告生成 `/reports`；另有一个已实现但尚未挂路由的工作统计大屏 `Dashboard.vue`。数据库统一由 `docker-compose.yml` 管理，库内只保留 6 张在用表（设计稿中未实现的 14 张表已由 `12_drop_unused.sql` 裁剪）。

## LifeDock 联调与当前进度

独立使用可注册登录。门户授权后可从首页返回 LifeDock，在门户搜索任务、打开对应记录、查看截止提醒，并在清单确认后新建个人任务。工作范围和个人范围分别统计。门户报告按创建与状态变化事件统计，启用迁移前的旧变化无法还原。删除任务同时清除相关事件。

| 场景 | 浏览器 | 后端 |
| --- | --- | --- |
| 单站开发 | localhost:5173 | localhost:8080 |
| 门户联调 | localhost:5182 | localhost:8080 |
| 生产同机 | 入口 8081 | 内部服务 8083 |

**AI 使用路径**　首页查看工作洞察，报告页选择公司或个人范围，生成日报、周报或月报。支持流式显示、编辑、保存与回看。配置 `AI_API_KEY` 后再验收模型输出。洞察显示 RULES 时使用的是规则文案。AI 拆分子任务并选择写入、针对报告追问并局部改写仍待开发。

**回归入口**　在 web 运行 `npm ci`、`npm test` 和 `npm run build`。在 server 运行 `mvn test`。按[后端测试说明](server/src/test/README.md)隔离数据库。重点核对跨范围切换、已完成任务的完成时间、未完成任务的新增与跟进，以及报告保存后的范围隔离。

**新库注意**　开发 Compose 挂载原初始化脚本以及 15、17、18。存量库需另行迁移。启动应用前核对 [15 号账号状态迁移](server/db/15_sys_user_status.sql) 所需的 sys_user.status 和 last_login。若缺失，由有 ALTER 权限的数据库管理员在目标库执行该迁移。旧库还要核对 13、14 号补丁。16 号涉及历史会话清理，先评估影响。不要将空库初始化当成现有库升级过程。

## 技术栈

| 层 | 选型 |
|---|---|
| 后端 | Java 17、Spring Boot 3.3.6、MyBatis-Plus 3.5.9、Spring Session JDBC、Caffeine（防重复提交本地实现）、Lombok、spring-security-crypto（仅 BCrypt） |
| 数据库 | MySQL 8.4（Docker 容器运行，验证使用 8.4.13）、InnoDB、utf8mb4 / utf8mb4_0900_ai_ci、DATETIME(3) |
| 前端 | Node.js 20+、Vue 3.5、Vite 6、TypeScript 5.7、Element Plus（全量注册 + 中文 locale + 全量图标）、Pinia、Vue Router 4、Axios、ECharts（按需引入） |

明确未引入：Spring Security 全家桶、Redis、消息队列、Elasticsearch、定时任务框架、Tailwind CSS。

## 功能模块

### 登录会话（`auth`）

- `POST /api/auth/login`、`GET /api/auth/info`
- 会话为 HttpOnly Cookie + Spring Session JDBC（默认 7 天），前端不能伪造登录态
- 前端 Pinia `user` store（localStorage 持久化，仅驱动路由守卫与 UI）；「退出登录」调用 `POST /api/auth/logout` 使当前服务端会话失效，并清理本地登录状态

### 任务管理（`task`，`/tasks` → `TaskList.vue`）

- **范围（公司/个人）**：`biz_task.task_scope` 取值 `COMPANY`/`PERSONAL`（独立字段，不复用 `category`），页面顶部 `el-segmented` 切换，**默认公司任务**；切换后树、统计、搜索、筛选、分页、批量选择全部限定在当前范围。新增顶层任务写入当前范围，子任务**必须继承父任务范围**——后端校验父任务归属与范围，跨范围挂接返回 400。范围调整走 `PUT /api/tasks/{id}/scope`（**整棵子树一起迁移**，返回受影响条数；子任务不能单独迁移，`@Transactional` 保证失败整体回滚），普通 `PUT /api/tasks` 带不同范围会被拒绝。切换时先冲刷未保存的行内编辑、重置分页/勾选/编辑态，并用 `createLatestGuard` 丢弃晚返回的旧范围响应
- **层级**：`parent_id` 前端组树，**每级 64px 真缩进 + 自制展开箭头**（EP 原生缩进/箭头渲染在首列、深层箭头会被标题文字盖住，已弃用改由标题列自制接管），父/子/孙三层底色（父行深蓝分组条 / 子级白底 / 子孙级浅蓝底+浅蓝条）；删除任务级联删除全部后代（BFS 收集）与跟进记录
- **完成时间**由服务端在完成时写入，取消完成后清空。日期筛选按完成时间匹配，命中子任务可独立展示。历史计划日期仅留库，不再读写。日报、周报和月报按完成时间收录已完成任务，未完成任务在周期内新增或有有效跟进时纳入，多条跟进只计一次。
- **行内编辑**：标题、类型、状态、优先级直接点单元格修改，改动按快照 diff 即时回写；类型/状态/优先级以白底芯片标签呈现（状态/优先级药丸形带同色圆点、类型圆角芯片），点击即改
- **进度**：叶子任务行内滑块**用户直接拖**（0-100，步长 5）；父任务显示子任务进度**均值派生**条。拖满 ⇔ 勾选完成双向联动（完成时进度=100，拖离 100 移出完成）
- **完成时间**：后端派生——状态首次变为已完成打 `finish_time` 时间戳，移出已完成清空（`NULL` 显示「—」）；重复完成不覆盖原时间
- **完成逻辑（B2 统一入口）**：首页勾选、任务管理勾选、批量完成、状态下拉选已完成、进度拖满 100 **全部走** `PUT /api/tasks/{id}/completion`（body `{completed:boolean}`，返回 `TaskCompletionVO{taskId,completed,affectedCount,affectedTasks[]}`）。服务端在单事务（任务树锁）内按真实树计算全部受影响后代与祖先后一次落库：完成 → `status=2`、`progress=100`、首次完成盖服务器时间；取消 → 叶子回 `status=0` 且进度 100→0、完成时间显式置 `NULL`，非叶子回 `status=1`、进度=子任务均值封顶 99、清完成时间；子任务全完成沿祖先链自动完成，已完成父出现未完成子沿链回退（清完成时间、修 100% 进度冲突），手动 待办/进行中/延期 语义保留，空子集不视为全完成。前端只应用 VO 结果，**不再自行发送父状态 PUT 或决定完成时间**；userId 取自会话，不存在/他用户任务返回 404。前端回归测试：`cd web && npm run test:completion`
- **跟进记录**：`biz_task_log` 时间线（找领导核实 / 备注 / 开发 / 其他），抽屉内新增 / 按时间线展示 / 逐条删除
- **重点标记**：操作列「设重点 / 取消重点」+ 标题橙色星标（`biz_task.is_key`）；首页展示所有未完成重点及其子树，类型选「其他」可自定义输入
- **小屏适配**：≤1440 自动收起「完成时间」列（matchMedia 断点驱动摘列，数据不丢），1280 级别屏幕无横向滚动，宽屏列自动回归
- **接口**：`GET /api/tasks/page`（一次拉全量，前端组树与筛选，`taskScope` 可选、缺省 COMPANY）、`GET /api/tasks/scroll`（游标分页，同样按 user+scope 过滤）、`POST /api/tasks`、`PUT /api/tasks`、`DELETE /api/tasks/{id}`（删除响应携带同事务派生的祖先确认 `TaskCompletionVO`）、`PUT /api/tasks/{id}/completion`（**统一完成/取消**，级联受影响任务随 VO 返回）、`PUT /api/tasks/{id}/scope`（整树迁移范围）；`GET /api/tasks/logs?taskId=`、`POST /api/tasks/logs`、`DELETE /api/tasks/logs/{id}`

### 首页（`/` → `Home.vue`）

- **范围开关**：顶部「公司任务 / 个人任务」切换（默认公司任务），KPI、任务走势、状态分布、今日聚焦、AI 洞察全部限定当前范围，洞察来源标注「基于公司/个人任务的分析」；切换即清空旧洞察并按新范围重新拉取
- 问候横幅（小时问候 + ICU 中文农历）、KPI 四卡（全部 / 进行中 / 已完成 / 待处理，真数据派生）
- 任务走势（ECharts 折线，近 7/30/90 天按创建 / 完成时间按日聚合）、任务状态分布（环形）
- 重点任务卡按优先级降序、ID 升序展示全部未完成重点入口。可折叠子树包含非重点和已完成后代，嵌套重点不重复展示。计数只统计重点任务。勾选走**统一完成接口**（完成父任务且影响多个未完成子任务时先弹确认），成功后回读刷新、重点标记保留；全部完成有独立空态。前端回归测试：`cd web && npm run test:focus`、`cd web && npm run test:completion`。
- AI 工作洞察卡（见下）；AI 报告中心入口（跳 `/reports?type=` 预选）

### AI 工作洞察（`insight`，`GET /api/insights/work?taskScope=`）

- **范围感知**：统计、分类、样例、缓存键（`userId|scope`）、响应快照全部带范围——公司/个人结果互不污染；`buildPrompt` 开头注入「统计范围：公司任务/个人任务」，解析与规则兜底同样限定范围。缺省 `COMPANY`
- 按当前用户真实任务统计生成洞察：后端组装总数、已完成、未完成等数值事实，DeepSeek 提供不含数字的定性解释与建议。分类累计数包含已完成任务，另列分类未完成数；「新增需求」分类与按创建时间计算的周期新增无关。
- **降级在服务端**：模型输出数量、中文数词、错误格式，或 AI key 缺失 / 超时 / 无任务时，返回基于同一统计快照的规则文案（source=RULES）；输出数量或格式不可信时直接降级，网络瞬时失败重试一次。响应携带 `stats`，首页仅在快照与当前任务卡片一致时展示，其他情况用当前任务生成本地规则文案。
- Caffeine 按用户缓存 AI 结果 30 分钟，命中前核对当前统计、分类、样例和协议版本；变化或主动刷新即失效，失败后旧缓存不会恢复。RULES 不缓存；配置复用 `ai.*`（与 AI 报告共用）。

### AI 报告（`report`，`/reports` → `ReportGenerator.vue`）

- `POST /api/reports/generate` 一次性生成；`POST /api/reports/stream-generate` **SSE 流式推送**（前端逐字渲染）
- **范围**：请求体 `taskScope` 默认 `COMPANY`（个人报告需显式选择，页面有「任务范围」单选）；统计聚合、祖先骨架、明细日志、任务树游走全部限定 user+scope，报告不会混入个人任务；生成记录保存 `biz_report.task_scope`，历史报告统一归 `COMPANY`
- **生成记录**：报告全部落库 `biz_report`（按 userId 隔离），页面下方列出历史记录（`GET /api/reports/page` 摘要分页、`GET /api/reports/{id}` 全文、`DELETE /api/reports/{id}` 删除，列表含「范围」列）；查看抽屉以 markdown-it + DOMPurify 渲染 Markdown，支持复制 / 导出

### 公共能力（`common`）

- 统一响应 `Result{code,message,data}`，HTTP 语义业务码（见下文「统一响应」）
- `GlobalExceptionHandler`：`BizException` 按携带码透传、参数校验 → 400、未知路径 → 404、其余兜底 500，堆栈只进日志
- `@Idempotent` 防重复提交注解 + 切面（Caffeine 本地实现，防重窗口可配）；注解已就绪，业务接口暂未挂载

## 目录结构

```
WorkTrace/
├─ docker-compose.yml           # 三容器编排：mysql（初始化 00–12 脚本）、backend、frontend
├─ docker/mysql-init/           # 容器专用初始化：00 时区表、09 账号主机适配
├─ server/
│  ├─ db/                       # DDL 分片 01–14（11=业务表，12=裁剪未用表，13=is_key 幂等迁移，14=task_scope 幂等迁移）+ 执行/验收说明
│  ├─ src/main/java/com/worktrace/
│  │  ├─ auth/                  # 登录会话（AuthController、LoginInterceptor、SysUser 实体/映射）
│  │  ├─ common/
│  │  │  ├─ api/                # Result（HTTP 语义业务码）
│  │  │  ├─ config/             # MyBatis-Plus、WebMvc 配置
│  │  │  ├─ exception/          # BizException
│  │  │  ├─ idempotent/         # @Idempotent 注解 + 切面
│  │  │  └─ web/                # GlobalExceptionHandler
│  │  ├─ insight/               # AI 工作洞察（DeepSeek + 规则兜底）
│  │  ├─ report/                # AI 报告生成（含 SSE 流式）
│  │  ├─ task/                  # 任务 + 跟进记录（entity/mapper/dto/service/web）
│  │  └─ WorkTraceApplication.java
│  ├─ src/main/resources/       # application.yml、dev/prod、logback、banner
│  └─ pom.xml
├─ web/
│  ├─ src/api/request.ts        # Axios 封装：统一拆包、401 清登录态跳登录
│  ├─ src/components/NavBar.vue # 顶部导航（登录态、页面切换、退出）
│  ├─ src/router/               # / /login /tasks /reports + 登录守卫 + 标题同步
│  ├─ src/stores/user.ts        # 登录态（localStorage 持久化）
│  ├─ src/views/                # Home / Login / TaskList / ReportGenerator / Dashboard(未挂路由)
│  ├─ src/assets/home/          # 首页设计稿裁切素材（KPI / 报告图标）
│  ├─ vite.config.ts            # '@' 别名、/api 开发代理
│  └─ package.json
├─ deploy/                      # 本地一键发布（GitHub 无流水线，见 deploy/README.md）
├─ .gitignore
└─ README.md
```

## 快速开始

最新发布范围、验证记录与回退说明见 [发布交接文档](deploy/HANDOFF.md)。

### 0. 前置条件

- JDK 17
- Maven 3.9+
- Node.js 20+、npm 10+
- Docker + Docker Compose（推荐，用于统一管理数据库）；或本机 MySQL 8.0.20+

### 1. 启动数据库（Docker）

仓库根目录的 `docker-compose.yml` 管理 `mysql` / `backend` / `frontend` 三个服务。本地开发通常只起数据库：

```bash
docker compose up -d mysql     # 只启动 MySQL（后端/前端在本机跑）
docker compose ps              # 查看状态，等 mysql 变为 healthy
docker compose logs -f mysql
```

`docker compose up -d` 则三容器全起（MySQL 初始化 + 后端 + 前端，适合快速体验整套系统）。

容器使用 `mysql:8.4` 镜像，参数与 `server/db/01_user_session.sql` 头部建议一致（utf8mb4 / `utf8mb4_0900_ai_ci` / `default-time-zone=+08:00`），数据保存在命名卷 `worktrace-mysql-data` 中。

常用操作：

```bash
docker compose down            # 停止，数据保留
docker compose down -v         # 停止并清空数据卷（下次 up 会重新执行 DDL）
docker compose restart mysql
```

初始化脚本由两部分组成，按文件名字典序执行：

| 顺序 | 来源 | 作用 |
|---|---|---|
| `00_load_tz.sh` | `docker/mysql-init/` | 加载 MySQL 时区表（JDBC 使用 `Asia/Shanghai` 必需） |
| `01`–`12` | `server/db/` | DDL 分片：`01–08` 设计稿建表（含 `01a` Spring Session 两张表——**唯一 DDL 来源**）、`10` 演示账号、`11` 业务表（`biz_task` 含 `is_key`/`finish_time`/`progress`/`task_scope`、`biz_task_log`、`biz_report` 含 `task_scope`）、`12` 裁剪未实现表。`13`（幂等补 `is_key`）、`14`（幂等补 `task_scope`）面向存量库，**不在容器初始化序列** |
| `09_docker_app_user.sql` | `docker/mysql-init/` | 把 `wt_app` 账号主机改为 `%`，适配宿主机经端口映射连接 |

> 本环境若无法访问 Docker Hub，可先从镜像站拉取再打标签：
> `docker pull docker.m.daocloud.io/library/mysql:8.4 && docker tag docker.m.daocloud.io/library/mysql:8.4 mysql:8.4`

**用本机 MySQL 替代 Docker（可选）**：在 `server/db` 目录按 01→14 顺序执行全部分片即可，此时 `wt_app` 按设计使用 `'wt_app'@'127.0.0.1'`，无需 `09` 适配脚本；并自行加载时区表：

```bash
mysql_tzinfo_to_sql /usr/share/zoneinfo | mysql -u root -p mysql
```

本地开发账号初始化见 08 和 10 号 SQL。生产应使用独立凭据，禁用演示账号。

**存量库升级**（已建过表的开发机/服务器）：`CREATE TABLE IF NOT EXISTS` 对已存在的表不生效，需执行 `server/db/11_biz_tables.sql` 头部注释里的 `ALTER`（补 `parent_id`/`category`/`finish_time`/`progress` 等历史列）并单独 `CREATE TABLE biz_task_log`；`is_key` 列直接跑幂等脚本 `server/db/13_task_is_key.sql`，`task_scope` 列直接跑 `server/db/14_task_scope.sql`（均重复执行安全，**14 含 ALTER、需 root/DBA 账号**，`wt_app` 无 DDL 权限）。生产迁移的备份、执行顺序、核对与回退见 **[deploy/MIGRATION-task-scope.md](deploy/MIGRATION-task-scope.md)**。

验证：

```bash
docker exec -it worktrace-mysql mysql -u root -p   # 容器内登录
```

```sql
SELECT CONVERT_TZ('2026-11-03 00:00:00', 'UTC', 'Asia/Shanghai');
-- 预期：2026-11-03 08:00:00
```

更多说明（版本检查、字符集、权限、UPSERT 自检、设计差异）见 `server/db/README.md`。

### 2. 启动后端

应用默认连接 `127.0.0.1:3306`（即上面的 Docker MySQL），开发环境使用 `dev` profile，数据库密码有本地默认值；也可显式注入：

```bash
cd server
export DB_USERNAME=wt_app
# 先在当前终端安全注入 DB_PASSWORD
mvn spring-boot:run
```

或打包后运行（JVM 时区必须固定；Windows PowerShell 下参数需要加引号）：

```bash
mvn clean package
java -Duser.timezone=Asia/Shanghai -jar target/worktrace-server-0.1.0-SNAPSHOT.jar
# PowerShell:
java '-Duser.timezone=Asia/Shanghai' -jar target\worktrace-server-0.1.0-SNAPSHOT.jar
```

服务默认监听 `127.0.0.1:8080`。验证：

```bash
curl -i http://127.0.0.1:8080/actuator/health
curl -i http://127.0.0.1:8080/api/no-such-path
```

### 3. 启动前端

```bash
cd web
npm install
npm run dev
```

打开 `http://localhost:5173/`，登录后进入首页。开发服务器把 `/api` 代理到 `http://localhost:8080`。

```bash
npm run type-check
npm run build
npm run preview
```

## 部署

线上部署采用**本地一键发布**的模式（GitHub 仓库只存代码、无任何流水线）：

- 上线 → 本机执行 `./deploy/publish.sh`（构建后端+前端 → 备份 → scp 直传 → md5 校验 → 发前端 → 重启 + 健康检查，失败自动回滚）
- 自检 → `./deploy/publish.sh --build-only`（只编译打包）

完整说明（配置、服务器拓扑、排障速查、历史沿革）见 **[deploy/README.md](deploy/README.md)**。

## 统一响应

统一结构 `{ code, message, data }`，**code 使用 HTTP 语义**，前后端共用一套认知：

| code | 含义 |
|---|---|
| 200 | 成功 |
| 400 | 参数错误（校验失败时 `message` 拼接字段级错误） |
| 401 | 未登录 / 会话过期 |
| 403 | 无权限 |
| 404 | 资源 / 接口不存在 |
| 500 | 系统异常（堆栈只进日志，对外仅「系统繁忙」） |

成功：

```json
{
  "code": 200,
  "message": "ok",
  "data": {}
}
```

无论业务成败，**HTTP 状态码恒为 200**（拦截器直接返回 401 的场景除外），前端只看 `body.code`：`web/src/api/request.ts` 统一拆包，`code=200` 返回 `data`，`401` 自动清登录态并跳登录，其余以 `ApiError` 抛出、页面统一提示。异常映射集中在 `GlobalExceptionHandler`（`BizException` 码与消息原样透传 → 400 / 404 / 403 / 500）。

已实现的探针行为：

| 请求 | 结果 |
|---|---|
| `GET /actuator/health` | `200`，`{"status":"UP"}` |
| `GET /actuator/info` | `200`，应用信息 |
| 未知路径 | `200`，`code=404`，`"接口不存在: …"` 统一响应体 |

## 关键配置

| 配置 | 默认值 | 说明 |
|---|---|---|
| `DB_USERNAME` | `wt_app` | 数据库账号（Docker 下主机为 `%`，见 `docker/mysql-init/09_docker_app_user.sql`） |
| `DB_PASSWORD` | 按环境注入 | 生产使用独立数据库凭据 |
| `MYSQL_ROOT_PASSWORD` | 本地 Compose 配置 | 仅用于数据库管理 |
| 数据库地址 | `127.0.0.1:3306` | Docker 端口映射，仅发布到本机回环 |
| `server.address` | `127.0.0.1` | 单机部署，由反向代理暴露 |
| `server.port` | `8080`（dev 默认） | 服务器经 `worktrace.env` 覆盖为 `SERVER_PORT=8083` + `SERVER_ADDRESS=0.0.0.0`（Monevo 内网直连用），公网入口仍是 nginx :8081 |
| `spring.profiles.default` | `dev` | |
| `spring.session.jdbc.initialize-schema` | `never` | 会话表 DDL 唯一来源 = `server/db/01a_spring_session.sql`（应用启动不执行建表 DDL；全新环境走 Docker 初始化或手动分片，见 `server/db/README.md`） |
| 会话 Cookie / 有效期 | `SESSION`，7 天 | 由 `SessionCookieConfig` 显式固定：HttpOnly、SameSite=Lax、Secure=false（纯 HTTP 部署）、Path=/、无 Domain |
| `VITE_API_BASE` | `/api` | 前端请求前缀 |
| `AI_API_KEY`（`ai.api-key`） | 空 | DeepSeek / OpenAI key，AI 报告与 AI 洞察共用；不配则报告报错、洞察降级为规则文案 |
| `ai.base-url` | `https://api.deepseek.com/v1` | OpenAI 兼容 Chat Completions 地址 |
| `ai.model` | `deepseek-chat` | OpenAI 可换 `gpt-4o-mini` |

时区三处对齐：MySQL `default-time-zone='+08:00'`、JDBC `connectionTimeZone=Asia/Shanghai&forceConnectionTimeZoneToSession=true`、JVM `-Duser.timezone=Asia/Shanghai`。

## 主题

当前为 **蓝绿白品牌色（Element Plus 浅色主题）**：品牌蓝 `#3988E8`、主操作青绿 `#13B8A6`、页面底 `#F2F4F7`、卡片白、边框 `#E5EAF0`：

- 首页与任务管理共用色板（页面级 CSS 变量覆盖 `--el-color-primary` 系列，`color-mix` 派生浅/深变体）
- 状态/优先级/类型为**白底芯片标签**（同色细描边 + 圆点 + 加深文字；状态/优先级药丸形、类型圆角芯片），在父/子/孙分层底色上层次清晰；进度条青绿、满格绿
- 历史的深青 `tokens.css` 主题已随页面重构移除

## 早期验证记录（用例数仅对应当时版本）

- **数据库（Docker）**：`docker compose up -d mysql` 按 `00–12` 脚本完成初始化，容器 `worktrace-mysql`（MySQL 8.4.13）`healthy`；6 张表（`sys_user`、`biz_task`、`biz_task_log`、`biz_report`、`SPRING_SESSION` ×2）引擎/排序规则一致、时区表可用（`CONVERT_TZ` 返回 `+08:00`）、`wt_app`@`%` 权限正确。
- **本轮回归**：`InsightServiceTest` 19 项 + `TaskServiceTest` 20 项单元测试通过；`TaskScopeTransactionTest` 3 项在独立临时 MySQL 容器中通过，覆盖整树迁移、子任务拒绝、真实 UPDATE 后异常回滚。运行方法见 [后端测试说明](server/src/test/README.md)。前端重点任务 11 项、范围切换 10 项测试及构建通过，范围测试直接覆盖组件的创建晚返回与切换行为。
- **任务双范围（本地实测）**：`14_task_scope.sql` 幂等执行两遍（重复列跳过、后建 PERSONAL 行不被改回 COMPANY、行数不变）；端到端——建 COMPANY 父子、子任务继承、跨范围挂接 400、`PUT /scope` 整树迁移 `migrated=2` 后两范围列表正确、重复迁移幂等 `migrated=0`、普通 update 改范围 400、`scroll`/`page` 非法范围 400、跨用户迁移 404。
- **前端**：`npm run type-check`、`npm run build` 均通过（build 14s 级，仅体积提示无报错）。
- **任务模块端到端（本地浏览器实测）**：登录守卫、树形层级、行内编辑按 diff 回写、进度滑块拖动 / 满格联动完成、完成时间打戳与清空、父任务状态手动修改不被子任务派生覆盖、子任务全完成父任务自动完成、跟进记录时间线增删，均验证通过；树形三层缩进与自制展开箭头（含深层）、1280 小屏自动收列无横向滚动，线上实测通过。
- **统一完成逻辑 B2（2026-12-14 已发布 ee9cc99）**：后端全套 **189 项**通过（原 153 项保留 + 真实 MySQL 事务/并发/回滚/隔离 `TaskCompletionTest` 36 项）；前端全套 **132 项**通过（原 105 项保留 + `npm run test:completion` 27 项），`type-check` 与 `build` 通过。上一轮真实浏览器 E2E 五场景（A 首页完成末子任务→父级联、B 首页完成父任务先确认后级联、C 取消完成→回退进行中+清完成时间+首页统计、D 已完成父新增子任务回退→删子重新完成盖新时间、E 个人范围完成 + 第二账号列表为空/跨用户与不存在任务 404 且库不变）全部经数据库核对通过；50 层大树完成实测 `B2_METRICS completion50 sql=9 elapsedMs=58 affectedRows=50`（断言 ≤15 次 SQL、<3s）。运行方法见 [后端测试说明](server/src/test/README.md)。
- **首页 / AI 洞察 / 重点标记端到端（线上实测）**：KPI 与图表真数据、ICU 农历问候、AI 洞察生成与缓存命中（空 key 降级 RULES 实测）、设重点 → 首页重点任务卡可见 → 取消即消失（按计划日期取 3 条、空日期排后），均验证通过。

## 已知差异与后续事项

1. `Dashboard.vue`（工作统计大屏，ECharts）已实现但尚未挂路由，导航暂无入口。
2. `@Idempotent` 注解与切面已就绪，业务接口暂未挂载（当前提交场景手工防重足够，需要时在 Controller 方法上加注解即可）。
3. ~~「退出登录」只清前端登录态~~ → 已有服务端登出：`POST /api/auth/logout` 使会话失效并清 Cookie；登录/注册成功会轮换 Session ID（会话固定防护）；会话 7 天过期。
4. 数据库从设计稿 19 张裁剪至 6 张（`12_drop_unused.sql`，线上已于 2026-11-05 同步删除）；被裁表的 DDL 仍保留在 `02–08` 分片中，未来实现某功能时把该表从 `12` 的 `DROP` 列表移除即可。
5. `biz_task_log` 与 `biz_task` 的 `parent_id` / `category` / `finish_time` / `progress` / `is_key` / `task_scope` 为后加能力：全新库由 `11_biz_tables.sql` 直接建全，**存量库需执行该文件头部注释中的 `ALTER`**；`is_key`、`task_scope` 另有幂等脚本 `13_task_is_key.sql`、`14_task_scope.sql` 可直接跑（14 需 root/DBA，生产步骤见 `deploy/MIGRATION-task-scope.md`）。
6. Element Plus 全量注册，主包 `index` 约 1.2MB（gzip 约 390KB，含 EP 全量组件与样式），构建有「>500KB」体积提示但成功；在意体积可改按需引入或 `manualChunks` 分包。
7. 登录兼容历史演示数据，生产账户应使用 BCrypt，避免保留明文密码。

## B05 与 B06 · 工作助手（2026-12-29 本地验收）

任务列表每行可点「AI 拆解」。核对父任务，输入“周五前发布新版”，生成预览后编辑并勾选，五分钟内确认。预览使用当前用户与会话，重启服务后失效。提交在同一事务中完成，继承父任务范围。若结果不明确，先刷新核对，不要直接重新生成提交。

新报告生成后可直接追问和改写。历史报告从「查看」进入「追问与局部改写」。追问发送已保存报告（前 12000 字）、同一用户和范围内的周期任务（最近更新 80 条标题）和跟进（最近 40 条，每条 240 字），材料截断会提示。引用基于当前可查的周期记录，不是历史快照。点击引用可查看跟进。改写只发送选区（最多 4000 字）和要求，预览后仅替换选区，仍需手动保存。若其他页面已修改原报告，请保留草稿并重新核对。

沿用后端 AI_API_KEY、AI_MODEL、AI_BASE_URL。前端本地代理可通过 WORKTRACE_PROXY_TARGET 指定。web/scripts/assistant-check.cjs 仅供本机 18652 端口连接临时工作库时使用，需 Chrome、playwright-core 和 WT_LIVE_DISPOSABLE=1。脚本创建虚构账号和任务，调用真实模型进行拆解、生成周报、追问和选区改写。
