# WorkTrace 发布交接

更新日期：2026-12-02（Asia/Shanghai）。本文件最新一节记录**任务树并发一致性**的交付；上一轮**任务双范围（公司任务/个人任务）**记录紧随其后；首页改进与更早记录见文末沿革，历史八项优化的提示词和当时验证边界见根目录 `优化提示词与核实清单.txt`，历史结果不代表当前环境已重新验收。

## 接手速览

本次整理以当前仓库代码及最近一次实际发布记录为基线，不代表重新进行了一轮线上验收。时间均为 Asia/Shanghai。

| 项目 | 交接结论 |
|---|---|
| 分支与远端 | `master` / `github`；GitHub 仅托管代码，push 不会自动部署 |
| 已发布应用源码 | `995501e9b7862a5be5b6f1d0109d828cb181ce89`（任务树并发修复） |
| 本次整理前的发布交接提交 | `f66d4b9`，与应用源码提交分开；文档提交不代表另一次应用发布 |
| 最近发布验证 | 2026-12-02 14:28：服务 UP、jar 与首页校验值一致，未登录接口 401 |
| 访问入口 | <http://140.143.166.155:8081/tasks>，按现有 HTTP 部署 |
| 后端测试 | 58 项通过、无跳过：45 项单元测试 + 13 项真实 MySQL 事务/并发测试 |
| 线上验证边界 | 当时浏览器未登录，登录后的业务页面及生产并发写入未复验 |
| 本轮数据库变更 | 无；`14_task_scope.sql` 已在 2026-11-26 执行，范围迁移详见历史记录 |
| 回退备份 | `/home/ubuntu/worktrace/backups/tree-lock-release-20261202142650/`，包含同版 `app.jar`、`web.tar.gz` |
| 建议下一项 | 修复任务快速编辑时旧保存请求覆盖新修改，见下方待办 A1 |

接手时先核对 `git status`。`web/assets/`、`web/sso-bridge.html` 是原有未跟踪文件，本轮未提交；`.tmp/` 中的运行副本和验证脚本属于本机临时产物，不作为仓库交付依赖。

## 本次改动（任务树并发一致性）

状态：2026-12-02 14:28（Asia/Shanghai）已完成提交、推送和部署。源码提交 `995501e9b7862a5be5b6f1d0109d828cb181ce89`，本次无数据库结构迁移；线上健康及产物校验通过，详细记录见下方。

- **问题**：新增子任务（先读父范围再 INSERT）、整树范围迁移（先 BFS 再 UPDATE）、级联删除（先 BFS 再 DELETE）三条改变任务树结构的写路径此前没有统一跨请求互斥，已确认的风险是父子范围不一致与父被删后残留孤儿任务。用户归属仍按 `user_id` 校验；跨用户关联是验收需要保持为零的不变量，不是本轮已复现的跨用户泄漏。仅加事务不能代替操作间互斥。
- **机制（新增统一组件 `TaskTreeLocks`）**：三条结构写路径都在同一个 Spring 事务内先对「起点所在任务树的**顶层任务行**」加 `SELECT ... FOR UPDATE` 行锁（锚点），之后整棵树的读写都在锁内完成：
  - **锚点唯一**：同树的新增/迁移/删除在顶层行上完全串行。
  - **事务隔离 READ_COMMITTED（两处验收缺口的修复点）**：新增、迁移、删除的事务显式声明 RC，避免已复现的 RR 范围扫描间隙锁阻塞无关树 INSERT。关键复核及后代收集仍保留 `SELECT ... FOR UPDATE` 当前读，不能把修复简化为删除行锁或改成可能过期的普通读。已验证的结论是：后代收集完成、尚未 UPDATE 时，同用户及不同用户其他树的新增可正常完成；不据此承诺所有 SQL 形态都绝不产生锁等待。
  - **锁定顺序与冲突处理**：先锁顶层行，再按实现中的 ID 排序查询路径与后代，减少锁顺序倒置。同树结构变更在共同锚点互斥；若数据库仍报告死锁，按 1213 返回明确冲突提示，不能将此策略描述为全系统绝无死锁。
  - **锁内复核**：锚点前的普通读只作定位提示；拿到锚点后复核——起点已删 → 按各操作语义返回 400/404/false（并发下的正确结果，不重试硬闯）；起点还在 → 父链必然齐全（parent_id 不可变、删除必整棵子树），此刻读到的父范围即最终值，据此写入绝不会与迁移/删除交错。
  - **明确失败不静默（含 INSERT）**：会话级 `innodb_lock_wait_timeout=5s`（默认 50s 会挂死前端）；行锁等待超时（1205）与死锁（1213）统一翻译为 `429「任务正在被其他操作修改，请稍后重试」`，经 `GlobalExceptionHandler` 原样透传 body.code。翻译由 `TaskTreeLocks.guard` 统一负责，并包住**所有可能等待的语句**：锚点/路径锁定读、后代收集、整树 UPDATE/DELETE，以及**新增路径的 INSERT**——此前 INSERT 未包，撞锁会以 `CannotAcquireLockException` 冒到全局兜底变成通用 500；非锁冲突异常（唯一键冲突等）不满足识别条件，原样抛出、语义不变。
