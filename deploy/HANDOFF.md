# WorkTrace 发布交接

更新日期为 2026-12-16（Asia/Shanghai）。**首页晨雾湖景主题已发布，前端 388e050，后端沿用 B2 ee9cc99。**

## 接手速览

本轮已核对生产部署产物、后端健康、公网页面和未登录访问保护。时间均为 Asia/Shanghai。

| 项目 | 交接结论 |
|---|---|
| 分支与远端 | `master` / `github`；GitHub 仅托管代码，push 不会自动部署 |
| 已发布应用源码 | 前端 `388e0502d11dc790f40b7d91c3551a0bf4e8da4d`，后端 `ee9cc99` |
| 发布前交接提交 | `a559068`，发布记录单独提交 |
| 最近发布验证 | 2026-12-16 14:58:32 +08:00，16 个静态文件校验通过，后端 UP，公网首页、入口与首页 JS/CSS、湖景图片校验一致，未登录任务请求返回 401 |
| 访问入口 | <http://140.143.166.155:8081/>，按现有 HTTP 部署 |
| 后端测试 | **189 项通过、无跳过**（B2 扩充后；原 153 项全部保留）：56 项单元测试 + 真实 MySQL 事务/并发 17 项 + 报告深层链路与性能 **38** 项 + Token 估算 11 项 + 模型上下文预算 **19** 项 + 真实 HTTP/SSE 集成 **12** 项 + **TaskCompletionTest 36**（新增，真实 MySQL 的统一完成级联/回滚/并发/隔离/性能）；A5 独立 harness 85/85（其快照两处需按 A6 验收许可适配：旧「查询次数≥30」下限已换更严上限、1032 层完整展示改在充足预算配置下断言） |
| 前端测试 | **132 项通过、无跳过**（B2 扩充后；原 105 项全部保留）：focus 11 / scope 10 / save 16 / logs 22 / home 3 / test:delete 43 / **test:completion 27**（新增，执行 Home/TaskList 真实完成函数）；`vue-tsc` 与 `npm run build` 本轮复跑通过 |
| 线上验证边界 | 本轮只读校验部署产物、服务健康和未登录访问保护；未做登录后页面或生产业务写入验收 |
| 本轮数据库变更 | 无结构变更、**无新增索引**（结构扫描走主键 keyset 分页，EXPLAIN 无需新索引）；`14_task_scope.sql` 已在 2026-11-26 执行 |
| 回退备份 | `/home/ubuntu/worktrace/backups/home-388e050/`，含上版前端 web.tar.gz 和 checksums |
| 上次发布（A4 + A2） | **已提交、推送并于 2026-12-06 发布 `35b0f1c`**——线上产物与健康验证通过，详见「本次改动（创建已完成任务补 finishTime A4）」与 A2 节 |
| 上次本地（A5） | 12-06 首轮 + 12-12 复核二轮完成，独立验收 5 失败用例已修复并原样复跑 85/85，详见 A5 节 |
| 本次工作（B1 批量删除） | 已发布 `fb6e398`。仅移除确认成功的任务，保留失败项，超时后核对迁移，只更新受影响的祖先。43 项删除测试及 3 项独立复测通过，详见 B1 节。 |
| 本次工作（B2 统一完成逻辑） | **2026-12-14 已发布 ee9cc99**。首页/任务管理/批量/状态选择/进度拖满 5 个入口统一走 `PUT /api/tasks/{id}/completion`，服务端单事务按真实树级联后代与祖先；后端 189/189、前端 132/132、type-check/build 通过。上一轮真实浏览器 E2E A–E 经数据库核对通过，本轮未复跑，详见 B2 节。 |
| 本次工作（A6 三/四轮 A6r3+A6r4） | **已验收并发布 8bebcae**——A6r3 修复独立验收 4 失败边界（空白跟进窗口排名前过滤、同刻决胜改跟进 id 降序、详情按实际渲染成本动态分配、`ReportTokenBudget` 统一预算按本类型 max_tokens 扣减）+ 第七节同步/SSE 真实请求链路验证；**A6r4 修复最后一项：输入预算下限不再自动放大**（正数 <2000 由「钳到 2000」改为「400 明确拒绝」，配置 100 → 同步 400 + SSE error、AI=0、落库 0、无残留，恢复预算后正常生成）；全套 **153/153**；A6r4 实测 600 条 6 次 SQL/54ms、1032 层 14 次/191ms（预热+3 次中位数，SQL 与基线逐项一致），详见 A6 节 |
| 建议下一项 | B2 已本地完成（待发布验收）；下一项 A3 日期清空后的逾期统计回归，或冷却检查原子化（原 A6 行遗留） |

接手时先核对 `git status`。`web/assets/`、`web/sso-bridge.html` 是原有未跟踪文件，本轮未提交；`.tmp/` 中的运行副本和验证脚本属于本机临时产物，不作为仓库交付依赖。

## 本次改动（统一父子任务完成逻辑 B2）

**2026-12-14 已推送并发布。** 无数据库结构变更。全套测试：后端 **189/189**（原 153 项全部保留 + 新增 `TaskCompletionTest` 36，真实 MySQL）、前端 **132/132**（原 105 项全部保留 + 新增 `test:completion` 27）、`vue-tsc` 0 错误、`npm run build` 成功；真实浏览器 E2E 场景 A–E 见下文。

### B2 复核修复（2026-12-14）

- 遇到同一用户跨范围的异常父子关系时拒绝级联，回滚整次事务。未扫描或修复生产数据。
- 任务管理按树根排队，独立树可以并行。超时及零变更回读目标、后代和祖先的完成字段，保留无关草稿。无法核实时提示结果未知。
- 去掉固定 100 层限制。真实 MySQL 覆盖 510 层双向级联、跨批次写入、不同状态分组回滚。前端新增 5 项受控请求测试。本轮未重跑浏览器 A–E。

### 问题与根因

同一「完成」动作因入口不同产生不同数据库结果：首页 `toggleKeyRow()` 直接 `PUT /tasks {id,status:2}` 不做任何级联；任务管理 `toggleDone/setLeaf/syncParents/persistDiff` 由前端逐个发父状态 PUT（多请求、无事务、可半途失败）；后端 `update()` 对 status 变更不做树派生。父子状态、进度、完成时间在不同入口下不一致，父状态写入失败还会留下「已删但父未保存」类半截状态。

### 统一规则（服务端唯一入口）

`PUT /api/tasks/{id}/completion`，body `{completed:boolean}`，返回 `TaskCompletionVO{taskId, completed, affectedCount, affectedTasks:[{id,status,progress,finishTime}]}`：

- **完成**：`status=2`、`progress=100`、首次完成盖服务器时间；重复完成零写入、不覆盖原 `finish_time`；再次取消后重新完成盖新时间。
- **取消**：叶子 → `status=0` 且进度 100→0、`finish_time` 显式置 `NULL`（wrapper.set 绕过 MP NOT_NULL 更新策略）；非叶子 → `status=1`、进度=子任务均值封顶 99、清完成时间。
- **祖先派生**（自底向上）：直接子任务全完成 → 父完成（同首次规则，级联向上）；已完成父出现未完成子 → 回退 `status=1`、进度=均值封顶 99、清完成时间（级联向上）；**空子集 ≠ 全完成**（删除最后一个子任务后父变叶子不自动完成）；手动 待办/进行中/延期 语义保留，不被派生覆盖；普通字段更新不重算树、不改完成时间。
- **权限**：userId 只取自会话；不存在或他用户任务返回 404，发现跨范围父子关联返回 400 并回滚。
- **五个入口全部走该接口**：首页聚焦勾选（影响多个未完成子任务先弹确认）、任务管理行内勾选、批量完成、状态下拉选「已完成」、进度拖满 100；创建子任务、删除子任务的父链派生由后端在**同一事务**内完成并随响应/删除 VO 返回——前端不再发送任何父状态 PUT，也不再自行决定 finishTime。

### 事务与并发

事务使用 READ_COMMITTED 和 MyBatis STATEMENT 缓存。先锁定根，再按 id 分批锁定路径，复用锁内祖先行。深树按当前用户读取 id、parent_id 构建索引并迭代遍历，避免随深度逐行查询。只锁定相关任务，批量校验范围，按状态、进度和完成时间分组，每批最多更新 500 行。深树索引的内存占用随该用户任务总数增长。

### 前端改动

- `web/src/api/tasks.ts`：新增 `setCompletion(id, completed)` 与 `AffectedTask/CompletionResult` 类型。
- `Home.vue`：`toggleKeyRow` 改走统一接口——影响多个未完成子任务先 `ElMessageBox` 确认、成功后 `loadTasks` 刷新（刷新失败与完成失败分文案：「任务已完成，但列表刷新失败」）、失败保留行可重试、防重 guard、洞察按 `isInsightCurrent` 判陈旧。
- `TaskList.vue`：`runCompletion`（在途防重、超时/断网 code=-1 → 受保护回读核实、epoch 守卫防旧响应污染新范围）+ `applyAffectedTasks`（应用 VO 并从 pendingSaves 剔除 status/progress）；`toggleDone`、`commitField(status)`、`commitProgress(p==100)`、`addTask`（本地仅镜像父回退）、`handleDelete/batchDelete`（应用服务端删除 VO，「父状态保存失败」模式消除）全部收口；`batchSetDone` 串行、父子去重只取最外层、五态结果（全部成功/部分/全部失败/结果未知/尚未执行）、成功按 `appliedIds`（目标+VO 受影响行）取消勾选、失败/未知保留选中可重试；批量按钮与删除/迁移互斥（`batchDeleting||batchCompleting`）。A1 保存队列/草稿/重试、B1 删除一致性、筛选/分页/展开/选中全部保留。

### 测试结果

- **后端 189/189**：原 153 项（TaskServiceTest/ScopeTx/TreeConcurrency/LocksGuard/Insight/Depth 38/Estimate 11/ContextBudget 19/SseFlow 12 等）全部保留；新增 `TaskCompletionTest` **36 项**（真实 MySQL、`WT_SCOPE_MYSQL_TEST` 门控、随机库结束即删）：叶子完成/取消、末子完成→父完成、取消回退、父完成级联、3/8/50/510 层链双向、重复完成零写入、重新完成盖新时间、create 回退、delete-last 完成 VO、delete-last 空集不误完成、无关树零写入、手动状态保留、普通更新不重算树（updateCount==1）、跨用户 404、异常跨范围关联 400、自环/祖先环、完成与新增中途回滚、并发 ×6（Mapper 暂停钉死锁窗口）、快速完成-取消-完成、幂等、50 层性能断言 SQL≤15 且 <3s。
- **前端 132/132**：原 105 项全保留（focus 11/scope 10/save 16/logs 22/home 3/delete 43 中删除类按 B2 语义适配断言、不降标准）；新增 `test:completion` **27 项**（AST 抽取 Home/TaskList 真实完成链路函数：首页确认/取消不发请求、行内勾选、批量五态/去重/防重、超时核实、旧响应丢弃、进度拖满、草稿不丢等）。`npm test` 全链、`vue-tsc`、`build` 通过。
- **上一轮真实浏览器 E2E（隔离环境，均数据库核对）**：A 首页完成最后一个子任务 → 父 `2/100/同刻时间戳`、首页统计 4/4、任务管理与整页刷新一致；B 首页完成父任务先弹「将同时完成其 2 个未完成子任务」确认→接受后 Q+Y1+Y2 同一事务时间全部完成；C 任务管理取消子 X3 → 父回退 `status=1 progress=67 finish_time=NULL`（均值封顶规则）、X3 `0/0/NULL`、已完成兄弟时间不被改、首页统计 5 完成/1 进行中/1 待处理；D 已完成父下新增子任务 → 父回退（`1/67/NULL`），删除该子任务 → 父重新完成且 `finish_time` 为**新时间**（≠原 00:30:44.304）；E 个人范围新建+完成 `task_scope=PERSONAL` 落库正确，第二账号列表 0 条、对第一账号任务 id=1 与不存在 id=999999 调完成接口均返回 `{"code":404,"message":"任务不存在或无权操作"}` 且第一账号任务库零变化。
- **大树性能**：`B2_METRICS completion50 sql=9 elapsedMs=58 affectedRows=50`（断言 SQL ≤15、<3s）。

### 修改文件

| 文件 | 改动 |
|---|---|
| `server/.../task/dto/TaskCompletionReq.java` / `TaskCompletionVO.java` | 新增：完成请求体与受影响确认 VO（含 `Affected{id,status,progress,finishTime}`） |
| `server/.../task/service/TaskTreeLocks.java` | 新增 `collectSubtreeRows`（子树 FOR UPDATE 行收集）；原 `collectSubtree` 保留 |
| `server/.../task/service/TaskService.java` | 新增 `setCompletion/computeCascade/deriveAncestors/applyStateChanges/averageProgressOf/stateChange/toVO`；`update()` 改 `@Transactional(RC)` 并对状态迁移入锁派生；`create()` 同事务派生父链；`delete()` 返回 `TaskCompletionVO`（同事务派生祖先） |
| `server/.../task/web/TaskController.java` | 新增 `PUT /{id}/completion`；delete 返回类型改 `Result<TaskCompletionVO>` |
| `server/src/main/resources/application.yml` | `mybatis-plus.configuration.local-cache-scope: STATEMENT`（并发正确性必要条件，注释说明） |
| `server/src/test/.../TaskCompletionTest.java` | 新增 36 项真实 MySQL 测试（见上）；`TaskTreeConcurrencyTest/TaskScopeTransactionTest` 适配（delete 返回 VO、move-out 进度 99 断言、harness 补 STATEMENT） |
| `web/src/api/tasks.ts` | `setCompletion` + 类型 |
| `web/src/views/Home.vue` | `toggleKeyRow` 重写（确认/统一接口/刷新失败分文案/防重）+ `countUnfinishedDescendants` |
| `web/src/views/TaskList.vue` | 完成链路（`runCompletion/applyAffectedTasks/verifyCompletionOutcome/applyChainFromRows/dedupeTopTargets/batchSetDone` 重写）+ 删除应用 VO + 防重互斥 |
| `web/scripts/test-completion.mjs` | 新建 27 项；`test-save-order/test-batch-delete/test-task-scope` 适配（harness 绑定、删除场景改 VO 零 PUT 断言、挂起用例改 POST 延迟） |
| `web/package.json` | 新增 `test:completion` 并入 `npm test` 链 |

