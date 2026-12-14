# 任务范围回归测试

普通单元测试使用模拟 Mapper 和 HTTP 服务，不依赖数据库、不调用真实 AI：

```powershell
mvn '-Dtest=TaskServiceTest,TaskTreeLocksGuardTest,InsightServiceTest' '-DargLine=-Djdk.net.URLClassPath.disableClassPathURLCheck=true' test
```

`TaskTreeLocksGuardTest` 是无数据库的单元测试，覆盖 `TaskTreeLocks.guard` 的翻译边界：MySQL 1205 等待超时 / 1213 死锁（及 Spring 翻译出的锁类异常）→ 明确 429；非锁冲突的 `DataAccessException`（如唯一键冲突）原样抛出、不被包装成 429；业务异常直接透传。

`TaskScopeTransactionTest` 是可选的真实 MySQL 测试，默认跳过。它通过 Spring 事务代理和真实 MyBatis Mapper 验证：整树迁移、子任务拒绝、UPDATE 实际执行后抛出异常时整树回滚，普通更新的字段语义（未提交字段保留原值、`clearFields` 只清声明列为 NULL、清空校验失败不写库），以及 **A4 完成时间派生的真实落库回读**（创建即已完成 → `finish_time = create_time` 同源落库；缺省/进行中/延期/仅传 `progress=100` → `finish_time` 为 NULL；子任务同样适用；更新路径首次转完成打戳、重复保存不刷新、移出完成清成 NULL——断言均查库回读，不是内存对象）。测试固定连接 `127.0.0.1`，必须指定非 3306 的临时端口；创建随机 `worktrace_scope_test_<UUID>` 库，结束时删除该库，不使用 `work_system`。

`TaskTreeConcurrencyTest` 是同套环境变量与容器方案下的并发验收测试（随机库名前缀 `worktrace_tree_test_`，同样结束即删）。它用 CountDownLatch + Mapper 调用点暂停把并发交错钉死在危险窗口，共 10 个场景：新增子任务×整树迁移、不同层级新增×迁移、同树两次迁移、新增子任务×删父、不同用户/不同树隔离（收集前窗口）、**同用户与不同用户的无关树在「后代收集完成、未 UPDATE」窗口的新增不被阻塞**（依赖事务的 READ_COMMITTED：范围锁定读不加间隙锁，锁不泄漏到无关任务树）、**INSERT 阶段人为制造锁等待 → 明确 429 且无残留**、锁等待超时显式 429、删除中途失败整树回滚。每个场景都断言无孤儿任务、无跨用户父子、无父子范围不一致；等待原因由 `performance_schema.data_lock_waits` 条件轮询确认（不是固定 sleep）。三组阴性对照已验证测试非空跑：去掉行锁 → 4 个互斥场景失败；去掉 RC 隔离（回退 RR）→ 两个无关树场景失败（间隙锁卡 5s）；去掉 INSERT 的 guard → INSERT 场景失败（漏成非 429）。

`TaskCompletionTest` 是同套环境变量下的 B2 统一完成逻辑测试（**36 项**，随机库名前缀 `worktrace_completion_test_`，同样结束即删；`WT_SCOPE_MYSQL_TEST` 门控，默认跳过）。它用真实 MyBatis Mapper + Spring 事务代理 + 真实锁验证 `setCompletion`/`update`/`create`/`delete` 的单事务树派生，**不是 mock-mapper 模拟**——完成时间、最终状态、回滚与并发都查真实库回读。覆盖：叶子完成/取消（进度 100↔0、finishTime 打戳/置 NULL）、最后一个子任务完成→父自动完成、取消子任务→已完成父回退（进行中、进度=子任务均值封顶 99、finishTime 清空）、父完成向后代级联（已盖章的旧完成时间不被覆盖）、3/8/50/510 层链双向完成与取消（50 层验证显式栈遍历无栈溢出）、重复完成零写入（finishTime 不变）、再次完成盖新时间、已完成父新增未完成子→回退、删除最后一个未完成子任务→父完成（VO 断言 affected）、删除后剩余子集为空→**不**误完成、无关任务树零写入、手动 待办/进行中/延期 状态保留、普通字段更新不重算树（updateCount==1）、他用户 404、异常跨范围关联 400 与隔离、自环与祖先环限时不挂死、完成中途失败与新增中途失败整树回滚、并发 ×6（兄弟完成、完成×取消、完成×新增、完成×删除、完成×迁移、完成×改标题，用 Mapper 调用点暂停把交错钉死在锁窗口）、快速 完成→取消→完成、父先子后幂等、50 层大树性能（断言 SQL ≤15 且 <3s，`B2_METRICS completion50 sql=9 elapsedMs=58 affectedRows=50`）。测试 harness 显式设置 `local-cache-scope=STATEMENT`——与 `application.yml` 一致，避免 MyBatis 会话级一级缓存让同事务派生读命中加锁前陈旧值（该配置是 B2 并发正确性的必要条件）。