- **改动文件**：新增 `server/src/main/java/com/worktrace/task/service/TaskTreeLocks.java`（锚点锁定、会话准备 `prepareSession`、锁内子树收集、`guard` 异常翻译）与测试 `TaskTreeConcurrencyTest.java`、`TaskTreeLocksGuardTest.java`；`TaskService.java`（三条路径 `@Transactional(isolation = READ_COMMITTED)`，`create`/`delete` 补事务并接入锁机制，`create` 补 `prepareSession` 与 INSERT guard，BFS 下沉为 `collectSubtree`）；`BizTaskMapper.java`（新增会话语句 `setLockWaitTimeout`）。对外错误码、提示文案、幂等返回 0、跨用户 404、子任务单独迁移 400、跨范围挂接 400 等行为契约全部保持不变；不改结构与范围的普通 `update` 不抢锁。
- **剩余限制**：手工改出的跨用户 parent_id / parent_id 环属脏数据，当前机制不承担历史脏数据修复。同树结构操作串行，耗时随树大小与数据库负载变化，未做生产量级性能基准。RC 显式设置在这三条事务上；5s 等待上限通过 `SET SESSION` 设置，连接池复用后的影响尚未专项验证，不能宣称其他请求完全不受影响。未做多实例部署压测。

## 上一轮改动（任务双范围 task_scope）

- **数据结构**：`biz_task.task_scope`、`biz_report.task_scope` 新增列（`VARCHAR(16) NOT NULL DEFAULT 'COMPANY'`，取值 COMPANY/PERSONAL，独立字段不复用 `category`）。迁移脚本 `server/db/14_task_scope.sql` 幂等（缺列才加、绝不全表回写，后建 PERSONAL 不会被改回），生产操作手册 `deploy/MIGRATION-task-scope.md`。
- **任务管理页**：顶部「公司任务/个人任务」切换（默认公司任务），切换后树/统计/搜索/筛选/分页/批量/空态全部限定当前范围；未保存行内编辑先冲刷、分页勾选编辑态重置、`createLatestGuard` 丢弃晚返回的旧范围响应。行操作新增「调范围」走 `PUT /api/tasks/{id}/scope` 整棵子树迁移并提示受影响条数（子任务不能单独迁移，`@Transactional` 失败整体回滚）。
- **后端**：`TaskScope` 常量/normalize（非法值 400、缺省 COMPANY）；create 校验父任务归属+范围（跨范围挂接 400、子任务强制继承）；update 未传范围保留原值、传不同值 400 提示走迁移接口；`page`/`scroll` 按 user+scope 过滤（游标排序与 size+1 hasMore 不变）；迁移接口整树 UPDATE 限 userId，并在幂等判断前拒绝直接传入子任务 ID（400）。所有接口范围参数从不绕过 user 归属校验。
- **首页与 AI**：首页同款范围开关（默认公司任务），KPI/走势/今日聚焦/洞察同范围并标注来源；洞察统计/分类/样例/缓存键（`userId|scope`）/响应快照全带范围，prompt 注入「统计范围：」。AI 报告 `taskScope` 默认 COMPANY（个人需显式选择），统计聚合/祖先骨架/明细日志/任务树游走限定 user+scope，`biz_report` 保存范围、历史报告归 COMPANY。
- **异步创建与切换修复**：创建请求捕获当前范围与切换版本；切换后旧创建回调不再插入列表或恢复旧编辑态，离开再返回同一范围时从服务端回读补齐。切换即清空旧任务和单行/批量选择；保存草稿期间再次选择范围，以最后一次选择为准。
- **前端类型与测试**：`TaskScope` 类型与 `scopeLabel`、`InsightStats.scope`、`ReportItem.taskScope`；`latestRequest.ts` 竞态守卫 + `npm run test:scope`（10 项 node:test，包含直接运行组件实际异步函数的回归测试）。