### 验证边界

前期本地验收的临时容器、测试账号及代理均已清理。本轮未连接生产库、未写入生产业务数据，保留未跟踪的 `web/assets/` 和 `web/sso-bridge.html`。

## 本次生产发布验证（2026-12-16，晨雾湖景首页）

- 仅发布 web/dist，后端未重启，数据库无变更。前端 132 项测试通过，类型检查和构建通过。使用本地模拟数据检查 1440、1174 和 390px 视口，线上未执行登录后业务操作。
- 公网首页 SHA-256 为 `01caafeda53ef92dc07f73eda8e7939ab1e919c4deb2de9594a8116fc842b47f`，背景图片为 `morning-lake-OoYGJW8h.jpg`。
- 发布前解包比对旧站通过，旧站归档 SHA-256 为 `54ea552c569f7a2174afea1ce3db01ccf2fa260f3204e2352b0eda03bc168f75`。回退时先校验归档，再恢复静态目录并核对公网首页。

## 历史生产发布验证（2026-12-14，B2）

- GitHub master 已确认应用提交 `ee9cc99`。替换 Jar 后重启 worktrace，服务为 active，健康检查 UP。随后同步 web/dist，15 个文件均通过 SHA-256 校验。
- 新 Jar SHA-256 为 `7c8e897e19bb1916e5ae8bb3a517c3f8c4e17b68bd4ed632577c6fa647a9641e`。公网 /tasks、TaskList、Home 和 tasks 脚本与本地构建一致。未登录访问 /api/tasks/scroll 返回 HTTP 401。
- 回退 B2 前进入 `/home/ubuntu/worktrace/backups/b2-ee9cc99/`执行 `sha256sum -c checksums`。成对恢复旧 Jar 和静态站，重启 worktrace，再核对健康与公网入口。旧版 Jar 和前端归档已在部署前分别与原文件和原目录比对。

## 历史生产发布验证（2026-12-13，B1）

- 已推送至 github/master，仅发布通过类型检查及构建的 web/dist。上传包 SHA256 校验后通过 rsync 同步至 /var/www/worktrace。后端 Jar 未更换，服务未重启。
- 公网首页 SHA256 为 `c87cdbafe6576eaf17e53ecab748c131ebb7bbb85625c176b4172d14f367becc`，公网 TaskList-BWhjlaOu.js 与本地一致。没有在生产环境执行删除。
- 如需回退，校验上表 web.tar.gz 的 SHA256 为 `0611a46fb94e6948a164912bc10f8ecd2686806f065ceea918b16b725ba253f0`，解压到独立空目录后同步至 /var/www/worktrace，复核公网首页与任务脚本。无需回退后端。

## 历史生产发布验证（2026-12-13，A5 + A6）

- `8bebcae` 推送至 github/master 后通过 deploy/publish.sh 发布。无需数据库变更。发布构建跳过测试，验收使用同版业务源码的独立测试副本。
- 本地 153 项正式测试和 1 项独立测试通过，零跳过。临时 MySQL 和本机模拟 AI 上游，三种报告 × 5 个预算 × 同步/SSE。1、100、1999 均拒绝且无调用、无落库，2000、2001 均成功。测试间清理冷却缓存。600 条、700 层、1032 层、10000 条整体 SQL 分别为 6、11、14、25 次，中位耗时 43、94、135、194 ms。
- 生产 Jar SHA256 `48e66f6812600d15e0ba883d173ae65c54c95c59adf2fa30c725fcdcea564fe2`，公网首页 SHA256 `b787633202923f9362053fa32ab5f9bfd2dfe6a560d47dca12122b26bf193bc6`。线上仅验证产物、服务健康及未登录访问保护，未生成真实业务报告。
- `/home/ubuntu/worktrace/backups/a5-a6-8bebcae/` 内旧 Jar SHA256 `8116d7c54631f75b650f4c07c3b916f6995fea278393da4c78c01d617e2d6e7b`，前端归档 SHA256 `05ffed01125a3de13f52e412803a04c8e5904f7f8054e1ceb35d5c557e15e2c1`，gzip 校验通过。回退时成对恢复并重启 worktrace，复查健康与公网入口。

## 历史生产发布验证（2026-12-06，A2 + A4）

- 应用源码 `35b0f1c0f3551eb60ab841bdf2eafe302e2f6e1f` 已于 12 月 5 日推送至 `github/master`。当日部署命令因自动审批服务用量限制未执行；12 月 6 日正常审批恢复后，使用 `deploy/publish.sh` 六步发布成功。无需数据库结构迁移，未回填历史完成时间。
- 发布前验收：2026-12-05 后端 **73/73**（含独立 MySQL 17 项，无跳过）、前端 **62/62**、类型检查与构建通过。源码自验收后未改动；发布脚本以 `-DskipTests` 打包，未将跳过测试的构建当作测试证据。
- 服务启动于 **2026-12-06 01:08:20 CST**；01:08:41 核对 `worktrace.service=active`、健康 `UP`。后端 Jar SHA256 `8116d7c54631f75b650f4c07c3b916f6995fea278393da4c78c01d617e2d6e7b` 与本地一致。
- 线上前端全部 **15 个文件**的文件集合与逐文件 SHA256 均匹配本地 `web/dist`；公网首页与部署文件一致。首页 SHA256 `b787633202923f9362053fa32ab5f9bfd2dfe6a560d47dca12122b26bf193bc6`；入口 `/assets/index-DZXJVvT8.js`，任务页 `/assets/TaskList-e4hcwINF.js`。旧页面可用 `Ctrl+F5` 刷新。
- 公网未登录访问 `/api/tasks/scroll` 返回 **401**。未做生产登录后任务写入、抽屉竞态或完成走势浏览器验收，未调用真实 AI；不能将部署校验代替业务验收。
- 同版前后端备份 `/home/ubuntu/worktrace/backups/a2-a4-release-20261205/` 已在首次发布尝试前建立，12 月 6 日确认线上仍是该旧版后复用。备份 Jar SHA256 `8fd275dc303ee54c2d7534417351f75285601d9a07986a8fb5fbd22ff672792e`，`web.tar.gz` SHA256 `8a630e9822bbec2780aa9df3957fb68108c368ac2b33ffee5a12ab08c32f1ab9`；gzip 完整性检查通过。部署脚本另备份 `app.jar.bak-20261206010813`。
- 本地发布日志、逐文件清单和核验 JSON 位于忽略的 `.tmp/release-a2-a4-20261206/`；当前 Bash 的 `WT_TMP_LOCAL` 使用 `/d/myWork/WorkTrace/...`。

## 本次改动（批量删除失败处理与数据一致性 B1）

状态：**2026-12-13 已发布 fb6e398**。无后端或数据库变更。首轮隔离浏览器验证与补修后的组件复测范围见下文。

**B1 补修复核**：单条和批量各新增 4 项（切回后才收到响应、仅重算相关祖先、超时后跨范围迁移、第二范围读取失败）。原先 3 项独立失败场景现均通过。使用真实组件函数及可控模拟接口，未对补修场景复跑浏览器或真实数据库。双范围读取不是事务快照，若核实期间发生连续迁移，需以重新加载后的状态为准。

### 问题与根因

`batchDelete()` 循环调用删除接口只统计 `ok/fail` 计数，随后**无条件遍历全部 targets 从本地树移除**——接口失败的任务也从页面消失，但数据库仍存在（刷新后复现）；且随后无条件 `syncParents()+persistDiff()` 会基于错误的剩余子任务把父任务误标完成并可能回写；提示一律 `ElMessage.success`。独立验收复现：A 成功 B 失败 → 页面 A、B 都消失、库中 B 仍在、提示「已删除1个任务，1个失败」。

### 修复机制

1. **逐目标结果集**：`DeleteOutcome = success | failed | unknown | moved | skipped`（尚未执行），每个目标单独记录；只用**成功目标 id 集合**移除本地树（`removeDeletedTasks` 移除根并连带其实际后代），失败/未知任务原位保留（id、标题、字段、父子关系、子任务、未保存草稿 `pendingSaves`、失败徽标、选中态全部不动）。
2. **结果核实**：超时、断网或 404 先读原范围；仍在则保留，缺失时再查另一范围。若已迁移，提示并刷新原范围；两边均缺失才按已删除处理，任一必要读取失败则保留未知状态。401 停止后续删除。
3. **父状态联动**：单条和批量共用 applyDeleteResults。只从成功移除节点的直接父级向上派生，保留无关分支手动状态。父级写入失败保留未保存标记，可重试保存。
4. **防重与冻结**：`batchDeleting` 从**点击起**锁定（含确认弹窗期间），`finally` 必然释放（取消/异常同样）；确认后冻结目标集合；删除期间按钮显示「删除中…」+ disabled（`pointer-events:none` 屏蔽 hover），`batchSetDone/batchSetKey/handleMigrateScope/handleDelete` 入口互斥；串行逐个 DELETE（不引入无限并发 Promise.all）；`deletingIds` 防同任务重复请求；保存队列协同——已删任务 `pendingSaves/failedSaves` 清理，迟到保存链因无 pending 不再发 PUT，`flushTaskSave` 失败分支不再给已删任务打徽标。
5. **竞态与卸载**：确认期间切换范围或卸载则中止。请求返回时如已切回原范围，按当前树的 ID 移除并推进 confirmedSaveVersion；仍在另一范围时不动其视图。仅 DELETE 明确成功才记录 sessionDeletedIds，避免将迁移任务长期隐藏。
6. **页面状态同步**：成功任务及其后代从 `selectedRows/selectedId/editing(+草稿)/expandedIds/rowDepth/pendingSaves/failedSaves` 清理；跟进抽屉属于被删任务则关闭并 `logEpoch` 换代（迟到抽屉回调失效）；当前页删空自动回退页码；搜索/筛选/无关任务状态不动。**失败任务保持选中**：el-table 在 `:data` 换新数组时会整体 `clearSelection`（EP `setData` 行为）——`nextTick` 落定后对仍保留的选中行 `toggleRowSelection(r,true)` 重新勾回（浏览器实测失败任务保持「已选 1 项」可直接重试）。
7. **分型提示**：全成 `已成功删除N个任务。`(success)；部分 `成功删除X个任务，Y个删除失败，失败任务已保留，可重新尝试。`(warning)；全败 `删除失败，N个任务均已保留，请稍后重试。`(error)；未知 `部分任务删除结果暂时无法确认，请重新加载核实。`(warning)；保存失败附加句——统计口径=**删除目标数**（去重后），不把级联子任务计入，绝不把未执行计为已删；部分/全败绝不 success。
8. **单条删除同步修复**：`handleDelete` 复用同一套共享方法（`dedupeDeleteTargets/classifyDeleteError/resolveUnknownOutcomes/collectSubtreeIds/removeDeletedTasks`），保留二次确认与后端级联，404 同样先核实（他端已删→移除、仍在→保留），范围版本/卸载守卫一致。

### 修改文件

| 文件 | 改动 |
|---|---|
| `web/src/views/TaskList.vue` | batchDelete/handleDelete 重写 + 共享删除助手（结果集/分类/核实/子树收集/移除清理/分型提示）；persistDiff 增可选 `{warnUnsaved}`；flushTaskSave 已删任务徽标守卫；loadTasks 墓碑过滤；batchDeleting/deletingIds/disposed/sessionDeletedIds 状态；批量按钮 loading/disabled + CSS |
| `web/scripts/test-batch-delete.mjs` | **新建 43 项**（AST 抽取 TaskList.vue 真实删除函数，可控 Promise 精确控制成败/顺序/挂起） |
| `web/package.json` | 新增 `test:delete` 并入 `npm test` 链 |
| `web/scripts/test-save-order.mjs` / `test-task-scope.mjs` | harness 各补一行 `sessionDeletedIds` 绑定（loadTasks 新增引用；断言未改） |

### 测试结果

- **`npm run test:delete` 43/43**：覆盖验收要求的 30 场景（一成一败/全成/全败/取消/防重/父子同选单请求/父败保子树/同父部分败/异父部分败/五层链/父不误完成/父联动完成/父保存失败/重试不重删/草稿保留/缓存清理/切范围/切回/迟到加载/卸载/超时已删/超时未删/核实失败/401 停请求/重试成功/分页回退/抽屉关闭/提示类型/统计口径/无关任务不变）+ 单条删除 5 项（成功/失败/404 双向/批量互斥/在途编辑不覆盖）。
- **全套前端 `npm test` 105/105**（原 62 全保留）、`vue-tsc` 0 错误、`npm run build` 成功。
- **真实浏览器 E2E（隔离环境）实测**：①A 成功 B 注入失败 → 页面仅移除 A、B 原位保留**且保持选中（已选 1 项）**、警告提示正确、统计 2→1；②刷新后 B 仍在（服务端真值）；③保持选中直接重试 → 成功移除、success 提示；④再刷新 B/C/D 均消失（DB 核对仅剩 B，HEX 确认中文无损）；⑤父子同选 → 代理日志**仅 1 次 DELETE（子任务从未请求）**、注入失败后整棵保留、全败 error 提示、重试整棵移除；⑥删除在途切到个人范围 → 个人列表零污染、提示如实、切回公司为服务端真值；⑦删除期间按钮「删除中…」+批量按钮禁用实测可见。
- **未做项**：浏览器未单独复验「删除未完成子任务→父状态回写数据库」（该链路由 `test:delete` 场景 11–14 覆盖至服务端存储模拟）；未做线上/生产验收。

### 验证边界

临时容器 `worktrace-b1-browser`（13317，root 分片全量初始化）与本地 18080 后端、5199 注入代理、浏览器标签页**验后全部清理**；两个 `b1e2e_/b1chk_` 临时账号随库销毁；不连生产库、不调真实付费 AI、不提交/推送/部署、不删未跟踪文件（`web/assets/`、`web/sso-bridge.html` 原样保留）；B2（统一任务树完成机制）未实施。

## 本次改动（报告性能与 Prompt 输入资源保护 A6）

