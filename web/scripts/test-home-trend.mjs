import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import assert from 'node:assert/strict'
import ts from 'typescript'

// 运行 Home.vue 中真实的完成走势聚合（dateKey + trendData）与范围化加载（loadTasks），
// 网络与 Vue 响应式只作依赖注入——覆盖「新建已完成任务按完成日期、按当前范围计入走势」。
const source = readFileSync(new URL('../src/views/Home.vue', import.meta.url), 'utf8')
  .split('<script setup lang="ts">')[1].split('</script>')[0]
const ast = ts.createSourceFile('Home.ts', source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS)

const fnNames = ['dateKey', 'loadTasks']
const fnDecls = fnNames.map(name => {
  const node = ast.statements.find(n => ts.isFunctionDeclaration(n) && n.name?.text === name)
  assert.ok(node, `Home 函数 ${name} 必须存在`)
  return node.getText(ast)
}).join('\n')
const trendStmt = ast.statements.find(n =>
  ts.isVariableStatement(n)
  && n.declarationList.declarations.some(d => d.name.getText(ast) === 'trendData'))
assert.ok(trendStmt, 'Home 必须存在 trendData 聚合')
const code = ts.transpileModule(fnDecls + '\n' + trendStmt.getText(ast), {
  compilerOptions: { module: ts.ModuleKind.None, target: ts.ScriptTarget.ES2022 },
}).outputText
const guardSource = readFileSync(new URL('../src/utils/latestRequest.ts', import.meta.url), 'utf8')
const guardCode = ts.transpileModule(guardSource, {
  compilerOptions: { module: ts.ModuleKind.ES2022, target: ts.ScriptTarget.ES2022 },
}).outputText
const { createLatestGuard } = await import(`data:text/javascript;base64,${Buffer.from(guardCode).toString('base64')}`)

async function settle(rounds = 10) {
  for (let i = 0; i < rounds; i++) await new Promise(ok => setTimeout(ok, 0))
}

/** 本地日期的 ISO LocalDateTime（不带 Z，与后端返回格式一致） */
function dayIso(offsetDays = 0, hour = 12) {
  const base = new Date()
  const d = new Date(base.getFullYear(), base.getMonth(), base.getDate() + offsetDays, hour, 0, 0)
  const pad = n => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(hour)}:00:00`
}

function harness({ rows = [], scope = 'COMPANY', fetch } = {}) {
  const ctx = vm.createContext({
    console,
    tasks: { value: [] },
    loading: { value: false }, loadFailed: { value: false }, loadErrorMsg: { value: '' },
    taskScope: { value: scope },
    loadGuard: createLatestGuard(),
    rangeDays: { value: 7 },
    // 惰性求值：每次 .value 都按当前 tasks 重新聚合（与 computed 语义一致）
    computed: fn => ({ get value() { return fn() } }),
    fetchAllTaskRows: fetch ?? (async () => rows),
  })
  vm.runInContext(code, ctx)
  // const 声明是词法绑定、不挂 global 对象——手动桥接到上下文供断言访问
  ctx.trendData = vm.runInContext('trendData', ctx)
  return ctx
}

const finishedTotal = trend => trend.finished.reduce((a, b) => a + b, 0)

test('完成走势按 finishTime 的本地日期入桶：今天/昨天各计 1，无完成时间不计', () => {
  const ctx = harness({
    rows: [],
    scope: 'COMPANY',
  })
  // 直接注入带完成时间的任务（走势只读 tasks 列表）
  ctx.tasks.value = [
    { id: 1, createTime: dayIso(0), finishTime: dayIso(0) },   // 今天完成
    { id: 2, createTime: dayIso(-1), finishTime: dayIso(-1) }, // 昨天完成
    { id: 3, createTime: dayIso(0), finishTime: null },        // 未完成：不计入完成
    { id: 4, createTime: dayIso(-3), finishTime: dayIso(-3) }, // 前天完成
  ]
  const trend = ctx.trendData.value
  assert.equal(trend.labels.length, 7)
  assert.equal(trend.finished[6], 1, '今天完成的任务必须计入今天（最后一格）')
  assert.equal(trend.finished[5], 1, '昨天完成计入昨天')
  assert.equal(trend.finished[3], 1, '前天完成计入前天')
  assert.equal(finishedTotal(trend), 3, 'finishTime 为空的任务不得计入完成走势')
  assert.equal(trend.added[6], 2, '今天新建 2 条（含未完成）计入新增走势')
})

test('新建已完成任务：按当前范围加载后计入正确日期与范围列表', async () => {
  const calls = []
  const personalDone = { id: 11, createTime: dayIso(0), finishTime: dayIso(0), taskScope: 'PERSONAL' }
  const ctx = harness({
    scope: 'PERSONAL',
    fetch: async scope => {
      calls.push(scope)
      return [personalDone] // 服务端已按 scope 过滤：个人范围只回个人任务
    },
  })
  await ctx.loadTasks()
  await settle()
  assert.deepEqual(calls, ['PERSONAL'], 'loadTasks 必须按当前范围拉取走势数据源')
  assert.equal(ctx.loadFailed.value, false)
  assert.equal(ctx.tasks.value.length, 1)

  const trend = ctx.trendData.value
  assert.equal(trend.finished[6], 1, '范围内新建已完成任务计入今天')
  assert.equal(finishedTotal(trend), 1, '只统计当前范围列表内的完成')
  assert.equal(trend.added[6], 1)
})

test('范围切换后走势只反映新范围的数据源（旧范围完成不串入）', async () => {
  let current = 'COMPANY'
  const companyRows = [{ id: 1, createTime: dayIso(0), finishTime: dayIso(0), taskScope: 'COMPANY' }]
  const personalRows = [{ id: 2, createTime: dayIso(0), finishTime: dayIso(0), taskScope: 'PERSONAL' }]
  const ctx = harness({
    scope: 'COMPANY',
    fetch: async scope => (scope === 'COMPANY' ? companyRows : personalRows),
  })
  await ctx.loadTasks()
  await settle()
  assert.equal(ctx.trendData.value.finished[6], 1)

  // 切到个人范围（与 Home.switchScope 相同的两步：改 scope → 重载）
  ctx.taskScope.value = 'PERSONAL'
  current = 'PERSONAL'
  await ctx.loadTasks()
  await settle()
  assert.equal(ctx.taskScope.value, current)
  assert.deepEqual(ctx.tasks.value.map(t => t.id), [2], '任务列表切换为个人范围数据源')
  assert.equal(ctx.trendData.value.finished[6], 1, '个人范围的完成计入走势')
  assert.equal(ctx.trendData.value.finished.some(v => v > 0), true)
  // 公司那条 id=1 不得残留在个人范围列表里
  assert.equal(ctx.tasks.value.some(t => t.id === 1), false)
})