## 验证记录（按证据等级分层）

### 本轮复核（2026-12-02，任务树并发一致性）

- **后端测试 58/58**：`TaskServiceTest` 20 + `InsightServiceTest` 19（单元，mock，无库）+ `TaskScopeTransactionTest` 3 + `TaskTreeConcurrencyTest` 10（真实 MySQL）+ `TaskTreeLocksGuardTest` 6（guard 翻译单元测试），`BUILD SUCCESS`、mvn 退出码 0。运行方式见 `server/src/test/README.md`。
- **并发验收场景**（隔离随机库 `worktrace_tree_test_<UUID>`，Spring 事务代理 + `DriverManagerDataSource` 每操作独立连接 + CountDownLatch 在 Mapper 调用点确定性钉住交错）：①新增子任务×整树迁移 ②不同层级新增×迁移 ③同树两次迁移 ④新增子任务×删父 ⑤不同用户/不同树隔离（收集前窗口）⑥同用户无关树在「后代收集完成、未 UPDATE」窗口新增 ⑦不同用户在同窗口顶层新增 ⑧INSERT 阶段人为制造锁等待 → 429 且无残留 ⑨锁等待超时必须显式 429 ⑩删除中途失败整树回滚。每场景断言无孤儿任务、无跨用户父子、无父子范围不一致；等待原因由 `performance_schema.data_lock_waits` 条件轮询确认，不使用固定 sleep。
- **独立复验**：除上述 58 项外，再次运行此前失败窗口：树 A 完成后代收集并暂停在 UPDATE 前，同用户另一棵已有树、不同用户另一棵已有树下新增子任务均在 A 提交前成功。此补充检查未计入 58 项，也未作为单独仓库测试用例固化。
- **实现阶段记录的阴性对照（本次交接整理未重跑）**：去掉三处 `FOR UPDATE` → 4 个互斥场景失败；去掉 RC 隔离 → ⑥⑦失败；去掉 INSERT guard → ⑧失败。恢复后记录为全绿；独立复核实际执行的是上方完整正向测试及补充场景。
- **边界**：复核仅连接本机独立临时容器的非 3306 映射端口，随机测试库与容器结束后均已清理；未连接 `work_system`/生产库，未读取其他项目凭据，未调用真实 AI。复跑步骤见 [后端测试说明](../server/src/test/README.md)。

### 本次生产发布验证（2026-12-02）

- `deploy/publish.sh` 六步全部完成：后端与前端构建通过（含 TypeScript 检查），jar 上传 MD5 一致，前端发布完成，服务重启健康检查通过。本次仅更新应用，无 SQL 迁移或数据库数据写入验收。
- `worktrace.service=active`，启动时间 `2026-12-02 14:27:50 CST`，健康接口 `{"status":"UP"}`；线上 jar SHA256 与本地一致，前端 `index.html` SHA256 与本地一致。
- 外网入口正常返回站点 HTML，未登录访问任务接口返回 HTTP 401；浏览器访问 `/tasks` 正确跳转 `/login?redirect=/tasks`。当前验证浏览器无有效登录态，未复验登录后的业务页面，也未在生产执行新增、删除、迁移等并发写入验证；并发行为的证据来自上方隔离 MySQL 测试。