状态：**2026-12-13 第三轮（A6r3）+ 第四轮（A6r4）完成**——A6r3 修复独立验收 4 个边界用例（空白跟进挤占、同刻决胜错键、Emoji 详情超限、4100 上下文日报误拒）并移植为正式测试；**A6r4 修复最后一项：用户明确配置的输入 Token 预算被系统自动放大**（`budgetFor` 原将正数 <2000 钳到 2000，配置 100 实际按 2000 生效并成功发送）——现改为**低于最低业务要求直接拒绝生成（400），绝不自动放大**。全套 **153/153**（原 127 项全部保留）。已随 `8bebcae` 发布。**无数据库结构或索引变更**（结构扫描按主键 id keyset 分页，无需新索引）；未改任务范围/用户归属/日期过滤/骨架规则、既有输出 max_tokens 上限、冷却、并发保护、报告历史与保存逻辑；同步与 SSE 共用同一 `buildPrompt` 与同一 `budgetFor` 预算对象；前端零改动；不调用付费 AI（同步与 SSE 测试上游均为本机 mock，请求体落录核对）。

**A6r4 失败用例的修复（auditExplicitBudget）**：

- **问题**：`budgetFor()` 中 `effective = min(配置, 可用)` 后紧跟 `if (effective < MIN_INPUT_TOKENS) effective = MIN_INPUT_TOKENS;`——把用户明确配置的正数（验收实测 100 Token）**强行放大到 2000**，Prompt（est 619）≤2000 通过终检，同步与 SSE 均成功发送、mock AI 调用 2 次、落库 2 条，违反输入预算上限保护。
- **修复**：删除放大逻辑，改为 `effective < 2000 → throw BizException(400, "报告输入预算过小，最低需要2000 Token，请调整配置后重试。")`；`MIN_INPUT_TOKENS=2000` 业务最低要求保留；公式不变（可用 = 上下文−系统提示−封装−本类型输出−余量，生效 = min(用户有效配置, 可用)）。配置语义：缺失→安全默认；0/负→回退默认（告警）；正数 <2000→**拒绝**；=2000→允许；>2000→按 min(配置, 可用)；超模型容量→钳到可用容量；模型可用 <2000→拒绝（保留既有「模型上下文配置过小」文案）。校验位于 `buildPrompt` 首行（`effectiveInputBudget`），**先于一切数据准备与 DB 查询**；同步经 Controller 返回 `Result.fail(400, 同文案)`，SSE 经 `sendErrorEvent` 返回同文案 error 事件，双路径不调 AI、不落库、无残留（inFlight/线程池释放）。

**A6r3 四个失败用例的修复**：

1. **空白跟进挤掉有效记录（第二节）**：`BizTaskLogMapper.selectLatestPerTask` 在窗口函数排名**之前**的 WHERE 增加 `content IS NOT NULL AND content REGEXP '[^[:space:]]'`（ICU White_Space：空格/制表/换行/CRLF/NBSP/全角空格等），与 Java 层新增 `hasVisibleContent`/`isUnicodeWhitespace` 口径对齐；正则只作用于已按 user+日期+任务ID 约束的候选行（索引路径不变、不放大 LIMIT、无全表扫描）；Java 侧防御性过滤保留。验收：1 有效+3 空白→有效保留；3 有效+100 新空白→3 条全保留；全空白→零跟进行；内部夹杂空白的有效记录不误判；过滤后仍 create_time DESC, id DESC。
2. **同刻跟进决胜错键（第三节）**：`selectLogsFairly` 第一轮排序在「时间 desc」与「任务 id（最终稳定键）」之间插入 **`newestLogId` desc**——单任务排序、跨批合并、round-1 公平选择、余量填充全部共用同一比较器；重要任务保底、全局 (time desc, **log id** desc) 填充、确定性不变。验收：log 101–131 同刻→保留 102–131 排除 101；任务/log id 反向仍按 log id；400 任务跨 2 批一致；重复生成逐字节相同。
3. **Emoji 详情固定 70 token 超限（第四节）**：删除 `DETAIL_GRANT_TOKENS=70`——`allocatePlans` 只收集详情候选并返回剩余额度 `freePool`，`fetchAndAllocateDetails` **分批读取**（DETAIL_BATCH_SIZE=300，绝不整读历史正文）后按**实际渲染成本** `detailLineOf(depth, content)`（与渲染同一函数：缩进+「详情：」+60 字 clip+换行）逐条分配，余量 < 4 token 即停止读取；放不下的计入 `detailOmitted` 并在 Prompt 追加「详情因输入预算从简」（只谈详情、绝不虚报任务数量省略）。验收：12×30 Emoji@2000 成功、est≤预算、12 标题全在、无预算异常；中英数/罕见汉字 U+20000/组合字符/超长详情按实际成本不超限。
4. **4100 上下文日报被月报口径误拒（第五/六节）**：新增不可变 `ReportTokenBudget` + 单一入口 `budgetFor(reportType)`——有效预算 = min(类型配置, 上下文 − **max(系统预留, 实际 system 估算)** − 消息封装 − **本类型实际输出 max_tokens** − 安全余量)，准备、渲染、同步发送、SSE 发送四处共用；`enforceFinalInputBudget(reportType, prompt)` 双条件终检（用户 Prompt ≤ 实际用户预算 **且** 完整 messages ≤ 上下文），开销只计一次；请求体 `max_tokens` 与终检同源。非法配置（0/负/超上下文/极大值）回退或钳制、连最低开销都装不下→明确 400「模型上下文配置过小」，绝不放宽真实上下文保护。验收：4100 日报 est≤2180 且终检过；6000 上下文日/周/月预算 4080/3280/2680；恰好边界过、超 1 token 拒。

### 修改文件与关键方法

| 文件 | 关键改动 |
|---|---|
| `server/.../report/service/ReportService.java` | A6r2 核心保留 + **A6r3**：① **三阶段预算管线**（删 `PromptBudget(Integer.MAX_VALUE)` 全量预渲染）——`planNodes`（逐节点有界临时串、成本测完即弃）→ `allocatePlans`（关键身份预留，**现返回剩余额度 freePool 并收集详情候选**）→ `selectLogsFairly`（跨任务全局公平）→ `fetchAndAllocateDetails`（**分批读取+按实际渲染成本分配详情**，替代固定 70 token）→ `fetchContentRows` 只读 FULL 正文 → `renderDecided` 只渲染保留项；正文读取被压缩/省略节点零读取；② **关键任务身份预留**：Σ(行+跟进) ≤ 正文预算 3/4 时全保，超出时第一轮等额公平上限 + 第二轮渲染序补发，放不下如实计入 `criticalSkipped` 并明示；③ **叶子/祖先分类**：`hasChildren` + `hasWrittenDescendant`——压缩计数只含真有已写出后代的容器，叶子 SKIP 归输入省略；④ **estimateTokens 按码点**：Emoji 每码点 4 不再除 4、CJK/罕见汉字/假名/谚文/全角=1、ASCII÷4、long 累加夹 int；`clip()` 末位高位代理回退防拆对；不声称≥真实（另有 250000 字符硬限制 + 发送前 messages 终检）；⑤ **统一预算 `ReportTokenBudget`/`budgetFor`（A6r3 定稿）**：min(类型配置, 上下文−max(系统预留,实际system估算)−封装−**本类型实际输出**−余量)，准备/同步/SSE 四处同源，`enforceFinalInputBudget(reportType,prompt)` 双条件终检、开销只计一次，请求体 `max_tokens` 与终检同源（DAILY 800/WEEKLY 1600/MONTHLY 2200）；非法配置回退/钳制/过小明确 400；⑥ **SSE 准备期活性探针**：≤200ms 写注释心跳，写失败即取消 + AI 调用前强制终检；⑦ `selectLogsFairly` 第一轮决胜 **时间 desc → 跟进 id desc → 任务 id（最终稳定键）**（A6r3 修正原任务 id 错键）；⑧ **`hasVisibleContent`/`isUnicodeWhitespace`**（A6r3，与 SQL ICU White_Space 对齐的 Java 侧防御过滤）；⑨ `PrepMetrics` 增 `detailOmitted`，性能日志含分类计数；⑩ **A6r4 输入预算下限语义**：`budgetFor` 删除「正数 <2000 钳到 2000」放大逻辑，改为 `effective < MIN_INPUT_TOKENS → BizException(400, "报告输入预算过小，最低需要2000 Token，请调整配置后重试。")`——缺失/0/负回退默认、正数 <2000 拒绝、≥2000 按 min(配置, 可用)、超容量钳可用、模型可用 <2000 拒绝（既有文案），校验仍在 `buildPrompt` 首行先于一切查询 |
| `server/.../task/mapper/BizTaskLogMapper.java` | A6r1 窗口函数每任务最近 N 条 + **A6r3 空白过滤前置**：WHERE 在 ROW_NUMBER **之前**加 `content IS NOT NULL AND content REGEXP '[^[:space:]]'`（ICU White_Space），空白不再挤占 3 条窗口名额；user+范围子查询+日期三重隔离、id 决序、perTask LIMIT 均不变，正则仅作用于已约束候选行（无全表扫描） |
| `server/src/main/resources/application.yml` | `ai.prompt-input-budget.daily/weekly/monthly`（48000/54000/58000）+ **`ai.model-context-tokens:65536`**（依据 DeepSeek 官方文档 platform.deepseek.com → deepseek-chat 标称 64K，换模型必须按官方文档调整）+ `system-prompt-overhead-tokens:64` / `message-overhead-tokens:32` / `safety-margin-tokens:1024`；estimate 口径注释重写（按码点、不声称≥真实、字符硬限制 250000、有效预算 min 公式）；**A6r4 注释改写**：正数 <2000 由「按下限处理」改为「直接拒绝生成（400），绝不自动放大用户配置，也不把小正数当缺失处理」 |
| `server/src/test/.../ReportPromptDepthTest.java` | 14→27→**38** 项（见测试结果）；SQL 计数为 **CountingDataSource 全链路代理**；主性能场景（600/1032/700/10000）**预热 1 次 + 重复 3 次取中位数与最大值**；A6r3 移植 4 个 audit 原用例 + 7 个新边界（多空白变体、100 空白不挤占、同刻反向 id、跨 400 任务跨批确定性、混合 Unicode 详情、4100 日报准备+终检、全空白零输出、确定性详情省略披露）；**A6r4 修正 `invalidBudgetConfigFallsBackSafely`**：原 `{50, 2000}` 钳制断言改为业务异常 400+文案断言（0/负回退默认并正常生成的原断言保留） |
| `server/src/test/.../PromptEstimateTest.java` | **11 项**：reviewEmoji 移植（单 Emoji=4）、null/空、100 连 Emoji=400、中英数标点混合精确值、罕见汉字（U+20000 代理对）、Emoji+ZWJ 组合、百万级长文本不溢出、clip 代理对边界、空白压平、估算口径不声称≥真实、字符硬限制存在 |
| `server/src/test/.../ReportContextBudgetTest.java` | 12→16→**19** 项：原 12 项全保留（`CountsSystemAndMessageOverhead` 按允许的签名适配改 MONTHLY，原 2680 边界场景原样保留）+ A6r3 新增 4：开销只扣一次（4080 过/4081 拒）、日/周/月预算差异 4080/3280/2680、完整 messages 恰好=上下文过+超 1 token 拒、非法/极端配置（系统开销超上下文→400、负数钳 0 不反向放大、Long.MAX_VALUE 不溢出）；**A6r4 修正 1 + 新增 3**：`invalidInputBudgetFallsBackButTinyPositiveRejected`（原「50→2000 钳制」改为 400 拒绝+verifyNoInteractions 未落库，0/负扩为三类型回退）、`explicitPositiveBudgetBelowMinimumRejectedForAllTypes`（1/100/1999×三类型全拒）、`explicitBudgetAtOrAboveMinimumAcceptedForAllTypes`（2000 恰好/2001 实配）、`modelAvailableCapacityBoundaryForAllTypes`（可用 1999 拒/2000 允许，按各类型输出构造） |
| `server/src/test/.../ReportSseFlowTest.java` | 4→10→**12** 项真实 HTTP/SSE 集成：原 4 路径保留 + 第七节 6 项（4100 日报双路径一致、日/周/月 max_tokens 对齐、超上下文 AI=0、Emoji 低预算完成、同步/SSE 聚焦请求校验）；mock AI 记录**实际请求体**（max_tokens/system/stream 分支，同步非流式回 JSON、流式回 SSE）；**A6r4 新增 2**：`auditExplicitBudgetRejectsSyncAndSseWithoutAiOrSave`（配置 100 → 同步 400+SSE 同文案 error、AI=0、落库 0、资源释放 0 残留、`lastPrepMetrics` 未置位=校验先于数据准备、无堆栈泄露）+ `restoredBudgetAllowsNormalGenerationAfterRejection`（恢复 48000 → 满足冷却后同步/SSE 各成功落库 1 条） |
| `server/src/test/README.md` | A6r3/A6r4 覆盖与配置说明 |

### 修复前后机制对比

| 机制 | 优化前（A5） | A6r1/A6r2 | A6r3/A6r4（本轮修复） |
|---|---|---|---|
| 子级读取 | 每展开节点 1 次查询（N+1） | 结构索引一次载入 | 同左（SQL 数与 A6r2 逐项一致） |
| Prompt 构建 | 单遍渲染 | 三阶段：成本测算→优先级分配→只渲染保留项 | 同左；详情改为**读取候选后按实际渲染成本分配** |
| 空白跟进 | 窗口排名后 Java isBlank 过滤（**空白挤占 3 条名额**） | 同左（存在缺陷） | **SQL 在 ROW_NUMBER 前 `REGEXP '[^[:space:]]'` 过滤** + Java `hasVisibleContent` 防御，口径对齐 ICU White_Space |
| 同刻决胜 | (time desc, **任务 id**) | 同左（错键：保留 101..130 错误排除 131） | **(time desc, 跟进 id desc)** → 任务 id 仅作最终稳定键；单任务/跨批/round-1/填充同一比较器 |
| 预算分配 | 渲染序先到先得 | 关键任务身份预留 3/4 + 等额公平 + 渲染序补发 | 同左；`allocatePlans` 返回 `freePool` 供详情动态分配 |
| 详情成本 | 固定 `DETAIL_GRANT_TOKENS=70`（**Emoji 实际远超 → 2169>2000 全盘失败**） | 同左（存在缺陷） | **分批读取 + `detailLineOf` 实际渲染成本逐条分配**（缩进+标签+60字clip+换行全计入），余量<4 停读；放不下计 `detailOmitted` +「详情从简」披露（绝不虚报任务数量省略） |
| 压缩分类 | — | `hasChildren` + 有已写出后代才计压缩 | 同左 |
| Token 估算 | Emoji÷4（**1 实际 4**） | 按码点：Emoji=4、CJK=1、ASCII÷4 | 同左 |
| 输入预算 | 仅输出 max_tokens | min(类型配置, 上下文−系统−封装−**月报 2200**−余量)，**准备按类型、终检硬编码 2200 口径漂移**；正数 <2000 **钳到 2000（放大用户配置）** | **统一 `ReportTokenBudget`/`budgetFor`**：输出按**本类型实际 max_tokens**（800/1600/2200），max(系统预留,实际估算) 只扣一次，准备/同步/SSE 四处同源；双条件终检；4100 日报 cap 780→**2180**；**A6r4：正数 <2000 改为 400「报告输入预算过小」直接拒绝，绝不自动放大** |
| 跟进选择 | 全局 LIMIT 200 挤占 | 分批+每任务窗口 3+全局公平 (time desc,id desc) | 决胜键修正为**跟进 id desc**（任务 id 仅稳定键） |
| 断开取消 | prep 在登记前，断开无法中止 | 先登记回调+活性探针 | 同左（第七节验证超上下文/预算失败不留残留任务） |
| SQL 统计 | 仅 BizTaskMapper 代理计数 | CountingDataSource 全链路 | 同左 |

