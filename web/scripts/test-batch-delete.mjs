import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import assert from 'node:assert/strict'
import ts from 'typescript'

// 运行 TaskList.vue 中的真实删除逻辑（batchDelete/handleDelete 及其完整调用链），
// 网络、确认弹窗、消息全部作依赖注入——覆盖的是「接线后的完整删除路径」，
// 而不是一份复制到测试里的简化删除规则。
const source = readFileSync(new URL('../src/views/TaskList.vue', import.meta.url), 'utf8')
  .split('<script setup lang="ts">')[1].split('</script>')[0]
const ast = ts.createSourceFile('TaskList.ts', source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS)
const names = [
  // 删除核心（B1）
  'batchDelete', 'handleDelete', 'dedupeTopTargets', 'classifyDeleteError', 'apiErrorCode',
  'applyDeleteResults', 'resolveUnknownOutcomes', 'collectSubtreeIds', 'removeById', 'removeDeletedTasks',
  'announceDeleteOutcome', 'applyAffectedTasks', 'fromApiStatus', 'batchSetDone',
  // 删除依赖的保存 / 派生 / 加载链
  'snapshot', 'savedFields', 'changedFields', 'persistDiff', 'enqueueSave', 'flushTaskSave',
  'buildUpdateBody', 'retrySave', 'reapplyPendingSaves',
  'loadTasks', 'flushPendingEdit', 'switchScope', 'commitField',
  'syncParents', 'setLeaf', 'findTask', 'buildTree', 'fromApi',
]
const declarations = names.map((name) => {
  const node = ast.statements.find((n) => ts.isFunctionDeclaration(n) && n.name?.text === name)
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
  for (let i = 0; i < rounds; i++) await new Promise((ok) => setTimeout(ok, 0))
}

/** 视图模型行（Task 形状，供本地树使用） */
function row(id, over = {}) {
  return {
    id, title: `任务${id}`, category: 'FEATURE', status: 'todo', priority: 'medium',
    progress: 0, planDate: '', hours: 0, parentId: null, isKey: 0,
    taskScope: 'COMPANY', finishTime: '', children: [], ...over,
  }
}

/** 服务端行（ApiTask 形状，供 fetchAllTaskRows / loadTasks 回读） */
function apiRow(id, over = {}) {
  return {
    id, title: `任务${id}`, status: 0, priority: 2, progress: 0, planDate: null,
    actualHours: null, parentId: null, category: 'FEATURE', isKey: 0,
    taskScope: 'COMPANY', finishTime: null, createTime: null, ...over,
  }
}

/**
 * 模拟服务端存储：删除按后端语义级联全部后代；核实读取返回当前真实行。
 * 请求被「处理完成（resolve/reject）」时才落库，可精确控制完成顺序与结果。
 */
function makeServer(initialRows = []) {
  const rows = initialRows.map((r) => ({ ...r }))
  const cascade = (id) => {
    const doomed = new Set([id])
    let added = true
    while (added) {
      added = false
      for (const r of rows) {
        if (r.parentId != null && doomed.has(r.parentId) && !doomed.has(r.id)) {
          doomed.add(r.id)
          added = true
        }
      }
    }
    return doomed
  }
  return {
    rows,
    has: (id) => rows.some((r) => r.id === id),
    get: (id) => rows.find((r) => r.id === id),
    remove(id) {
      const doomed = cascade(id)
      for (let i = rows.length - 1; i >= 0; i--) if (doomed.has(rows[i].id)) rows.splice(i, 1)
      return doomed
    },
    add(r) { rows.push(r) },
  }
}

/**
 * 可控 DELETE：script(id, index) 决定该请求的命运——
 * ok = 服务端级联删除并成功响应；business/auth/not-found = 明确业务失败（服务端不动）；
 * timeout-deleted/timeout-intact = 无响应（服务端已删/未删，结果未知）；
 * not-found-gone = 404 但服务端实际已被他端删除（核实后应视为成功）；
 * hang = 挂起，由测试通过 call.succeed()/call.fail() 手动推进。
 */
function makeDelete(server, script = () => 'ok', { affected } = {}) {
  const calls = []
  const httpDelete = (url) => new Promise((resolve, reject) => {
    const id = Number(String(url).split('/').pop())
    const mode = script(id, calls.length)
    const call = { id, url, mode }
    calls.push(call)
    // B2：删除成功响应携带服务端同事务派生的父状态确认结果（affected 按目标任务注入）
    const succeed = () => {
      server.remove(id)
      resolve({
        taskId: id, completed: null,
        affectedCount: affected ? affected(id).length : 0,
        affectedTasks: affected ? affected(id) : [],
      })
    }
    const fail = (code, message) => reject({ code, message }) // ApiError 同形：数字 code
    call.succeed = succeed
    call.fail = fail
    if (mode === 'hang') return // 手动推进
    queueMicrotask(() => {
      switch (mode) {
        case 'ok': succeed(); break
        case 'business': fail(400, '模拟业务失败'); break
        case 'auth': fail(401, '登录已过期，请重新登录'); break
        case 'not-found': fail(404, '任务不存在或无权操作'); break
        case 'not-found-gone': server.remove(id); fail(404, '任务不存在或无权操作'); break
        case 'timeout-deleted': server.remove(id); fail(-1, '请求超时'); break
        case 'timeout-intact': fail(-1, '请求超时'); break
        default: throw new Error(`未知删除模式 ${mode}`)
      }
    })
  })
  return { calls, httpDelete }
}

/** 可控 PUT（父状态回写等）：failWhen(body, index) 决定失败；成功按补丁落库 */
function makePut(server, { failWhen } = {}) {
  const calls = []
  const httpPut = (url, body) => new Promise((resolve, reject) => {
    const index = calls.length
    calls.push({ body, index })
    queueMicrotask(() => {
      if (failWhen && failWhen(body, index)) {
        reject({ code: 500, message: '模拟保存失败' })
        return
      }
      const r = server.get(body.id)
      if (r) {
        for (const k of ['title', 'category', 'status', 'priority', 'progress', 'planDate', 'actualHours', 'isKey']) {
          if (Object.hasOwn(body, k)) r[k] = body[k]
        }
      }
      resolve({ finishTime: r && r.status === 2 ? '2026-12-03T10:00:00' : '' })
    })
  })
  return { calls, httpPut }
}

function harness({ server, httpDelete, httpPut, fetchImpl, confirmFn } = {}) {
  const messages = { success: [], warning: [], error: [] }
  const ElMessage = {
    success: (m) => messages.success.push(m),
    warning: (m) => messages.warning.push(m),
    error: (m) => messages.error.push(m),
    info: (m) => messages.warning.push(m),
  }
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
  const toggles = [] // tableRef.toggleRowSelection 记录（勾选清理核对）
  const fetchCalls = []
  const defaultFetch = async (scope) =>
    server.rows.filter((r) => (r.taskScope ?? 'COMPANY') === scope).map((r) => ({ ...r }))

  const ctxObj = {
    console, ElMessage, ElMessageBox,
    scopeVersion: 0, confirmedSaveVersion: 0, disposed: false,
    loadGuard: createLatestGuard(), scopeSwitchGuard: createLatestGuard(),
    taskScope: { value: 'COMPANY' },
    tasks: { value: [] },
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
    deletingIds: new Set(), completingIds: new Set(), sessionDeletedIds: new Set(),
    STATUS_TO_API: { todo: 0, doing: 1, done: 2, delayed: 3 },
    PRIORITY_TO_API: { low: 1, medium: 2, high: 3 },
    httpDelete: httpDelete ?? (() => Promise.resolve()),
    httpPut: httpPut ?? (() => Promise.resolve({ finishTime: '' })),
    fetchAllTaskRows: async (scope) => {
      fetchCalls.push(scope)
      if (fetchImpl) return fetchImpl(scope)
      return defaultFetch(scope)
    },
    clearSelection: () => { ctxObj.selectedRows.value = [] },
    // 组件内 nextTick（removeDeletedTasks 在 EP 清空勾选后重新勾回失败任务）：微任务语义与 Vue 一致
    nextTick: (fn) => (fn ? Promise.resolve().then(fn) : Promise.resolve()),
    // 跟进抽屉状态（删除时按需清理；本文件不测抽屉读写本身）
    logDrawer: { value: false }, logTask: { value: null }, logs: { value: [] },
    logsLoading: { value: false }, logsError: { value: false },
    logForm: { value: { logType: 'NOTE', content: '' } }, logSaving: { value: false },
    logEpoch: 0, sessionAdded: [], sessionRemoved: new Set(),
  }
  // visibleTasks（组件内为 computed）：测试按「无筛选」口径展开整棵树
  Object.defineProperty(ctxObj, 'visibleTasks', {
    get() {
      const flat = []
      const walk = (list) => list.forEach((t) => { flat.push(t); walk(t.children) })
      walk(ctxObj.tasks.value)
      return { value: flat }
    },
  })
  const ctx = vm.createContext(ctxObj)
  vm.runInContext(code, ctx)
  return { ctx, messages, ElMessage, toggles, confirmCtl, fetchCalls }
}

/** 组一棵 5 层链：L1(根) → L2 → L3 → L4 → L5 */
function chain5(startId, status = 'todo') {
  const nodes = []
  for (let i = 0; i < 5; i++) {
    nodes.push(row(startId + i, {
      title: `层${i + 1}-${startId + i}`,
      parentId: i === 0 ? null : startId + i - 1,
      status,
    }))
  }
  return nodes
}
function wireTree(list) {
  const byId = new Map(list.map((t) => [t.id, t]))
  const roots = []
  for (const t of list) {
    const p = t.parentId != null ? byId.get(t.parentId) : undefined
    if (p) p.children.push(t)
    else roots.push(t)
  }
  return roots
}

/* ════════ 1–3：独立任务一成一败 / 全成 / 全败（提示类型 + 统计口径） ════════ */

test('场景1 两个独立任务一成一败：只移除成功的，失败的原位保留并保持选中，提示为警告', async () => {
  const server = makeServer([apiRow(1), apiRow(2)])
  const { calls, httpDelete } = makeDelete(server, (id) => (id === 1 ? 'ok' : 'business'))
  const { httpPut } = makePut(server)
  const a = row(1); const b = row(2)
  const { ctx, messages, toggles } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a, b]
  ctx.selectedRows.value = [a, b]

  await ctx.batchDelete()

  assert.equal(calls.length, 2, '两个目标各发一次 DELETE')
  assert.equal(ctx.tasks.value.length, 1, '只有确认成功的任务被移除')
  assert.equal(ctx.tasks.value[0].id, 2, '失败任务 B 保留在原位置')
  assert.equal(ctx.selectedRows.value.length, 1)
  assert.equal(ctx.selectedRows.value[0].id, 2, '失败任务保持选中，便于重试')
  assert.deepEqual(toggles, [[1, false], [2, true]],
    '取消成功任务的勾选；失败任务在数据刷新落定后重新确保选中（对齐 el-table 的清空行为）')
  assert.equal(messages.warning.length, 1, '部分失败必须是警告提示')
  assert.equal(messages.success.length, 0, '部分失败绝不得 success')
  assert.equal(messages.error.length, 0)
  assert.match(messages.warning[0], /成功删除1个任务，1个删除失败，失败任务已保留/)
  assert.equal(ctx.batchDeleting.value, false, '结束后释放删除状态')
})

