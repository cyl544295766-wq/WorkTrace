# WorkTrace 发布交接

更新日期：2026-12-06（Asia/Shanghai）。本文件记录 **A2 跟进抽屉与 A4 创建完成时间**的生产发布；其后保留两项修复的实现与验证记录、**快速编辑保存覆盖（A1）**的交付与生产发布、**任务树并发一致性**、**任务双范围（公司任务/个人任务）**；首页改进与更早记录见文末沿革，历史八项优化的提示词和当时验证边界见根目录 `优化提示词与核实清单.txt`，历史结果不代表当前环境已重新验收。

## 接手速览

本次整理以当前仓库代码及最近一次实际发布记录为基线，不代表重新进行了一轮线上验收。时间均为 Asia/Shanghai。

| 项目 | 交接结论 |
|---|---|
| 分支与远端 | `master` / `github`；GitHub 仅托管代码，push 不会自动部署 |
| 已发布应用源码 | `35b0f1c0f3551eb60ab841bdf2eafe302e2f6e1f`（A2 跟进抽屉隔离与 A4 创建完成时间） |
| 本次发布前的交接提交 | `e8455f1`；发布后的文档单独提交，不代表另一次应用发布 |
| 最近发布验证 | 2026-12-06 01:08:41：服务 UP、jar 与前端全部 15 个文件校验一致，公网首页一致，未登录接口 401 |
| 访问入口 | <http://140.143.166.155:8081/tasks>，按现有 HTTP 部署 |
| 后端测试 | 73 项通过、无跳过：56 项单元测试 + 17 项真实 MySQL 事务/并发/字段语义/完成时间落库回读测试 |
| 前端测试 | 62 项通过（focus 11 / scope 10 / save 16 / logs 22 / **home 3**，save、logs、home 均运行组件真实逻辑）；`vue-tsc` 与构建通过 |
| 线上验证边界 | 本轮只读校验部署产物、服务健康和未登录访问保护；未做登录后页面或生产业务写入验收 |
| 本轮数据库变更 | 无结构变更；`14_task_scope.sql` 已在 2026-11-26 执行，范围迁移详见历史记录 |
| 回退备份 | `/home/ubuntu/worktrace/backups/a2-a4-release-20261205/`，包含本次发布前的 `app.jar`、`web.tar.gz` |
| 本次工作（A4 + A2） | **已提交、推送并于 2026-12-06 发布 `35b0f1c`**——线上产物与健康验证通过，详见「本次改动（创建已完成任务补 finishTime A4）」与 A2 节 |
| 建议下一项 | A4、A2 已完成发布；下一项建议 A3（日期清空后的逾期统计回归）或 A5（报告层级截断规则） |

接手时先核对 `git status`。`web/assets/`、`web/sso-bridge.html` 是原有未跟踪文件，本轮未提交；`.tmp/` 中的运行副本和验证脚本属于本机临时产物，不作为仓库交付依赖。

## 本次生产发布验证（2026-12-06，A2 + A4）

