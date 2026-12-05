import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import assert from 'node:assert/strict'
import ts from 'typescript'

// 运行 TaskList.vue 中真实的跟进抽屉异步逻辑（openLogs/loadLogs/addLog/removeLog），
// 网络全部换成可控 Promise：按测试指定的顺序 resolve/reject，断言记录、草稿、
// 加载状态与提交状态——覆盖的是接线后的完整回调路径，而不是独立守卫函数。
const source = readFileSync(new URL('../src/views/TaskList.vue', import.meta.url), 'utf8')
  .split('<script setup lang="ts">')[1].split('</script>')[0]
const ast = ts.createSourceFile('TaskList.ts', source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS)
const names = ['isLogCtxCurrent', 'openLogs', 'loadLogs', 'retryLogs', 'addLog', 'removeLog']
const declarations = names.map(name => {
  const node = ast.statements.find(n => ts.isFunctionDeclaration(n) && n.name?.text === name)
  assert.ok(node, `组件函数 ${name} 必须存在`)
  return node.getText(ast)
}).join('\n')
const code = ts.transpileModule(declarations, {
  compilerOptions: { module: ts.ModuleKind.None, target: ts.ScriptTarget.ES2022 },
}).outputText

function deferred() {
  let resolve, reject
  const promise = new Promise((ok, fail) => { resolve = ok; reject = fail })
  return { promise, resolve, reject }
}

/** 排空微任务与宏任务队列（确定性推进，不是固定 sleep） */
async function settle(rounds = 20) {
  for (let i = 0; i < rounds; i++) await new Promise(ok => setTimeout(ok, 0))
}

function task(id, title = `任务${id}`) {
  return { id, title, children: [] }
}

function logRow(id, taskId, content = `记录${id}`) {
  return { id, taskId, logType: 'NOTE', content, createTime: '2026-12-04T10:00:00' }
}

/** 可控网络：每次调用登记一条请求，由测试按指定顺序完成（resolve=成功，reject=失败） */
function makeNets() {
  const gets = []
  const posts = []
  const dels = []
  return {
    gets, posts, dels,
    httpGet: (_url, params) => { const d = deferred(); gets.push({ params, ...d }); return d.promise },
    httpPost: (_url, body) => { const d = deferred(); posts.push({ body, ...d }); return d.promise },
    httpDelete: url => { const d = deferred(); dels.push({ url, ...d }); return d.promise },
  }
}

function harness(nets) {
  const messages = { success: [], warning: [], error: [] }
  const ElMessage = {
    success: m => messages.success.push(m),
    warning: m => messages.warning.push(m),
    error: m => messages.error.push(m),
    info: m => messages.warning.push(m),
  }
  const ctx = vm.createContext({
    console, ElMessage,
    logDrawer: { value: false },
    logTask: { value: null },
    logs: { value: [] },
    logsLoading: { value: false },
    logsError: { value: false },
    logForm: { value: { logType: 'NOTE', content: '' } },
    logSaving: { value: false },
    logEpoch: 0,
    sessionAdded: [],
    sessionRemoved: new Set(),
    httpGet: nets.httpGet,
    httpPost: nets.httpPost,
    httpDelete: nets.httpDelete,
  })
  vm.runInContext(code, ctx)
  return { ctx, messages }
}

function ids(ctx) {
  // 展开成宿主数组再比较：vm 内创建的数组原型与宿主不同，deepStrictEqual 会误报
  return [...ctx.logs.value].map(l => l.id)
}

/* ── 打开/切换：立即清状态 ── */