test('场景2 全部删除成功：本地树清空、成功提示、选择清空', async () => {
  const server = makeServer([apiRow(1), apiRow(2), apiRow(3)])
  const { calls, httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const rows3 = [row(1), row(2), row(3)]
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = rows3
  ctx.selectedRows.value = [rows3[0], rows3[1], rows3[2]]

  await ctx.batchDelete()

  assert.equal(calls.length, 3)
  assert.equal(ctx.tasks.value.length, 0, '全部成功 → 本地树清空')
  assert.equal(ctx.selectedRows.value.length, 0, '成功任务全部取消选中')
  assert.equal(messages.success.length, 1)
  assert.equal(messages.warning.length + messages.error.length, 0, '全成功不得有警告/错误')
  assert.equal(messages.success[0], '已成功删除3个任务。')
  assert.equal(server.rows.length, 0, '服务端同步清空')
})

test('场景3 全部删除失败：本地树/选择/父状态完全不动，零 PUT 回写，错误提示', async () => {
  const server = makeServer([apiRow(1), apiRow(2)])
  const { calls, httpDelete } = makeDelete(server, () => 'business')
  const { calls: putCalls, httpPut } = makePut(server)
  const a = row(1); const b = row(2)
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a, b]
  ctx.selectedRows.value = [a, b]

  await ctx.batchDelete()

  assert.equal(calls.length, 2)
  assert.equal(ctx.tasks.value.length, 2, '全部失败不得修改本地任务树')
  assert.equal(ctx.tasks.value[0], a, '对象引用不变（字段未被动过）')
  assert.equal(ctx.selectedRows.value.length, 2, '失败任务保持选中')
  assert.equal(putCalls.length, 0, '全部失败不得执行任何父状态回写')
  assert.equal(messages.error.length, 1, '全部失败必须是错误提示')
  assert.equal(messages.success.length, 0, '绝不 success')
  assert.match(messages.error[0], /删除失败，2个任务均已保留，请稍后重试/)
})

/* ════════ 4–5：取消确认 / 防重复提交 ════════ */

test('场景4 用户取消确认：不发送任何删除请求、不弹结果提示、状态释放', async () => {
  const server = makeServer([apiRow(1)])
  const { calls, httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, messages, confirmCtl } = harness({
    server, httpDelete, httpPut, confirmFn: () => Promise.reject(new Error('用户取消')),
  })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  await ctx.batchDelete()

  assert.equal(confirmCtl.calls, 1)
  assert.equal(calls.length, 0, '取消后不得发送删除请求')
  assert.equal(ctx.tasks.value.length, 1, '本地不动')
  assert.equal(messages.success.length + messages.warning.length + messages.error.length, 0)
  assert.equal(ctx.batchDeleting.value, false, '取消也必须释放状态（finally）')
})