- 应用源码 `35b0f1c0f3551eb60ab841bdf2eafe302e2f6e1f` 已于 12 月 5 日推送至 `github/master`。当日部署命令因自动审批服务用量限制未执行；12 月 6 日正常审批恢复后，使用 `deploy/publish.sh` 六步发布成功。无需数据库结构迁移，未回填历史完成时间。
- 发布前验收：2026-12-05 后端 **73/73**（含独立 MySQL 17 项，无跳过）、前端 **62/62**、类型检查与构建通过。源码自验收后未改动；发布脚本以 `-DskipTests` 打包，未将跳过测试的构建当作测试证据。
- 服务启动于 **2026-12-06 01:08:20 CST**；01:08:41 核对 `worktrace.service=active`、健康 `UP`。后端 Jar SHA256 `8116d7c54631f75b650f4c07c3b916f6995fea278393da4c78c01d617e2d6e7b` 与本地一致。
- 线上前端全部 **15 个文件**的文件集合与逐文件 SHA256 均匹配本地 `web/dist`；公网首页与部署文件一致。首页 SHA256 `b787633202923f9362053fa32ab5f9bfd2dfe6a560d47dca12122b26bf193bc6`；入口 `/assets/index-DZXJVvT8.js`，任务页 `/assets/TaskList-e4hcwINF.js`。旧页面可用 `Ctrl+F5` 刷新。
- 公网未登录访问 `/api/tasks/scroll` 返回 **401**。未做生产登录后任务写入、抽屉竞态或完成走势浏览器验收，未调用真实 AI；不能将部署校验代替业务验收。
- 同版前后端备份 `/home/ubuntu/worktrace/backups/a2-a4-release-20261205/` 已在首次发布尝试前建立，12 月 6 日确认线上仍是该旧版后复用。备份 Jar SHA256 `8fd275dc303ee54c2d7534417351f75285601d9a07986a8fb5fbd22ff672792e`，`web.tar.gz` SHA256 `8a630e9822bbec2780aa9df3957fb68108c368ac2b33ffee5a12ab08c32f1ab9`；gzip 完整性检查通过。部署脚本另备份 `app.jar.bak-20261206010813`。
- 本地发布日志、逐文件清单和核验 JSON 位于忽略的 `.tmp/release-a2-a4-20261206/`；当前 Bash 的 `WT_TMP_LOCAL` 使用 `/d/myWork/WorkTrace/...`。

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
| A5 | 中 | 深层报告截断：`planTaskTree`、`renderTaskTree` 在 depth>6 时直接返回；当前任务创建没有对应七层业务限制 | 明确层级规则或改用访问集合防环，对裁剪提供说明；构造周期内八层任务验证 |
| A6 | 中 | 报告资源控制：Prompt 准备在线程池提交前，展开节点仍逐个查询子级，冷却为非原子的先读后写 | 将准备阶段纳入有界调度、评估分层批量读取，冷却检查改为原子操作 |
| A7 | 中 | 首页全量加载与重复扫描：近 90 天走势逐日过滤全部任务；索引优化尚无生产执行计划验证 | 提供同用户同范围的聚合统计接口；结合 EXPLAIN 评估范围/游标组合索引，保留完整加载正确性 |
| A8 | 低 | 前端体积：现有构建入口约 1277kB、首页约 529.5kB，均为未压缩体积；组件与图标全量注册 | 评估按需引入和拆包，比较构建体积与实际加载效果 |

代码入口：[任务保存与跟进抽屉](../web/src/views/TaskList.vue)、[任务字段写入](../server/src/main/java/com/worktrace/task/service/TaskService.java)、[报告准备与遍历](../server/src/main/java/com/worktrace/report/service/ReportService.java)、[首页统计](../web/src/views/Home.vue)、[前端组件注册](../web/src/main.ts)。

A1、A2、A4 均已实施（见上方对应「本次改动」节；A2、A4 已于 2026-12-06 发布）；下一项建议 A3（日期清空后的逾期统计回归）或 A5。父级派生状态涉及多行写入时，应明确部分失败及回读的处理方式，不能只验证单个字段的成功路径。

尚待专项验证：

- 用户登录后对线上公司/个人任务、首页统计和报告范围进行只读回归；当前浏览器未登录，不能将 401 保护检查算作登录后页面验收。
- 任务删除与新增跟进记录并发，以及真实跟进表删除失败的回滚。现有树并发测试中的 `BizTaskLogMapper` 为模拟对象，不应据此宣称这两类真实日志场景已通过。
- 生产量级数据、多实例并发及连接池复用下的会话参数影响。当前 63 项后端测试不等同于这些压力/池化连接验证。
- 真实模型输出、主动刷新洞察及付费报告生成尚未专项验收；正常打开首页会请求洞察接口，执行前应明确验证范围。

保留的交互优化：首页“新增任务”和任务标题目前导航到任务列表，尚未直接打开创建窗口或定位指定任务；宽屏 KPI 装饰条不代表真实比例。历史八项优化的全部生产场景也未在本轮重跑。

## 历史沿革（上一轮：首页改进，已发布）

2026-11-26 10:18 发布成功（提交 `7ac2ce6`，jar SHA256 前缀 `5512f7d0`，备份见上方「上一轮」记录）：首页紧凑问候/统计区、今日聚焦排序与补位、AI 洞察真实统计+规则降级+缓存核对、README 同步。当轮验证：`test:focus` 11 项、`InsightServiceTest` 17 项、本地浏览器 1174/1366/900/390px 布局。此后已发布任务双范围及 2026-12-02 任务树并发修复，当前线上以本次最新发布记录为准。