### 实测性能（同一真实 MySQL 临时容器 `worktrace-scope-test`；**预热 1 次+重复 3 次，记录中位数/最大值**；`A6_METRICS` 原始输出，A6r4 最终全套实测）

| 场景 | 指标 | A5 优化前 | A6r2 实测（median/max） | **A6r4 实测（median/max，3 次）** |
|---|---|---|---|---|
| 600 条已完成 | 全链路 SQL | 39 | 6 / 6 | **6 / 6**（≤20 ✓） |
| | 数据准备+构建耗时 | 472ms | 40ms / 42ms | **54ms / 57ms** |
| | Prompt 长度 | 2057 | 2057 | 2057（不变） |
| 1032 层链（充足预算） | 全链路 SQL | 1038 | 14 / 14 | **14 / 14**（≤30 ✓，分类 aggregate1+skeleton1+skel-round1+structure3+detail4+log4 不变） |
| | 数据准备+构建耗时 | 13.82s | 153ms / 165ms | **191ms / 251ms**（prep+build=251ms < 3s ✓） |
| | Prompt 长度 | 71325 | 71325 | 71325（全量展示不变） |
| 10000 条 | 全链路 SQL | — | 25 / 25 | **25 / 25**（≤30 ✓，structure21=分页页数+固定4 不变） |
| | 数据准备+构建耗时 | — | 214ms / 215ms | **252ms / 287ms** |
| | Prompt 长度 | — | 1970 | 1970（不变） |
| 700 层链+跟进 | 全链路 SQL | — | 11 / 11 | **11 / 11**（structure2+detail3+log3+固定3 不变） |
| | 数据准备+构建耗时 | — | 97ms / 102ms | **120ms / 125ms** |

验收口径全部满足：600 条 SQL≤20 ✓（实际 6）；1032 层 SQL≤30 且 prep+build<3s ✓（14/251ms）；10000 条 SQL≤30 ✓（25，结构批次≈页数）；充足预算 1032 深层任务全量展示 ✓；估算/字符双界内 ✓。**SQL 次数、批次数、Prompt 长度与 A6r2/A6r3 基线逐项完全一致——无 N+1 回退、无结构回归**；A6r4 仅改 `budgetFor` 分支判断（配置 <2000 抛异常而非赋值，正常配置路径语句数不变），耗时中位数较上轮高 4–47ms、与前两轮同量级波动（查询计划/返回行数/代码路径均未变），按实测如实记录为环境负载波动，全部指标在验收上限内，不归因为代码回归也不掩盖差值。

### 输入预算与压缩口径（A6r3 公式 + A6r4 下限语义定稿）

- `ai.prompt-input-budget.daily|weekly|monthly`（48000/54000/58000）与 `ai.model-context-tokens:65536`（**DeepSeek 官方文档标称 64K**；换模型必须按其官方文档改）——有效输入预算 = min(类型配置, 上下文−max(系统预留64, 实际system估算)−封装32−**本类型输出 800/1600/2200**−余量1024)，由 `budgetFor(reportType)` 单一入口计算，准备/同步发送/SSE 发送四处同源；终检双条件：用户 Prompt ≤ 有效预算 **且** 完整 messages（system+prompt+封装+实际 max_tokens+余量）≤ 上下文——**开销只计一次，严禁在已扣开销的可用预算上再拿完整 messages 总量比较**。
- **下限语义（A6r4）**：`MIN_INPUT_TOKENS=2000` 为业务最低要求——配置缺失→安全默认；0/负→回退默认（告警）；**正数 <2000→直接拒绝（400「报告输入预算过小，最低需要2000 Token，请调整配置后重试。」），绝不自动放大、绝不把小正数当缺失、绝不覆盖有效正数配置**；=2000→允许；>2000→min(配置, 可用)；超模型容量→钳到可用容量（收紧非放大）；模型可用 <2000→拒绝（「模型上下文配置过小」）。校验在 `buildPrompt` 首行，先于一切数据准备与查询。
- **详情动态成本**：分配与渲染共用 `detailLineOf(depth, content)`（缩进 + 「详情：」+ clip 60 字 + 换行）；分批读取（300/批）逐条按实际成本占用 `freePool`，余量 < 4 token 停止读取；省略计 `detailOmitted` 并追加「（部分任务详情因输入预算从简未展开，任务标题与状态均已保留）」——**只披露详情省略，绝不混入任务数量省略口径**；不为算预算整读历史正文。
- `estimateTokens` 按 Unicode 码点分类（Emoji=4/码点、中文系=1/字、ASCII=4 字符/token、其他非 ASCII=1/码点）；**保守近似，不声称一定 ≥ 真实 Token**；独立字符硬限制 250000 + AI 调用前完整 messages 终检双兜底；接分词器可替换该方法。
- 压缩说明 `（已压缩 N 个仅用于层级展示的已完成祖先…）` 仅统计**真有已写出后代的容器**；叶子与预算淘汰归 `（因输入预算限制，部分任务未完整展示）`；关键任务淘汰单独 `（有 N 个重点或进行中任务因输入预算不足未能展示）`——三类口径不混计，均不计入「另有 N 条」预算省略。
- 父级引用只指向实际写出的 `[T#]`，压缩路径用 `[上级路径已压缩]`（无悬空引用）。

### 测试结果（分层，全部真实 MySQL 临时容器、本机 mock AI 上游、不调付费模型）

- **全套后端 153/153、无跳过、无错误、BUILD SUCCESS**：TaskService 31 + Insight 19 + Guard 6 + ScopeTx 7 + Concurrency 10 + **ReportPromptDepth 38 + PromptEstimate 11 + ReportContextBudget 19 + ReportSseFlow 12**（原 127 项全部保留，未删除、未跳过、未放宽；A6r3 新增 21 个命名测试 + A6r4 新增 5 个命名测试、修正 2 个依赖旧放大行为的断言）。
- **4 个独立验收失败用例移植为正式测试并全过**：auditBlankLogs→`auditBlankLogsBlankFilteredBeforeWindowRanking`（1 有效+3 新空白 → 有效保留、只 1 条跟进行）；auditTiedLogs→`auditTiedLogsSameTimeOrderedByLogIdDesc`（log 101–131 同刻 → marker-31 在、marker-1 出、恰 30 条、重复逐字节一致）；auditEmojiDetails→`auditEmojiDetailsDynamicBudgetNoOverflow`（12×30 Emoji@2000 → 12 标题全在、est≤预算、详情从简披露合规）；auditDailyContext→`auditDailyContextPrepAndFinalCheckUseDailyOutput`（4100 上下文 → 有效预算 2180、准备过、`enforceFinalInputBudget("DAILY",…)` 终检过、任务24 在）。
- **A6r4 失败用例 auditExplicitBudget 移植并全过**：`auditExplicitBudgetRejectsSyncAndSseWithoutAiOrSave`（配置 100 → 同步 body.code=**400**「报告输入预算过小，最低需要2000 Token…」、SSE **同文案 error** 事件、无 done、**mock AI 调用 0、报告新增 0、inFlight/线程池 0 残留**、`lastPrepMetrics` 未置位=校验先于数据准备、错误文案无堆栈/内部类名）+ `restoredBudgetAllowsNormalGenerationAfterRejection`（恢复 48000 → 满足冷却规则后同步成功落库 1 条、SSE 成功再落库 1 条、mock AI 各 1 次）；单元侧 `explicitPositiveBudgetBelowMinimumRejectedForAllTypes`（1/100/1999×三类型全拒）、`explicitBudgetAtOrAboveMinimumAcceptedForAllTypes`（2000/2001）、`modelAvailableCapacityBoundaryForAllTypes`（可用 1999 拒/2000 允许）覆盖第五节场景 1–12。
- **A6r3 新增边界场景（17 个）**：8 种纯空白变体全过滤且内部夹杂空白的有效记录保留、3 有效+100 新空白不挤占、同刻任务/log id 反向仍按 log id 决胜、400 任务跨 ≥2 批同刻选择确定性、混合 Unicode（中英数/罕见汉字 U+20000/组合字符/Emoji/超长）实际成本不超限、全空白零跟进行、确定性详情省略（25 标题全留+从简说明+无任务数量虚报）、开销只扣一次（4080 过/4081 拒）、日/周/月预算 4080/3280/2680、完整 messages 恰好=上下文过+超 1 token 拒、非法/极端配置安全、**第七节同步/SSE 真实请求 6 项**（见下）。
- **第七节真实请求链路（本机 mock AI，同步 + SSE 双模式）实测**：
  1. 4100 上下文正常日报：同步与 SSE **均成功**、判断一致，各落库 1 条；
  2. 同一 6000 上下文日/周/月：有效预算 **4080/3280/2680**（差=输出差 800/600）；
  3. 实际发送 `max_tokens`：日报 **800**、周报 **1600**、月报 **2200**（同步与 SSE 均从 mock AI 收到的请求体解析核对）；
  4. 实际发送的 system 消息与预算所用 `SYSTEM_PROMPT` **逐字一致**（双路径断言）；
  5. 预算充足 → mock AI 均收到请求（调用计数 ≥1）；
  6. 超上下文（4100+周报，可用 1380 < 2000 下限）→ 同步 body.code=400、SSE error 事件**同文案**「模型上下文配置过小」，**mock AI 调用数 = 0**（绝不达上游）、无落库、inFlight/线程池无残留；
  7. Emoji 低预算（12×30@2000）经真实 SSE **完成** mock 生成、est≤2000、落库 1 条；
  8. 同步与 SSE 对相同数据/类型/预算判断一致（成功同成功、拒绝同拒绝同文案）；
  9. 预算失败后无运行中任务残留（`inFlight` 空、executor 空闲）；
  10. 正常生成仍恰好保存 1 条报告（原用例回归通过）。
- **浏览器验收：未做**（本轮未起浏览器）。

### 验证边界与剩余限制

- 临时容器随机库 `worktrace_prompt_test_<UUID>` / `worktrace_sse_flow_<UUID>` 结束即删；未连 `work_system`/生产库、未改生产数据、未调付费 AI（同步与 SSE 测试上游均为本机 JDK HttpServer mock，**请求体落录核对 max_tokens/system**）。
- **活性探针**在准备阶段以 ≤200ms 间隔写 SSE 注释（每生成多几条 ~16 字节注释行，可忽略）；TCP 半关闭下单次写可能被缓冲不抛错，周期心跳保证后续写必失败——已由真实断开集成测试验证。
- **三阶段管线**不再有全量预渲染；最坏情况字符硬界触发逐节点降级（纯内存，有界）；结构索引占 O(周期任务数) 内存（仅结构四列），`STRUCTURE_MAX_ROWS=100_000` 触顶报业务错误。
- 跟进窗口查询依赖 MySQL 8.0 窗口函数（生产/测试均为 8.x ✓）；空白过滤 `REGEXP '[^[:space:]]'` 依赖 MySQL ICU 空白类（8.x ✓），仅作用于 user+日期+任务ID 已约束的候选行。
- 详情省略披露仅在 `detailOmitted>0` 时追加；详情行 clip 60 字为既有展示规则（成本按 clip 后实际渲染内容核算，与渲染零漂移）。
- 模型上下文/开销/余量为配置项，**换模型必须按其官方文档核对**（当前依据 DeepSeek deepseek-chat 64K）。
- **输入预算最小业务要求 `MIN_INPUT_TOKENS=2000` 为业务规则保留**（A6r4：低于即拒绝，不降低要求、不放大配置）；如未来确需 <2000 的合法场景，须先修订业务下限再改配置，不得靠测试放宽。
- 原 A6 待办行中的「**冷却检查原子化**」不在本任务要求范围——未改动，仍为遗留项。
- 性能耗时中位数较 A6r2 基线有 9–56ms 波动（SQL/Prompt 长度逐项一致），已如实记录、未归因为代码回归亦未掩盖。
- 真实付费模型端到端、浏览器级 E2E、生产发布仍未做；独立验收待进行。


## 本次改动（报告层级截断 A5）

状态：2026-12-06 首轮完成；**2026-12-12 复核修复（第二轮）完成**——独立验收新增的 5 个针对性用例首轮**全部失败**，本轮修完后独立 harness **原样复跑 85/85 全过**（其测试文件未改一行，仅替换业务代码副本）。已随 `8bebcae` 发布。无数据库结构变更；未改任务范围、用户归属、报告日期过滤、祖先骨架规则、预算与分页读取；同步与 SSE 共用的 `buildPrompt` 未分叉；报告调度与冷却未动；前端零改动。

