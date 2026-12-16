import type { TaskRow } from '@/api/tasks'

type FocusTask = Pick<TaskRow, 'id' | 'parentId' | 'isKey' | 'status' | 'priority'>

/** 仅在上级已展开时将重点归入上级，否则独立展示。重点计数与实际展示的子任务数分开。 */
export function buildFocusTasks<T extends FocusTask>(tasks: readonly T[], expanded: ReadonlySet<number> = new Set()) {
  const byId = new Map(tasks.map(t => [t.id, t]))
  const kids = new Map<number, T[]>()
  const roots: T[] = []
  const marked: T[] = []
  let total = 0
  for (const t of byId.values()) {
    if (t.isKey === 1) {
      total++
      if (t.status !== 2) marked.push(t)
    }
    if (t.parentId == null || !byId.has(t.parentId)) roots.push(t)
    else {
      const group = kids.get(t.parentId) ?? []
      group.push(t)
      kids.set(t.parentId, group)
    }
  }
  const order = (a: T, b: T) => b.priority - a.priority || a.id - b.id
  const visited = new Set<number>()
  const entries: T[] = []
  // 未标重点的上级不占一行，其下独立的未完成重点仍可作为入口。
  const scan = roots.map(row => ({ row, covered: false }))
  while (scan.length) {
    const { row, covered } = scan.pop()!
    if (visited.has(row.id)) continue
    visited.add(row.id)
    const eligible = row.isKey === 1 && row.status !== 2
    if (eligible && !covered) entries.push(row)
    for (const child of kids.get(row.id) ?? []) scan.push({ row: child, covered: (covered || eligible) && expanded.has(row.id) })
  }
  // 无根环中也保留可达的重点，展开时按 id 去重。
  for (const row of marked) if (!visited.has(row.id)) entries.push(row)
  const items: (T & { depth: number; hasChildren: boolean; childCount: number; doneCount: number })[] = []
  const seen = new Set<number>()
  const stack = entries.sort(order).reverse().map(row => ({ row, depth: 0 }))
  while (stack.length) {
    const { row, depth } = stack.pop()!
    if (seen.has(row.id)) continue
    seen.add(row.id)
    const children = (kids.get(row.id) ?? []).filter(child => !seen.has(child.id)).sort(order)
    items.push({
      ...row, depth, hasChildren: children.length > 0, childCount: children.length,
      doneCount: children.filter(child => child.status === 2).length,
    })
    if (!expanded.has(row.id)) continue
    for (let i = children.length - 1; i >= 0; i--) {
      stack.push({ row: children[i]!, depth: depth + 1 })
    }
  }
  return { total, unfinished: marked.length, items }
}
