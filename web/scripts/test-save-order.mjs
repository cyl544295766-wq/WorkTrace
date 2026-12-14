import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import assert from 'node:assert/strict'
import ts from 'typescript'

// 运行 TaskList.vue 中的真实保存逻辑（persistDiff 及其调用链），网络仅作依赖注入。
// 这样覆盖的是「接线后的完整保存路径」，而不是一个独立的队列或守卫函数。
const source = readFileSync(new URL('../src/views/TaskList.vue', import.meta.url), 'utf8')
  .split('<script setup lang="ts">')[1].split('</script>')[0]
const ast = ts.createSourceFile('TaskList.ts', source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS)
const names = [
  // 保存协调核心
  'savedFields', 'snapshot', 'changedFields', 'persistDiff', 'enqueueSave', 'flushTaskSave',
  'buildUpdateBody', 'retrySave', 'reapplyPendingSaves',
  // 真实调用方 / 恢复路径
  'loadTasks', 'flushPendingEdit', 'switchScope', 'commitField', 'toggleDone',
  'syncParents', 'setLeaf', 'findTask', 'buildTree', 'fromApi',
  // B2 统一完成链（toggleDone / commitField 状态分支的真实实现）
  'runCompletion', 'applyAffectedTasks', 'fromApiStatus',
  'verifyCompletionOutcome', 'applyChainFromRows', 'apiErrorCode',
]
const declarations = names.map(name => {
  const node = ast.statements.find(n => ts.isFunctionDeclaration(n) && n.name?.text === name)
  assert.ok(node, `组件函数 ${name} 必须存在`)
  return node.getText(ast)
}).join('\n')
const code = ts.transpileModule(declarations, {
  compilerOptions: { module: ts.ModuleKind.None, target: ts.ScriptTarget.ES2022 },
}).outputText
const guardSource = readFileSync(new URL('../src/utils/latestRequest.ts', import.meta.url), 'utf8')
const guardCode = ts.transpileModule(guardSource, {
  compilerOptions: { module: ts.ModuleKind.ES2022, target: ts.ScriptTarget.ES2022 },
}).outputText
const { createLatestGuard } = await import(`data:text/javascript;base64,${Buffer.from(guardCode).toString('base64')}`)

function deferred() {
  let resolve, reject
  const promise = new Promise((ok, fail) => { resolve = ok; reject = fail })
  return { promise, resolve, reject }
}

/** 排空微任务与宏任务队列（确定性推进，不是固定 sleep 同步） */
async function settle(rounds = 20) {
  for (let i = 0; i < rounds; i++) await new Promise(ok => setTimeout(ok, 0))
}

/** 视图模型行 */
function row(id, over = {}) {
  return {
    id, title: `任务${id}`, category: 'FEATURE', status: 'todo', priority: 'medium',
    progress: 0, planDate: '', hours: 0, parentId: null, isKey: 0,
    taskScope: 'COMPANY', finishTime: '', children: [], ...over,
  }
}

/** 服务端行（ApiTask 形状，供 loadTasks 回读） */
function apiRow(id, over = {}) {
  return {
    id, title: '服务端标题', status: 0, priority: 2, progress: 0, planDate: null,
    actualHours: null, parentId: null, category: 'FEATURE', isKey: 0,
    taskScope: 'COMPANY', finishTime: null, ...over,
  }
}

/** 模拟服务端存储：请求被「处理完成（resolve）」时才落库，可精确控制完成顺序 */
function makeServer(initial = {}) {
  const store = structuredClone(initial)
  const apply = (body) => {
    const s = store[body.id] ?? (store[body.id] = {})
    for (const key of ['title', 'category', 'status', 'priority', 'progress', 'planDate', 'actualHours', 'isKey']) {
      if (Object.hasOwn(body, key)) s[key] = body[key]
    }
    if (Array.isArray(body.clearFields) && body.clearFields.includes('planDate')) s.planDate = null
    s.finishTime = s.status === 2 ? '2026-12-03T10:00:00' : null
    return s
  }
  return { store, apply }
}