test('场景5 连续点击只提交一次；删除期间批量完成被拒；异常路径也释放 loading', async () => {
  const server = makeServer([apiRow(1), apiRow(2)])
  const gate = deferred() // 确认弹窗挂起：锁定应从点击起生效
  const { calls, httpDelete } = makeDelete(server, () => 'hang')
  const { httpPut } = makePut(server)
  const a = row(1); const b = row(2)
  const { ctx, confirmCtl } = harness({
    server, httpDelete, httpPut, confirmFn: () => gate.promise,
  })
  ctx.tasks.value = [a, b]
  ctx.selectedRows.value = [a, b]

  const p1 = ctx.batchDelete() // 停在确认弹窗（挂起）
  const p2 = ctx.batchDelete() // 第二次点击
  await settle()
  assert.equal(confirmCtl.calls, 1, '确认弹窗只弹一次（锁定含弹窗期间）')
  assert.equal(calls.length, 0, '确认未完成前不发请求')

  // 删除进行中：批量完成等其它批量操作不得并发执行
  const beforeTitle = a.title
  await ctx.batchSetDone(true)
  assert.equal(a.title, beforeTitle, '删除期间批量完成必须直接返回')
  assert.equal(ctx.batchDeleting.value, true, '执行期间保持锁定')

  gate.resolve() // 用户确认
  await settle()
  assert.equal(calls.length, 1, '确认后串行发出第一个请求（在途期间不并发第二个）')
  assert.equal(calls[0].id, 1)
  assert.equal(ctx.batchDeleting.value, true, '执行期间保持锁定')

  calls[0].succeed()
  await settle()
  assert.equal(calls.length, 2, '第一个完成后才发出第二个')
  calls[1].succeed()
  await p1
  await p2
  assert.equal(calls.length, 2, '两次点击合计仍只发目标数的请求，不重复')
  assert.equal(ctx.batchDeleting.value, false, '结束后释放')

  // 异常路径（结果提示环节抛错）也必须释放 loading
  const s2 = makeServer([apiRow(9)])
  const d2 = makeDelete(s2, () => 'ok')
  const h2 = harness({ server: s2, httpDelete: d2.httpDelete, httpPut: makePut(s2).httpPut })
  h2.ElMessage.success = () => { throw new Error('boom') }
  h2.ctx.tasks.value = [row(9)]
  h2.ctx.selectedRows.value = [h2.ctx.tasks.value[0]]
  await assert.rejects(() => h2.ctx.batchDelete(), /boom/, '异常向调用方透出')
  assert.equal(h2.ctx.batchDeleting.value, false, '异常路径 finally 释放')
})

/* ════════ 6–10：父子去重与级联 ════════ */