test('打开或切换任务时立即清除上一任务的记录、加载错误与输入状态', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  // 预置上一任务残留：旧记录、旧错误、旧草稿、旧提交状态
  ctx.logs.value = [logRow(1, 1, '旧任务的记录')]
  ctx.logsError.value = true
  ctx.logForm.value = { logType: 'DEV', content: '未保存的旧草稿' }
  ctx.logSaving.value = true

  ctx.openLogs(task(2))
  assert.deepEqual(ids(ctx), [], '不得在新标题下短暂显示旧记录')
  assert.equal(ctx.logsError.value, false, '旧加载错误必须清除')
  assert.equal(ctx.logForm.value.logType, 'NOTE', '输入类型重置')
  assert.equal(ctx.logForm.value.content, '', '草稿重置')
  assert.equal(ctx.logSaving.value, false, '旧提交状态不得带入')
  assert.equal(ctx.logsLoading.value, true, '打开即进入加载态')
  assert.equal(nets.gets[0].params.taskId, 2, '按新任务发起读取')

  nets.gets[0].resolve([logRow(9, 2, '新任务的记录')])
  await settle()
  assert.deepEqual(ids(ctx), [9])
  assert.equal(ctx.logsLoading.value, false)
  assert.equal(ctx.logsError.value, false)
})

/* ── 读取乱序与失败 ── */

test('A/B 读取乱序：A 晚返回不得覆盖 B 列表，其 finally 也不得抢清 B 的加载态', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1))
  ctx.openLogs(task(2))
  assert.equal(nets.gets.length, 2)

  // A 先返回（相对 B 已过期）：整段丢弃，B 仍在途
  nets.gets[0].resolve([logRow(10, 1, 'A的记录')])
  await settle()
  assert.deepEqual(ids(ctx), [], '旧任务数据不得进入 B 抽屉')
  assert.equal(ctx.logsLoading.value, true, 'A 的 finally 不得清掉 B 在途的加载态')

  nets.gets[1].resolve([logRow(20, 2, 'B的记录')])
  await settle()
  assert.deepEqual(ids(ctx), [20])
  assert.equal(ctx.logsLoading.value, false)
  assert.equal(ctx.logsError.value, false)
  assert.equal(ctx.logTask.value.id, 2)
})

test('B 先返回成功后，A 的迟到成功仍不得覆盖 B 列表', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1))
  ctx.openLogs(task(2))
  nets.gets[1].resolve([logRow(20, 2, 'B的记录')])
  await settle()
  nets.gets[0].resolve([logRow(10, 1, 'A的记录')])
  await settle()
  assert.deepEqual(ids(ctx), [20], '迟到的旧读取必须丢弃')
  assert.equal(ctx.logsError.value, false)
  assert.equal(ctx.logsLoading.value, false)
})

test('旧读取失败：不标脏当前抽屉、不抢清在途加载；当前读取失败才标错误', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1))
  ctx.openLogs(task(2))

  // A 失败到达时 B 仍在途：A 的 catch/finally 都不得作用于 B
  nets.gets[0].reject(new Error('A 读取失败'))
  await settle()
  assert.equal(ctx.logsError.value, false, '旧失败不得标记当前抽屉')
  assert.equal(ctx.logsLoading.value, true, '旧 finally 不得清 B 的加载态')
  assert.deepEqual(ids(ctx), [])

  nets.gets[1].resolve([logRow(20, 2)])
  await settle()
  assert.deepEqual(ids(ctx), [20])
  assert.equal(ctx.logsLoading.value, false)

  // 当前读取失败：标错误并可重试恢复
  ctx.retryLogs()
  assert.equal(nets.gets.length, 3)
  nets.gets[2].reject(new Error('B 读取失败'))
  await settle()
  assert.equal(ctx.logsError.value, true, '当前读取失败必须标错误')
  assert.equal(ctx.logsLoading.value, false)
  ctx.retryLogs()
  nets.gets[3].resolve([logRow(21, 2)])
  await settle()
  assert.equal(ctx.logsError.value, false, '重试成功后错误清除')
  assert.deepEqual(ids(ctx), [21])
})

test('当前读取成功后，旧读取的迟到失败不得把错误标到当前抽屉', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1))
  ctx.openLogs(task(2))
  nets.gets[1].resolve([logRow(20, 2)])
  await settle()
  nets.gets[0].reject(new Error('A 迟到失败'))
  await settle()
  assert.equal(ctx.logsError.value, false)
  assert.deepEqual(ids(ctx), [20])
  assert.equal(ctx.logsLoading.value, false)
})

/* ── A→B→A 与关闭重开 ── */