### 此前本地复核（2026-11-26，任务双范围）

- **后端测试 42/42**：`InsightServiceTest` 19 项 + `TaskServiceTest` 20 项单元测试全部通过；另有 `TaskScopeTransactionTest` 3 项真实 MySQL 集成测试通过。包括直接传子任务 ID 拒绝、同范围子任务也不能绕过顶层校验。
- **真实事务回滚**：在新建临时 MySQL 容器的随机独立测试库中，通过 Spring 事务代理 + 真实 MyBatis Mapper 执行 UPDATE 后抛异常，确认父/子/孙范围全部恢复；成功迁移保持其他用户及任务字段不变。未连接现有业务库或生产库，运行方法见 `server/src/test/README.md`。
- **前端 21/21**：`npm run test:scope` 10/10、`npm run test:focus` 11/11；`npm run build`（含 `vue-tsc`）成功。Vite 大包提示仍存在。
- **回归有效性**：修复前新增的两个后端子任务测试及五个前端异步场景均失败，修复后通过。
- **文档**：迁移手册已统一为先迁移数据库、核对，再发布新应用。

### 此前本地验证记录（本轮未重复执行）

- **迁移幂等（本地 MySQL 实测）**：root 执行 `14` 两遍——首次加列后存量全 COMPANY、行数不变；插入 PERSONAL 行重跑，两列均「already exists, skip」、PERSONAL 保留、计数不变。`wt_app` 执行报 `ERROR 1142`（无 ALTER），已写入手册。
- **端到端（本地 jar + 真库冒烟）**：scroll COMPANY/PERSONAL 200；page 非法范围 400；migrate 不存在/跨用户 404、非法目标 400；建 COMPANY 父子（子继承）、跨范围挂接 400、`migrated=2` 后两范围列表正确、重复迁移 `migrated=0`、普通 update 改范围 400、洞察响应回显 scope。测试数据已清理，基线恢复（1 用户/4 任务/2 报告/2 日志）。

### 模拟验证

- >500 行范围分页由 `scrollPagesBeyond500WithHasMore`（501 行 mock → LIMIT 501、hasMore、游标推进）+ LIMIT 501 冒烟覆盖，**未在真实 5 万行数据集上跑生产量级分页**。
- 快速切换竞态由 `test:scope` 10 项测试覆盖（旧加载丢弃、创建晚返回、切换后返回同范围、保存期间切换与取消），**未做浏览器级并发切换压测**。
- 前端交互（范围切换 UI、调范围弹窗、报告范围单选）以类型检查+构建+接口冒烟保证，**未做完整浏览器 E2E 遍历**。

### 生产发布验证（2026-11-26 14:56）

- **数据库迁移完成**：先停 WorkTrace、备份，再执行已校验的 `14_task_scope.sql`。124 条存量任务全部归入 COMPANY；报告 0 条、跟进 6 条。三张业务表除新增范围列外，原字段数据 SHA256 和各用户任务数迁移前后完全一致。
- **正式发布完成**：提交 `0169139d632206aad96b67c997037ea37e4df33b` 已推送 `github/master`，通过 `deploy/publish.sh` 完成构建、校验、前端发布与服务重启。健康响应 UP，未登录任务接口返回 401。
- **真实已登录页面与接口**：公司范围接口返回 124 条且全为 COMPANY，个人范围返回 0 条；任务页公司统计 124/5/99/20（全部/进行中/已完成/待处理），切换个人后全部为 0 并显示空态。首页个人范围统计为 0，洞察标注个人任务规则建议；报告页默认 COMPANY，可显式选择 PERSONAL。
- 线上只读验收未新增、编辑、删除或移动业务任务，未点击重新生成洞察及报告生成按钮。真实报告生成与线上写入流程未在此次发布验收中执行；正常打开首页会请求洞察接口。

