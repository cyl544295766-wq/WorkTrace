import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import assert from 'node:assert/strict'
import ts from 'typescript'

// B2 统一任务完成逻辑测试：AST 抽取 TaskList.vue 与 Home.vue 的真实业务函数运行，
// 完成接口 / 网络 / 确认弹窗 / 消息全部可控注入——覆盖「接线后的完整完成路径」，
// 不在测试里复制一份简化完成规则。
const taskListSource = readFileSync(new URL('../src/views/TaskList.vue', import.meta.url), 'utf8')
  .split('<script setup lang="ts">')[1].split('</script>')[0]
const homeSource = readFileSync(new URL('../src/views/Home.vue', import.meta.url), 'utf8')
  .split('<script setup lang="ts">')[1].split('</script>')[0]

function extract(source, file, names) {
  const ast = ts.createSourceFile(file, source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS)
  return names.map((name) => {
    const node = ast.statements.find((n) => ts.isFunctionDeclaration(n) && n.name?.text === name)
    assert.ok(node, `组件函数 ${name} 必须存在`)
    return node.getText(ast)
  }).join('\n')
}

function transpile(code, module = ts.ModuleKind.None) {
  return ts.transpileModule(code, {
    compilerOptions: { module, target: ts.ScriptTarget.ES2022 },
  }).outputText
}

const taskListCode = transpile(extract(taskListSource, 'TaskList.ts', [
  // 完成核心与入口
  'toggleDone', 'batchSetDone', 'batchDelete', 'commitField', 'commitProgress',
  'runCompletion', 'applyAffectedTasks', 'fromApiStatus',
  'verifyCompletionOutcome', 'applyChainFromRows', 'apiErrorCode', 'dedupeTopTargets',
  // 完成依赖的保存 / 派生 / 加载 / 切换链
  'snapshot', 'savedFields', 'changedFields', 'persistDiff', 'enqueueSave', 'flushTaskSave',
  'buildUpdateBody', 'retrySave', 'reapplyPendingSaves', 'clampProgress',
  'loadTasks', 'flushPendingEdit', 'switchScope',
  'syncParents', 'findTask', 'buildTree', 'fromApi', 'unfinishedFirst',
]))
const homeCode = transpile(extract(homeSource, 'Home.ts', [
  'toggleKeyRow', 'countUnfinishedDescendants', 'loadTasks',
]))

const guardSource = readFileSync(new URL('../src/utils/latestRequest.ts', import.meta.url), 'utf8')
const focusSource = readFileSync(new URL('../src/utils/focusTasks.ts', import.meta.url), 'utf8')
// 带 import/export 的工具源必须按 ESM 输出（与 save-order 同一技法）
const { createLatestGuard } = await import(`data:text/javascript;base64,${
  Buffer.from(transpile(guardSource, ts.ModuleKind.ES2022)).toString('base64')
}`)
const { buildFocusTasks } = await import(`data:text/javascript;base64,${
  Buffer.from(transpile(focusSource, ts.ModuleKind.ES2022)).toString('base64')
}`)

function deferred() {
  let resolve, reject
  const promise = new Promise((ok, fail) => { resolve = ok; reject = fail })
  return { promise, resolve, reject }
}

async function settle(rounds = 20) {
  for (let i = 0; i < rounds; i++) await new Promise((ok) => setTimeout(ok, 0))
}

/** 视图模型行（Task 形状） */
function row(id, over = {}) {
  return {
    id, title: `任务${id}`, category: 'FEATURE', status: 'todo', priority: 'medium',
    progress: 0, hours: 0, parentId: null, isKey: 0,
    taskScope: 'COMPANY', finishTime: '', children: [], ...over,
  }
}

/** 服务端行（ApiTask/TaskRow 形状，供 loadTasks 与核实回读） */
function apiRow(id, over = {}) {
  return {
    id, title: `任务${id}`, status: 0, priority: 2, progress: 0,
    actualHours: null, parentId: null, category: 'FEATURE', isKey: 0,
    taskScope: 'COMPANY', finishTime: null, createTime: null, ...over,
  }
}

/** 完成接口可注入 mock：记录调用；complete 可返回受控 Promise（resolve=VO / reject=错误） */
function makeComplete() {
  const calls = []
  let impl = null
  const setCompletion = (id, completed) => {
    calls.push({ id, completed })
    if (impl) return impl(id, completed)
    return Promise.resolve({
      taskId: id, completed, affectedCount: 0, affectedTasks: [],
    })
  }
  return { calls, setCompletion, setImpl(fn) { impl = fn } }
}