test('A→B→A：只有最后一次打开的读取允许写入，前两次迟到返回全部丢弃', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1)) // r1
  ctx.openLogs(task(2)) // r2
  ctx.openLogs(task(1)) // r3（回到 A）

  nets.gets[2].resolve([logRow(30, 1, '第三次打开的A')])
  await settle()
  assert.deepEqual(ids(ctx), [30])
  assert.equal(ctx.logsLoading.value, false)

  // 前两次的响应更晚到达：任务 ID 都匹配过，仅靠版本号识别过期
  nets.gets[0].resolve([logRow(10, 1, '第一次打开的A')])
  nets.gets[1].resolve([logRow(20, 2, 'B的记录')])
  await settle()
  assert.deepEqual(ids(ctx), [30], '同任务旧版本响应必须丢弃')
  assert.equal(ctx.logsError.value, false)
  assert.equal(ctx.logsLoading.value, false)
})

test('关闭后重新打开同一任务：关闭期间的旧读取不得写入新实例', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1)) // r1
  ctx.logDrawer.value = false // 关闭
  ctx.openLogs(task(1)) // 重开同任务（版本已换）

  nets.gets[0].resolve([logRow(10, 1, '关闭前发起的读取')])
  await settle()
  assert.deepEqual(ids(ctx), [], '关闭前的旧读取必须丢弃')
  assert.equal(ctx.logsLoading.value, true, '重开的读取仍在途')

  nets.gets[1].resolve([logRow(11, 1, '重开后的读取')])
  await settle()
  assert.deepEqual(ids(ctx), [11])
  assert.equal(ctx.logsLoading.value, false)
})

/* ── 新增：切换、继续输入、失败、防重 ── */

test('新增期间切换任务：旧成功不插入新列表、不清新草稿、不动加载与提交状态', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()
  ctx.logForm.value = { logType: 'NOTE', content: 'A的待存内容' }
  const adding = ctx.addLog()
  await settle()
  assert.equal(nets.posts.length, 1)
  assert.equal(ctx.logSaving.value, true)
  // 请求体冻结了发起时的任务、类型与内容
  assert.equal(nets.posts[0].body.taskId, 1)
  assert.equal(nets.posts[0].body.content, 'A的待存内容')
  assert.equal(nets.posts[0].body.logType, 'NOTE')

  ctx.openLogs(task(2)) // 切到 B
  nets.gets[1].resolve([logRow(20, 2, 'B的记录')])
  await settle()
  ctx.logForm.value = { logType: 'NOTE', content: 'B的草稿' }

  nets.posts[0].resolve(logRow(100, 1, 'A新增的记录')) // A 的新增晚返回
  await adding
  await settle()
  assert.deepEqual(ids(ctx), [20], '不得把 A 的记录插入 B 列表')
  assert.equal(ctx.logForm.value.content, 'B的草稿', '不得清空 B 的草稿')
  assert.equal(ctx.logsLoading.value, false, '不得改动 B 的加载状态')
  assert.equal(ctx.logSaving.value, false, '旧提交 finally 不得改提交状态')
  assert.equal(messages.success.length, 0, '过期成功不弹提示')
})

test('新增期间继续修改草稿：旧成功不得清掉后续输入，类型与内容按提交时冻结', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()
  ctx.logForm.value = { logType: 'NOTE', content: '第一版' }
  const adding = ctx.addLog()
  await settle()

  // 请求在途时用户继续输入并换了类型
  ctx.logForm.value = { logType: 'DEV', content: '第一版追加的第二版' }
  nets.posts[0].resolve(logRow(100, 1, '第一版'))
  await adding
  await settle()
  assert.equal(ctx.logForm.value.content, '第一版追加的第二版', '旧成功不得清掉后续输入')
  assert.equal(ctx.logForm.value.logType, 'DEV', '类型选择保留')
  assert.equal(nets.posts[0].body.content, '第一版', '发送的是提交时冻结的内容')
  assert.equal(nets.posts[0].body.logType, 'NOTE')
  assert.deepEqual(ids(ctx), [10, 100])
  assert.equal(ctx.logSaving.value, false)
  assert.equal(messages.success.length, 1)
})

