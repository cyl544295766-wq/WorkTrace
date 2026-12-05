# 任务范围回归测试

普通单元测试使用模拟 Mapper 和 HTTP 服务，不依赖数据库、不调用真实 AI：

```powershell
mvn '-Dtest=TaskServiceTest,TaskTreeLocksGuardTest,InsightServiceTest' '-DargLine=-Djdk.net.URLClassPath.disableClassPathURLCheck=true' test
```

`TaskTreeLocksGuardTest` 是无数据库的单元测试，覆盖 `TaskTreeLocks.guard` 的翻译边界：MySQL 1205 等待超时 / 1213 死锁（及 Spring 翻译出的锁类异常）→ 明确 429；非锁冲突的 `DataAccessException`（如唯一键冲突）原样抛出、不被包装成 429；业务异常直接透传。

`TaskScopeTransactionTest` 是可选的真实 MySQL 测试，默认跳过。它通过 Spring 事务代理和真实 MyBatis Mapper 验证：整树迁移、子任务拒绝、UPDATE 实际执行后抛出异常时整树回滚，普通更新的字段语义（未提交字段保留原值、`clearFields` 只清声明列为 NULL、清空校验失败不写库），以及 **A4 完成时间派生的真实落库回读**（创建即已完成 → `finish_time = create_time` 同源落库；缺省/进行中/延期/仅传 `progress=100` → `finish_time` 为 NULL；子任务同样适用；更新路径首次转完成打戳、重复保存不刷新、移出完成清成 NULL——断言均查库回读，不是内存对象）。测试固定连接 `127.0.0.1`，必须指定非 3306 的临时端口；创建随机 `worktrace_scope_test_<UUID>` 库，结束时删除该库，不使用 `work_system`。

`TaskTreeConcurrencyTest` 是同套环境变量与容器方案下的并发验收测试（随机库名前缀 `worktrace_tree_test_`，同样结束即删）。它用 CountDownLatch + Mapper 调用点暂停把并发交错钉死在危险窗口，共 10 个场景：新增子任务×整树迁移、不同层级新增×迁移、同树两次迁移、新增子任务×删父、不同用户/不同树隔离（收集前窗口）、**同用户与不同用户的无关树在「后代收集完成、未 UPDATE」窗口的新增不被阻塞**（依赖事务的 READ_COMMITTED：范围锁定读不加间隙锁，锁不泄漏到无关任务树）、**INSERT 阶段人为制造锁等待 → 明确 429 且无残留**、锁等待超时显式 429、删除中途失败整树回滚。每个场景都断言无孤儿任务、无跨用户父子、无父子范围不一致；等待原因由 `performance_schema.data_lock_waits` 条件轮询确认（不是固定 sleep）。三组阴性对照已验证测试非空跑：去掉行锁 → 4 个互斥场景失败；去掉 RC 隔离（回退 RR）→ 两个无关树场景失败（间隙锁卡 5s）；去掉 INSERT 的 guard → INSERT 场景失败（漏成非 429）。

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
    mvn '-Dtest=TaskServiceTest,TaskScopeTransactionTest,TaskTreeConcurrencyTest,TaskTreeLocksGuardTest,InsightServiceTest' '-DargLine=-Djdk.net.URLClassPath.disableClassPathURLCheck=true' test
} finally {
    Remove-Item Env:WT_SCOPE_MYSQL_PASSWORD,Env:WT_SCOPE_MYSQL_PORT,Env:WT_SCOPE_MYSQL_TEST -ErrorAction SilentlyContinue
    docker stop worktrace-scope-test
}
```

这里的密码仅用于新建临时容器，不应替换为生产凭据或读取已有容器的密码。测试容器使用 `--rm`，停止后自动删除；若测试进程被强制终止，也应停止这个临时容器。