test('场景6 父子同时选中：只调用一次父任务 DELETE，不重复调用子任务', async () => {
  const server = makeServer([apiRow(10, { parentId: null }), apiRow(11, { parentId: 10 }), apiRow(12, { parentId: 10 })])
  const { calls, httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const parent = row(10, { title: '父10' })
  const c1 = row(11, { parentId: 10 }); const c2 = row(12, { parentId: 10 })
  parent.children = [c1, c2]
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [parent]
  ctx.selectedRows.value = [parent, c1, c2] // 父子同选

  await ctx.batchDelete()

  assert.equal(calls.length, 1, '只调用一次父任务删除接口')
  assert.equal(calls[0].id, 10, '调用的是最外层目标')
  assert.equal(ctx.tasks.value.length, 0, '父删除成功 → 整棵子树移除')
  assert.equal(server.rows.length, 0, '服务端级联一致')
})

test('场景7 父任务删除失败：整棵子树完整保留，不转为删除子任务', async () => {
  const server = makeServer([apiRow(10), apiRow(11, { parentId: 10 }), apiRow(12, { parentId: 10 })])
  const { calls, httpDelete } = makeDelete(server, () => 'business')
  const { httpPut } = makePut(server)
  const parent = row(10)
  parent.children = [row(11, { parentId: 10 }), row(12, { parentId: 10 })]
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [parent]
  ctx.selectedRows.value = [parent, ...parent.children]

  await ctx.batchDelete()

  assert.equal(calls.length, 1, '失败后不得擅自转为删除子任务')
  assert.equal(calls[0].id, 10)
  assert.equal(ctx.tasks.value.length, 1, '父任务保留')
  assert.equal(ctx.tasks.value[0].children.length, 2, '全部子任务保留')
  assert.equal(messages.error.length, 1, '全部失败 → 错误提示')
})

test('场景8 同一父任务下部分子任务删除失败：成功的移除、失败的保留、父状态不被误改', async () => {
  // P: A1(将成功) / A2(将失败) / A3(未选中) —— 剩余子任务并非全完成 → 父不动、零 PUT
  const server = makeServer([
    apiRow(20), apiRow(21, { parentId: 20 }), apiRow(22, { parentId: 20, status: 1 }),
    apiRow(23, { parentId: 20, status: 2 }),
  ])
  const { calls, httpDelete } = makeDelete(server, (id) => (id === 21 ? 'ok' : 'business'))
  const { calls: putCalls, httpPut } = makePut(server)
  const p = row(20, { status: 'doing' })
  const a1 = row(21, { parentId: 20, status: 'done' })
  const a2 = row(22, { parentId: 20, status: 'doing' })
  const a3 = row(23, { parentId: 20, status: 'done' })
  p.children = [a1, a2, a3]
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [p]
  ctx.selectedRows.value = [a1, a2] // 只选 A1、A2

  await ctx.batchDelete()

  assert.equal(calls.length, 2, '两个兄弟目标各一次')
  const kept = ctx.tasks.value[0]
  assert.equal(kept.id, 20, '父任务保留')
  assert.deepEqual(kept.children.map((c) => c.id).sort(), [22, 23], 'A2(失败) 与 A3(未选) 保留，A1 移除')
  assert.equal(kept.status, 'doing', '剩余子任务未全完成 → 父状态不变')
  assert.equal(putCalls.length, 0, '父状态没变 → 不发任何回写')
  assert.equal(server.get(22).parentId, 20, '失败子任务仍属于原父任务')
})

test('场景9 不同父任务下部分失败：A2 与 B1 分别保留且仍属于原父任务', async () => {
  const server = makeServer([
    apiRow(30), apiRow(31, { parentId: 30 }), apiRow(32, { parentId: 30, status: 1 }),
    apiRow(40), apiRow(41, { parentId: 40, status: 1 }), apiRow(42, { parentId: 40 }),
  ])
  // A2(32) 失败、B1(41) 失败，其余选中成功
  const { calls, httpDelete } = makeDelete(server, (id) => (id === 32 || id === 41 ? 'business' : 'ok'))
  const { httpPut } = makePut(server)
  const ax = row(30); const a1 = row(31, { parentId: 30 }); const a2 = row(32, { parentId: 30, status: 'doing' })
  const bx = row(40); const b1 = row(41, { parentId: 40, status: 'doing' }); const b2 = row(42, { parentId: 40 })
  ax.children = [a1, a2]; bx.children = [b1, b2]
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [ax, bx]
  ctx.selectedRows.value = [a1, a2, b1, b2]

  await ctx.batchDelete()

  assert.equal(calls.length, 4, '四个兄弟目标各一次')
  const keptA = ctx.tasks.value.find((t) => t.id === 30)
  const keptB = ctx.tasks.value.find((t) => t.id === 40)
  assert.deepEqual(keptA.children.map((c) => c.id).sort(), [32], 'A2 失败保留、A1 成功移除')
  assert.deepEqual(keptB.children.map((c) => c.id), [41], 'B1 失败保留、B2 成功移除')
  assert.equal(server.get(32).parentId, 30, 'A2 仍属于原父任务 A')
  assert.equal(server.get(41).parentId, 40, 'B1 仍属于原父任务 B（服务端也未动）')
})

test('场景10 五层嵌套：父子同选仅一次请求；成功链整棵移除、失败链整棵保留、无孤儿无重复', async () => {
  const okChain = chain5(100) // L1..L5 将成功
  const failChain = chain5(200) // L1..L5 将失败
  const all = [...okChain, ...failChain]
  const server = makeServer(all.map((t) => apiRow(t.id, { parentId: t.parentId })))
  const { calls, httpDelete } = makeDelete(server, (id) => (id === 100 ? 'ok' : id === 200 ? 'business' : 'ok'))
  const { httpPut } = makePut(server)
  const okRoot = wireTree([...chain5(100)])[0]
  const failRoot = wireTree([...chain5(200)])[0]
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [okRoot, failRoot]
  // 父子同时选中：两条链的全部 10 个节点都勾上
  const flat = []
  const collect = (l) => l.forEach((t) => { flat.push(t); collect(t.children) })
  collect(ctx.tasks.value)
  ctx.selectedRows.value = flat

  await ctx.batchDelete()

  assert.equal(calls.length, 2, '每条链只按最外层目标请求一次（10 选 2）')
  assert.deepEqual(calls.map((c) => c.id).sort(), [100, 200])
  assert.equal(ctx.tasks.value.length, 1, '成功链移除、失败链保留')
  const remain = ctx.tasks.value[0]
  assert.equal(remain.id, 200, '保留的是失败链根')
  assert.equal(remain.children.length, 1, '第2层保留')
  assert.equal(remain.children[0].children[0].children[0].children.length, 1, '第5层保留（整棵 5 层无缺失）')
  const ids = []
  const walk = (l) => l.forEach((t) => { ids.push(t.id); walk(t.children) })
  walk(ctx.tasks.value)
  assert.equal(new Set(ids).size, ids.length, '无重复任务')
  assert.ok(ids.every((id) => id >= 200 && id < 205), '无孤儿节点（全部仍在失败根下）')
  assert.ok(!ids.some((id) => id >= 100 && id < 105), '成功链 5 层全部移除')
  assert.equal(server.rows.length, 5, '服务端仅剩失败链')
})

/* ════════ 11–14：父任务状态联动 ════════ */

test('场景11 删除未完成子任务失败：父任务不得被判完成、不得发送状态回写', async () => {
  const server = makeServer([
    apiRow(50, { status: 1 }), apiRow(51, { parentId: 50, status: 2 }), apiRow(52, { parentId: 50, status: 1 }),
  ])
  const { httpDelete } = makeDelete(server, () => 'business')
  const { calls: putCalls, httpPut } = makePut(server)
  const p = row(50, { status: 'doing' })
  const done = row(51, { parentId: 50, status: 'done' })
  const todo = row(52, { parentId: 50, status: 'doing' })
  p.children = [done, todo]
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [p]
  ctx.selectedRows.value = [todo]

  await ctx.batchDelete()

  assert.equal(ctx.tasks.value.length, 1, '失败子任务保留')
  assert.equal(ctx.tasks.value[0].status, 'doing', '父任务仍为进行中')
  assert.equal(putCalls.length, 0, '不得发送任何错误的父状态更新')
  assert.equal(server.get(50).status, 1, '服务端父状态未被污染')
})

test('场景12 删除最后一个未完成子任务成功：父状态由服务端确认结果同步（前端零 PUT）', async () => {
  const parentDoneAt = '2026-12-13T12:00:00'
  const server = makeServer([
    apiRow(60, { status: 1 }), apiRow(61, { parentId: 60, status: 2 }), apiRow(62, { parentId: 60, status: 1 }),
  ])
  // B2：父任务完成由后端删除事务同派生并随 VO 返回（真实后端行为由 TaskCompletionTest 覆盖）
  const { httpDelete } = makeDelete(server, () => 'ok', {
    affected: (id) => (id === 62
      ? [{ id: 60, status: 2, progress: 100, finishTime: parentDoneAt }]
      : []),
  })
  const { calls: putCalls, httpPut } = makePut(server)
  const p = row(60, { status: 'doing' })
  const done = row(61, { parentId: 60, status: 'done' })
  const todo = row(62, { parentId: 60, status: 'doing' })
  p.children = [done, todo]
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [p]
  ctx.selectedRows.value = [todo]

  await ctx.batchDelete()

  assert.equal(ctx.tasks.value.length, 1, '子任务移除')
  assert.equal(ctx.tasks.value[0].status, 'done', '剩余子任务全完成 → 父自动完成（服务端确认）')
  assert.equal(ctx.tasks.value[0].progress, 100, '父进度 100（服务端确认）')
  assert.equal(ctx.tasks.value[0].finishTime, parentDoneAt, '父完成时间来自服务端确认结果')
  assert.equal(putCalls.length, 0, 'B2：前端不再发送父状态 PUT（服务端同事务派生）')
  assert.equal(messages.success.length, 1, '删除成功提示')
})

test('场景13 删除后父状态由服务端确认结果同步（B2 原子派生：不再存在单独的父状态保存失败）', async () => {
  // B2 适配：父状态与删除在同一后端事务内完成，旧「删除成功但父状态保存失败」的
  // 半截状态不复存在——前端只应用 VO 确认结果，零 PUT、零未保存徽标。
  const parentDoneAt = '2026-12-13T12:00:00'
  const server = makeServer([
    apiRow(70, { status: 1 }), apiRow(71, { parentId: 70, status: 2 }), apiRow(72, { parentId: 70, status: 1 }),
  ])
  const { httpDelete } = makeDelete(server, () => 'ok', {
    affected: (id) => (id === 72
      ? [{ id: 70, status: 2, progress: 100, finishTime: parentDoneAt }]
      : []),
  })
  const { calls: putCalls, httpPut } = makePut(server, { failWhen: () => true })
  const p = row(70, { status: 'doing' })
  const done = row(71, { parentId: 70, status: 'done' })
  const todo = row(72, { parentId: 70, status: 'doing' })
  p.children = [done, todo]
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [p]
  ctx.selectedRows.value = [todo]

  await ctx.batchDelete()

  assert.equal(ctx.tasks.value.length, 1, '已删任务不得被恢复')
  assert.equal(ctx.tasks.value[0].id, 70, '父任务仍在')
  assert.equal(ctx.tasks.value[0].status, 'done', '父状态以服务端确认结果为准')
  assert.equal(ctx.tasks.value[0].finishTime, parentDoneAt)
  assert.equal(putCalls.length, 0, '前端不再发送任何父状态 PUT（后端原子派生）')
  assert.equal(ctx.failedSaves.value.size, 0, '不存在需要重试的父状态保存')
  assert.equal(messages.success.length, 1, '删除成功即提示成功（无保存失败分支）')
})

test('场景14 父状态由服务端确认后无待保存补丁：retrySave 为无害 no-op 且绝不再次删除', async () => {
  // B2 适配：父状态不再经前端保存（服务端同事务派生）→ 不存在「重试父状态保存」路径；
  // 验证 retrySave 对已同步完成的父任务不产生任何请求、更不会重复 DELETE。
  const server = makeServer([
    apiRow(70, { status: 1 }), apiRow(71, { parentId: 70, status: 2 }), apiRow(72, { parentId: 70, status: 1 }),
  ])
  const del = makeDelete(server, () => 'ok', {
    affected: (id) => (id === 72
      ? [{ id: 70, status: 2, progress: 100, finishTime: '2026-12-13T12:00:00' }]
      : []),
  })
  const put = makePut(server)
  const p = row(70, { status: 'doing' })
  p.children = [row(71, { parentId: 70, status: 'done' }), row(72, { parentId: 70, status: 'doing' })]
  const { ctx } = harness({ server, httpDelete: del.httpDelete, httpPut: put.httpPut })
  ctx.tasks.value = [p]
  ctx.selectedRows.value = [p.children[1]]

  await ctx.batchDelete()
  assert.equal(del.calls.length, 1, '删除已发生一次')
  assert.equal(ctx.findTask(70).status, 'done', '父状态以服务端确认结果同步')
  assert.equal(ctx.pendingSaves.has(70), false, '没有待保存的父状态补丁')
  assert.equal(ctx.failedSaves.value.has(70), false, '没有未保存徽标')

  ctx.retrySave(70) // 即便用户触发重试，也必须是无害 no-op
  await settle()

  assert.equal(del.calls.length, 1, '绝不再次删除任务')
  assert.equal(put.calls.length, 0, '没有可重发的状态保存（零 PUT）')
})

/* ════════ 15–16：保存缓存与草稿 ════════ */

test('场景15 删除失败后保留未保存的编辑内容（草稿与徽标都不丢）', async () => {
  const server = makeServer([apiRow(80)])
  const { httpDelete } = makeDelete(server, () => 'business')
  const { httpPut } = makePut(server)
  const a = row(80, { title: '页面上的草稿标题' })
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]
  // 模拟此前一次保存失败留下的待保存字段
  ctx.pendingSaves.set(80, { title: '页面上的草稿标题' })
  ctx.failedSaves.value.add(80)

  await ctx.batchDelete()

  assert.equal(ctx.tasks.value.length, 1, '失败任务保留')
  assert.equal(ctx.tasks.value[0].title, '页面上的草稿标题', '未保存字段仍在行上')
  assert.deepEqual(ctx.pendingSaves.get(80), { title: '页面上的草稿标题' }, '草稿不丢')
  assert.equal(ctx.failedSaves.value.has(80), true, '失败徽标保留')
})