test('新增成功且草稿未再修改：正常追加记录并清空草稿', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()
  ctx.logForm.value.content = '要保存的内容'
  const adding = ctx.addLog()
  await settle()
  nets.posts[0].resolve(logRow(100, 1))
  await adding
  await settle()
  assert.deepEqual(ids(ctx), [10, 100])
  assert.equal(ctx.logForm.value.content, '')
  assert.equal(ctx.logSaving.value, false)
  assert.equal(messages.success.length, 1)
})

test('新增失败：明确提示、草稿保留、列表不动、可再次提交', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()
  ctx.logForm.value = { logType: 'DEV', content: '失败也要留着的草稿' }
  const adding = ctx.addLog()
  await settle()
  nets.posts[0].reject(new Error('保存失败'))
  await adding
  await settle()
  assert.equal(ctx.logForm.value.content, '失败也要留着的草稿', '失败必须保留草稿')
  assert.equal(ctx.logForm.value.logType, 'DEV')
  assert.deepEqual(ids(ctx), [10], '失败不得改动列表')
  assert.equal(ctx.logSaving.value, false, '失败后允许重试')
  assert.ok(messages.error.some(m => m.includes('跟进保存失败')), '必须有明确失败提示：' + messages.error)
  assert.equal(messages.success.length, 0, '不得误报成功')

  // 失败后可再次提交
  const retry = ctx.addLog()
  await settle()
  assert.equal(nets.posts.length, 2)
  nets.posts[1].resolve(logRow(101, 1))
  await retry
  await settle()
  assert.deepEqual(ids(ctx), [10, 101])
})

test('提交期间重复点击：只发一次请求、只产生一条记录', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()
  ctx.logForm.value.content = '双击的内容'
  const first = ctx.addLog()
  const second = ctx.addLog() // 同步连点
  await settle()
  assert.equal(nets.posts.length, 1, '提交期间重复点击不得并发第二次')
  nets.posts[0].resolve(logRow(100, 1))
  await first
  await second
  await settle()
  assert.equal(ctx.logs.value.filter(l => l.id === 100).length, 1, '只产生一条记录')
  assert.equal(ctx.logSaving.value, false)

  // 完成后允许再次提交
  ctx.logForm.value.content = '再来一条'
  const third = ctx.addLog()
  await settle()
  assert.equal(nets.posts.length, 2)
  nets.posts[1].resolve(logRow(101, 1))
  await third
  await settle()
  assert.deepEqual(ids(ctx), [10, 100, 101])
})

/* ── 读取与新增/删除交错 ── */

test('读取晚于新增返回：旧列表快照不得覆盖刚保存的记录', async () => {
  const nets = makeNets()
  const { ctx } = harness(nets)
  ctx.openLogs(task(1)) // 读取在途（服务端快照早于新增提交）
  ctx.logForm.value.content = '新增内容'
  const adding = ctx.addLog()
  await settle()
  nets.posts[0].resolve(logRow(100, 1, '新增内容'))
  await adding
  await settle()
  assert.deepEqual(ids(ctx), [100])

  nets.gets[0].resolve([logRow(10, 1, '快照里的旧记录')]) // 不含 100
  await settle()
  assert.deepEqual(ids(ctx).sort((a, b) => a - b), [10, 100], '迟到读取不得抹掉新增记录')
  assert.equal(ctx.logsLoading.value, false)
  assert.equal(ctx.logsError.value, false)
})

test('删除先完成、读取晚到：已删记录不得因旧快照重现', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1)) // 读取在途
  const removing = ctx.removeLog(logRow(10, 1))
  await settle()
  nets.dels[0].resolve()
  await removing
  await settle()
  assert.equal(messages.success.filter(m => m === '已删除').length, 1)

  nets.gets[0].resolve([logRow(10, 1, '快照里仍含已删记录'), logRow(11, 1, '保留')])
  await settle()
  assert.deepEqual(ids(ctx), [11], '已删除的 10 必须被对齐过滤，不得重现')
  assert.equal(ctx.logsLoading.value, false)
})

test('读取先完成、删除晚到：删除成功后从当前列表移除', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1), logRow(11, 1)])
  await settle()
  const removing = ctx.removeLog(logRow(10, 1))
  await settle()
  nets.dels[0].resolve()
  await removing
  await settle()
  assert.deepEqual(ids(ctx), [11])
  assert.equal(messages.success.filter(m => m === '已删除').length, 1)
})