/** 可控 PUT 队列：每次调用登记请求体，resolve=处理完成落库，reject=保存失败 */
function makePut(server, { failWhen } = {}) {
  const calls = []
  const httpPut = (url, body) => new Promise((resolve, reject) => {
    const call = {
      body,
      resolve(value) {
        const s = server.apply(body)
        resolve(value ?? { finishTime: s.finishTime ?? '' })
      },
      reject,
    }
    if (failWhen && failWhen(body, calls.length)) {
      // 失败请求不落库（与真实 4xx/5xx 语义一致）
      calls.push(call)
      queueMicrotask(() => reject(new Error('模拟保存失败')))
      return
    }
    calls.push(call)
  })
  return { calls, httpPut }
}

function harness({ rows = [], httpPut, fetchRows, complete } = {}) {
  const messages = { success: [], warning: [], error: [] }
  const ElMessage = {
    success: m => messages.success.push(m),
    warning: m => messages.warning.push(m),
    error: m => messages.error.push(m),
    info: m => messages.warning.push(m),
  }
  const fetchCalls = []
  const completionCalls = []
  // B2 统一完成接口 mock：可由用例注入以精确控制完成结果与时机
  const setCompletion = complete
    ?? (async (id, completed) => {
      completionCalls.push({ id, completed })
      return { taskId: id, completed, affectedCount: 0, affectedTasks: [] }
    })
  const ctx = vm.createContext({
    console, ElMessage,
    scopeVersion: 0, confirmedSaveVersion: 0, disposed: false,
    loadGuard: createLatestGuard(), scopeSwitchGuard: createLatestGuard(),
    taskScope: { value: 'COMPANY' },
    tasks: { value: rows },
    loading: { value: false }, loadFailed: { value: false }, loadErrorMsg: { value: '' },
    editing: { value: null }, titleDraft: { value: '' },
    categoryInputMode: { value: false }, categoryDraft: { value: '' },
    selectedId: { value: null }, selectedRows: { value: [] },
    expandedIds: { value: new Set() }, page: { value: 1 },
    tableRef: { value: { setCurrentRow() {}, toggleRowExpansion() {} } },
    failedSaves: { value: new Set() },
    pendingSaves: new Map(), saveChains: new Map(), rowDepth: new Map(),
    sessionDeletedIds: new Set(), // B1：loadTasks 过滤已确认删除的墓碑 id
    batchDeleting: { value: false }, batchCompleting: { value: false },
    completingIds: new Set(), completionQueues: new Map(), setCompletion,
    STATUS_TO_API: { todo: 0, doing: 1, done: 2, delayed: 3 },
    PRIORITY_TO_API: { low: 1, medium: 2, high: 3 },
    httpPut,
    fetchAllTaskRows: async scope => {
      fetchCalls.push(scope)
      return fetchRows ? await fetchRows(scope) : []
    },
    clearSelection: () => { ctx.selectedRows.value = [] },
  })
  vm.runInContext(code, ctx)
  return { ctx, messages, fetchCalls, completionCalls }
}

test('同一任务：先改标题再改优先级，旧请求未完成时新请求排队，两项最终都保存', async () => {
  const server = makeServer({ 1: { title: '旧标题', priority: 1, status: 0 } })
  const { calls, httpPut } = makePut(server)
  const t = row(1)
  const { ctx } = harness({ rows: [t], httpPut })

  const first = ctx.commitField(t, 'title', '新标题')
  await settle()
  assert.equal(calls.length, 1, '第一个保存请求应已发出')
  assert.deepEqual(Object.keys(calls[0].body).sort(), ['id', 'title'],
    '只提交实际修改的字段（补丁），不携带整行旧快照')

  const second = ctx.commitField(t, 'priority', 'high')
  await settle()
  assert.equal(calls.length, 1, '同一任务的第二次保存必须排队，不得与在途请求并发（旧请求晚完成即覆盖的根因）')

  calls[0].resolve()
  await first
  await settle()
  assert.equal(calls.length, 2, '第一个完成后第二个才发出')
  assert.deepEqual(Object.keys(calls[1].body).sort(), ['id', 'priority'],
    '第二次只提交优先级——即使旧请求携带旧优先级也不会与新值竞争')

  calls[1].resolve()
  await second
  assert.equal(server.store[1].title, '新标题')
  assert.equal(server.store[1].priority, 3, '页面上的高优先级必须保存为高优先级')
  assert.equal(ctx.pendingSaves.size, 0)
  assert.equal(ctx.failedSaves.value.size, 0)
})