`ReportPromptDepthTest` 是同套环境变量下的 A5/A6 报告链路测试（随机库名前缀 `worktrace_prompt_test_`，同样结束即删）。它经反射调用 `buildPrompt`（5 参同步入口与 6 参带取消的 SSE 入口）——同步与 SSE 共用的数据准备+渲染全链路（统计聚合 → 骨架 → 批量结构索引 → 容器/不可达内存判定 → 决策遍历 → 明细分批 → 跟进分批 → **三阶段预算规划（成本测算 → 关键任务身份预留/公平分配 → 跟进全局公平选择 → 按实际渲染成本分配详情 → 只渲染保留项）** → 终检），不是独立遍历工具的单测；只生成 Prompt，不调用真实付费模型。SQL 计数用 **CountingDataSource**（DataSource 代理，统计准备期间任务+跟进+聚合全部语句并按类别输出，测试数据初始化不计入）；600/1032/700/10000 主性能场景**预热 1 次 + 重复 3 次取中位数与最大值**。**38 个场景**，分四组：

- **A5 保留（14）**：八层链（最深层任务/详情/跟进各一次、父先子后）、日期范围+祖先骨架成链、公司/个人与跨用户隔离（含跨用户父级→孤儿根）、自环+二环限时并披露层级异常、分页重复行注入（索引按 id 去重、同 id 只渲染一次）、50 层链缩进封顶与 `[第N层][父级:T#]`、600 条超预算（省略精确 570、查询上限）、32 条含被剪子任务（精确 2、禁报 1）、82 条未完成（精确 2）、混合多层被剪子树分桶精确、单自环独任务披露、三节点环+正常树、链式 vs 兄弟 Prompt 必须不同、1032 层全量渲染（**预算充足口径**：反射抬高 `promptInputBudgetDaily`，查询 ≤30、prep+build <3s）。
- **A6 首轮（9）**：700 层链批量结构（查询 ≤20、明细/跟进分批批次断言、跨批归属）、10000 条（结构批次≈分页页数、统计与省略精确、输出与耗时受控）、400 展开的跟进分批（单任务 3 条上限、同刻 id 降序稳定、全局 ≤30、跨批任务归属）、日/周/月输入预算（反射配置生效）+ 中英数 Emoji 混合文本、超长标题/详情/跟进字段截断、预算临界（充足零压缩 → 恰好容纳 → 减半触发压缩且深层关键任务与跟进保留、父级引用全部指向已写出编号）、准备期取消（6 参入口抛 `CancelledPromptException`、查询 ≤5、取消后可再生成）、同步与 SSE 入口 Prompt 逐字节一致、非法预算配置安全回退与拒绝（0/-5→默认正常生成；**A6r4：正数 50 → 业务异常 400「报告输入预算过小」**，异常发生在 buildPrompt 入口、先于一切数据准备）。
- **A6 二轮（4）**：`reviewKeyLeafDeepKeyTaskAndLogSurviveLowBudget`（独立评审用例移植：80 层链、前 79 层 60 字中文正文、第 80 层重点+关键跟进、预算 2000 → deep-0080 标题与 critical-log 跟进都必须在最终 Prompt）、`reviewLeavesNeverCountedAsAncestorCompression`（1 父 + 29 普通已完成叶子、预算 2000 → compressed 必须为 0、叶子绝不计为祖先压缩）、`logsGlobalFairSelectionBeyondBudgetDeterministic`（400 任务 ≥2 跟进批次、候选 44 > 全局预算 30 → 恰好 30 条不超发、重点任务旧日志保底、末批树序靠后的全局最新不丢、单任务多条旧日志不挤占他人、重复执行逐字节一致）、`multiKeyTasksFairAllocationWithHonestSkipCount`（充足预算 6 重点行+跟进全保 criticalSkipped=0；紧张预算 30 重点 → 展示数+跳过数=30 无静默丢失、明示披露跳过数、确定性）。
- **A6 三轮新增（11，含 4 个独立验收 audit 原用例移植）**：`auditBlankLogsBlankFilteredBeforeWindowRanking`（1 有效+3 更新纯空白、单任务上限 3 → 空白必须在 ROW_NUMBER 排名前过滤，有效跟进保留且只 1 条跟进行）、`blankLogWhitespaceVariantsAllFilteredValidKept`（8 种纯空白变体 `""/" "/\t/\n/\r\n/混合/NBSP/全角空格` 全过滤，内部夹杂空白的有效记录不误判、恰 2 条）、`hundredNewerBlankLogsDoNotCrowdOutThreeValid`（3 有效+100 更新空白 → 3 条全保留）、`auditTiedLogsSameTimeOrderedByLogIdDesc`（31 任务同刻跟进 log id 101–131、全局 30 → 保留 102–131 排除 101、恰 30 条、重复逐字节一致）、`tiedLogsFollowLogIdNotTaskIdWhenReversed`（任务 id 与 log id 完全反向 → 仍按 log id 决胜）、`tiedLogsAcrossBatchesStableAndDeterministic`（400 任务跨 ≥2 批、同刻、log id 反向分配 → 重要任务保底+按 log id 全局决胜+确定性）、`auditEmojiDetailsDynamicBudgetNoOverflow`（12 任务×30 Emoji、预算 2000 → 12 标题全在、est≤预算、详情从简披露且绝不虚报任务数量省略）、`mixedUnicodeDetailsActualCostWithinBudget`（中文长/英文长/U+20000 代理对/组合字符/Emoji/超长 详情按实际成本不超限、标题全在）、`auditDailyContextPrepAndFinalCheckUseDailyOutput`（4100 上下文日报 → 有效预算 2180、准备过、按日报 800 输出的终检过、任务 24 在——旧按月报 2200 口径会在此误拒）、`allBlankLogsProduceNoLogLines`（任务只有纯空白跟进 → 零跟进行、标题与尾部照常）、`detailShortfallKeepsAllTitlesWithOmissionDisclosure`（25 已完成×长详情@2000 → detailOmitted>0 确定发生、25 标题全留、只给「详情从简」说明、无任务数量/关键任务虚报省略、est≤预算）。