test('场景16 删除成功清理该任务的保存缓存，其它任务缓存不受影响', async () => {
  const server = makeServer([apiRow(81), apiRow(82)])
  const { httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const a = row(81); const b = row(82)
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a, b]
  ctx.selectedRows.value = [a]
  ctx.pendingSaves.set(81, { title: 'A草稿' })
  ctx.pendingSaves.set(82, { title: 'B草稿' })
  ctx.failedSaves.value.add(81)
  ctx.failedSaves.value.add(82)

  await ctx.batchDelete()

  assert.equal(ctx.tasks.value.length, 1)
  assert.equal(ctx.pendingSaves.has(81), false, '已删任务的待保存缓存清理')
  assert.equal(ctx.failedSaves.value.has(81), false, '已删任务的失败徽标清理')
  assert.deepEqual(ctx.pendingSaves.get(82), { title: 'B草稿' }, '其它任务缓存原样')
  assert.equal(ctx.failedSaves.value.has(82), true, '其它任务徽标原样')
  // 迟到的保存链对已删任务不再发 PUT：flush 找不到 pending 即跳过
  ctx.retrySave(81)
  await settle()
})

/* ════════ 17–20：范围切换与异步竞态 ════════ */

test('场景17 公司任务删除中切到个人：旧请求不污染个人范围视图', async () => {
  const server = makeServer([apiRow(1), apiRow(900, { taskScope: 'PERSONAL' })])
  const del = makeDelete(server, () => 'hang')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, messages, fetchCalls } = harness({ server, httpDelete: del.httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  const p = ctx.batchDelete()
  await settle()
  assert.equal(del.calls.length, 1, '删除请求已发出')

  await ctx.switchScope('PERSONAL') // 删除执行期间切换范围
  await settle()
  assert.equal(ctx.scopeVersion, 1, '范围版本已推进')
  assert.equal(ctx.taskScope.value, 'PERSONAL')
  // 注：loadTasks 组树在 vm realm 内完成，数组比较用字符串（避开跨 realm 原型差异）
  assert.equal(ctx.tasks.value.map((t) => t.id).join(','), '900', '个人范围列表就绪')

  del.calls[0].succeed() // 删除请求此刻才返回
  await p

  assert.equal(ctx.tasks.value.map((t) => t.id).join(','), '900',
    '旧范围的删除不得改动个人范围列表')
  assert.equal(ctx.taskScope.value, 'PERSONAL')
  assert.equal(messages.success.length, 1, '结果提示仍如实反映请求结果')
  assert.ok(fetchCalls.includes('PERSONAL'))
  assert.equal(ctx.batchDeleting.value, false)
})

test('场景18 删除中切走再切回原范围：迟到加载不得复活已删任务（墓碑过滤）', async () => {
  const server = makeServer([apiRow(1), apiRow(2), apiRow(900, { taskScope: 'PERSONAL' })])
  const del = makeDelete(server, () => 'hang')
  const { httpPut } = makePut(server)
  const a = row(1); const b = row(2)
  // 切回 COMPANY 时返回「含已删任务 A」的旧快照（模拟迟到的列表响应）
  const staleCompany = [apiRow(1), apiRow(2)]
  const { ctx, fetchCalls } = harness({
    server, httpDelete: del.httpDelete, httpPut,
    fetchImpl: async (scope) => (scope === 'COMPANY' ? staleCompany.map((r) => ({ ...r })) : [apiRow(900, { taskScope: 'PERSONAL' })]),
  })
  ctx.tasks.value = [a, b]
  ctx.selectedRows.value = [a]

  const p = ctx.batchDelete()
  await settle()
  await ctx.switchScope('PERSONAL')
  await settle()
  del.calls[0].succeed() // A 服务端删除成功
  await p
  await ctx.switchScope('COMPANY') // 切回原范围（回读含旧快照）
  await settle()

  assert.equal(ctx.tasks.value.map((t) => t.id).join(','), '2',
    '返回原范围后：已删 A 不得被旧快照复活，B 在')
  assert.ok(fetchCalls.filter((s) => s === 'COMPANY').length >= 1)
  assert.equal(ctx.sessionDeletedIds.has(1), true, '墓碑记录了已删任务')
})

test('场景19 删除成功后旧加载响应晚到：强制重读，不得恢复已删除任务', async () => {
  const server = makeServer([apiRow(1), apiRow(2)])
  const { httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const a = row(1); const b = row(2)
  const stale = deferred()
  let fetchCount = 0
  const { ctx } = harness({
    server, httpDelete, httpPut,
    fetchImpl: async () => {
      fetchCount++
      if (fetchCount === 1) return stale.promise // 第一次：删除完成前发出的旧读取
      return server.rows.map((r) => ({ ...r })) // 重读：服务端真实状态
    },
  })
  ctx.tasks.value = [a, b]

  const pLoad = ctx.loadTasks() // 旧加载在途
  await settle()
  assert.equal(fetchCount, 1)

  ctx.selectedRows.value = [a]
  await ctx.batchDelete() // 删除 A 成功（confirmedSaveVersion++）
  assert.equal(ctx.sessionDeletedIds.has(1), true)

  stale.resolve([apiRow(1), apiRow(2)]) // 旧响应此刻才到（含已删的 A）
  await pLoad
  await settle()

  assert.ok(fetchCount >= 2, '跨越已确认删除的读取必须重读')
  assert.equal(ctx.tasks.value.map((t) => t.id).join(','), '2', '最终列表不得包含已删除的 A')
})

test('场景20 删除请求返回时页面已卸载：不改状态、不弹提示、不抛错、状态照常释放', async () => {
  const server = makeServer([apiRow(1)])
  const del = makeDelete(server, () => 'hang')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, messages } = harness({ server, httpDelete: del.httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  const p = ctx.batchDelete()
  await settle()
  ctx.disposed = true // 模拟组件已卸载
  del.calls[0].succeed()
  await p // 不得抛错

  assert.equal(messages.success.length + messages.warning.length + messages.error.length, 0,
    '卸载后不得再弹提示')
  assert.equal(ctx.tasks.value.length, 1, '卸载后的迟到回调不改（已无意义的）视图状态')
  assert.equal(ctx.batchDeleting.value, false, 'finally 照常释放')
})

/* ════════ 21–24：结果未知与会话失效 ════════ */

test('场景21 网络超时且服务端实际已删除：核实后按成功移除', async () => {
  const server = makeServer([apiRow(1)])
  const { httpDelete } = makeDelete(server, () => 'timeout-deleted')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, messages, fetchCalls } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  await ctx.batchDelete()

  assert.deepEqual(fetchCalls, ['COMPANY', 'PERSONAL'], '原范围缺失时再核实另一范围')
  assert.equal(ctx.tasks.value.length, 0, '服务端已删 → 核实后移除本地')
  assert.equal(messages.success.length, 1, '核实为成功 → 成功提示')
  assert.equal(messages.warning.length, 0)
})

test('场景22 网络超时且服务端实际未删除：核实后按失败保留', async () => {
  const server = makeServer([apiRow(1)])
  const { httpDelete } = makeDelete(server, () => 'timeout-intact')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, messages, fetchCalls } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  await ctx.batchDelete()

  assert.equal(fetchCalls.length, 1, '未知结果经服务端重读核实')
  assert.equal(ctx.tasks.value.length, 1, '服务端仍在 → 保留原任务')
  assert.equal(messages.error.length, 1, '全部失败 → 错误提示')
  assert.equal(messages.success.length, 0)
})

test('场景23 结果未知且核实请求也失败：保持未知、任务保留、提示重新加载核实', async () => {
  const server = makeServer([apiRow(1)])
  const { httpDelete } = makeDelete(server, () => 'timeout-intact')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, messages } = harness({
    server, httpDelete, httpPut,
    fetchImpl: async () => { throw new Error('核实读取也失败') },
  })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  await ctx.batchDelete()

  assert.equal(ctx.tasks.value.length, 1, '未核实不得假定删除，也不得假定失败而乱动')
  assert.equal(messages.warning.length, 1)
  assert.match(messages.warning[0], /部分任务删除结果暂时无法确认，请重新加载核实/)
  assert.equal(messages.success.length, 0)
})