test('同一字段连续修改多次：在途期间的修改合并发送，最终以最后一次为准', async () => {
  const server = makeServer({ 1: { title: '旧标题' } })
  const { calls, httpPut } = makePut(server)
  const t = row(1)
  const { ctx } = harness({ rows: [t], httpPut })

  const p1 = ctx.commitField(t, 'title', 'A')
  await settle()
  assert.equal(calls[0].body.title, 'A')

  // A 还在途时连续改两次：B 被 C 覆盖（待保存合并），且都不得并发发出
  const p2 = ctx.commitField(t, 'title', 'B')
  const p3 = ctx.commitField(t, 'title', 'C')
  await settle()
  assert.equal(calls.length, 1, '在途期间同任务不得并发请求')

  calls[0].resolve()
  await p1
  await settle()
  assert.equal(calls.length, 2, 'B/C 合并为一次后续保存')
  assert.equal(calls[1].body.title, 'C', '同字段连续修改以最后一次为准，B 不得覆盖 C')

  calls[1].resolve()
  await p2
  await p3
  assert.equal(server.store[1].title, 'C')
  assert.equal(ctx.pendingSaves.size, 0)
  assert.equal(ctx.failedSaves.value.size, 0)
})

test('前一次保存失败：后一次修改仍待保存，失败字段不丢、重发时合并带出', async () => {
  const server = makeServer({ 1: { title: '旧标题', priority: 1 } })
  const { calls, httpPut } = makePut(server, { failWhen: (_body, index) => index < 2 })
  const t = row(1)
  const { ctx, messages, fetchCalls } = harness({ rows: [t], httpPut })

  const p1 = ctx.commitField(t, 'title', '失败标题')
  await p1
  assert.equal(ctx.failedSaves.value.has(1), true, '失败必须留下「未保存」标记')
  assert.equal(ctx.pendingSaves.get(1)?.title, '失败标题', '失败字段不得丢失')
  assert.equal(messages.warning.length, 1, '失败必须有明确提示，不得静默吞掉')
  assert.equal(messages.success.length, 0)
  assert.equal(fetchCalls.length, 0, '保存失败不得整页重载（会清掉其他未保存修改）')

  // 后一次修改（也失败）：本地修改仍待保存，不被上一次失败吞掉，也不误标已保存
  const p2 = ctx.commitField(t, 'priority', 'high')
  await p2
  assert.equal(ctx.pendingSaves.get(1)?.title, '失败标题', '前一次失败字段仍待保存')
  assert.equal(ctx.pendingSaves.get(1)?.priority, 'high', '后一次修改仍待保存（不误标已保存）')
  assert.equal(server.store[1].title, '旧标题')
  assert.equal(server.store[1].priority, 1)
  assert.equal(messages.warning.length, 2, '每次失败都有提示')
  assert.equal(messages.success.length, 0, '不得误报成功')
  assert.equal(fetchCalls.length, 0)

  // 再次编辑触发重试：失败字段与新修改合并为一次补丁发出
  const p3 = ctx.commitField(t, 'planDate', '2026-12-10')
  await settle()
  assert.equal(calls.length, 3)
  assert.equal(calls[2].body.title, '失败标题', '重发必须带上此前失败的字段')
  assert.equal(calls[2].body.priority, 3, '重发必须带上仍待保存的后一次修改')
  assert.equal(calls[2].body.planDate, '2026-12-10')
  calls[2].resolve()
  await p3
  assert.equal(server.store[1].title, '失败标题')
  assert.equal(server.store[1].priority, 3)
  assert.equal(ctx.pendingSaves.size, 0)
  assert.equal(ctx.failedSaves.value.size, 0, '全部保存成功后徽标清除')
})