省略计数口径 = 周期内统计 − 周期内已展开 − 索引识别的层级异常，与分支剪枝数无关；输入预算/压缩标记（`已压缩`、`未完整展示`、`有 N 个重点或进行中任务…`）三类口径严格分列。测试内 `A6_METRICS` 行输出全链路 SQL 数（含 log/aggregate/skeleton/structure/detail 分类）、结构/明细/跟进批次数、预热后 3 次的中位数/最大耗时与 Prompt 长度（另有 `A5_METRICS` 历史输出保留于 600/1032 场景）。

`PromptEstimateTest` 是无数据库的纯单测（11 项）：`estimateTokens` 的 Unicode 口径——独立评审 reviewEmoji 移植（单 😀=4 Token）、null/空、100 连 Emoji=400、中英数半角标点混合精确值、罕见汉字 U+20000（代理对）、Emoji+ZWJ 组合（每码点 4）、百万级长文本不溢出不为负、`clip()` 截断点恰在代理对中间时回退一格不拆对、空白压平与长度上限、估算口径不声称「一定 ≥ 真实 Token」、`PROMPT_CHAR_HARD_LIMIT=250000` 独立存在。

`ReportContextBudgetTest` 是无数据库的纯单测（19 项）：模型上下文统一预算——默认 min(配置,63616)、配置超大钳到上下限、上下文 0/负回退 65536、Long.MAX_VALUE 不溢出、过小上下文/输出超容量/安全余量过大 → 400 明确业务错误（绝不放宽到超过模型容量）、输入预算 0/负三类型均回退默认（**A6r4：正数 <2000 不再钳到 2000，改为 400「报告输入预算过小，最低需要2000 Token…」明确拒绝且 verifyNoInteractions 证明未产生任何落库**）、`enforceFinalInputBudget` 正常通过/超限拒绝（错误信息不泄露 Prompt 内容）/上下文过小时明确报错/按完整 messages（system+prompt+消息封装）口径计数（原 12 项全部保留，其中 `CountsSystemAndMessageOverhead` 按允许的签名适配改 MONTHLY——其 2680 边界本就按月报输出 2200 推算，场景原样保留）；**A6r3 新增 4 项**：`enforceFinalInputBudgetCountsOverheadExactlyOnce`（6000 上下文日报可用 4080，恰好 4080 过、4081 拒——开销只扣一次，重复扣减会误拒）、`outputBudgetDiffersPerReportTypeInContextMath`（日/周/月 4080/3280/2680，差=输出差 800/600，证明按本类型实际 max_tokens 计算）、`fullMessagesExactlyAtContextLimitAndOneTokenOver`（系统预留置 0 后完整 messages 恰好=6000 过、+1 token 拒）、`illegalAndExtremeConfigsHandledSafely`（系统开销 70000>上下文→400、负数封装/余量钳 0 不反向放大、Long.MAX_VALUE 上下文+Integer.MAX_VALUE 配置不溢出）；**A6r4 修正 1 项 + 新增 3 项**：`invalidInputBudgetFallsBackButTinyPositiveRejected`（原「50 钳到 2000」断言改写：0/负三类型回退默认 + 正数 50 拒绝——400+文案+verifyNoInteractions 未落库）、`explicitPositiveBudgetBelowMinimumRejectedForAllTypes`（正数 1/100/1999 × 日/周/月 全拒绝，绝不放大）、`explicitBudgetAtOrAboveMinimumAcceptedForAllTypes`（2000 恰好生效、2001 按实际配置，三类型）、`modelAvailableCapacityBoundaryForAllTypes`（模型可用 1999 拒 / 恰好 2000 允许，按各类型输出 800/1600/2200 分别构造上下文）。