- **问题**：`planTaskTree`、`renderTaskTree` 在 `depth > 6` 时直接 `return`——第八层及更深任务被**静默遗漏**（详情与跟进记录一并丢失），而任务创建侧没有七层业务限制；原 depth 上限同时兼任防环手段，直接删除会引入自环/祖先环死循环与栈溢出风险。
- **修复机制**：
  - **迭代遍历替代递归**：两处改为显式栈前序遍历——决策帧保留自己的子级游标状态（`PlanFrame`），弹出顺序与原递归完全一致（页面内逆序入栈），访问顺序、分页节奏、预算消费时序不变；渲染帧（`RenderFrame`）同理。栈帧在堆上，**任意深度不栈溢出**（50 层链实测）。
  - **按任务 ID 的访问状态防环**：`visitedPlan`（决策）与 `rendered`（渲染，跨根共享）每个 id 至多处理/输出一次——自环、祖先环、重复节点（含分页期间并发写造成的同 id 重复行）一经到达即终止该分支。
  - **容器判定轮次修复（测试暴露的第二处深层截断）**：`loadContainerIds` 沿父链上溯原限 **10 轮**，八层以上链条中距未完成任务 10 代之外的已完成祖先被误判出容器集 → 错误消费「已完成预算」→ 在第 31 层剪掉整条链，**连坐丢掉本应全量展开的未完成任务**。集合去重（`containers.add`）本就保证自然终止，轮次上限改为 `CONTAINER_WALK_MAX_ROUNDS=1000` 硬闸门；骨架内行走是纯内存零查询轮次，走出骨架的补查仍按批进行。
  - **缩进封顶**：`RENDER_INDENT_CAP=6`——详情/跟进行的空白缩进不再随深度膨胀（49 层实测 ≤14 空格）；父子关系由前序顺序（子紧跟父）与项目符号体现，深层结构仍可读。
  - **省略说明真实化**：预算裁剪沿用精确计数（「另有 N 条…」，来自决策遍历）；遍历中实际发生重复到达（环/重复行）时追加「任务层级数据异常…被省略后代的数量无法确定」——**没有遍历到的后代绝不虚报精确数量**。骨架 ≤5 轮、`UNFINISHED_CAP=80`、已完成预算（日30/周60/月100）、跟进预算、`NODE_PAGE_SIZE=500` 分页全部保留，未取消任何预算、未一次性加载全量任务。
- **改动文件**：`server/src/main/java/com/worktrace/report/service/ReportService.java`（plan/render 迭代化与访问集、缩进封顶、容器轮次、异常说明）、`server/src/test/java/com/worktrace/report/service/ReportPromptDepthTest.java`（新增 7 项，真实 MySQL）、`server/src/test/README.md`（覆盖说明与命令）。前端未改；`web/assets/`、`web/sso-bridge.html` 保持未跟踪不动。
- **测试结果（分层）**：
  - **真实数据库链路测试**（一次性容器随机库 `worktrace_prompt_test_<UUID>`，结束即删，非 `work_system`；反射调用真实 `buildPrompt`——同步/SSE 共用的数据准备+渲染全链路，**不是独立遍历工具测试**；只生成 Prompt，不调用付费模型）：`ReportPromptDepthTest` **7/7**——①**八层链**：8 个标题各出现一次且父先子后、最深层详情+2 条跟进进入最终提示词、统计完整、无省略说明；②**日期范围**：周期外非祖先不进清单、周期外祖先经骨架成链、深层详情照常渲染；③**范围与跨用户**：公司/个人互不混入、他人任务与跟进不进、跨用户父级 → 「父任务不在本范围」孤儿根；④**自环+祖先环**：`@Timeout(15)` 内终止、正常树不受污染、无虚假异常说明；⑤**重复节点**（代理在首次 children 查询注入同 id 重复行，模拟分页期间并发写）：同 id 只渲染一次、预算计数不被打穿、异常说明如实（数量无法确定）；⑥**50 层链**：终止不栈溢出、首尾与深层详情在场、详情行缩进 ≤14 空格；⑦**600 条已完成超预算**（跨 `NODE_PAGE_SIZE` 两页）：「另有 570 条」精确、第 31 条起不进清单、统计仍 600 条、提示词 <60KB、查询次数断言 30≤n≤60。
  - **全套后端**：**80/80**（TaskServiceTest 31 + InsightServiceTest 19 + TaskTreeLocksGuardTest 6 + TaskScopeTransactionTest 7 + TaskTreeConcurrencyTest 10 + ReportPromptDepthTest 7），`BUILD SUCCESS`，无跳过。
  - **浏览器验收：未做**（本轮未起浏览器）——报告 Prompt 链路为真实库函数级验证，不宣称浏览器级验收。
- **验证边界**：真实 MySQL 为一次性临时容器随机库，未连接 `work_system`/生产业务数据；未调用真实付费模型（止于 Prompt）；测试数据随库删除。
- **剩余限制**：祖先骨架 ≤5 轮规则保留——「周期外祖先尾巴」超过 5 代的部分仍按既有骨架规则截断（属骨架预算，非本次七层问题）；重复节点场景用代理注入模拟分页期间并发写，**真实并发写交错未做专项注入**；未做浏览器级 E2E 与生产发布。

### 复核修复（第二轮，2026-12-12：独立验收 5 失败用例）

独立验收在 `.tmp/a5-check-1212/`（自带业务代码与测试副本）以真实 MySQL 跑出 **80 过、5 挂**：`reviewPrunedDescendantsMustNotBeUndercounted`、`checkUnfinished`、`reviewCycleOmissionMustBeDisclosed`、`checkShape`、`checkDeepLeaf`（日志 `check.log`）。逐项根因与修复：