test('删除期间切换任务：旧删除回调不得动新任务列表、不弹提示', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()
  const removing = ctx.removeLog(logRow(10, 1)) // A 的删除在途
  await settle()

  ctx.openLogs(task(2)) // 切到 B
  nets.gets[1].resolve([logRow(20, 2, 'B的记录')])
  await settle()
  nets.dels[0].resolve()
  await removing
  await settle()
  assert.deepEqual(ids(ctx), [20], 'B 列表原样，不受 A 删除影响')
  assert.equal(messages.success.filter(m => m === '已删除').length, 0, '不给当前抽屉弹旧操作提示')
  assert.equal(ctx.logsLoading.value, false)
})

test('删除期间关闭并重开同一任务：服务端已删的记录不得因迟到回调重现', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()
  const removing = ctx.removeLog(logRow(10, 1)) // 删除在途
  await settle()

  ctx.logDrawer.value = false // 关闭
  ctx.openLogs(task(1)) // 重开同任务
  nets.gets[1].resolve([logRow(10, 1)]) // 读取快照仍含 10（删除尚未完成）
  await settle()
  assert.deepEqual(ids(ctx), [10], '此刻读取含 10 是服务端事实')

  nets.dels[0].resolve()
  await removing
  await settle()
  assert.deepEqual(ids(ctx), [], '删除完成后 10 必须消失（同任务重开仍按 id 过滤）')
  assert.equal(messages.success.filter(m => m === '已删除').length, 0, '过期操作不弹当前提示')
})

test('删除失败：列表、草稿与加载状态保持原样，不弹成功提示', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1), logRow(11, 1)])
  await settle()
  ctx.logForm.value.content = '与删除无关的草稿'
  const removing = ctx.removeLog(logRow(10, 1))
  await settle()
  nets.dels[0].reject(new Error('删除失败'))
  await removing
  await settle()
  assert.deepEqual(ids(ctx), [10, 11], '失败不得改动列表')
  assert.equal(ctx.logForm.value.content, '与删除无关的草稿')
  assert.equal(ctx.logsLoading.value, false)
  assert.equal(ctx.logSaving.value, false)
  assert.equal(messages.success.filter(m => m === '已删除').length, 0, '失败不得报成功')
})

/* ── 复核补修（三遗漏）：同 ID 唯一、删除优先、草稿双字段校验 ── */

test('GET 先包含新增记录、POST 响应后到：同一 ID 只显示一次且保持时间线顺序', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1)) // GET 在途
  ctx.logForm.value.content = '新增内容'
  const adding = ctx.addLog()
  await settle()
  assert.equal(nets.posts.length, 1)

  // 服务端已提交 POST 但其响应未到；这次迟到的 GET 快照已包含新记录
  nets.gets[0].resolve([logRow(10, 1), logRow(100, 1, '新增内容')])
  await settle()
  assert.deepEqual(ids(ctx), [10, 100], '按服务端时间线顺序展示')

  nets.posts[0].resolve(logRow(100, 1, '新增内容')) // POST 响应最后到
  await adding
  await settle()
  assert.deepEqual(ids(ctx), [10, 100], '同 ID 只显示一次，不得再追加')
  assert.equal(ctx.logs.value.filter(l => l.id === 100).length, 1)
  assert.equal(ctx.logForm.value.content, '', '草稿未修改 → 正常清空')
  assert.equal(ctx.logSaving.value, false)
  assert.equal(messages.success.length, 1)
})