test('后一次保存失败：页面不得提示全部成功（字段保存真实路径）', async () => {
  // B2 适配：完成操作已改走统一服务端完成接口（其失败语义由 test:completion 覆盖）；
  // 本用例保留原业务断言于仍走 persistDiff 的字段保存路径——本地意图保留、不误报成功、
  // 打「未保存」徽标、不整页重载、服务端保持原值。
  const server = makeServer({ 1: { title: '任务1', status: 0, progress: 0 } })
  const { httpPut } = makePut(server, { failWhen: () => true })
  const t = row(1)
  const { ctx, messages, fetchCalls } = harness({ rows: [t], httpPut })

  await ctx.commitField(t, 'title', '失败标题')
  assert.equal(t.title, '失败标题', '本地意图保留（用户看到的内容不被回滚）')
  assert.equal(messages.success.length, 0, '保存失败不得误报全部成功')
  assert.equal(messages.warning.length, 1, '必须明确提示有修改未保存')
  assert.equal(ctx.failedSaves.value.has(1), true, '失败行必须有「未保存」徽标')
  assert.equal(ctx.pendingSaves.get(1)?.title, '失败标题', '失败字段不得丢失')
  assert.equal(fetchCalls.length, 0, '失败不整页重载')
  assert.equal(server.store[1].title, '任务1', '服务端保持原值')
})

test('保存在途时切换范围（成功返回）：旧回调不得改新范围列表/选中/编辑状态', async () => {
  const server = makeServer({ 10: { title: '旧范围标题' } })
  const { calls, httpPut } = makePut(server)
  const old = row(10)
  const { ctx, fetchCalls } = harness({
    rows: [old], httpPut,
    fetchRows: async scope => scope === 'PERSONAL' ? [apiRow(20, { taskScope: 'PERSONAL' })] : [],
  })

  const saving = ctx.commitField(old, 'title', '旧范围标题改')
  await settle()
  assert.equal(calls.length, 1)

  await ctx.switchScope('PERSONAL')
  await settle() // switchScope 内 loadTasks 为 fire-and-forget，等待新范围列表返回
  assert.deepEqual([...ctx.tasks.value.map(r => r.id)], [20])

  calls[0].resolve()
  await saving
  await settle()
  assert.deepEqual([...ctx.tasks.value.map(r => r.id)], [20], '旧保存成功回调不得改动新范围列表')
  assert.equal(ctx.selectedId.value, null, '旧回调不得恢复选中状态')
  assert.equal(ctx.editing.value, null, '旧回调不得恢复编辑状态')
  assert.equal(fetchCalls.length, 1, '只有切换本身触发一次加载')
})

test('保存在途时切换范围（失败返回）：旧失败回调不得重载新范围或清掉新草稿', async () => {
  const server = makeServer({ 10: { title: '旧范围标题' } })
  const { calls, httpPut } = makePut(server, { failWhen: () => false })
  const old = row(10)
  const { ctx, messages, fetchCalls } = harness({
    rows: [old], httpPut,
    fetchRows: async scope => scope === 'PERSONAL' ? [apiRow(20, { taskScope: 'PERSONAL' })] : [],
  })

  const saving = ctx.commitField(old, 'title', '旧范围标题改')
  await settle()
  await ctx.switchScope('PERSONAL')
  // 新范围里的用户草稿
  ctx.editing.value = { id: 20, field: 'title' }
  ctx.titleDraft.value = '个人草稿'

  calls[0].reject(new Error('模拟网络失败'))
  await saving
  await settle()
  assert.equal(fetchCalls.length, 1, '旧保存失败不得触发额外重载（否则会清掉新范围草稿）')
  assert.deepEqual([...ctx.tasks.value.map(r => r.id)], [20], '新范围列表不被旧失败回调改动')
  assert.equal(ctx.titleDraft.value, '个人草稿', '新草稿不得被旧失败回调清空')
  assert.equal(ctx.editing.value.id, 20, '编辑状态不被旧失败回调改动')
  assert.equal(ctx.selectedId.value, null)
  assert.equal(messages.warning.length, 1, '失败仍有提示（不静默）')
})

test('回读列表时保留未保存草稿，「未保存」点击可重试', async () => {
  const server = makeServer({ 1: { title: '服务端标题' } })
  const { calls, httpPut } = makePut(server, { failWhen: (_body, index) => index === 0 })
  const t = row(1)
  const { ctx, fetchCalls } = harness({
    rows: [t], httpPut,
    fetchRows: async () => [apiRow(1, { title: '服务端标题' })],
  })

  await ctx.commitField(t, 'title', '草稿标题')
  assert.equal(ctx.failedSaves.value.has(1), true)

  await ctx.loadTasks() // 回读：服务端仍是旧标题
  assert.equal(ctx.tasks.value[0].title, '草稿标题', '回读后未保存草稿必须重新落回视图')
  assert.equal(ctx.failedSaves.value.has(1), true, '徽标保留')

  ctx.retrySave(1) // 「未保存」徽标点击
  await settle()
  assert.equal(calls.length, 2)
  assert.equal(calls[1].body.title, '草稿标题')
  calls[1].resolve()
  await settle()
  assert.equal(server.store[1].title, '草稿标题')
  assert.equal(ctx.pendingSaves.size, 0)
  assert.equal(ctx.failedSaves.value.size, 0)
  assert.ok(fetchCalls.length >= 1)
})