`ReportSseFlowTest` 是 **@SpringBootTest 真实 HTTP/SSE 集成测试**（12 项，同套环境变量，随机库前缀 `worktrace_sse_flow_`）：随机端口起完整 Spring 应用、真实注册登录拿 SESSION Cookie、真实 POST `/api/reports/stream-generate` 与 **`/api/reports/generate` 同步路径**；上游大模型为本机 JDK HttpServer mock（NORMAL 流式 / 非流式 JSON / FAIL 500 / HANG 挂起 + 调用计数 + **请求体落录 `lastAiRequest`**，绝不外呼付费 API）。原 4 项覆盖：正常路径（connected → data 增量 → done → 恰好落库 1 条、mock AI 恰好 1 次、500ms 后仍 1 条无重复保存）、**准备阶段真实断开**（DataSource 代理逐语句延迟让断开时 prep 必在进行 → 断开后 SQL 计数停止增长、mock AI 调用数必须为 0、inFlight 与 SSE 线程池释放、无落库、同用户下次生成正常且仍只 1 条）、SSE 超时（服务端 4s 关连接、无 done、无落库、资源释放、可再生成）、上游 500（error 事件带业务文案不泄内部细节、无落库、资源释放、可再生成）。**A6r3 第七节新增 6 项**（同步+SSE 真实请求链路）：`dailyAt4100ContextSyncAndSseConsistentWithDailyMaxTokens`（4100 上下文日报双路径均成功、判断一致、有效预算 2180、实际 max_tokens=800、system 逐字=SYSTEM_PROMPT、各落库 1 条）、`reportTypeBudgetAndActualMaxTokensAlignAtSameContext`（同一 6000 上下文日/周/月 → 预算 4080/3280/2680、实际 max_tokens 800/1600/2200、system 一致、各落库 1 条）、`overContextRejectedByBothPathsWithoutCallingUpstream`（4100+周报 → 同步 body.code=400 与 SSE error 同文案「模型上下文配置过小」、**mock AI 调用数 0**、无落库、无 inFlight/线程池残留）、`emojiDetailLowBudgetCompletesThroughMockAi`（12×30 Emoji@2000 经真实 SSE 完成、est≤2000、落库 1 条）、`syncMockAiRequestCarriesDailyMaxTokensAndSystemPrompt`（同步聚焦：mock AI 1 次、max_tokens=800、system 逐字一致、落库 1 条）、`sseMockAiRequestCarriesMonthlyMaxTokensAndSystemPrompt`（SSE 月报聚焦：max_tokens=2200、system 一致、done 落库 1 条）。mock AI 分支按 `stream` 标志区分：同步 RestTemplate 非流式回 JSON、SSE 回 data 增量+[DONE]。**A6r4 新增 2 项**：`auditExplicitBudgetRejectsSyncAndSseWithoutAiOrSave`（独立验收 auditExplicitBudget 正式纳入：`promptInputBudgetDaily=100` → 同步 body.code=400 + 文案「报告输入预算过小…2000」、SSE 同文案 error 事件无 done、mock AI 调用 0、报告新增 0、inFlight/线程池释放 0 残留、`lastPrepMetrics` 不被置位证明预算校验先于数据准备、错误信息不含异常堆栈/内部类名）、`restoredBudgetAllowsNormalGenerationAfterRejection`（低预算拒绝后恢复 48000 → 满足现有 30s 冷却规则（脚手架清冷却）同步成功落库 1 条 + SSE 成功再落库 1 条，mock AI 各 1 次）。