- **已完成省略少计（二，必修）**：`completedDropped` 数的是**被剪枝分支数**而非省略任务数——31 根 + 第31根下1子共32条、预算30，实省略2却报「另有 1 条」。改为**统计核算**：省略数 = 周期内统计（聚合，同用户同范围同日期）− 周期内已展开数 − 层级异常数；展开侧只数周期内节点（**排除仅作层级展示的周期外祖先**），与统计口径严格对齐。32→**2**、600→**570** 精确保留；差值中属于异常的部分由结构扫描分出，绝不拿分支数或全量差值冒充（**禁止将被裁剪分支数直接当省略总数**）。无法核算时才用非精确说明——本设计在有差值时必做扫描，两侧恒可精确。
- **未完成省略少计（三，必修）**：同上，81 根 + 第81根下1子共82条、上限80，实省略2却报「另有 1 条」。`unfinishedDropped` 同步改为核算口径；82→**2** 精确；80 条上限、日30/周60/月100 已完成预算全部**未动**；混合多层被剪子树按状态分桶各自精确、不重不漏（新测试 `mixedStatusMultiLevelSubtreeCountsBothBucketsExactly`）。
- **成环任务静默遗漏（四，必修）**：自环/互引环从任何根都不可达，**从根开始的 `visited` 集合根本碰不到它们**（首轮因此漏披露）。新增 `findUnreachablePeriodTasks` 结构扫描：周期内 `(id,parent_id,status)` 按 id keyset 分页加载（≤500 行/页，非全量详情）∪ 骨架并入图，入口条件与根分页同构（父为空或父不在图中），BFS 求可达集，**周期内不可达差集 = 层级异常**——与预算剪枝（结构可达但被剪）、日期过滤、骨架补拉、用户/范围隔离严格区分（这些根本不在扫描集合或仍在可达集）。命中时在最终 Prompt 追加：**「检测到部分任务存在层级异常，相关任务未能完整展开，生成报告时请勿推测缺失内容。」**（不虚构成因比例、不虚报精确数量）；正常任务照常生成；图 BFS 有界终止、无死循环/无限查询。原不合理断言 `assertFalse(p.contains("数据异常"))` 已按要求**替换为正向披露断言**（`层级异常`+`请勿推测缺失内容`，且不得伪装成预算省略）。
- **深层父子关系无法区分（五，必修）**：第三层起同项目符号同缩进，链式与兄弟结构 Prompt **逐字节相同**（`checkShape` 实测）。渲染时按前序分配报告内唯一稳定编号，行内携带 **`[T#][第N层][父级:T#]`**（如 `[T4][第4层][父级:T3]`）；同日并列排序补 id 决序保证编号跨运行稳定；**不复读完整祖先路径**（文本线性，仅父级一个编号）；父级编号只引用本报告已渲染节点（孤儿根父级在用户/范围外不引用，只留「父任务不在本范围」）；详情/跟进行紧随任务行归属不变、缩进封顶不变；输出要求新增**「[T#]/[第N层]/[父级:T#] 为层级结构标注，请勿在报告正文中输出」**。
- **1000 轮容器判定截断（六，必修）**：1032 层链（前1031已完成、末层进行中、全在周期内）首轮只展开 30 层、最深层丢失、误报「另有 1 条」——`CONTAINER_WALK_MAX_ROUNDS=1000` 硬顶使 1000 代之外的已完成祖先漏出容器集 → 错误消费已完成预算 → 第31层连坐剪链。**不改更大的固定数**：直接删除轮次上限，`containers.add` 集合去重保证自然终止（每 id 至多处理一次，轮数 ≤ 图节点数），骨架内行走纯内存零查询；补查带**节点集边界**（周期内 ∪ 骨架）——集外祖先从不被遍历渲染，不做无界深挖，批查询有界。完成后 1032 层全量展开、最深层带 `[第1032层][父级:T1031]`，「另有 N 条」类说明为零（全部展开，无一遗漏）。**保留**日期范围与祖先骨架业务规则（骨架 ≤5 轮未动）、游标分页 500、全部预算与 Token 上限、请求取消/冷却/并发/SSE。
- **性能与资源（七）**：未新增逐节点查询——结构扫描为 keyset 分页批量（有差值才触发，全展开路径**零额外查询**），容器行走去上限后反而消除深层链的补查轮；一次性全量详情/跟进仍禁止；既有「逐展开节点子级游标分批」架构未动。实测度量（见下）。
- **改动文件**：`server/src/main/java/com/worktrace/report/service/ReportService.java`（`buildPrompt` 省略核算+异常披露+输出要求、新方法 `findUnreachablePeriodTasks`、`loadContainerIds` 去轮次上限+节点集边界、`renderTaskTree`/`RenderFrame` 层级编号、排序 id 决序）、`server/src/test/java/com/worktrace/report/service/ReportPromptDepthTest.java`（7→**14**：更新2处冲突断言、强化50 层标签断言、新增 7 场景）、`server/src/test/README.md`。前端未改；`web/assets/`、`web/sso-bridge.html` 未纳入。
- **5 个失败用例逐项结果（修复后）**：
  | 用例 | 首轮失败原因 | 修复 | 复跑结果 |
  |---|---|---|---|
  | `reviewPrunedDescendantsMustNotBeUndercounted` | 报「另有 1 条」（实为 2） | 统计核算 → 精确 2 | ✅（官方对应 `completedBudgetOmissionCountsPrunedDescendantTasksExactly` 断言精确 2、禁 1） |
  | `checkUnfinished` | 报「另有 1 条未完成」（实为 2） | 同上 → 精确 2 | ✅（`unfinishedBudgetOmissionCountsPrunedDescendantTasksExactly`） |
  | `reviewCycleOmissionMustBeDisclosed` | 单自环清单全空无任何说明 | 结构扫描 + 异常披露 | ✅（`singleSelfCycleOnlyTaskStillDisclosed`） |
  | `checkShape` | 链式/兄弟 Prompt 完全相同 | `[T#][第N层][父级:T#]` 编号 | ✅（`chainAndSiblingStructuresProduceDifferentPrompts`，另断言第4层有无） |
  | `checkDeepLeaf` | 1032 层只展30、最深丢失 | 容器行走去固定轮次 | ✅（`thousandLevelChainRendersDeepestWithoutSilentLoss`） |
- **测试结果（第二轮，分层）**：
  - **官方真实 MySQL 链路**：`ReportPromptDepthTest` **14/14**（原7 + 新7：32 条精确省略 / 82 条精确省略 / 混合多层分桶 / 单自环披露 / 三节点环+正常树 / 链式 vs 兄弟结构 / 1032 层全量渲染）。原 7 场景（八层/日期/范围跨用户/自环+二环/重复节点/50 层/600 条）全部继续通过。
  - **全套后端**：**87/87**（TaskServiceTest 31 + InsightServiceTest 19 + TaskTreeLocksGuardTest 6 + TaskScopeTransactionTest 7 + TaskTreeConcurrencyTest 10 + ReportPromptDepthTest 14），`BUILD SUCCESS` 无跳过。
  - **独立 harness 原样复跑**（`.tmp/a5-check-1212`，**其5+7 用例一行未改**，仅刷新业务代码副本）：**85/85 全过**（Insight 19 + Report 12 + Scope 7 + TaskService 31 + Concurrency 10 + Guard 6），`BUILD SUCCESS`——首轮 5 失败已全部转绿。
  - **实测度量**：1032 层链 `sqlSelects=1038、elapsed≈10.8s、promptLen=71,325`（上界断言 ≤1100 次，线性长度 <300KB）；600 条超预算 `sqlSelects=39、elapsed≈260ms、promptLen=2,057`（断言 30≤n≤60、<60KB）。
  - **前后 Prompt 对比**（同一 harness 同用例，`check.log` vs `check-after.log`）：
    - 32 条预算：修复前 30 根 +「另有 **1** 条已完成…」→ 修复后 30 根（带 `[T#][第1层]`）+「另有 **2** 条已完成…」；
    - 单自环：修复前清单空、**无任何说明** → 修复后清单空 +「（检测到部分任务存在层级异常，相关任务未能完整展开，生成报告时请勿推测缺失内容。）」；
    - 1032 层：修复前 node-1…node-30 +「另有 1 条」即截断 → 修复后全链 node-1…node-1032 逐层 `[T#][第N层][父级:T#]`、无省略说明、最深层在场。
  - **浏览器验收：未做**（本轮未起浏览器）。
- **验证边界（第二轮）**：真实 MySQL 为一次性临时容器随机库（结束即删），未连 `work_system`/生产业务数据；止于 Prompt 不调付费模型；独立复跑只替换 harness 内业务代码副本、未改其测试文件。
- **剩余限制（第二轮）**：结构扫描在「存在未展开周期内任务」时执行（分页批量，最坏 O(周期任务数) 内存图）——极大周期且有省略时的扫描耗时未做专项压测；层级异常仅披露「存在」不给具体条数（按要求不虚报）；`[T#]` 编号跨两次独立生成不稳定（同一次报告内稳定，比较两次 Prompt 时须注意）；真实并发写交错、浏览器级 E2E 与生产发布仍未做。

## 本次改动（创建已完成任务补 finishTime A4）

状态：2026-12-05 本地修复与验证完成。已于 2026-12-06 随 `35b0f1c` 提交、推送并部署，详见本次生产发布验证。无数据库结构变更；未改任务范围、用户归属、任务树锁与事务行为；**未批量修改历史任务**。

- **问题**：`TaskService.create` 对 status=2 已强制 progress=100，但不写 finishTime——直接创建的已完成任务完成时间为空，首页完成走势（`Home.vue` 按 finishTime 本地日聚合）与洞察 `done_last7/done_prev7`（SQL 按 finish_time 边界）都会漏计这条任务。
- **修复**：create 在统一时间值 `now`（本就同时用于 createTime/updateTime）基础上，`status==2` 时 `setFinishTime(now)`——**完成时间与本次创建使用同一时间值**；进度强制 100 逻辑保持不变。待办/进行中/延期/缺省状态、以及**只传 progress=100 而未指定已完成状态**的请求 finishTime 保持 NULL，状态语义不变。`update` 的派生规则（首次转完成打戳、重复保存不刷新、移出完成清空）**未改动**。顶层与子任务走同一 create 路径均生效；用户归属、公司/个人范围继承、`TaskTreeLocks` 锁与 `@Transactional(READ_COMMITTED)` 均未触碰。
- **首页完成走势核对（不做无关重构）**：`Home.vue` 的 `trendData` 按 `dateKey(finishTime)` 对**当前范围已加载列表**逐日入桶（finishTime 为空不计），数据源 `loadTasks → fetchAllTaskRows(taskScope)` 已按范围过滤，范围开关切换即重载——**逻辑正确，统计代码零改动**；洞察侧 `done_last7/done_prev7` SQL 同样按 finish_time，创建补齐后自动纳入。核对结论：修复 create 即可让新建已完成任务计入正确日期与范围。
- **改动文件**：`server/src/main/java/com/worktrace/task/service/TaskService.java`（create 补 finishTime 派生）、`server/src/test/java/.../TaskServiceTest.java`（+8 函数级）、`server/src/test/java/.../TaskScopeTransactionTest.java`（+2 真实 MySQL 落库回读；测试 DDL 主键补 `AUTO_INCREMENT` 以支持 create 的自增插入）、`server/src/test/README.md`（覆盖说明）、`web/scripts/test-home-trend.mjs`（新增 3 项）、`web/package.json`（`test:home` 并入 `test`）。A2 改动（TaskList/test-log-drawer 等）与 A4 一并提交发布。
- **测试结果（分层）**：
  - **函数级（mock Mapper，无库）**：`TaskServiceTest` **31/31**（23→31，+8）——创建组 5 项（建成已完成：finishTime=createTime 且进度 100、INSERT 实体同步；状态 0/1/3 与缺省 NULL；仅 progress=100 → 状态仍 0 进度 100 且 NULL；子任务同样打戳且范围继承）+ update 回归 3 项（首次转完成打戳+强制 100、重复保存实体不写 finishTime 且 SQL SET 不含该列、移出完成走 wrapper SET 清空）。
  - **真实数据库（一次性容器随机库 `worktrace_scope_test_<UUID>`，结束即删，非 `work_system`）**：`TaskScopeTransactionTest` **7/7**（5→7，+2）——新增两项**查库回读**：①建成已完成（顶层+子任务）`finish_time IS NOT NULL AND finish_time = create_time`，缺省/进行中/延期/仅 progress=100 均 `finish_time IS NULL`；②更新路径首次打戳真实落库、重复保存两次查询值相等（不刷新）、移出后库与回读实体均为 NULL。全套后端（TaskServiceTest + TaskScopeTransactionTest + TaskTreeConcurrencyTest + TaskTreeLocksGuardTest + InsightServiceTest）**73/73**（原 63 + 单测 8 + 真实库 2，实跑 `Tests run: 73, Failures: 0, Errors: 0`）。
  - **前端（函数级，AST 抽取 Home 真实逻辑）**：`test:home` **3/3**——finishTime 本地日期入桶（今天/昨天/前天各计 1、空 finishTime 不计）、按当前范围 `loadTasks` 后新建已完成计入今天且只统计该范围列表、切换范围后旧范围完成不串入。全套 `npm run test` **62/62**（focus 11 / scope 10 / save 16 / logs 22 / home 3）；`vue-tsc --noEmit` 与 `npm run build` 通过。
  - **浏览器验收**：**未做**（本轮未起浏览器）——首页走势为函数级测试 + 真实库落库回读的组合验证，不宣称浏览器级验收。
- **历史数据处理边界**：**不批量修改历史任务、不猜测缺失的完成时间**。存量 status=2 且 finish_time 为空的历史行保持原样；若业务确认要修，建议单独评估一次性回填（如按 create_time 回填并先备份、逐用户核对完成走势影响）——本轮不执行、不提供自动回填 SQL。
- **验证边界**：真实 MySQL 测试跑在一次性容器随机库（结束即删），未连接 `work_system`/生产业务数据；未调用付费模型；A4 未做浏览器级 E2E；生产发布仅验证产物、健康与未登录访问保护，未执行生产任务写入。

## 本次改动（跟进抽屉串任务显示 A2）

状态：2026-12-04 本地修复与验证完成（含同日复核发现的**三遗漏补修**，见下方专条）。已于 2026-12-06 随 `35b0f1c` 提交、推送并部署，详见本次生产发布验证。本次无数据库变更、无后端改动（用户归属与任务范围校验本就在服务端 GET/POST/DELETE 上，未削弱）。

- **问题**：`TaskList.vue` 跟进抽屉的 `openLogs/loadLogs/addLog/removeLog` 回调不校验上下文——快速切换任务（A→B）时 A 的读取晚返回会把 A 的记录写进 B 的列表、抢清 B 在途的加载态；`addLog` 成功后无条件 `push` 并清空草稿，会把旧任务记录插入当前列表、清掉用户请求期间继续输入的内容；无提交防重，连点产生重复记录；`removeLog` 成功回调直接改列表不区分当前抽屉；读取失败无状态，失败被伪装成「暂无记录」空态。
- **修复机制**：
  - **抽屉版本 `logEpoch`**：每次 `openLogs` 递增（覆盖 A→B、A→B→A、关闭后重开同任务——同任务重开也换代）。所有回调（读取成功/失败/finally、新增成功/失败/finally、删除成功）先过 `isLogCtxCurrent(epoch, taskId)` = 抽屉仍打开 && 版本一致 && 任务 ID 一致；不匹配即整段丢弃——不写列表、不动草稿、不动 loading/saving、不弹提示。
  - **打开即清**：`openLogs` 同步清空上一任务的 `logs`、`logsError`、重置 `logForm` 与 `logSaving`，新读取立即置 loading——旧记录没有展示窗口，也不再有旧错误/旧草稿/旧提交状态残留。
  - **新增冻结与防重**：提交时冻结 taskId/logType/content；成功回调仅在当前上下文才 `push`，且仅当草稿仍等于提交内容才清空（请求期间继续输入不被旧成功抹掉，类型选择也不动）；`logSaving` 同步置位 + 按钮 loading，提交期间重复点击只发一次；失败明确提示「跟进保存失败，草稿已保留」且草稿原样保留、可立即重试。
  - **读取与增删交错对齐**：本次打开内的 `sessionAdded`/`sessionRemoved` 记录本地已确认的增删；迟到的读取快照先按 `sessionRemoved` 过滤、再把服务端快照中缺失的 `sessionAdded` 补回——旧列表快照既抹不掉刚保存的记录，也放不回已删记录。删除回调按「抽屉仍打开且同一任务」才动列表（同任务重开也按 id 过滤，防服务端已删记录因迟到读取重现），「已删除」提示只在版本也匹配时弹；跨任务的新抽屉完全不受旧删除回调影响。
  - **读取失败态**：新增 `logsError` + el-alert「跟进记录加载失败」+ 重试按钮，失败不再伪装成空态；打开/切换时同步清除。
- **复核补修（三遗漏，2026-12-04 第二轮）**：
  - **同 ID 重复显示**：POST 已在服务端提交但响应未到时，GET 可能先返回包含该新增记录的列表，随后 POST 成功回调再 `push` 同一 id 就出现两条。修复：`addLog` 推入前按 id 查重（列表已含或已被确认删除则不再追加），`sessionAdded` 记录同样按 id 唯一；`loadLogs` 合并本就按 id 去重——正常时间线顺序（服务端序）不变，重复只去不重排。
  - **已删记录被补回**：原合并顺序「先滤 `sessionRemoved`、再补 `sessionAdded`」会把「本次打开后新增、随后又删除」的记录从新增缓存里重新加回。修复：**删除优先于新增缓存**——补回循环对 `sessionRemoved` 中的 id 直接跳过，`addLog` 推入前也查 `sessionRemoved`；确认删除后任何迟到读取都不得让记录重现。跨任务、关闭重开、删除失败（失败不写 `sessionRemoved`）保护全部保留。
  - **改类型后草稿被清空**：成功回调原来只比对 content，请求期间仅改类型也会被清空草稿。修复：**`logType` 与 `content` 双字段都仍等于提交时冻结值才清空**；只改类型、只改内容、两者都改一律保留当前草稿；提交体始终使用发起时冻结的值。
- **改动文件**：`web/src/views/TaskList.vue`（抽屉状态、五个函数与模板——保存按钮 `:loading`、失败 alert、三遗漏修复）、`web/scripts/test-log-drawer.mjs`（18 项 + 复核补修 4 项 = 22 项）、`web/package.json`（`test:logs` 并入 `test`）。未改后端；`web/assets/`、`web/sso-bridge.html` 保持未跟踪不动。
- **测试结果**：`test:logs` **22/22**——打开即清、A/B 读取乱序（A 先回不抢 loading、B 先回后 A 迟到仍丢弃）、旧读取失败+finally 不抢不清当前抽屉、当前读取失败才标错且重试恢复、当前成功后旧迟到失败不标错、A→B→A（旧版本同任务响应丢弃）、关闭后重开同任务、新增期间切换任务（同断言覆盖记录/草稿/加载/提交四态 + 请求体冻结）、新增期间继续输入（内容与类型都保留）、新增成功正常清草稿、新增失败保留草稿+明确提示+可重试、防重复提交（连点只发一次、只落一条、完成后可再发）、读取晚于新增（快照不抹新记录）、删除与读取双向交错（已删不重现/删除成功后移除）、删除跨任务（不动新列表不弹提示）、删除期间关闭重开（同任务仍过滤、过期不弹提示）、删除失败（列表草稿加载全不动）；**复核补修新增 4 项**——a) GET 先含新增、POST 后到 → 同 id 只显示一次且保序；b) 先增后删、旧 GET 最后回 → 已删不被补回；c) 删除失败 → 记录保留、不写已删缓存、重试读取仍可见；d) 保存期间只改类型/只改内容/两者都改 → 草稿全保留且提交体为冻结值（e) 草稿未改正常清空由既有用例覆盖）。**阴性对照两轮**：第一轮 `isLogCtxCurrent` 恒 `true` → 7/18 失败；第二轮同时回退三处补修 → **恰好 a/b/d 三场失败**（19/20/22），还原后 22/22。全套 `npm run test` **59/59**（focus 11 / scope 10 / save 16 / logs 22）；`vue-tsc --noEmit` 与 `npm run build` 通过。
- **浏览器级 E2E（2026-12-04，ego-browser 真实页面补验）**：本地 `localhost:5174`（Vite dev）+ `127.0.0.1:8080` + 隔离本地库；用 CDP `Network.emulateNetworkConditions` 加 1500ms 延迟制造真竞态（**金丝雀请求实测 1538ms 确认生效**；该延迟不跨 ego 调用保留，必须与竞态同轮设置），页面内 40ms 采样器逐帧抓「标题×记录×加载态」。结果——①**关 A 开 B 真竞态**（A 读取响应晚于关闭到达，理想窗口）：B 标题下 182 个采样 **0 条污染**，B 自己的加载态完整保持、终态正确；②**A→B→A 连开**：B 段 12 采样 0 污染，终态 A 恰好 2 条**不翻倍**；③**防重连点 + 在途继续输入**：双击保存只落 1 条（DB 核对），请求期间输入的第二版草稿完整保留，成功后仅清提交时内容；④**新增期间切换**：切到根任务后其抽屉只有自己原有 2 条（新记录不串入），重开子任务两条新增各恰好 1 条；⑤**UI 删除** 2 条测试记录 → DB 恢复基线（总计 2、仅 task8 有）。登录、展开树、抽屉开关全部真实点击；**测试数据已全部清理**。
- **验证边界**：单测为 AST 抽取组件真实函数在 vm 中执行（与 `test:save`/`test:scope` 同一技法），网络为可控 Promise 按指定顺序 resolve/reject——测的是接线后的完整回调路径而非独立守卫函数；**复核补修的 a–e 场景是函数级测试，不是浏览器验收**——上一轮浏览器 E2E 没有覆盖「同 id 双路径」「先增后删的迟到 GET」「改类型草稿」这三个交错，不据本轮函数级测试宣称浏览器行为已验。此前浏览器 E2E 为**本地单浏览器单客户端**，未做多标签并发、未在浏览器触发读取失败 alert、未做视觉走查；未连生产业务库、A2 未改后端；合并 A4 后后端 73 项通过。已于 2026-12-06 发布，未在生产复验抽屉业务操作。
- **剩余限制**：三遗漏补修未经浏览器复验（仅函数级测试）；失败 alert 为新增 UI，未做视觉走查；抽屉内没有手动「刷新」按钮，交错对齐只覆盖打开时那一次读取与失败重试；跨客户端（多标签）并发增删的最终一致仍依赖下次读取；`sessionAdded`/`sessionRemoved` 每次打开重置、不跨打开保留（重开走服务端新快照）；`logSaving` 期间禁止再次提交（含修改后重交），须等在途请求结束。

## 本次改动（快速编辑保存覆盖 A1）

状态：2026-12-04 10:04:46（Asia/Shanghai）已完成提交、推送和部署。应用源码 `ae0ba6a793c4258e238744be35c55645dae7e375`；服务健康和前后端产物校验通过，本次无数据库结构迁移。