test('场景24 登录失效：停止后续无效请求，未执行任务保留、不统计为已删除', async () => {
  const server = makeServer([apiRow(1), apiRow(2), apiRow(3)])
  const { calls, httpDelete } = makeDelete(server, (id, index) => {
    if (index === 0) return 'ok'
    if (id === 2) return 'auth' // 第二个请求 401
    return 'ok' // 第三个不应被发出
  })
  const { httpPut } = makePut(server)
  const r1 = row(1); const r2 = row(2); const r3 = row(3)
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [r1, r2, r3]
  ctx.selectedRows.value = [r1, r2, r3]

  await ctx.batchDelete()

  assert.equal(calls.length, 2, '401 后停止发送第三个请求（会话失效不再无效请求）')
  assert.equal(ctx.tasks.value.map((t) => t.id).join(','), '2,3',
    '成功的 1 被移除；401 的 2 与未执行的 3 都保留')
  assert.equal(messages.success.length, 0, '不得报全部成功')
  assert.equal(messages.warning.length, 1, '部分成功 → 警告')
  assert.match(messages.warning[0], /成功删除1个任务，2个删除失败/)
})

/* ════════ 25–27：重试 / 分页 / 跟进抽屉 ════════ */

test('场景25 删除失败后重新选择并重试成功', async () => {
  const server = makeServer([apiRow(1)])
  let allow = false
  const { calls, httpDelete } = makeDelete(server, () => (allow ? 'ok' : 'business'))
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  await ctx.batchDelete() // 第一次失败
  assert.equal(ctx.tasks.value.length, 1, '失败保留')
  assert.equal(ctx.selectedRows.value.length, 1, '失败任务仍保持选中（可直接重试）')
  assert.equal(messages.error.length, 1)

  allow = true // 服务端问题解决
  await ctx.batchDelete() // 直接再次执行（选中仍在）

  assert.equal(calls.length, 2, '重试再次发送请求')
  assert.equal(ctx.tasks.value.length, 0, '重试成功 → 移除')
  assert.equal(messages.success.length, 1, '重试成功提示')
  assert.equal(messages.error.length, 1, '历史错误提示不被覆盖（各自一条）')
})