## 发布方式与环境

- 分支：`master`；远端：`github`（GitHub 仅托管代码，不会因 push 自动部署）。
- 唯一发布入口：本机 Git Bash 执行 `bash deploy/publish.sh`。脚本构建时跳过测试执行，因此必须单独执行上面的回归测试。
- **上线顺序**：先按 `deploy/MIGRATION-task-scope.md` 使用具备权限的账号迁移并核对，**再** `publish.sh` 发布；本次已按此顺序完成。旧代码可容忍新增列，新代码要求范围列已存在。
- 访问入口：<http://140.143.166.155:8081/>，按现有 HTTP 部署。
- 服务：`worktrace.service`；后端 `/home/ubuntu/worktrace/app.jar`，健康接口仅服务器本机 `http://127.0.0.1:8083/actuator/health`。
- 前端：`/var/www/worktrace`。只发布 WorkTrace，不调整同机其他项目或数据库结构。
- 部署凭据保持在本地忽略文件和服务器受限环境文件中，不写入本交接文档。
- 当前数据库实例为共享容器 `monevo-mysql`，WorkTrace 只使用独立库 `work_system`，经宿主机客户端连接 `127.0.0.1:3306`。本次使用自身 `worktrace.env` 配置账号（已核对具备库级 ALL PRIVILEGES）；旧 `worktrace-mysql` 容器和旧 root 密码文件说明已失效。未改动或重启共享数据库与其他应用。

## 发布记录

### 本次：任务树并发一致性（2026-12-02）

源码提交 `995501e9b7862a5be5b6f1d0109d828cb181ce89` 已推送到 `github/master`，2026-12-02 14:28 发布验证通过。本记录随后以独立文档提交补齐，线上应用产物对应上述源码提交。

- 后端 MD5：`b6a1d401f0a9b670c35b6f72fe1614e7`；SHA256：`50404ef1ca11747ea88bb0768d6018a65fb8e49b8cf7f060b63900b02be8e85d`，本机与服务器一致。
- 前端 `index.html` SHA256：`4f419006d8acdca1c116399e3b29cbdcfb9f35c33f33d00ce528fa215f0f6442`；入口 `/assets/index-Qk_ks0EG.js`。本次无前端源码变更，重新构建后的校验值与上一版本一致。
- 同版发布前备份：`/home/ubuntu/worktrace/backups/tree-lock-release-20261202142650/`，包含 `app.jar`、`web.tar.gz`。备份 jar SHA256：`dd92bac7959ec932498e60be4dce47faccfa2ae670e5607d304b0ccfc146ecdf`；前端压缩包 SHA256：`4ea349985d3824e18fee4f92379605c5d381cbde2e652bd7d5f29492a791e595`。
- 发布脚本额外生成 jar 备份：`/home/ubuntu/worktrace/backups/app.jar.bak-20261202142744`。
- 本次没有修改数据库表结构、共享 MySQL 容器配置、其他应用或业务任务数据。

### 上一轮：任务双范围

2026-11-26 14:55 数据库迁移完成，14:56 应用发布成功（Asia/Shanghai）。源码提交 `0169139d632206aad96b67c997037ea37e4df33b`；本记录随后以独立文档提交更新并推送，线上二进制对应上述源码提交。