test('多行保存部分失败：只标失败行未保存，重试后恢复一致', async () => {
  // B2 适配：完成类父子派生已由服务端原子完成（不再有「父状态单独保存失败」）；
  // 本用例保留原业务核心——同一轮多行保存部分失败时只标失败行、成功行不标、
  // 失败字段保留可重试、不整页重载、重试后与服务端一致。
  const parent = row(10, { title: '父任务' })
  const child = row(11, { parentId: 10, title: '子任务' })
  parent.children.push(child)
  const server = makeServer({
    10: { title: '父任务', status: 0 },
    11: { title: '子任务', status: 0, progress: 0 },
  })
  const { calls, httpPut } = makePut(server, { failWhen: (body, index) => body.id === 10 && index === 0 })
  const { ctx, messages, fetchCalls } = harness({ rows: [parent], httpPut })

  // 先发父、后发子：父的第一条保存失败（与原用例同一失败注入）
  const savingParent = ctx.commitField(parent, 'title', '父任务改')
  const savingChild = ctx.commitField(child, 'title', '子任务改')
  await settle()
  assert.equal(calls.length, 2, '父与子是不同任务，应并发发出')
  const byId = Object.fromEntries(calls.map(c => [c.body.id, c]))
  byId[11].resolve()
  await Promise.all([savingParent, savingChild])
  await settle()

  assert.equal(server.store[11].title, '子任务改', '子任务保存成功')
  assert.equal(server.store[10].title, '父任务', '父任务保存失败，服务端保持原值')
  assert.equal(parent.title, '父任务改', '视图保留本地编辑（不被失败回滚）')
  assert.equal(ctx.failedSaves.value.has(10), true, '失败的父任务行标记未保存')
  assert.equal(ctx.failedSaves.value.has(11), false, '成功的子任务行不标记')
  assert.equal(ctx.pendingSaves.get(10)?.title, '父任务改', '父任务待保存字段保留')
  assert.equal(fetchCalls.length, 0, '部分失败不得整页重载')
  assert.equal(messages.warning.length, 1, '部分失败必须明确反馈')
  assert.equal(messages.success.length, 0, '不得误报全部成功')

  ctx.retrySave(10)
  await settle()
  const retry = calls.find(c => c !== byId[10] && c.body.id === 10)
  assert.ok(retry, '重试应发出父任务保存')
  retry.resolve()
  await settle()
  assert.equal(server.store[10].title, '父任务改', '重试后父子字段与服务端一致')
  assert.equal(ctx.failedSaves.value.size, 0)
  assert.equal(ctx.pendingSaves.size, 0)
})

test('不同任务的保存互不影响：并发发出、逆序完成各自正确', async () => {
  const a = row(10)
  const b = row(20)
  const server = makeServer({ 10: { title: '任务10' }, 20: { title: '任务20' } })
  const { calls, httpPut } = makePut(server)
  const { ctx } = harness({ rows: [a, b], httpPut })

  const pa = ctx.commitField(a, 'title', '十号改')
  const pb = ctx.commitField(b, 'title', '二十号改')
  await settle()
  assert.equal(calls.length, 2, '不同任务应并发发出（互不排队）')

  // 逆序完成：后发的先回
  calls[1].resolve()
  await settle()
  calls[0].resolve()
  await pa
  await pb

  assert.equal(server.store[10].title, '十号改')
  assert.equal(server.store[20].title, '二十号改')
  assert.equal(ctx.pendingSaves.size, 0)
  assert.equal(ctx.failedSaves.value.size, 0)
})