- **问题**：`TaskList.vue` 的 `persistDiff` 用 `Promise.all` 并发保存且每次提交整行字段——同一任务的旧请求晚完成会把后一次修改覆盖回旧值（A1 已复现：页面显示高优先级、库里存成低优先级）；保存失败一律整页 `loadTasks()`，会清掉其他行与用户随后输入的未保存修改；成功提示不区分部分失败。
- **保存顺序（按任务串行、任务间并发）**：新增保存协调状态 `pendingSaves`（每任务待保存字段合并）、`saveChains`（每任务 Promise 串行链）、`failedSaves`（失败徽标）。`persistDiff` 仍由原有调用链驱动（内联编辑、勾选派生、批量、删除后父级漂移），流程改为：逐字段 diff → 合并进 `pendingSaves`（同一字段后来者覆盖先前者，连续修改以最后一次为准；不同字段各自保留）→ 按任务入队串行发送，不同任务并发。请求体在**发送时定格**且只含待保存字段（补丁）：未提交字段服务端按 NOT_NULL 保留原值；`planDate` 被清空时带 `clearFields:['planDate']` 显式声明——后端 `TaskUpdateReq.clearFields` 白名单 planDate/actualHours，白名单外字段名或「既给值又清空」一律 400（区分「未提交」与「明确清空」，即 A3 的前端侧基础）。
- **确认与失败恢复**：确认时只清除**与已发送值相等**的字段——飞行期间用户又改过的值仍留在待保存，不被误标为已保存；回调只回写服务端派生的 `finishTime`，不覆盖用户随后输入。失败**不再整页重载**：字段原样保留、行上出现「未保存」徽标（点击立即重试，或下次编辑自动合并重发），提示由 `persistDiff` 汇总数 + request.ts 原因给出；成功提示（完成/重点/批量/删除）仅在全部保存成功时出现，部分失败单独提示未保存项数，不把前端 `Promise.all` 当作数据库事务。保存回调携带 `epoch=scopeVersion`：切换公司/个人范围后旧回调不改新范围列表、不动选中与编辑状态；回读时 `reapplyPendingSaves` 把未保存字段落回同 id 行，恢复视图不丢草稿。
- **复核遗漏修复（2026-12-03）**：原方案仍会在「保存请求发出 → 列表读取旧值 → 保存成功并清理待保存字段 → 旧列表晚返回」时把页面恢复成旧值。现在每次 PUT 成功递增本地 `confirmedSaveVersion`；一次全量列表读取（包含全部游标页）跨越成功写入时，丢弃该份快照并重新读取，直到读取期间没有新确认，再恢复仍待保存的字段。每次返回先检查最新加载守卫，范围切换或新加载会终止旧读取的重试。未修改字段和完成时间仍采用重新读取的服务端值，不永久缓存已保存字段。
- **补充验收**：`test:save` 从 11 项扩为 16 项，新增旧列表晚返回、连续保存跨越两次回读、回读时仍有更新草稿、重新回读中切换范围后旧请求成功/失败共 5 项；全部通过。临时仅禁用版本校验，新增测试即因标题回退失败（阴性对照）；临时脚本和日志放在忽略的 `.tmp/audit-save-20261203/`。本次补修只修改前端逻辑和测试；后端沿用同日核查通过的 63 项结果（无跳过，含 15 项独立 MySQL 测试），未访问或写入生产数据。
- **行为保留**：父子状态/进度派生（`setLeaf`/`syncParents`）、重点标记、完成时间派生、任务范围规则、用户归属校验与任务树并发修复全部未动。**未引入版本号/乐观锁**（无数据库迁移）：单客户端内的保存顺序由串行队列保证，跨客户端并发仍为后写覆盖（与现状一致）。
- **改动文件**：`web/src/views/TaskList.vue`（逐字段快照、保存协调器、徽标与提示守卫、回读重放、保存确认版本校验）、`web/scripts/test-save-order.mjs`（新增 16 项）、`web/scripts/test-task-scope.mjs`（harness 适配）、`web/package.json`（`test:save` 并入 `test`）、`server/.../dto/TaskUpdateReq.java`（clearFields）、`server/.../service/TaskService.java`（applyClearFields 白名单校验）、`TaskServiceTest`（+3）、`TaskScopeTransactionTest`（+2 真实 MySQL 回读）。
- **剩余限制**：跨客户端（多标签/多设备）并发编辑仍可能互相覆盖（未做版本校验）；这里的本地保存确认版本不是后端乐观锁。列表读取期间持续有保存成功时会重新拉取全量数据并延长加载，未做该交错下的大数据量性能测试。「未保存」徽标是行级而非字段级；串行队列只覆盖本页面发起的保存，绕过页面的 API 直调不受此协调；`clearFields` 仅开放 planDate/actualHours，其他列要支持清空需扩白名单。

### 本次生产发布验证（2026-12-04，快速编辑保存 A1）

- `ae0ba6a` 已推送 `github/master`。发布使用 `deploy/publish.sh`；前后端构建（包含 TypeScript 检查）通过，上传 Jar MD5 `6c4a6a137fbe17c9da66236ffe6ed399` 与本地一致。此次构建使用 `-DskipTests`，测试证据来自 2026-12-03 的后端 63 项、前端 37 项，测试后应用源码未再修改。
- 首次执行在前端归档处因本机 `WT_TMP_LOCAL=/cygdrive/d/...` 路径不兼容失败，尚未重启服务；已将落盘 Jar 恢复为发布前备份，再以 `WT_TMP_LOCAL=/d/myWork/WorkTrace/.tmp/release-save-20261204` 重跑六步部署成功。后续在当前 Bash 环境使用 `/d/...`，不要使用 `/cygdrive/d/...`。
- `worktrace.service=active`，启动时间 `2026-12-04 10:04:18 CST`；10:04:46 核对健康接口 `{"status":"UP"}`。后端 SHA256 `8fd275dc303ee54c2d7534417351f75285601d9a07986a8fb5fbd22ff672792e` 与本地新 Jar 一致。
- 线上前端全部 **15 个文件**的文件集合和逐文件 SHA256 均与本地 `web/dist` 一致；公网首页读取校验也一致。`index.html` SHA256 `fb2ab5d257cb6f8b74603adc076a6e92fd216ab04955d2d1e7d8868827180f05`，入口 `/assets/index-BgK8G97Y.js`，任务页 `/assets/TaskList-rQwz-2rp.js`。浏览器保留旧页面时使用 `Ctrl+F5`。
- 公网未登录访问 `/api/tasks/scroll` 返回 **401**。本轮未进行登录后的页面操作、生产任务写入或真实 AI 调用；不将产物一致视为生产并发行为已实测。无 SQL 迁移。
- 发布前同版前后端备份：`/home/ubuntu/worktrace/backups/save-release-20261204/`。旧 Jar SHA256 `50404ef1ca11747ea88bb0768d6018a65fb8e49b8cf7f060b63900b02be8e85d`，`web.tar.gz` SHA256 `69b9ac129c98039e6cbbd42c845b26024ddc358a5f87582516ae8c7bbb4e1f1e`；gzip 完整性检查通过。日志与本地只读核验结果位于忽略的 `.tmp/release-save-20261204/`。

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

### 初次复核（2026-12-03，快速编辑保存 A1，旧列表补修前）

- **后端测试 63/63**：`TaskServiceTest` 23（含 clearFields 生成 SET NULL、白名单外字段 400、既给值又清空 400）+ `InsightServiceTest` 19 + `TaskTreeLocksGuardTest` 6 + `TaskScopeTransactionTest` 5（真实 MySQL 回读：未提交字段保留、clearFields 只清声明列、校验失败不写库）+ `TaskTreeConcurrencyTest` 10，`BUILD SUCCESS`、退出码 0。运行方式见 `server/src/test/README.md`。
- **前端测试 32/32**：`test:focus` 11 + `test:scope` 10 + 新增 `test:save` 11。`test:save` 运行组件**真实保存逻辑**（`persistDiff`/`commitField`/`toggleDone`/`loadTasks`/`switchScope` 经 AST 抽取执行，网络为注入的可控 Promise，按 resolve/reject 顺序固定交错，不依赖 Mock Mapper 与固定 sleep）：先标题后优先级的排队与补丁断言、同字段连续修改合并取最后一次、前次失败后次仍待保存并合并重发、后次失败不误报全部成功、在途切换范围成功/失败两路旧回调隔离、在途回读落回草稿、回读后徽标重试、父子派生多行单行失败按行反馈、不同任务并发互不影响、清空提交 clearFields。`vue-tsc --noEmit` 与 `npm run build` 通过。
- **边界**：未连接生产业务库、未读取其他项目凭据、未调用真实 AI；真实 MySQL 为本机临时容器随机库（结束即删）。未做浏览器级 E2E、跨客户端并发实测与生产量级验证。

### 此前复核（2026-12-02，任务树并发一致性）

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

本次 A2/A4 回退使用 `/home/ubuntu/worktrace/backups/a2-a4-release-20261205/` 内的同版 Jar 与前端备份，恢复后重启 WorkTrace 并核对健康和页面。无数据库迁移，无需回滚数据库；回退会重新引入跟进抽屉竞态及直接创建完成任务缺少完成时间的问题。

发布脚本保留最近三份后端 jar；只有重启后的健康检查失败分支会自动恢复 jar，前端不会自动回退。前端发布阶段失败也不会自动回退。

此前 A1 发布回退使用 `save-release-20261204` 同版前后端备份；没有数据库迁移，无需恢复数据库。恢复 Jar 与前端目录后重启 `worktrace`，核对健康及页面。回退会重新引入快速编辑保存覆盖、旧列表回退与日期无法显式清空的问题；不会撤销此前的任务树并发修复。

此前任务树并发修复的回退使用 `tree-lock-release-20261202142650` 同版前后端备份；该历史版本回退会重新引入当时的任务树并发风险。

更早的任务双范围数据库备份见上方「上一轮：任务双范围」记录。若回退到不支持范围字段的更早版本，需评估个人任务在旧版列表/报告中混用的影响；优先保留新增列，不要自动 DROP 列或整库覆盖，不要覆盖其他应用目录。额外备份独立于脚本的三份 jar 保留策略，确认版本稳定后可手动清理。

## 后续事项

以下为 2026-12-02 重新分析后的优化事项，实施状态更新至 2026-12-04，不包含此前已发布的任务树并发与级联删除事务修复。后续提示词按项提供、实施后逐项复核。

| 编号 | 优先级 | 待办与现有证据 | 修改方向 |
|---|---|---|---|
| A1 | 高 | ✅ 2026-12-04 已提交、推送并发布 `ae0ba6a`：按任务串行队列 + 字段级补丁 + 失败保留重试，并补齐旧列表覆盖已确认修改的保护；`test:save` 16 项与后端清空语义测试通过，详见「本次改动（快速编辑保存覆盖 A1）」 | 原修改方向已落地；跨客户端版本校验未引入，剩余限制见该节 |
| A2 | 高 | ✅ 2026-12-06 已提交、推送并发布 `35b0f1c`：抽屉版本 `logEpoch` + 任务 ID + 开启状态三重校验，打开即清，新增冻结/防重/失败保草稿，读取与增删交错对齐；同日复核补修三遗漏（同 id 唯一 / 删除优先于新增缓存 / 草稿双字段校验）；`test:logs` 22 项（两轮阴性对照：7 失败、三遗漏回退恰 3 失败）与全套 59 项通过，另有首轮 ego-browser 慢网竞态浏览器 E2E（未覆盖三遗漏交错），详见「本次改动（跟进抽屉串任务显示 A2）」 | 已发布；三遗漏未浏览器复验，产物与健康验证通过 |
| A3 | 中 | 原日期无法清空问题已随 A1 发布：前端 clearFields 声明与后端 SET NULL 路径、真实 MySQL 回读已通过；逾期统计尚未专项核对 | 补充日期清空后的逾期统计回归，不重复实现已发布的清空路径 |
| A4 | 中 | ✅ 2026-12-06 已提交、推送并发布 `35b0f1c`：create 在 status=2 时用本次创建统一时间值写 finishTime（进度 100 不变），其他状态与仅传 progress=100 保持 NULL；update 派生与首页/洞察统计核对后零改动。`TaskServiceTest` 31、真实 MySQL 回读 `TaskScopeTransactionTest` 7（+2 落库断言）全套后端 73、前端 `test:home` 3 全套 62 通过，详见「本次改动（创建已完成任务补 finishTime A4）」 | 已落地；历史行不回填（建议另评估），浏览器业务验收未做，发布产物与健康验证通过 |
| A5 | 中 | ✅ 2026-12-12 复核二轮完成（**已发布 8bebcae**）：首轮 depth>6 迭代化+防环后，独立验收再揪出 5 失败——①省略少计（剪枝分支数冒充省略任务数）→ 改统计核算（周期内统计−周期内展开−层级异常），32→2、82→2、600→570 精确；②自环/互引环从根不可达、visited 发现不了 → 新增结构扫描（周期图 BFS）+ Prompt 层级异常披露（原 assertFalse(数据异常) 断言已替换）；③链式/兄弟结构 Prompt 相同 → `[T#][第N层][父级:T#]` 稳定编号+输出要求禁出内部编号；④1032 层链被 1000 轮容器判定截断 → 去固定轮次改集合去重自然终止+节点集边界，全链展开。`ReportPromptDepthTest` 7→**14/14**、全套 **87/87**、独立 harness **85/85**（原5用例一行未改），度量 deep1032=1038 查询/10.8s/71KB、bulk600=39 查询/260ms/2KB，详见 A5 节「复核修复（第二轮）」 | 已落地；骨架 ≤5 轮与全部预算保留，未做登录后浏览器验收 |
| A6 | 中 | ✅ 2026-12-06 首轮 + 2026-12-13 二轮（A6r2）+ 2026-12-13 三轮（A6r3）+ **2026-12-13 四轮（A6r4）完成**（**已发布 8bebcae**）：A6r2 完成结构索引批量载入消 N+1、三阶段预算管线、关键任务公平预留、estimateTokens 按码点、模型上下文统一预算、SSE 活性探针、跟进跨批全局公平；A6r3 修复独立验收 4 失败用例（空白跟进窗口排名前 SQL 过滤、同刻决胜改跟进 id 降序、详情按实际渲染成本动态分配、`ReportTokenBudget`/`budgetFor` 统一预算按本类型 max_tokens 扣减开销只计一次）+ 第七节同步/SSE 真实请求链路验证；**A6r4 修复最后一项——输入预算下限不再自动放大**（`budgetFor` 原把正数 <2000 钳到 2000，配置 100 实际按 2000 发送；改为 400「报告输入预算过小」直接拒绝，缺失/0/负回退默认、2000/2001 允许、模型可用 1999 拒/2000 允许，同步 400 + SSE 同文案 error + AI=0 + 落库 0 + 无残留，恢复预算后正常生成）；测试 Depth 27→**38**、ContextBudget 12→**19**、SseFlow 4→**12**，全套 **153/153**；性能 600 条 6 次 SQL/54ms、1032 层 14 次/191ms（SQL 与基线逐项一致，≤20/≤30 上限全满足） | 已验收并发布；**冷却检查原子化未做（本任务未要求）**，未做登录后浏览器验收 |
| A7 | 中 | 首页全量加载与重复扫描：近 90 天走势逐日过滤全部任务；索引优化尚无生产执行计划验证 | 提供同用户同范围的聚合统计接口；结合 EXPLAIN 评估范围/游标组合索引，保留完整加载正确性 |
| A8 | 低 | 前端体积：现有构建入口约 1277kB、首页约 529.5kB，均为未压缩体积；组件与图标全量注册 | 评估按需引入和拆包，比较构建体积与实际加载效果 |
| B1 | 高 | ✅ 2026-12-13 已发布 `fb6e398`，删除测试 43/43，前端 105/105，详见 B1 节 | 补修场景未复跑浏览器，线上仅做只读验证 |
| B2 | 中 | ✅ **2026-12-14 本地完成（未提交、未发布）**：`PUT /api/tasks/{id}/completion` 统一 5 个完成入口，服务端单事务级联后代+祖先（任务树锁、STATEMENT 一级缓存、链读 FOR UPDATE）；后端 186/186（新增 TaskCompletionTest 33）、前端 127/127（新增 test:completion 22）、type-check/build 通过、真实浏览器 E2E A–E 数据库核对通过，详见 B2 节 | 待发布验收：发布时前后端需同批更换（前端依赖新接口）；浏览器 E2E 在隔离临时环境执行，未在生产验证 |