- 服务启动时间：`2026-11-26 14:56:11 CST`；`worktrace.service=active`，健康接口 `{"status":"UP"}`。
- 后端 jar MD5 本机与服务器一致：`b062eb7a1eb1b08d36552376d4aabd23`；SHA256：`dd92bac7959ec932498e60be4dce47faccfa2ae670e5607d304b0ccfc146ecdf`。
- 前端 `index.html` SHA256 本机与服务器一致：`4f419006d8acdca1c116399e3b29cbdcfb9f35c33f33d00ce528fa215f0f6442`；入口 JS `/assets/index-Qk_ks0EG.js`。浏览器若保留旧页面，请 `Ctrl+F5` 刷新。
- 同版发布前备份：`/home/ubuntu/worktrace/backups/scope-release-20261126145501/`，包含 `app.jar`、`web.tar.gz`、`work_system.sql.gz`、`before.json`、`after.json`、`release-migration.json`。数据库 gzip 完整性读取通过；压缩包 SHA256 `46ab7ad9351ebe76118768b50a64dda70212ac8b9a64b37d77a2647ef9d75e09`。
- 执行 SQL SHA256：`15bc93f1be24fdb836109a537a55c665c5e576b9a63499a5305c349cb5d90f6b`，与本地已提交脚本一致。脚本额外保留后端备份 `/home/ubuntu/worktrace/backups/app.jar.bak-20261126145542`。
- 本机构建遇到运行进程占用 target jar，已用相同启动参数从 `.tmp/local-runtime/worktrace-server.jar` 恢复本地后端（8080），后续发布构建不会再占用该运行副本。

### 上一轮：首页改进

状态：2026-11-26 10:18（Asia/Shanghai）发布成功。源码提交 `7ac2ce614e8387b1fc86802e39c787793e8ea47b` 已推送到 `github/master`；本记录随后以文档提交补齐，线上产物对应上述源码提交。

- `deploy/publish.sh` 全部六步执行成功；后端构建、上传 MD5 比对、前端发布及重启健康检查通过。
- `worktrace.service` 为 `active`，本次启动时间 `2026-11-26 10:18:11 CST`；健康响应为 `{"status":"UP"}`。
- 本地与服务器 SHA256 一致：后端 jar `5512f7d072d8302f6bdeb937872e44879acf94302f68f0cbcf22d79f7c7f482b`；前端 `index.html` `2e9a437b67830b10288a6a623dd31ade2841c7e3dc614bb36851ddedf02d89df`。
- 线上入口可访问，未携带登录态访问 `/api/tasks/scroll` 返回 HTTP 401。
- 已登录用户真实首页只读检查通过：1174×736 下今日聚焦顶部约 377px，第三条任务底部约 703px；总数 115、进行中 5、完成 92、待处理 18，与页面洞察的未完成 23 一致。390px 下按单列显示，没有横向溢出。
- 浏览器最初保留旧页面，绕过缓存刷新后加载新入口 `/assets/index-iXQbL5qY.js`。如仍显示旧版，使用 `Ctrl+F5` 强制刷新。
- 同版发布前备份目录：`/home/ubuntu/worktrace/backups/release-20261126101653/`，包含 `app.jar` 与 `web.tar.gz`；脚本额外生成后端备份 `/home/ubuntu/worktrace/backups/app.jar.bak-20261126101737`。
- 本次无数据库迁移、无业务数据写入；线上仅检查正常首页与访问保护，未点击任务完成、重新生成洞察或报告按钮。

## 回退说明

发布脚本保留最近三份后端 jar；只有重启后的健康检查失败分支会自动恢复 jar，前端不会自动回退。前端发布阶段失败也不会自动回退。

本次任务树并发修复的回退使用上方 `tree-lock-release-20261202142650` 同版前后端备份；没有数据库迁移，无需恢复数据库。恢复 jar 和前端目录后重启 `worktrace`，核对健康接口及页面。回退将重新引入此前已识别的任务树并发风险。

更早的任务双范围数据库备份见上方「上一轮：任务双范围」记录。若回退到不支持范围字段的更早版本，需评估个人任务在旧版列表/报告中混用的影响；优先保留新增列，不要自动 DROP 列或整库覆盖，不要覆盖其他应用目录。额外备份独立于脚本的三份 jar 保留策略，确认版本稳定后可手动清理。

## 后续事项

以下为 2026-12-02 重新分析后尚未实施的优化项，不包含已发布的任务树并发与级联删除事务修复。后续提示词按项提供、实施后逐项复核。