test('保存在途时重新加载列表：在途字段先落回视图，确认后不覆盖用户输入', async () => {
  const server = makeServer({ 1: { title: '服务端标题' } })
  const { calls, httpPut } = makePut(server)
  const t = row(1)
  const { ctx } = harness({
    rows: [t], httpPut,
    fetchRows: async () => [apiRow(1, { title: '服务端标题' })],
  })

  const saving = ctx.commitField(t, 'title', '编辑中标题')
  await settle()
  assert.equal(calls.length, 1, '请求已发出但尚未确认')

  await ctx.loadTasks() // 回读时服务端还是旧标题
  assert.equal(ctx.tasks.value[0].title, '编辑中标题',
    '保存在途时重新加载，在途未确认字段必须先落回视图（不被旧值冲掉）')

  calls[0].resolve()
  await saving
  await settle()
  assert.equal(ctx.tasks.value[0].title, '编辑中标题', '确认回调不得覆盖视图内容')
  assert.equal(server.store[1].title, '编辑中标题')
  assert.equal(ctx.pendingSaves.size, 0)
  assert.equal(ctx.failedSaves.value.size, 0)
})

test('清空计划日期提交 clearFields（与「未提交」语义区分）', async () => {
  const server = makeServer({ 1: { title: '任务1', planDate: '2026-12-01' } })
  const { calls, httpPut } = makePut(server)
  const t = row(1, { planDate: '2026-12-01' })
  const { ctx } = harness({ rows: [t], httpPut })

  const p = ctx.commitField(t, 'planDate', '')
  await settle()
  assert.equal(calls[0].body.planDate, null)
  assert.deepEqual([...calls[0].body.clearFields], ['planDate'], '清空必须显式声明 clearFields')
  calls[0].resolve()
  await p
  assert.equal(server.store[1].planDate, null, '服务端按 clearFields 清成 NULL')
})

test('列表读取晚于保存确认：丢弃旧快照并重新回读，已保存标题不回退', async () => {
  const server = makeServer({ 1: { title: '旧标题' } })
  const { calls, httpPut } = makePut(server)
  const reads = [deferred(), deferred()]
  const t = row(1, { title: '旧标题' })
  let readIndex = 0
  const { ctx } = harness({ rows: [t], httpPut, fetchRows: () => reads[readIndex++].promise })

  const saving = ctx.commitField(t, 'title', '已保存的新标题')
  await settle()
  const loading = ctx.loadTasks()
  calls[0].resolve()
  await saving
  assert.equal(ctx.pendingSaves.size, 0, '确认后不依赖待保存记录保护新值')
  reads[0].resolve([apiRow(1, { title: '旧标题' })])
  await settle()
  assert.equal(ctx.tasks.value[0].title, '已保存的新标题', '旧快照不得短暂显示')
  assert.equal(readIndex, 2, '保存跨越读取时重新获取服务端数据')
  assert.equal(ctx.loading.value, true, '重新回读期间保持加载状态')
  reads[1].resolve([apiRow(1, { title: server.store[1].title, category: '服务端新分类' })])
  await loading
  assert.equal(ctx.tasks.value[0].title, server.store[1].title)
  assert.equal(ctx.tasks.value[0].category, '服务端新分类', '未编辑字段仍采用最新服务端值')
  assert.equal(ctx.loading.value, false)
  assert.equal(ctx.failedSaves.value.size, 0)
})