function makeMessages() {
  const messages = { success: [], warning: [], error: [] }
  const ElMessage = {
    success: (m) => messages.success.push(m),
    warning: (m) => messages.warning.push(m),
    error: (m) => messages.error.push(m),
    info: (m) => messages.warning.push(m),
  }
  return { messages, ElMessage }
}

/* ════════ TaskList harness（任务管理完成路径） ════════ */

function harness({ rows = [], httpPut, fetchRows, complete, confirmFn } = {}) {
  const { messages, ElMessage } = makeMessages()
  const { calls: completionCalls, setCompletion, setImpl } = makeComplete()
  if (complete) setImpl(complete)
  const confirmCtl = {
    calls: 0,
    fn: confirmFn ?? null,
    set(fn) { this.fn = fn },
  }
  const ElMessageBox = {
    confirm: () => {
      confirmCtl.calls++
      return confirmCtl.fn ? confirmCtl.fn() : Promise.resolve()
    },
  }
  const fetchCalls = []
  const toggles = []
  const ctxObj = {
    console, ElMessage, ElMessageBox,
    scopeVersion: 0, confirmedSaveVersion: 0, disposed: false,
    loadGuard: createLatestGuard(), scopeSwitchGuard: createLatestGuard(),
    taskScope: { value: 'COMPANY' },
    tasks: { value: rows },
    loading: { value: false }, loadFailed: { value: false }, loadErrorMsg: { value: '' },
    editing: { value: null }, titleDraft: { value: '' },
    categoryInputMode: { value: false }, categoryDraft: { value: '' },
    selectedId: { value: null }, selectedRows: { value: [] },
    expandedIds: { value: new Set() }, page: { value: 1 }, pageSize: { value: 10 },
    rowDepth: new Map(),
    tableRef: {
      value: {
        setCurrentRow() {},
        toggleRowExpansion() {},
        toggleRowSelection(r, on) { toggles.push([r.id, on]) },
      },
    },
    failedSaves: { value: new Set() },
    pendingSaves: new Map(), saveChains: new Map(),
    batchDeleting: { value: false }, batchCompleting: { value: false },
    deletingIds: new Set(), completingIds: new Set(), completionQueues: new Map(), sessionDeletedIds: new Set(),
    progressBaseline: null,
    STATUS_TO_API: { todo: 0, doing: 1, done: 2, delayed: 3 },
    PRIORITY_TO_API: { low: 1, medium: 2, high: 3 },
    httpPut: httpPut ?? (() => Promise.resolve({ finishTime: '' })),
    setCompletion,
    fetchAllTaskRows: async (scope) => {
      fetchCalls.push(scope)
      return fetchRows ? await fetchRows(scope) : []
    },
    clearSelection: () => { ctxObj.selectedRows.value = [] },
  }
  Object.defineProperty(ctxObj, 'visibleTasks', {
    get() {
      const flat = []
      const walk = (list) => list.forEach((t) => { flat.push(t); walk(t.children) })
      walk(ctxObj.tasks.value)
      return { value: flat }
    },
  })
  const ctx = vm.createContext(ctxObj)
  vm.runInContext(taskListCode, ctx)
  return { ctx, messages, completionCalls, confirmCtl, fetchCalls, toggles, ElMessage }
}

/* ════════ Home harness（今日聚焦完成路径） ════════ */

function homeHarness({ rows = [], fetchRows, complete, confirmFn } = {}) {
  const { messages, ElMessage } = makeMessages()
  const { calls: completionCalls, setCompletion, setImpl } = makeComplete()
  if (complete) setImpl(complete)
  const confirmCtl = {
    calls: 0,
    fn: confirmFn ?? null,
    set(fn) { this.fn = fn },
  }
  const ElMessageBox = {
    confirm: () => {
      confirmCtl.calls++
      return confirmCtl.fn ? confirmCtl.fn() : Promise.resolve()
    },
  }
  const fetchCalls = []
  const ctxObj = {
    console, ElMessage, ElMessageBox,
    scopeVersion: 0, confirmedSaveVersion: 0,
    loadGuard: createLatestGuard(),
    taskScope: { value: 'COMPANY' },
    tasks: { value: rows },
    loading: { value: false }, loadFailed: { value: false }, loadErrorMsg: { value: '' },
    completingKeyIds: { value: new Set() },
    setCompletion,
    fetchAllTaskRows: async (scope) => {
      fetchCalls.push(scope)
      return fetchRows ? await fetchRows(scope) : []
    },
  }
  const ctx = vm.createContext(ctxObj)
  vm.runInContext(homeCode, ctx)
  return { ctx, messages, completionCalls, confirmCtl, fetchCalls }
}



