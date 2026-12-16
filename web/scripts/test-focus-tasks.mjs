import { readFileSync } from 'node:fs'
import test from 'node:test'
import assert from 'node:assert/strict'
import ts from 'typescript'

// 直接运行生产使用的纯视图函数；只移除 TypeScript 类型，不引入测试框架或网络依赖。
const source = readFileSync(new URL('../src/utils/focusTasks.ts', import.meta.url), 'utf8')
const output = ts.transpileModule(source, {
  compilerOptions: { module: ts.ModuleKind.ES2022, target: ts.ScriptTarget.ES2022 },
}).outputText
const { buildFocusTasks } = await import(`data:text/javascript;base64,${Buffer.from(output).toString('base64')}`)

const row = (id, parentId = null, isKey = 1, status = 0, priority = 2) => ({ id, parentId, isKey, status, priority })
const ids = (tasks, expanded) => buildFocusTasks(tasks, expanded).items.map(t => t.id)

test('只将未完成重点作为入口，包含历史延期状态', () => {
  assert.deepEqual(ids([row(1),row(2,null,0),row(3,null,1,2),row(4,null,1,3)]), [1,4])
})
test('超过三条全部展示，按优先级和 id 排序', () => {
  assert.deepEqual(ids([row(4),row(2),row(1),row(3),row(5,null,1,1,3)]), [5,1,2,3,4])
})
test('保留所有层级的非重点后代与完成时间', () => {
  const list = buildFocusTasks([row(1),row(2,1,0),{...row(3,2,0,2),finishTime:'2026-12-16T11:01:00'}],new Set([1,2]))
  assert.deepEqual(list.items.map(t => t.depth),[0,1,2])
  assert.equal(list.items[2].finishTime,'2026-12-16T11:01:00')
  assert.equal(list.unfinished,1)
})
test('父子同时重点不重复，统计仍按重点任务计数', () => {
  const result = buildFocusTasks([row(2,1),row(1),row(3,1,1,2)],new Set([1]))
  assert.deepEqual(result.items.map(t=>t.id),[1,2,3])
  assert.equal(result.total,3)
  assert.equal(result.unfinished,2)
})
test('默认折叠，独立重点保持可见，展开后归位且不重复', () => {
  const tasks=[row(1),row(2,1,0),row(3,2),row(4,1,1,2),row(5,3,0)]
  const initial = buildFocusTasks(tasks)
  assert.deepEqual(initial.items.map(t=>[t.id,t.depth,t.doneCount,t.childCount]),[[1,0,1,2],[3,0,0,1]])
  assert.deepEqual(ids(tasks,new Set([1])),[1,2,4,3])
  assert.deepEqual(ids(tasks,new Set([1,2])),[1,2,3,4])
  assert.deepEqual(ids(tasks,new Set([3])),[1,3,5])
})
test('非重点祖先下的重点子任务独立展示',()=>assert.deepEqual(ids([row(1,null,0),row(2,1),row(3,1,0)]),[2]))
test('已完成重点入口移除，未完成的重点子任务独立保留',()=>assert.deepEqual(ids([row(1,null,1,2),row(2,1)]),[2]))
test('无重点与重点全完成分别统计',()=>{
  assert.equal(buildFocusTasks([row(1,null,0)]).total,0)
  assert.equal(buildFocusTasks([row(1,null,1,2)]).total,1)
  assert.equal(ids([row(1,null,1,2)]).length,0)
})
test('缺失父任务及异常环不会漏掉重点或死循环',()=>assert.deepEqual(ids([row(1,2),row(2,1),row(3,999)]),[1,2,3]))
test('深树不递归且不截断',()=>{
  const tasks=Array.from({length:12000},(_,i)=>row(i+1,i||null,i===0?1:0))
  assert.equal(buildFocusTasks(tasks,new Set(tasks.map(t=>t.id))).items.at(-1).depth,11999)
})
test('不改写原始数据，历史日期不影响顺序',()=>{
  const tasks=[row(2),{...row(3),planDate:'1990-01-01'}]
  const copy=structuredClone(tasks)
  assert.deepEqual(ids(tasks),[2,3])
  assert.deepEqual(tasks,copy)
})