test('场景26 删除当前页最后一条任务：页码自动回退到有效页', async () => {
  const server = makeServer([apiRow(11)])
  const { httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const tops = []
  for (let i = 1; i <= 11; i++) tops.push(row(i))
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = tops
  ctx.page.value = 2 // 第 2 页只剩第 11 条
  ctx.pageSize.value = 10
  ctx.selectedRows.value = [tops[10]]

  await ctx.batchDelete()

  assert.equal(ctx.tasks.value.length, 10)
  assert.equal(ctx.page.value, 1, '当前页被删空 → 回退到有效页码')
})

test('场景27 删除当前跟进抽屉所属任务：关闭抽屉并使迟到回调失效', async () => {
  const server = makeServer([apiRow(1)])
  const { httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]
  ctx.logDrawer.value = true
  ctx.logTask.value = a
  ctx.logs.value = [{ id: 9, taskId: 1, logType: 'NOTE', content: '留痕' }]
  ctx.logEpoch = 7

  await ctx.batchDelete()

  assert.equal(ctx.logDrawer.value, false, '抽屉关闭')
  assert.equal(ctx.logTask.value, null, '抽屉任务引用清理')
  assert.equal(ctx.logs.value.length, 0, '列表清理')
  assert.equal(ctx.logEpoch, 8, '抽屉换代 → 迟到的读取/增删回调全部失效')
  assert.equal(typeof ctx.sessionRemoved.has, 'function', '本地增删对齐缓存已重建')
})

/* ════════ 28–30：提示类型 / 统计口径 / 无关任务不变 ════════ */

test('场景28 三种结果的提示类型严格区分：成功=success、部分=warning、全败=error', async () => {
  // 全成功
  const s1 = makeServer([apiRow(1)])
  const d1 = makeDelete(s1, () => 'ok')
  const h1 = harness({ server: s1, httpDelete: d1.httpDelete, httpPut: makePut(s1).httpPut })
  h1.ctx.tasks.value = [row(1)]
  h1.ctx.selectedRows.value = [h1.ctx.tasks.value[0]]
  await h1.ctx.batchDelete()
  assert.equal(h1.messages.success.length, 1)
  assert.equal(h1.messages.warning.length + h1.messages.error.length, 0)

  // 部分失败
  const s2 = makeServer([apiRow(1), apiRow(2)])
  const d2 = makeDelete(s2, (id) => (id === 1 ? 'ok' : 'business'))
  const h2 = harness({ server: s2, httpDelete: d2.httpDelete, httpPut: makePut(s2).httpPut })
  h2.ctx.tasks.value = [row(1), row(2)]
  h2.ctx.selectedRows.value = [...h2.ctx.tasks.value]
  await h2.ctx.batchDelete()
  assert.equal(h2.messages.warning.length, 1, '部分失败必须 warning')
  assert.equal(h2.messages.success.length, 0, '部分失败不得 success')
  assert.equal(h2.messages.error.length, 0)

  // 全部失败
  const s3 = makeServer([apiRow(1), apiRow(2)])
  const d3 = makeDelete(s3, () => 'business')
  const h3 = harness({ server: s3, httpDelete: d3.httpDelete, httpPut: makePut(s3).httpPut })
  h3.ctx.tasks.value = [row(1), row(2)]
  h3.ctx.selectedRows.value = [...h3.ctx.tasks.value]
  await h3.ctx.batchDelete()
  assert.equal(h3.messages.error.length, 1, '全部失败必须 error')
  assert.equal(h3.messages.success.length + h3.messages.warning.length, 0)
})

test('场景29 成功/失败数量按删除目标统计（不把级联子任务算进去）', async () => {
  // 目标 P（含 3 个子任务）成功 + 独立 Q 失败 → 提示必须是 1 成功 1 失败（不是 4 成功）
  const server = makeServer([
    apiRow(10), apiRow(11, { parentId: 10 }), apiRow(12, { parentId: 10 }), apiRow(13, { parentId: 10 }),
    apiRow(20),
  ])
  const { httpDelete } = makeDelete(server, (id) => (id === 10 ? 'ok' : 'business'))
  const { httpPut } = makePut(server)
  const p = row(10)
  p.children = [row(11, { parentId: 10 }), row(12, { parentId: 10 }), row(13, { parentId: 10 })]
  const q = row(20)
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [p, q]
  ctx.selectedRows.value = [p, q] // 只选两个目标

  await ctx.batchDelete()

  assert.equal(messages.warning.length, 1)
  assert.match(messages.warning[0], /成功删除1个任务，1个删除失败/,
    '统计口径=删除目标数（1/1），级联的 3 个子任务不计入成功数')
  assert.equal(ctx.tasks.value.length, 1, '只剩失败的 Q')
})

test('场景30 未参与删除的任务及其字段、展开状态、选择完全不变', async () => {
  const server = makeServer([apiRow(1), apiRow(2), apiRow(3)])
  const { httpDelete } = makeDelete(server, (id) => (id === 1 ? 'ok' : 'business'))
  const { httpPut } = makePut(server)
  const a = row(1, { title: '将被删除' })
  const b = row(2, { title: '失败任务' })
  const c = row(3, { title: '旁观任务', status: 'doing', priority: 'high', progress: 40, planDate: '2026-12-05', isKey: 1 })
  const { ctx } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a, b, c]
  ctx.selectedRows.value = [a, b] // c 未参与
  ctx.expandedIds.value.add(3)
  ctx.expandedIds.value.add(2)
  ctx.rowDepth.set(3, 0)
  ctx.selectedId.value = 3

  await ctx.batchDelete()

  const keptC = ctx.tasks.value.find((t) => t.id === 3)
  assert.equal(keptC, c, '对象引用不变（未被重写）')
  assert.deepEqual(
    { title: keptC.title, status: keptC.status, priority: keptC.priority, progress: keptC.progress,
      planDate: keptC.planDate, isKey: keptC.isKey },
    { title: '旁观任务', status: 'doing', priority: 'high', progress: 40, planDate: '2026-12-05', isKey: 1 },
    '字段逐一不变',
  )
  assert.ok(ctx.expandedIds.value.has(3), '无关任务展开状态保留')
  assert.ok(ctx.expandedIds.value.has(2), '失败任务展开状态保留')
  assert.equal(ctx.expandedIds.value.has(1), false, '已删任务展开状态清理')
  assert.equal(ctx.selectedId.value, 3, '无关任务的选中行不动')
  assert.deepEqual(ctx.rowDepth.get(3), 0, '层级缓存不动')
  assert.equal(ctx.tasks.value.find((t) => t.id === 2), b, '失败任务引用不变')
})

/* ════════ 附加：单条删除同步修复（第十一节） ════════ */

test('附加31 单条删除成功：移除子树、清理抽屉/选中、成功提示', async () => {
  const server = makeServer([apiRow(10), apiRow(11, { parentId: 10 })])
  const { calls, httpDelete } = makeDelete(server, () => 'ok')
  const { httpPut } = makePut(server)
  const p = row(10)
  p.children = [row(11, { parentId: 10 })]
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [p]
  ctx.selectedId.value = 11
  ctx.logDrawer.value = true
  ctx.logTask.value = p
  ctx.logEpoch = 3

  await ctx.handleDelete(p)

  assert.equal(calls.length, 1)
  assert.equal(ctx.tasks.value.length, 0, '子树整体移除')
  assert.equal(ctx.selectedId.value, null, '选中清理')
  assert.equal(ctx.logDrawer.value, false, '抽屉关闭')
  assert.equal(ctx.logEpoch, 4, '抽屉换代')
  assert.equal(messages.success.length, 1)
  assert.equal(messages.success[0], '已删除')
})

test('附加32 单条删除明确失败：本地视图不动、不回写父状态、不弹成功提示', async () => {
  const server = makeServer([apiRow(10), apiRow(11, { parentId: 10 })])
  const { httpDelete } = makeDelete(server, () => 'business')
  const { calls: putCalls, httpPut } = makePut(server)
  const p = row(10, { status: 'doing' })
  p.children = [row(11, { parentId: 10, status: 'done' })]
  const { ctx, messages } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [p]

  await ctx.handleDelete(p)

  assert.equal(ctx.tasks.value.length, 1, '失败保留')
  assert.equal(ctx.tasks.value[0].children.length, 1, '子任务保留')
  assert.equal(putCalls.length, 0, '不回写父状态')
  assert.equal(messages.success.length, 0, '不弹成功提示')
})