/* ════════ 1-3：首页今日聚焦完成 ════════ */

test('场景1 首页完成普通任务：调统一完成接口并回读刷新', async () => {
  const t = row(1, { isKey: 1 })
  const { ctx, completionCalls, fetchCalls } = homeHarness({
    rows: [t],
    fetchRows: async () => [apiRow(1, { isKey: 1, status: 2, finishTime: '2026-12-13T10:00:00' })],
  })

  await ctx.toggleKeyRow(t)

  assert.equal(completionCalls.length, 1, '调用统一完成接口')
  assert.equal(completionCalls[0].id, 1)
  assert.equal(completionCalls[0].completed, true)
  assert.equal(fetchCalls.length, 1, '成功后回读刷新')
  assert.equal(ctx.tasks.value[0].status, 2, '回读后的状态生效')
  assert.equal(ctx.loadFailed.value, false)
})

test('场景2 首页完成父任务：影响多个未完成子任务先确认；取消则不发请求', async () => {
  // 首页任务为扁平行（无 children 数组），后代关系由 parentId 推导
  const parent = row(10, { isKey: 1, status: 1 })
  const c1 = row(11, { parentId: 10, status: 0 })
  const c2 = row(12, { parentId: 10, status: 1 })
  let confirmAnswer = 'cancel'
  const { ctx, completionCalls, confirmCtl } = homeHarness({
    rows: [parent, c1, c2],
    confirmFn: () => (confirmAnswer === 'cancel' ? Promise.reject(new Error('用户取消')) : Promise.resolve()),
    fetchRows: async () => [apiRow(10, { status: 2 }), apiRow(11, { parentId: 10, status: 2 }), apiRow(12, { parentId: 10, status: 2 })],
  })

  await ctx.toggleKeyRow(parent)
  assert.equal(confirmCtl.calls, 1, '影响 2 个未完成后代 → 必须确认')
  assert.equal(completionCalls.length, 0, '取消确认不发送请求')

  confirmAnswer = 'ok'
  await ctx.toggleKeyRow(parent)
  assert.equal(completionCalls.length, 1, '确认后发送一次完成请求')
  assert.equal(completionCalls[0].id, 10)
  assert.equal(completionCalls[0].completed, true)
})

test('场景3 首页完成最后一个子任务：无未完成后代不弹确认', async () => {
  const parent = row(10, { status: 1 })
  const done1 = row(11, { parentId: 10, status: 2 })
  const target = row(12, { parentId: 10, isKey: 1, status: 0 })
  parent.children = [done1, target]
  const { ctx, completionCalls, confirmCtl } = homeHarness({
    rows: [target],
    fetchRows: async () => [apiRow(12, { isKey: 1, status: 2 })],
  })
  // 焦点行是子任务本身：其无后代 → 0 个未完成子任务 → 不确认
  await ctx.toggleKeyRow(target)
  assert.equal(confirmCtl.calls, 0, '没有未完成后代 → 不弹确认')
  assert.equal(completionCalls.length, 1)
  assert.equal(completionCalls[0].id, 12)
  void parent
  void done1
})

/* ════════ 4-6：任务管理完成与联动同步 ════════ */

test('场景4 任务管理完成任务：应用服务端确认结果并成功提示', async () => {
  const t = row(1)
  const { ctx, messages, completionCalls } = harness({
    rows: [t],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 1,
      affectedTasks: [{ id, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
    }),
  })

  await ctx.toggleDone(t, true)

  assert.equal(completionCalls.length, 1)
  assert.equal(t.status, 'done', '本地状态来自服务端确认结果')
  assert.equal(t.progress, 100)
  assert.equal(t.finishTime, '2026-12-13T10:00:00', '完成时间以服务端为准')
  assert.equal(messages.success.length, 1)
  assert.match(messages.success[0], /已标记为完成/)
})

test('场景5 任务管理取消完成：清空完成时间并提示未完成', async () => {
  const t = row(1, { status: 'done', progress: 100, finishTime: '2026-12-13T10:00:00' })
  const { ctx, messages, completionCalls } = harness({
    rows: [t],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 1,
      affectedTasks: [{ id, status: 0, progress: 0, finishTime: null }],
    }),
  })

  await ctx.toggleDone(t, false)

  assert.equal(completionCalls[0].completed, false)
  assert.equal(t.status, 'todo')
  assert.equal(t.progress, 0)
  assert.equal(t.finishTime, '', '取消完成清空完成时间')
  assert.match(messages.success[0], /已标记为未完成/)
})