在独立临时容器中运行（已有本机 Docker 和 `mysql:8.4` 镜像，工作目录为 `server`）：

```powershell
docker run --rm --detach --name worktrace-scope-test --publish 127.0.0.1:13316:3306 --env MYSQL_ROOT_PASSWORD=worktrace_scope_test_only mysql:8.4
```

等待下面命令成功返回 `1` 后再运行测试；不要仅用 `mysqladmin ping` 判断初始化完成。如果端口已占用，选择另一个非 3306 的空闲端口并同步修改下方环境变量。

```powershell
docker exec --env MYSQL_PWD=worktrace_scope_test_only worktrace-scope-test mysql -uroot -N -e 'SELECT 1'

$env:WT_SCOPE_MYSQL_TEST='1'
$env:WT_SCOPE_MYSQL_PORT='13316'
$env:WT_SCOPE_MYSQL_PASSWORD='worktrace_scope_test_only'
try {
    mvn '-Dtest=TaskServiceTest,TaskScopeTransactionTest,TaskTreeConcurrencyTest,TaskTreeLocksGuardTest,TaskCompletionTest,InsightServiceTest,ReportPromptDepthTest,PromptEstimateTest,ReportContextBudgetTest,ReportSseFlowTest' '-DargLine=-Djdk.net.URLClassPath.disableClassPathURLCheck=true' test
} finally {
    Remove-Item Env:WT_SCOPE_MYSQL_PASSWORD,Env:WT_SCOPE_MYSQL_PORT,Env:WT_SCOPE_MYSQL_TEST -ErrorAction SilentlyContinue
    docker stop worktrace-scope-test
}
```

这里的密码仅用于新建临时容器，不应替换为生产凭据或读取已有容器的密码。测试容器使用 `--rm`，停止后自动删除；若测试进程被强制终止，也应停止这个临时容器。