test('附加33 单条删除 404：先核实——他端已删则移除、仍在则保留（绝不盲判）', async () => {
  // 404 + 服务端实际已消失（他端删除）→ 核实后移除
  const s1 = makeServer([apiRow(1)])
  const d1 = makeDelete(s1, () => 'not-found-gone')
  const h1 = harness({ server: s1, httpDelete: d1.httpDelete, httpPut: makePut(s1).httpPut })
  h1.ctx.tasks.value = [row(1)]
  await h1.ctx.handleDelete(h1.ctx.tasks.value[0])
  assert.equal(h1.ctx.tasks.value.length, 0, '他端已删 → 核实后本地移除')
  assert.equal(h1.messages.success.length, 1)

  // 404 + 服务端仍在（权限/异常）→ 核实后保留；失败提示由 request.ts 给出（本层不误报成功）
  const s2 = makeServer([apiRow(2)])
  const d2 = makeDelete(s2, () => 'not-found')
  const h2 = harness({ server: s2, httpDelete: d2.httpDelete, httpPut: makePut(s2).httpPut })
  h2.ctx.tasks.value = [row(2)]
  await h2.ctx.handleDelete(h2.ctx.tasks.value[0])
  assert.equal(h2.ctx.tasks.value.length, 1, '服务端仍在 → 保留')
  assert.equal(h2.messages.success.length, 0, '绝不误报成功')
  assert.equal(h2.messages.warning.length + h2.messages.error.length, 0,
    '明确失败沿用 request.ts 统一错误提示（本层不重复弹）')
})

test('附加34 批量删除进行中：单条删除入口互斥（不发请求、不弹确认）', async () => {
  const server = makeServer([apiRow(1)])
  const { calls, httpDelete } = makeDelete(server, () => 'hang')
  const { httpPut } = makePut(server)
  const a = row(1)
  const { ctx, confirmCtl } = harness({ server, httpDelete, httpPut })
  ctx.tasks.value = [a]
  ctx.selectedRows.value = [a]

  const p = ctx.batchDelete()
  await settle()
  confirmCtl.calls = 0 // 计数基线：此后单条删除不得再弹确认
  await ctx.handleDelete(a)
  assert.equal(confirmCtl.calls, 0, '批量进行中单条删除直接返回（不弹确认）')
  assert.equal(calls.length, 1, '不追加删除请求')

  for (const c of calls) c.succeed()
  await p
  assert.equal(ctx.batchDeleting.value, false)
})

test('附加35 删除期间其它任务的快速编辑不被本次删除回写覆盖', async () => {
  const server = makeServer([apiRow(1), apiRow(2)])
  const del = makeDelete(server, () => 'hang')
  const { calls: putCalls, httpPut } = makePut(server)
  const a = row(1); const b = row(2, { title: '原标题' })
  const { ctx } = harness({ server, httpDelete: del.httpDelete, httpPut })
  ctx.tasks.value = [a, b]
  ctx.selectedRows.value = [a]

  const p = ctx.batchDelete()
  await settle()
  // 删除请求在途时，用户快速编辑了无关任务 B
  await ctx.commitField(b, 'title', '删除期间改的新标题')
  assert.equal(putCalls.length, 1, '编辑已发出一次保存')
  del.calls[0].succeed()
  await p
  await settle()

  assert.equal(ctx.tasks.value.length, 1, 'A 被移除')
  assert.equal(ctx.tasks.value[0].title, '删除期间改的新标题', '快速编辑不被删除回写覆盖')
  const putB = putCalls.filter((c) => c.body.id === 2)
  assert.equal(putB.length, 1, 'B 只被保存一次（删除的 diff 不重复回写 B）')
  assert.equal(server.get(2).title, '删除期间改的新标题')
})

for (const mode of ['单条', '批量']) {
  function start(ctx, target) {
    ctx.selectedRows.value = [target]
    return mode === '单条' ? ctx.handleDelete(target) : ctx.batchDelete()
  }

  test(mode + '：切回原范围且列表已加载后才收到删除确认', async () => {
    const server = makeServer([apiRow(1), apiRow(2)])
    const del = makeDelete(server, () => 'hang')
    const {ctx} = harness({server, httpDelete: del.httpDelete})
    ctx.tasks.value = [row(1), row(2)]
    const pending = start(ctx, ctx.tasks.value[0])
    await settle()
    await ctx.switchScope('PERSONAL')
    await ctx.switchScope('COMPANY')
    await settle()
    assert.ok(ctx.findTask(1))
    ctx.selectedRows.value = [ctx.findTask(2)]
    del.calls[0].succeed()
    await pending
    assert.equal(ctx.findTask(1), undefined)
    assert.equal(ctx.tasks.value.length, 1)
    assert.equal(ctx.selectedRows.value[0].id, 2)
  })

  test(mode + '：只更新受影响祖先，保留其他分支手动状态', async () => {
    const rows = [apiRow(1, {status:1}), apiRow(2, {parentId:1,status:1}),
      apiRow(3, {parentId:2,status:2}), apiRow(4, {parentId:2}),
      apiRow(5, {status:1}), apiRow(6, {parentId:5,status:2})]
    const server = makeServer(rows)
    const put = makePut(server)
    // B2：受影响祖先（2、1 逐级完成）由服务端删除事务派生并随 VO 返回，前端零 PUT
    const del = makeDelete(server, () => 'ok', {
      affected: (id) => (id === 4
        ? [{ id: 2, status: 2, progress: 100, finishTime: '2026-12-13T12:00:00' },
           { id: 1, status: 2, progress: 100, finishTime: '2026-12-13T12:00:00' }]
        : []),
    })
    const {ctx} = harness({server, httpDelete: del.httpDelete, httpPut: put.httpPut})
    await ctx.loadTasks()
    await start(ctx, ctx.findTask(4))
    assert.equal(put.calls.length, 0, 'B2：受影响祖先由服务端派生，前端零 PUT')
    assert.equal(ctx.findTask(2).status, 'done', '受影响祖先 2 已完成（服务端确认）')
    assert.equal(ctx.findTask(1).status, 'done', '受影响祖先 1 已完成（服务端确认）')
    assert.equal(server.get(5).status, 1)
    assert.equal(ctx.findTask(5).status, 'doing', '无关分支手动状态保留')
    assert.equal(ctx.findTask(6).status, 'done', '无关分支子任务不变')
  })

  test(mode + '：超时时任务已迁移，原范围更新且新范围完整可见', async () => {
    const server = makeServer([apiRow(1), apiRow(2,{parentId:1})])
    const del = makeDelete(server, () => 'hang')
    const {ctx,messages} = harness({server,httpDelete:del.httpDelete})
    await ctx.loadTasks()
    const pending = start(ctx, ctx.findTask(1))
    await settle()
    for (const item of server.rows) item.taskScope = 'PERSONAL'
    del.calls[0].fail(-1,'timeout')
    await pending
    assert.equal(messages.success.length,0)
    assert.match(messages.warning[0], /迁移/)
    assert.equal(ctx.sessionDeletedIds.size,0)
    assert.equal(ctx.tasks.value.length,0)
    await ctx.switchScope('PERSONAL')
    await settle()
    assert.equal(ctx.findTask(1).children[0].id,2)
    assert.equal(del.calls.length,1)
  })

  test(mode + '：另一范围核实失败，保留任务且不报成功', async () => {
    const server = makeServer([apiRow(1)])
    const {ctx,messages} = harness({server,
      httpDelete: makeDelete(server, () => 'timeout-deleted').httpDelete,
      fetchImpl: async scope => {
        if (scope === 'PERSONAL') throw new Error('offline')
        return []
      }})
    ctx.tasks.value = [row(1)]
    await start(ctx, ctx.findTask(1))
    assert.ok(ctx.findTask(1))
    assert.equal(ctx.sessionDeletedIds.size,0)
    assert.equal(messages.success.length,0)
    assert.match(messages.warning[0], /无法确认/)
  })
}