test('场景6 父子任务联动结果同步：受影响祖先随 VO 一并应用', async () => {
  const parent = row(10, { status: 'done', progress: 100, finishTime: '2026-12-12T09:00:00' })
  const child = row(11, { parentId: 10, status: 'done', progress: 100, finishTime: '2026-12-12T09:00:00' })
  parent.children = [child]
  const { ctx, completionCalls } = harness({
    rows: [parent],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 2,
      affectedTasks: [
        { id: 11, status: 0, progress: 0, finishTime: null },
        { id: 10, status: 1, progress: 50, finishTime: null },
      ],
    }),
  })

  await ctx.toggleDone(child, false)

  assert.equal(completionCalls.length, 1)
  assert.equal(child.status, 'todo')
  assert.equal(child.finishTime, '')
  assert.equal(parent.status, 'doing', '受影响祖先回退进行中（服务端确认）')
  assert.equal(parent.progress, 50, '祖先进度按服务端确认值同步')
  assert.equal(parent.finishTime, '', '祖先完成时间清空')
})

/* ════════ 7-8：入口一致与防重 ════════ */

test('场景7 首页与任务管理入口调用一致：同一 id、同一 completed 语义', async () => {
  const home = homeHarness({
    rows: [row(7, { isKey: 1 })],
    fetchRows: async () => [apiRow(7, { status: 2 })],
  })
  await home.ctx.toggleKeyRow(home.ctx.tasks.value[0])

  const list = harness({ rows: [row(7)] })
  await list.ctx.toggleDone(list.ctx.tasks.value[0], true)

  assert.deepEqual(
    { id: home.completionCalls[0].id, completed: home.completionCalls[0].completed },
    { id: list.completionCalls[0].id, completed: list.completionCalls[0].completed },
    '两入口必须调用同一完成语义（id + completed 完全一致）',
  )
})

test('场景8 快速连续点击防重：在途期间第二次点击不重复发请求', async () => {
  const gate = deferred()
  const t = row(1)
  const { ctx, completionCalls } = harness({
    rows: [t],
    complete: () => gate.promise,
  })

  const first = ctx.toggleDone(t, true)
  await settle()
  assert.equal(completionCalls.length, 1, '第一次点击已发出')
  await ctx.toggleDone(t, true) // 在途期间再次点击
  assert.equal(completionCalls.length, 1, '在途期间不得重复发请求')

  gate.resolve({
    taskId: 1, completed: true, affectedCount: 1,
    affectedTasks: [{ id: 1, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
  })
  await first
  assert.equal(t.status, 'done')
})

/* ════════ 9-11：批量完成 ════════ */

test('场景9 批量完成父子去重：父子同选只发一次最外层请求', async () => {
  const parent = row(10)
  const child = row(11, { parentId: 10 })
  parent.children = [child]
  const { ctx, completionCalls, messages } = harness({
    rows: [parent],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 2,
      affectedTasks: [
        { id: 10, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' },
        { id: 11, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' },
      ],
    }),
  })
  ctx.selectedRows.value = [parent, child]

  await ctx.batchSetDone(true)

  assert.equal(completionCalls.length, 1, '父子同选只处理最外层目标')
  assert.equal(completionCalls[0].id, 10)
  assert.equal(parent.status, 'done')
  assert.equal(child.status, 'done', '子任务随 VO 同步')
  assert.match(messages.success[0], /已将1个任务标记为完成/)
  assert.equal(ctx.selectedRows.value.length, 0, '成功目标取消选中')
})

test('场景10 批量取消完成：全部成功提示与状态回退', async () => {
  const a = row(1, { status: 'done', progress: 100, finishTime: '2026-12-12T09:00:00' })
  const b = row(2, { status: 'done', progress: 100, finishTime: '2026-12-12T09:00:00' })
  const { ctx, completionCalls, messages } = harness({
    rows: [a, b],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 1,
      affectedTasks: [{ id, status: 0, progress: 0, finishTime: null }],
    }),
  })
  ctx.selectedRows.value = [a, b]

  await ctx.batchSetDone(false)

  assert.equal(completionCalls.length, 2, '两个独立目标各一次')
  assert.ok(completionCalls.every((c) => c.completed === false))
  assert.equal(a.status, 'todo')
  assert.equal(a.finishTime, '')
  assert.equal(b.status, 'todo')
  assert.match(messages.success[0], /已将2个任务标记为未完成/)
  assert.equal(messages.warning.length + messages.error.length, 0)
})