| 编号 | 优先级 | 待办与现有证据 | 修改方向 |
|---|---|---|---|
| A1 | 高 | 快速编辑保存覆盖：实际 `persistDiff` 函数的模拟已复现，旧请求晚完成会把新优先级覆盖回旧值 | 按任务协调保存顺序、只提交变更字段，并评估版本校验；覆盖请求乱序及失败回读 |
| A2 | 高 | 跟进抽屉串任务显示：模拟已复现，A 任务旧请求覆盖 B 任务记录；`addLog` 回调也未校验当前任务 | 切换即清空旧记录，读取与写入回调均校验任务 ID 和请求版本 |
| A3 | 中 | 清空计划日期：前端传 null，后端普通更新使用 NOT_NULL 策略；代码检查确认不能表达明确清空 | 区分字段未提交与明确清空，回读验证日期为 null，并核对逾期统计 |
| A4 | 中 | 创建已完成任务：服务模拟确认 status=2、progress=100，但 finishTime 为空 | 创建路径补齐完成时间派生，验证首页完成走势及相关统计 |
| A5 | 中 | 深层报告截断：`planTaskTree`、`renderTaskTree` 在 depth>6 时直接返回；当前任务创建没有对应七层业务限制 | 明确层级规则或改用访问集合防环，对裁剪提供说明；构造周期内八层任务验证 |
| A6 | 中 | 报告资源控制：Prompt 准备在线程池提交前，展开节点仍逐个查询子级，冷却为非原子的先读后写 | 将准备阶段纳入有界调度、评估分层批量读取，冷却检查改为原子操作 |
| A7 | 中 | 首页全量加载与重复扫描：近 90 天走势逐日过滤全部任务；索引优化尚无生产执行计划验证 | 提供同用户同范围的聚合统计接口；结合 EXPLAIN 评估范围/游标组合索引，保留完整加载正确性 |
| A8 | 低 | 前端体积：现有构建入口约 1277kB、首页约 529.5kB，均为未压缩体积；组件与图标全量注册 | 评估按需引入和拆包，比较构建体积与实际加载效果 |

代码入口：[任务保存与跟进抽屉](../web/src/views/TaskList.vue)、[任务字段写入](../server/src/main/java/com/worktrace/task/service/TaskService.java)、[报告准备与遍历](../server/src/main/java/com/worktrace/report/service/ReportService.java)、[首页统计](../web/src/views/Home.vue)、[前端组件注册](../web/src/main.ts)。

建议下一项先实施 A1：用可控的请求完成顺序证明「最后一次修改不会被旧保存覆盖」，同时覆盖其中一个请求失败的情况。父级派生状态涉及多行写入时，应明确部分失败及回读的处理方式，不能只验证单个字段的成功路径。

尚待专项验证：

- 用户登录后对线上公司/个人任务、首页统计和报告范围进行只读回归；当前浏览器未登录，不能将 401 保护检查算作登录后页面验收。
- 任务删除与新增跟进记录并发，以及真实跟进表删除失败的回滚。现有树并发测试中的 `BizTaskLogMapper` 为模拟对象，不应据此宣称这两类真实日志场景已通过。
- 生产量级数据、多实例并发及连接池复用下的会话参数影响。当前 58 项测试不等同于这些压力/池化连接验证。
- 真实模型输出、主动刷新洞察及付费报告生成尚未专项验收；正常打开首页会请求洞察接口，执行前应明确验证范围。

保留的交互优化：首页“新增任务”和任务标题目前导航到任务列表，尚未直接打开创建窗口或定位指定任务；宽屏 KPI 装饰条不代表真实比例。历史八项优化的全部生产场景也未在本轮重跑。

## 历史沿革（上一轮：首页改进，已发布）

2026-11-26 10:18 发布成功（提交 `7ac2ce6`，jar SHA256 前缀 `5512f7d0`，备份见上方「上一轮」记录）：首页紧凑问候/统计区、今日聚焦排序与补位、AI 洞察真实统计+规则降级+缓存核对、README 同步。当轮验证：`test:focus` 11 项、`InsightServiceTest` 17 项、本地浏览器 1174/1366/900/390px 布局。此后已发布任务双范围及 2026-12-02 任务树并发修复，当前线上以本次最新发布记录为准。