test('重新回读期间再次保存成功：持续拒绝旧快照，并保留完成时间派生', async () => {
  const server = makeServer({ 1: { title: '任务1', status: 0, progress: 0 } })
  const { calls, httpPut } = makePut(server)
  const reads = [deferred(), deferred(), deferred()]
  let readIndex = 0
  const t = row(1)
  const completionDeferred = deferred()
  const { ctx, completionCalls } = harness({
    rows: [t], httpPut, fetchRows: () => reads[readIndex++].promise,
    complete: (id, completed) => {
      completionCalls.push({ id, completed })
      return completionDeferred.promise
    },
  })
  const loading = ctx.loadTasks()
  const first = ctx.commitField(t, 'title', '新标题')
  await settle()
  calls[0].resolve()
  await first
  reads[0].resolve([apiRow(1, { title: '旧标题' })])
  await settle()
  assert.equal(readIndex, 2)

  // B2：完成走统一完成接口（不再 PUT /tasks），返回受影响确认结果
  const doneAt = '2026-12-13T10:30:00'
  const completing = ctx.toggleDone(t, true)
  await settle()
  assert.equal(completionCalls.length, 1, '完成必须调用统一完成接口')
  assert.equal(completionCalls[0].completed, true)
  completionDeferred.resolve({
    taskId: 1, completed: true, affectedCount: 1,
    affectedTasks: [{ id: 1, status: 2, progress: 100, finishTime: doneAt }],
  })
  await completing
  reads[1].resolve([apiRow(1, { title: '新标题', status: 0, finishTime: null })]) // 完成前的旧快照
  await settle()
  assert.equal(readIndex, 3, '第二次成功写入同样使正在读取的快照失效')
  assert.equal(ctx.tasks.value[0].status, 'done')
  assert.equal(ctx.tasks.value[0].finishTime, doneAt, '完成时间来自服务端确认结果')
  reads[2].resolve([apiRow(1, { title: '新标题', status: 2, progress: 100, finishTime: doneAt })])
  await loading
  assert.equal(ctx.tasks.value[0].status, 'done')
  assert.equal(ctx.tasks.value[0].progress, 100)
  assert.equal(ctx.tasks.value[0].finishTime, doneAt)
})

test('重新回读时仍有更新的保存排队：服务端确认值不得冲掉后续草稿', async () => {
  const server = makeServer({ 1: { title: '旧标题' } })
  const { calls, httpPut } = makePut(server)
  const oldRead = deferred()
  let readIndex = 0
  const t = row(1, { title: '旧标题' })
  const { ctx } = harness({ rows: [t], httpPut, fetchRows: async () => {
    if (readIndex++ === 0) return await oldRead.promise
    return [apiRow(1, { title: server.store[1].title })]
  } })
  const first = ctx.commitField(t, 'title', '第一次标题')
  await settle()
  const loading = ctx.loadTasks()
  const second = ctx.commitField(t, 'title', '后续草稿')
  calls[0].resolve()
  await first
  await settle()
  assert.equal(calls.length, 2)
  oldRead.resolve([apiRow(1, { title: '旧标题' })])
  await loading
  assert.equal(readIndex, 2)
  assert.equal(ctx.tasks.value[0].title, '后续草稿')
  assert.equal(ctx.pendingSaves.get(1).title, '后续草稿')
  calls[1].resolve()
  await second
  assert.equal(ctx.tasks.value[0].title, server.store[1].title)
  assert.equal(ctx.pendingSaves.size, 0)
})

for (const outcome of ['成功', '失败']) {
  test(`旧列表重新回读时切换范围：旧请求${outcome}均不污染新列表或再次回读`, async () => {
    const server = makeServer({ 1: { title: '旧标题' } })
    const { calls, httpPut } = makePut(server)
    const reads = [deferred(), deferred()]
    let companyReads = 0
    const t = row(1, { title: '旧标题' })
    const { ctx, fetchCalls } = harness({ rows: [t], httpPut, fetchRows: async scope => {
      if (scope === 'PERSONAL') return [apiRow(20, { title: '个人任务', taskScope: 'PERSONAL' })]
      return await reads[companyReads++].promise
    } })
    const loading = ctx.loadTasks()
    const saving = ctx.commitField(t, 'title', '已保存标题')
    await settle()
    calls[0].resolve()
    await saving
    reads[0].resolve([apiRow(1, { title: '旧标题' })])
    await settle()
    assert.equal(companyReads, 2)
    await ctx.switchScope('PERSONAL')
    await settle()
    ctx.editing.value = { id: 20, field: 'title' }
    ctx.titleDraft.value = '个人草稿'
    ctx.selectedId.value = 20
    if (outcome === '成功') reads[1].resolve([apiRow(1, { title: '旧范围数据' })])
    else reads[1].reject(new Error('旧范围读取失败'))
    await loading
    assert.equal(ctx.tasks.value[0].id, 20)
    assert.equal(ctx.editing.value.id, 20)
    assert.equal(ctx.titleDraft.value, '个人草稿')
    assert.equal(ctx.selectedId.value, 20)
    assert.equal(ctx.loadFailed.value, false)
    assert.equal(ctx.loading.value, false)
    assert.equal(fetchCalls.length, 3, '过期回读不得继续发请求')
  })
}