test('场景11 批量部分失败：警告提示、失败任务保留选中可重试', async () => {
  const a = row(1)
  const b = row(2)
  const { ctx, completionCalls, messages } = harness({
    rows: [a, b],
    complete: async (id, completed) => {
      if (id === 2) throw { code: 400, message: '模拟业务失败' }
      return {
        taskId: id, completed, affectedCount: 1,
        affectedTasks: [{ id, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
      }
    },
  })
  ctx.selectedRows.value = [a, b]

  await ctx.batchSetDone(true)

  assert.equal(completionCalls.length, 2, '两个目标都尝试过')
  assert.equal(a.status, 'done', '成功目标已生效')
  assert.equal(b.status, 'todo', '失败目标本地保留原状')
  assert.equal(messages.success.length, 0, '部分失败绝不 success')
  assert.equal(messages.warning.length, 1)
  assert.match(messages.warning[0], /成功标记完成1个任务，1个失败或未执行，失败任务已保留，可重试/)
  assert.equal(ctx.selectedRows.value.length, 1, '失败任务保持选中')
  assert.equal(ctx.selectedRows.value[0].id, 2)
  assert.equal(ctx.batchCompleting.value, false, '结束后释放状态')
})

/* ════════ 12：网络超时结果核实 ════════ */

test('场景12 网络超时后受保护回读核实：服务端已完成 → 确认；核实失败 → 明确未知', async () => {
  // ① 超时但服务端实际已完成 → 回读核实为成功
  const t1 = row(1)
  const h1 = harness({
    rows: [t1],
    complete: () => Promise.reject({ code: -1, message: '请求超时' }),
    fetchRows: async () => [apiRow(1, { status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' })],
  })
  await h1.ctx.toggleDone(t1, true)
  assert.equal(h1.fetchCalls.length, 1, '未知结果必须回读核实')
  assert.equal(t1.status, 'done', '核实为已完成 → 应用服务端状态')
  assert.equal(h1.messages.success.length, 1, '核实成功 → 成功提示')
  assert.equal(h1.messages.warning.length, 0)

  // ② 超时且回读也失败 → 明确提示未知，不假定成功或失败
  const t2 = row(2)
  const h2 = harness({
    rows: [t2],
    complete: () => Promise.reject({ code: -1, message: '请求超时' }),
    fetchRows: async () => { throw new Error('offline') },
  })
  await h2.ctx.toggleDone(t2, true)
  assert.equal(t2.status, 'todo', '核实失败 → 本地不得假定成功')
  assert.equal(h2.messages.success.length, 0)
  assert.equal(h2.messages.warning.length, 1)
  assert.match(h2.messages.warning[0], /暂时无法确认，请重新加载核实/)
})

/* ════════ 13-14：范围切换与旧列表竞态 ════════ */

test('场景13 范围切换期间完成请求返回：不污染新范围视图', async () => {
  const oldTask = row(1)
  const gate = deferred() // 完成请求挂起，确保响应晚于范围切换
  const { ctx, completionCalls } = harness({
    rows: [oldTask],
    complete: () => gate.promise,
    fetchRows: async (scope) => (scope === 'PERSONAL' ? [apiRow(900, { taskScope: 'PERSONAL' })] : []),
  })

  const completing = ctx.toggleDone(oldTask, true)
  await settle()
  assert.equal(completionCalls.length, 1, '请求已发出（在途）')
  await ctx.switchScope('PERSONAL') // 完成在途时切换范围
  await settle()
  gate.resolve({
    taskId: 1, completed: true, affectedCount: 1,
    affectedTasks: [{ id: 1, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
  })
  await completing

  assert.equal(ctx.taskScope.value, 'PERSONAL')
  assert.equal(ctx.tasks.value.map((t) => t.id).join(','), '900', '新范围视图不被旧完成回调污染')
  assert.equal(ctx.findTask(1), undefined, '旧范围任务不在新视图')
})

test('场景14 旧列表响应晚于完成返回：强制重读，不得恢复旧状态', async () => {
  const reads = [deferred(), deferred()]
  let readIndex = 0
  const t = row(1)
  const { ctx } = harness({
    rows: [t],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 1,
      affectedTasks: [{ id, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
    }),
    fetchRows: () => reads[readIndex++].promise,
  })

  const loading = ctx.loadTasks() // 旧读取在途
  await settle()
  assert.equal(readIndex, 1)

  await ctx.toggleDone(t, true) // 完成成功 → confirmedSaveVersion++
  reads[0].resolve([apiRow(1, { status: 0 })]) // 完成前的旧快照此刻才返回
  await settle()
  assert.equal(readIndex, 2, '跨越已完成写入的旧读取必须重读')
  assert.equal(ctx.tasks.value[0].status, 'done', '旧快照被丢弃，不得把已完成回退为未完成')

  reads[1].resolve([apiRow(1, { status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' })])
  await loading
  assert.equal(ctx.tasks.value[0].status, 'done', '重读后的最新状态生效（fromApi 映射）')
  assert.equal(ctx.tasks.value[0].finishTime, '2026-12-13T10:00:00')
})

/* ════════ 15-16：待保存字段与草稿 ════════ */

test('场景15 完成任务不覆盖其他待保存字段', async () => {
  const t = row(1, { title: '原标题' })
  const { ctx } = harness({
    rows: [t],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 1,
      affectedTasks: [{ id, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
    }),
  })
  ctx.pendingSaves.set(1, { title: '未保存的新标题' }) // 此前失败的标题补丁

  await ctx.toggleDone(t, true)

  assert.equal(t.status, 'done')
  assert.equal(t.title, '原标题', '行上标题不被完成操作改写')
  assert.deepEqual(ctx.pendingSaves.get(1), { title: '未保存的新标题' },
    '非状态字段的待保存补丁原样保留')
  assert.equal(ctx.pendingSaves.get(1).status, undefined, '状态补丁被服务端确认结果清理（防旧值回刷）')
})

test('场景16 保存失败的编辑草稿在完成后仍然保留', async () => {
  const t = row(1, { title: '页面标题' })
  const { ctx } = harness({
    rows: [t],
    httpPut: () => Promise.reject({ code: 500, message: '模拟保存失败' }),
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 1,
      affectedTasks: [{ id, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
    }),
  })
  // 先制造一次失败的字段保存
  await ctx.commitField(t, 'title', '编辑中的草稿标题')
  assert.equal(ctx.failedSaves.value.has(1), true, '失败徽标存在')
  assert.equal(ctx.pendingSaves.get(1)?.title, '编辑中的草稿标题')

  await ctx.toggleDone(t, true)

  assert.equal(t.status, 'done')
  const pending = ctx.pendingSaves.get(1)
  assert.equal(pending?.title, '编辑中的草稿标题', '完成操作不得丢掉失败草稿')
  assert.equal(Object.keys(pending ?? {}).length, 1, '只保留草稿字段（跨 realm 对象逐字段断言）')
  assert.equal(ctx.failedSaves.value.has(1), true, '徽标保留，可继续重试')
})

/* ════════ 17-19：首页统计/补位/回读失败 ════════ */

test('场景17 成功完成后首页重点任务自动补位', async () => {
  const k1 = row(1, { isKey: 1, status: 0 })
  const k2 = row(2, { isKey: 1, status: 0 })
  const before = buildFocusTasks([k1, k2])
  assert.equal(before.items.length, 2, '完成前两个重点在列')

  const { ctx } = homeHarness({
    rows: [k1, k2],
    fetchRows: async () => [apiRow(1, { isKey: 1, status: 2 }), apiRow(2, { isKey: 1, status: 0 })],
  })
  await ctx.toggleKeyRow(ctx.tasks.value[0])

  const after = buildFocusTasks(ctx.tasks.value)
  assert.equal(after.items.length, 1, '已完成重点移出聚焦')
  assert.equal(after.items[0].id, 2, '后续符合条件的重点自动补位')
})

test('场景18 首页统计随回读同步更新', async () => {
  const k = row(1, { isKey: 1, status: 1 })
  const other = row(2, { status: 1 })
  const { ctx } = homeHarness({
    rows: [k, other],
    fetchRows: async () => [apiRow(1, { isKey: 1, status: 2 }), apiRow(2, { status: 1 })],
  })
  const countDone = (list) => list.filter((t) => t.status === 2).length
  assert.equal(countDone(ctx.tasks.value), 0, '完成前已完成数为 0')

  await ctx.toggleKeyRow(ctx.tasks.value[0])

  assert.equal(ctx.tasks.value.length, 2, '任务总数不变')
  assert.equal(countDone(ctx.tasks.value), 1, '已完成数随回读 +1（KPI/走势/分布同源）')
  assert.equal(ctx.tasks.value[1].status, 1, '未参与任务状态不变')
})

test('场景19 完成成功但回读失败：明确提示保存成功、刷新失败', async () => {
  const k = row(1, { isKey: 1 })
  const { ctx, messages } = homeHarness({
    rows: [k],
    fetchRows: async () => { throw new Error('网络异常') },
  })

  await ctx.toggleKeyRow(ctx.tasks.value[0])

  assert.equal(ctx.loadFailed.value, true, '回读失败进入失败态')
  assert.equal(messages.error.length, 0, '不得提示完成操作失败')
  assert.equal(messages.warning.length, 1)
  assert.match(messages.warning[0], /任务已完成，但列表刷新失败，请稍后重试/)
})

/* ════════ 20-22：交错守卫 / 零父级 PUT / 无关任务不变 ════════ */

test('场景20 完成与删除、迁移请求交错：入口互斥守卫生效', async () => {
  const t = row(1)
  const { ctx, completionCalls, confirmCtl } = harness({ rows: [t] })
  ctx.selectedRows.value = [t]

  // 删除进行中 → 完成入口直接返回
  ctx.batchDeleting.value = true
  await ctx.toggleDone(t, true)
  await ctx.batchSetDone(true)
  assert.equal(completionCalls.length, 0, '删除进行中不得发起完成请求')
  ctx.batchDeleting.value = false

  // 完成进行中 → 删除/迁移/批量完成入口直接返回
  ctx.batchCompleting.value = true
  const confirmBefore = confirmCtl.calls
  await ctx.batchDelete()
  await ctx.batchSetDone(true)
  assert.equal(confirmCtl.calls, confirmBefore, '完成进行中不得弹出删除确认')
  assert.equal(completionCalls.length, 0, '完成进行中不得重复发起批量完成')
  ctx.batchCompleting.value = false
})

test('场景21 完成操作不触发任何父级 PUT（统一走完成接口）', async () => {
  const parent = row(10, { status: 'doing' })
  const child = row(11, { parentId: 10 })
  parent.children = [child]
  const putCalls = []
  const { ctx } = harness({
    rows: [parent],
    httpPut: (url, body) => { putCalls.push({ url, body }); return Promise.resolve({ finishTime: '' }) },
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 2,
      affectedTasks: completed
        ? [
            { id: 11, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' },
            { id: 10, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' },
          ]
        : [
            { id: 11, status: 0, progress: 0, finishTime: null },
            { id: 10, status: 1, progress: 50, finishTime: null },
          ],
    }),
  })
  ctx.selectedRows.value = [child]

  await ctx.batchSetDone(true)
  assert.equal(child.status, 'done')
  assert.equal(parent.status, 'done')

  await ctx.toggleDone(parent, false) // 取消也走完成接口
  assert.equal(putCalls.length, 0, '完成/取消全程零 PUT（父子状态都由完成接口确认）')
  assert.equal(parent.status, 'doing', '取消经完成接口回退祖先')
  assert.equal(child.status, 'todo')
  assert.equal(parent.finishTime, '')
})

test('场景22 未参与操作的其他任务保持不变', async () => {
  const target = row(1)
  const bystander = row(2, { title: '旁观任务', status: 'doing', progress: 40, isKey: 1, category: 'FEATURE' })
  const { ctx } = harness({
    rows: [target, bystander],
    complete: async (id, completed) => ({
      taskId: id, completed, affectedCount: 1,
      affectedTasks: [{ id, status: 2, progress: 100, finishTime: '2026-12-13T10:00:00' }],
    }),
  })
  ctx.expandedIds.value.add(2)
  ctx.pendingSaves.set(2, { category: 'BUG' })

  await ctx.toggleDone(target, true)

  assert.equal(target.status, 'done')
  assert.equal(bystander.title, '旁观任务')
  assert.equal(bystander.status, 'doing')
  assert.equal(bystander.progress, 40)
  assert.equal(bystander.isKey, 1)
  assert.equal(bystander.category, 'FEATURE')
  assert.ok(ctx.expandedIds.value.has(2), '无关任务展开状态不变')
  assert.deepEqual(ctx.pendingSaves.get(2), { category: 'BUG' }, '无关任务待保存字段不变')
  assert.equal(ctx.findTask(2), bystander, '对象引用不变')
})

const doneState = id => ({ id, status: 2, progress: 100, finishTime: '2026-12-14T10:00:00' })

test('分页前将已完成项移到全部未完成项之后，保留各组顺序和行引用', () => {
  const { ctx } = harness()
  const rows = Array.from({ length: 13 }, (_, i) =>
    ctx.fromApi(apiRow(i + 1, { status: [2, 3, 1, 2][i] ?? 0 })))
  const ordered = ctx.unfinishedFirst(rows)
  assert.equal(ordered.slice(0, 10).map(t => t.id).join(), '2,3,5,6,7,8,9,10,11,12')
  assert.equal(ordered.slice(10).map(t => t.id).join(), '13,1,4')
  assert.equal(ordered[11], rows[0])
  assert.equal(rows[0].id, 1)
})

test('同级子任务随完成和取消即时重排，孙任务始终跟随父行', async () => {
  const { ctx } = harness({
    complete: async (id, done) => ({ affectedTasks: done ? [doneState(id)] :
      [{ id, status: 0, progress: 0, finishTime: null }] }),
  })
  const root = ctx.fromApi(apiRow(1))
  const children = [2, 3, 4].map(id => ctx.fromApi(apiRow(id, { parentId: 1, status: id === 3 ? 2 : 0 })))
  root.children = children
  children[2].children = [ctx.fromApi(apiRow(5, { parentId: 4 }))]
  ctx.tasks.value = [root]
  const order = () => root.displayChildren.map(t => t.id).join()
  assert.equal(order(), '2,4,3')
  await ctx.toggleDone(children[0], true)
  assert.equal(order(), '4,2,3')
  assert.equal(root.displayChildren[0].children[0].id, 5)
  await ctx.toggleDone(children[0], false)
  assert.equal(order(), '2,4,3')
  assert.equal(root.children.map(t => t.id).join(), '2,3,4')
})

for (const mode of ['timeout', 'noop']) {
  test(mode + ' 回读同步整棵目标子树和祖先，保留无关草稿', async () => {
    const leaf = row(3, { parentId: 2, title: '本地草稿' })
    const target = row(2, { parentId: 1, children: [leaf] })
    const sibling = row(4, { parentId: 1, progress: 37 })
    const root = row(1, { children: [target, sibling] })
    const h = harness({
      rows: [root],
      complete: async () => {
        if (mode === 'timeout') throw { code: -1 }
        return { taskId: 2, completed: true, affectedCount: 0, affectedTasks: [] }
      },
      fetchRows: async () => [1, 2, 3, 4].map(id =>
        apiRow(id, { ...doneState(id), parentId: [null, null, 1, 2, 1][id] })),
    })
    await h.ctx.toggleDone(target, true)
    assert.equal(h.fetchCalls.length, 1)
    assert.equal(h.completionCalls.length, 1)
    assert.equal(h.messages.success.length, 1)
    for (const t of [root, target, leaf]) {
      assert.equal(t.status, 'done')
      assert.equal(t.progress, 100)
      assert.equal(t.finishTime, doneState(t.id).finishTime)
    }
    assert.equal(leaf.title, '本地草稿')
    assert.equal(sibling.progress, 37)
    assert.equal(h.ctx.confirmedSaveVersion, 1)
  })
}

test('父任务完成与子任务取消按顺序发送，其他树不阻塞', async () => {
  const gate = deferred()
  const child = row(2, { parentId: 1, status: 'done', progress: 100 })
  const other = row(3, { parentId: 1 })
  const parent = row(1, { children: [child, other] })
  const independent = row(4)
  const h = harness({
    rows: [parent, independent],
    complete: async (id) => {
      if (id === 1) return gate.promise
      if (id === 4) return { affectedTasks: [doneState(4)] }
      return { affectedTasks: [
        { id: 2, status: 0, progress: 0, finishTime: null },
        { id: 1, status: 1, progress: 50, finishTime: null },
      ] }
    },
  })
  const a = h.ctx.toggleDone(parent, true)
  const b = h.ctx.toggleDone(child, false)
  await h.ctx.toggleDone(independent, true)
  assert.deepEqual(h.completionCalls.map(c => c.id), [1, 4])
  gate.resolve({ affectedTasks: [doneState(1), doneState(3)] })
  await Promise.all([a, b])
  assert.deepEqual(h.completionCalls.map(c => c.id), [1, 4, 2])
  assert.equal(parent.status, 'doing')
  assert.equal(parent.progress, 50)
  assert.equal(child.status, 'todo')
  assert.equal(other.status, 'done')
  assert.equal(h.ctx.completionQueues.size, 0)
})

test('幂等取消批量回读同步后代并取消父子勾选', async () => {
  const child = row(2, { parentId: 1, status: 'done', progress: 100 })
  const parent = row(1, { children: [child], status: 'done', progress: 100 })
  const h = harness({ rows: [parent], fetchRows: async () =>
    [apiRow(1, { status: 1 }), apiRow(2, { parentId: 1 })] })
  h.ctx.selectedRows.value = [parent, child]
  await h.ctx.batchSetDone(false)
  assert.equal(parent.status, 'doing')
  assert.equal(child.status, 'todo')
  assert.equal(h.ctx.selectedRows.value.length, 0)
  assert.equal(h.messages.success.length, 1)
})

test('零变更后回读不可用时不提示成功，队列释放', async () => {
  const t = row(1)
  const h = harness({ rows: [t], fetchRows: async () => { throw Error('offline') } })
  await h.ctx.toggleDone(t, true)
  assert.equal(h.messages.success.length, 0)
  assert.equal(h.messages.warning.length, 1)
  assert.equal(h.ctx.completionQueues.size, 0)
})