test('新增成功后删除成功，旧 GET 最后返回：记录不得被重新补回', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1)) // 最初的 GET 一直未返回
  ctx.logForm.value.content = '先增后删'
  const adding = ctx.addLog()
  await settle()
  nets.posts[0].resolve(logRow(100, 1, '先增后删'))
  await adding
  await settle()
  assert.deepEqual(ids(ctx), [100])

  const removing = ctx.removeLog(ctx.logs.value[0])
  await settle()
  nets.dels[0].resolve()
  await removing
  await settle()
  assert.deepEqual(ids(ctx), [])
  assert.equal(messages.success.filter(m => m === '已删除').length, 1)

  // 最初的 GET 此刻才返回：快照同时含 100（POST 已提交、删除尚未提交）
  nets.gets[0].resolve([logRow(10, 1), logRow(100, 1, '先增后删')])
  await settle()
  assert.deepEqual(ids(ctx), [10], '删除优先于新增缓存：100 不得被 sessionAdded 补回')
  assert.equal(ctx.logs.value.some(l => l.id === 100), false)
})

test('删除失败：记录仍保留，不被误标已删，后续读取也不得把它过滤掉', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1), logRow(11, 1)])
  await settle()
  const removing = ctx.removeLog(logRow(10, 1))
  await settle()
  nets.dels[0].reject(new Error('删除失败'))
  await removing
  await settle()
  assert.deepEqual(ids(ctx), [10, 11], '失败后记录仍保留')
  assert.equal(messages.success.filter(m => m === '已删除').length, 0, '不得误标已删除')
  assert.equal(ctx.sessionRemoved.has(10), false, '失败不得写入已删缓存')

  // 失败后的重试读取：10 仍在（未被 sessionRemoved 过滤）
  ctx.retryLogs()
  assert.equal(nets.gets.length, 2)
  nets.gets[1].resolve([logRow(10, 1), logRow(11, 1)])
  await settle()
  assert.deepEqual(ids(ctx), [10, 11])
  assert.equal(ctx.logsError.value, false)
  assert.equal(ctx.logsLoading.value, false)
})

test('保存期间只改类型 / 只改内容 / 两者都改：草稿一律保留，提交体仍是冻结值', async () => {
  const nets = makeNets()
  const { ctx, messages } = harness(nets)
  ctx.openLogs(task(1))
  nets.gets[0].resolve([logRow(10, 1)])
  await settle()

  // ① 请求期间只改类型
  ctx.logForm.value = { logType: 'NOTE', content: '甲内容' }
  const a = ctx.addLog()
  await settle()
  ctx.logForm.value.logType = 'DEV'
  nets.posts[0].resolve(logRow(100, 1))
  await a
  await settle()
  assert.equal(nets.posts[0].body.logType, 'NOTE', '提交体用冻结类型')
  assert.equal(nets.posts[0].body.content, '甲内容', '提交体用冻结内容')
  assert.equal(ctx.logForm.value.content, '甲内容', '只改类型 → 草稿内容保留（不得清空）')
  assert.equal(ctx.logForm.value.logType, 'DEV', '用户改的类型保留')

  // ② 请求期间只改内容
  ctx.logForm.value = { logType: 'DEV', content: '乙内容' }
  const b = ctx.addLog()
  await settle()
  ctx.logForm.value.content = '乙内容改后'
  nets.posts[1].resolve(logRow(101, 1))
  await b
  await settle()
  assert.equal(nets.posts[1].body.content, '乙内容', '提交体用冻结内容')
  assert.equal(ctx.logForm.value.logType, 'DEV')
  assert.equal(ctx.logForm.value.content, '乙内容改后', '只改内容 → 草稿保留')

  // ③ 请求期间两者都改
  ctx.logForm.value = { logType: 'NOTE', content: '丙内容' }
  const c = ctx.addLog()
  await settle()
  ctx.logForm.value.logType = 'OTHER'
  ctx.logForm.value.content = '丙内容改后'
  nets.posts[2].resolve(logRow(102, 1))
  await c
  await settle()
  assert.equal(nets.posts[2].body.logType, 'NOTE', '提交体仍用冻结类型')
  assert.equal(nets.posts[2].body.content, '丙内容', '提交体仍用冻结内容')
  assert.equal(ctx.logForm.value.logType, 'OTHER', '两者都改 → 类型保留')
  assert.equal(ctx.logForm.value.content, '丙内容改后', '两者都改 → 内容保留')

  assert.deepEqual(ids(ctx), [10, 100, 101, 102], '三条新增各恰好一条')
  assert.equal(ctx.logSaving.value, false)
  assert.equal(messages.success.length, 3)
})