代码入口：[任务保存与跟进抽屉](../web/src/views/TaskList.vue)、[任务字段写入](../server/src/main/java/com/worktrace/task/service/TaskService.java)、[报告准备与遍历](../server/src/main/java/com/worktrace/report/service/ReportService.java)、[首页统计](../web/src/views/Home.vue)、[前端组件注册](../web/src/main.ts)。

A1、A2、A4、A5、A6 均已实施并发布（见上方对应「本次改动」节；A2、A4 于 2026-12-06 发布，A5、A6 于 2026-12-13 发布）；**B1 已于 2026-12-13 发布 fb6e398**；**B2 已于 2026-12-14 本地完成（未提交、未发布，前后端需同批发布）**；下一项建议 A3（日期清空后的逾期统计回归）或冷却检查原子化（原 A6 行遗留）。父级派生状态涉及多行写入时，应明确部分失败及回读的处理方式，不能只验证单个字段的成功路径——B2 已把完成/取消的多行写入收进单事务（服务端派生、VO 确认），新增此类需求沿用同一模式。

尚待专项验证：

- 用户登录后对线上公司/个人任务、首页统计和报告范围进行只读回归；当前浏览器未登录，不能将 401 保护检查算作登录后页面验收。
- 任务删除与新增跟进记录并发，以及真实跟进表删除失败的回滚。现有树并发测试中的 `BizTaskLogMapper` 为模拟对象，不应据此宣称这两类真实日志场景已通过。
- 生产量级数据、多实例并发及连接池复用下的会话参数影响。当前 80 项后端测试不等同于这些压力/池化连接验证。
- 真实模型输出、主动刷新洞察及付费报告生成尚未专项验收；正常打开首页会请求洞察接口，执行前应明确验证范围。

保留的交互优化：首页“新增任务”和任务标题目前导航到任务列表，尚未直接打开创建窗口或定位指定任务；宽屏 KPI 装饰条不代表真实比例。历史八项优化的全部生产场景也未在本轮重跑。

## 历史沿革（上一轮：首页改进，已发布）

2026-11-26 10:18 发布成功（提交 `7ac2ce6`，jar SHA256 前缀 `5512f7d0`，备份见上方「上一轮」记录）：首页紧凑问候/统计区、今日聚焦排序与补位、AI 洞察真实统计+规则降级+缓存核对、README 同步。当轮验证：`test:focus` 11 项、`InsightServiceTest` 17 项、本地浏览器 1174/1366/900/390px 布局。此后已发布任务双范围及 2026-12-02 任务树并发修复，当前线上以本次最新发布记录为准。

## 2026-12-26 门户管理端联动（本地未发布）

LoginInterceptor 每次校验当前账号启用状态，禁用后即使清理 JDBC 会话失败也会拒绝访问。配套管理端允许重复清理，重新启用前先清理旧会话。部署前核对 15、16 号 SQL。Maven package 成功，86 项通过、104 跳过。临时 MySQL 8.4 与真实 JAR 验证双设备强退、对照隔离、禁用失败与重试通过。四应用授权、退出与六库结构恢复通过。未提交、推送或部署。

## 首页返回门户（本地验收）

Monevo 总览、WorkTrace 首页、织途 /home/、元气日常总览已加入“返回门户”原生链接。当前标签页跳转到同协议同主机的根地址，本机回环开发环境使用 5173。独立登录和门户登录共用入口，不调用退出或撤销授权，不携带业务参数。部分窄屏显示带无障碍名称的返回箭头。
三套 Vue 前端构建通过，元气日常 App.spec.ts 39/39。Chrome 使用模拟身份和接口对四套实际前端在 1440、390、320 宽度点击，12/12 到达预期网址，未使用真实账号或生产数据。截图见 D:/myWork/.portal-return-qa。未提交、推送或部署。

### 生产发布 nav-f1c4c72a（仅前端）
四应用已登录页面公共导航提供返回门户，包含织途 21 个页面（hub-return.js/css?v=1，sw.js v14）。门户上线 8 秒闲置靠边收起。仅部署，未提交推送，后续发布须保留本地改动及织途两个新增资源。未改业务库、后端及登录桥接。旧静态目录备份 /var/backups/myhub/nav-f1c4c72a，分别为 hub/money/work/travel/health。包及验证脚本位于 D:/myWork/.portal-return-qa。
服务端 120 文件 HTTP 校验一致，公网 37/37 关键文件一致。三套业务 Vue 构建通过，元气 App.spec.ts 39/39，复用已验证门户 dist。模拟身份和接口，本地 1440/390/320 首页及内页点击 24/24；公网真实静态页面 1440 首页、390 内页点击 8/8 到达 http://140.143.166.155/，观察到门户自动收起。未使用真实账号，未逐页真机验收。WorkTrace 任务页在 390 下文档宽度为 402，返回按钮可见可点。

### 导航发布后代码归档
本轮将已部署的全局返回门户导航及相关正式改动纳入 Git，保留原有生产前端。排除本地模拟数据、临时会话和旧构建产物。


### 2026-12-27 LifeDock 门户联调
新建任务弹出标题输入框，确认才创建，构建通过。仅接收本应用固定动作，消费后清理参数。Chrome 本地模拟接口通过。需与门户桥接同步发布，未提交推送或部署此应用。


### 2026-12-27 LifeDock P1 核心功能增强（本地）
门户消息和搜索通过 SSO 固定目标跳转至按个人或公司范围定位任务，打开跟进抽屉。Chrome 本地构建与模拟接口记录跳转通过，未执行生产真实账号测试。与门户、桥接文件同步发布，当前未提交或部署。


### 2026-12-27 LifeDock 第一阶段跳转发布 phase1-1798355635-r2
门户新建和任务定位发布，仅前端。WorkTrace 自身首页入口另列 B4。五站跳转已发布，未提交推送，未修改数据库、管理员后台或域名配置。线上按文件备份于 /var/backups/myhub/phase1-1798355635-r2，必要时由管理员执行其中 rollback.py 恢复覆盖文件并重启 myhub-sso。详细验收见 D:/myWork/myHub.md。

### 2026-12-27 第三阶段 B4
首页新增、标题及列表入口延续公司或个人范围。标题打开该任务跟进抽屉，取消新增不落库，确认后保留输入标题。合并处理门户及首页入口，导航参数只消费一次。npm test 共 137 项通过，生产构建通过，scripts/test-home-links.mjs 双范围 Chrome 模拟接口通过，门户 4 快捷及 11 路径回归通过。仅前端，不含接口和表结构变更。

## 2026-12-27 第四阶段核验

五站抽查 112 个文件均与线上一致。四个真实子应用在隔离库通过门户授权、重绑、会话撤销和禁用恢复验证。门户测试 187/187。本轮未重发站点。Windows 已校验两份备份，定时自然执行待观察。详见 D:/myWork/首页集合/docs/第四阶段验收.md。

## 2026-12-27 E1–G6 本地开发与分段验收

门户新增报告、记忆、定时简报、确认执行和用量统计。子应用桥接和页面增加前台时长采样。使用虚构账号完成四站业务写入、旅行费用去重、已读同步及授权回归。本机恢复 6 库 144 表通过。尚未提交、推送或部署。自然备份、真实站点验收与 AI 计费参数待核对。详见 D:/myWork/首页集合/docs/第五至七阶段验收.md。

## 2026-12-28　WorkTrace 文档同步与后续验收

本地业务代码基线 `5ae11bf`。更新根 README。公司与个人洞察独立，日周月报支持生成与保存。首次启动需检查 15 号迁移中的 status 和 last_login，Compose 默认只挂载至 12。

12 月 28 日已联合发布。历史隔离数据实测公司和个人洞察各 3 次均为 AI，日周月报已验证。相关回滚备份在 /var/backups/myhub/ai-9631a24-5ae11bf-127778c/backup。

核对空库迁移、任务定位、切换范围与报告保存。按历史状态复盘、AI 拆分任务、报告追问及局部改写尚待开发。 对应桌面《LifeDock-未闭环问题与分段验收记录-20261227》末尾的 AI 清单。

本轮只修订说明与交接记录，核对仓库配置和文档引用。未重跑业务测试、调用模型、检查实时生产状态或执行发布。

## 2026-12-28　第一阶段 A01–A05 本地实现

A02 新增按用户及请求号去重的个人任务创建接口。A04 新增任务状态事件、分页查询及门户统计。存量库先备份并按账号调整 17、18 号迁移，先上线工作服务再上门户。历史从触发器启用时开始，删除任务会清除相应历史。隔离 MySQL 任务测试 39 项通过，含重复提交、跨周状态、HTTP 日期绑定、跨账号和重复建表。另以 wt_app 实测授权后创建、完成、重开。 本次未调用真实模型，未修改生产库，未提交、推送或部署。前文待开发状态以本条为准。

## 2026-12-28　第一阶段真实四站联合回归

模拟 503 和已写入后 502，两种重试都只创建一条任务。真实接口完成、重开后在临时库模拟跨周，门户分日统计及真实模型重开时间回答通过。 使用本地临时数据库和虚构账号，测试服务及容器已停止。详见 D:/myWork/首页集合/docs/第一阶段四站联合回归-20261228.md。未提交、推送或部署。

## 2026-12-28　第一阶段生产发布结果

3290d10 已上线。17 号迁移已创建任务状态事件和请求去重表及两个触发器。现有账号具备所需库权限，未重复执行 18 号授权脚本。A02 重试不重复建任务，A04 可按周查看完成及重开时间。迁移前缺失的历史无法补回。

五站公网首页均返回 200，共核对 204 个发布文件。未进行生产登录或业务写入测试。回滚点为 /var/backups/myhub/phaseA-20261228-6c7c672，优先恢复程序并保留新增数据。A01 生产未启用。此前“未提交、推送或部署”仅指发布前的测试阶段。

### 2026-12-29　WorkTrace B05、B06 本地验收完成

- B05 新增 /api/assistant/split 和 /confirm。任务行指定父任务，预览仅发标题和目标，可改名、勾选、确认。五分钟一次性方案校验用户、会话、父任务范围和标题，使用原任务树锁与创建服务，事务失败整批回滚。预览保存在单实例内存中，重启后须重做。
- B06 新增 /api/assistant/report，新生成报告和历史报告都可追问、查看引用和改写选区。按已有周期条件读取同用户同范围的任务跟进，服务端校验引用，前端点击新开对应任务跟进。追问使用已保存报告，截断范围见 README。改写只发选区与要求，正文变化会使旧建议失效，预览后显式替换，手动保存传 expected 以拒绝陈旧覆盖。无数据库结构变化。
- 验证使用隔离 MySQL 8.4、虚构账号和真实 DeepSeek。修正新增测试嵌套 Mockito 桩后 Maven package 197 项全部通过，无跳过。npm test 137 项通过，类型检查与 Vite 构建成功，有大包提示。Chrome 实测只创建一项改名后的子任务，重复票据被拒。真实周报追问、点击来源打开正确任务跟进、局部改写保留手工首尾和空格、保存回读与陈旧写入拒绝通过。单独在临时库模拟第二条写入失败，核实同一父任务没有残留子项，故障触发器已清理。
- 未提交、推送或部署，未更改生产服务和生产库。发布需同时更新 WorkTrace 前后端，沿用服务端 AI 配置。

### 2027-01-01 · B05/B06 发布确认

12 月 31 日已完成 master 569fca2 推送和前后端发布，早期“未部署”仅描述当时阶段。隔离库真实模型及浏览器已验收子任务拆解、选择提交、防重复和周报追问改写。线上当时核对 17 个文件，旧 JAR 与静态站保存在 /var/backups/myhub/life-b03-b10-20261231/w。本轮首页 200、服务运行，未写入生产任务。管理后台 12 月 30、31 日的工作库 8 表结构隔离验证报 PUBLIC_KEY_RETRIEVAL_NOT_ALLOWED，仍需复验，见工作区 myHub.md。

### 2027-01-01 · 复验

第一阶段管理端修复后，工作库 8 表结构隔离恢复成功。第三阶段工作后端从 569fca2 重建，使用临时库完成门户授权、任务创建与续办、状态复盘、独立会话保留及改密重绑。此次工作仓仅更新交接，线上业务代码无需切换。
