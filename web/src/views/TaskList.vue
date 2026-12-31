<script setup lang="ts">
import SplitTask from '@/components/SplitTask.vue'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox, type TableInstance } from 'element-plus'
import {
  ArrowRight,
  CircleCheck,
  Clock,
  Close,
  Delete,
  Filter,
  List,
  Memo,
  Plus,
  Refresh,
  RefreshLeft,
  Search,
  Star,
  StarFilled,
  Switch,
  VideoPlay,
} from '@element-plus/icons-vue'
import SubtaskComposer from '@/components/SubtaskComposer.vue'
import { useRouter } from 'vue-router'
import {
  fetchAllTaskRows,
  SCOPE_COMPANY,
  SCOPE_OPTIONS,
  scopeLabel,
  setCompletion,
  type AffectedTask,
  type TaskRow,
  type TaskScope,
} from '@/api/tasks'
import { createLatestGuard } from '@/utils/latestRequest'
import { httpDelete, httpGet, httpPost, httpPut } from '@/api/request'

type TaskStatus = 'todo' | 'doing' | 'done' | 'delayed'
type TaskPriority = 'low' | 'medium' | 'high'

/** 任务业务类型可选项（as const + 派生 value 类型，避免退化成 string） */
const TASK_CATEGORY_OPTIONS = [
  { value: 'FEATURE', label: '新增需求' },
  { value: 'BUG', label: 'bug修改' },
  { value: 'DATA', label: '数据处理' },
  { value: 'JOINT', label: '联调对接' },
  { value: 'DOC', label: '文档' },
  { value: 'OPS', label: '部署运维' },
  { value: 'OTHER', label: '其他' },
] as const

type TaskCategory = (typeof TASK_CATEGORY_OPTIONS)[number]['value']

interface Task {
  id: number
  title: string
  /** 已知枚举值（FEATURE/…/OTHER）或用户自定义文本（如"评审"）——后端存自由字符串 */
  category: string
  status: TaskStatus
  priority: TaskPriority
  progress: number // 0-100：叶子任务手动维护；父任务展示时按子任务均值派生
  hours: number
  parentId: number | null // NULL=顶层大任务（组树用）
  isKey: number // 重点标记 1=重点（首页「重点任务」卡） 0=普通
  taskScope: TaskScope // 任务范围（当前列表内全部同范围）
  finishTime: string // 完成时间（后端派生），'' = 未完成
  children: Task[]
  readonly displayChildren: Task[]
}

/** 可内联编辑的字段（进度走滑块的 preview/commit 专用链路，不进内联编辑） */
type TaskField = 'title' | 'category' | 'status' | 'priority'

/* ── 枚举显示 / 编辑器选项 ─────────────────── */
const STATUS_OPTIONS: { value: TaskStatus; label: string }[] = [
  { value: 'todo', label: '待办' },
  { value: 'doing', label: '进行中' },
  { value: 'done', label: '已完成' },
]
const PRIORITY_OPTIONS: { value: TaskPriority; label: string }[] = [
  { value: 'low', label: '低' },
  { value: 'medium', label: '中' },
  { value: 'high', label: '高' },
]
const STATUS_LABEL: Record<TaskStatus, string> = {
  todo: '待处理',
  doing: '进行中',
  done: '已完成',
  delayed: '已延期',
}
const STATUS_TYPE: Record<TaskStatus, 'warning' | 'primary' | 'success' | 'danger'> = {
  todo: 'warning',
  doing: 'primary',
  done: 'success',
  delayed: 'danger',
}
const PRIORITY_LABEL: Record<TaskPriority, string> = { low: '低', medium: '中', high: '高' }
const PRIORITY_TYPE: Record<TaskPriority, 'info' | 'warning' | 'danger'> = {
  low: 'info',
  medium: 'warning',
  high: 'danger',
}
const CATEGORY_LABEL: Record<TaskCategory, string> = Object.fromEntries(
  TASK_CATEGORY_OPTIONS.map((o) => [o.value, o.label]),
) as Record<TaskCategory, string>
const CATEGORY_TYPE: Record<TaskCategory, 'primary' | 'success'> = {
  FEATURE: 'primary',
  BUG: 'success',
  DATA: 'primary',
  JOINT: 'success',
  DOC: 'primary',
  OPS: 'success',
  OTHER: 'primary',
}

/* ── 类型显示/编辑辅助：已知枚举走映射，自定义文本原样显示 ── */
function isKnownCategory(cat: string): boolean {
  return TASK_CATEGORY_OPTIONS.some((o) => o.value === cat)
}
function categoryLabel(cat: string): string {
  return (CATEGORY_LABEL as Record<string, string>)[cat] ?? cat
}
function categoryType(cat: string): 'primary' | 'success' {
  return (CATEGORY_TYPE as Record<string, 'primary' | 'success'>)[cat] ?? 'success'
}

/* ── 跟进记录类型（与后端 TaskLogService.ALLOWED_TYPES 对齐） ── */
const LOG_TYPE_OPTIONS = [
  { value: 'VERIFY', label: '找领导核实' },
  { value: 'NOTE', label: '备注' },
  { value: 'DEV', label: '开发' },
  { value: 'OTHER', label: '其他' },
] as const
type TaskLogType = (typeof LOG_TYPE_OPTIONS)[number]['value']
const LOG_TYPE_LABEL: Record<TaskLogType, string> = Object.fromEntries(
  LOG_TYPE_OPTIONS.map((o) => [o.value, o.label]),
) as Record<TaskLogType, string>
/** 时间线节点圆点颜色 */
const LOG_TYPE_COLOR: Record<TaskLogType, string> = {
  VERIFY: '#E6A23C',
  NOTE: '#909399',
  DEV: '#1FB6A6',
  OTHER: '#C0C4CC',
}

/** 跟进记录（GET /tasks/logs 返回行，createTime 为 ISO LocalDateTime） */
interface TaskLog {
  id: number
  taskId: number
  logType: TaskLogType
  content: string
  createTime: string
}

const router = useRouter()
function goReport(): void {
  router.push('/reports')
}

onBeforeUnmount(() => {
  disposed = true // B1：页面已卸载——迟到的删除回调不再改动视图/弹提示
})
/** 页面是否已卸载（B1 删除竞态保护：卸载后的迟到响应不得再碰状态） */
let disposed = false

/* ── 数据：真接口（GET /tasks/page 拉全量 → 前端按 parentId 组树 → 改动即时回写） ── */
const tasks = ref<Task[]>([])
const loading = ref(true)

/** 后端 BizTask 的 JSON 形状（status/priority 数字枚举，日期可空） */
interface ApiTask {
  id: number
  title: string
  status: number // 0待办 1进行中 2已完成 3已延期
  priority: number // 1低 2中 3高
  progress: number // 0-100
  actualHours: number | null
  parentId: number | null
  category: string | null
  isKey: number | null // 重点标记 1=重点 0=普通
  taskScope: TaskScope // 任务范围 COMPANY/PERSONAL（历史行后端兜底 COMPANY）
  finishTime: string | null // ISO LocalDateTime，null = 未完成
}

const STATUS_TO_API: Record<TaskStatus, number> = { todo: 0, doing: 1, done: 2, delayed: 3 }
const PRIORITY_TO_API: Record<TaskPriority, number> = { low: 1, medium: 2, high: 3 }

/** 同级内稳定分组，保留原始顺序和行引用，取消完成后能回到原位置。 */
function unfinishedFirst(rows: Task[]): Task[] {
  const active: Task[] = []
  const completed: Task[] = []
  for (const row of rows) {
    if (row.status === 'done') completed.push(row)
    else active.push(row)
  }
  return active.concat(completed)
}

/** 后端行 → 视图模型，保留历史延期状态 */
function fromApi(r: ApiTask): Task {
  const status: TaskStatus =
    r.status === 1 ? 'doing' : r.status === 2 ? 'done' : r.status === 3 ? 'delayed' : 'todo'
  const priority: TaskPriority = r.priority === 1 ? 'low' : r.priority === 3 ? 'high' : 'medium'
  return {
    id: r.id,
    title: r.title,
    // 原样透传：已知枚举与自定义文本都保留（映射成 OTHER 会在下次回写时吞掉自定义值）
    category: r.category || 'OTHER',
    status,
    priority,
    progress: r.progress ?? 0,
    hours: r.actualHours ?? 0,
    parentId: r.parentId,
    isKey: r.isKey ?? 0,
    taskScope: r.taskScope || 'COMPANY',
    finishTime: r.finishTime ?? '',
    children: [],
    get displayChildren(): Task[] {
      return unfinishedFirst(this.children)
    },
  }
}

/** 完成时间显示：ISO LocalDateTime → YYYY-MM-DD HH:mm */
function fmtTime(s: string): string {
  return s ? s.replace('T', ' ').slice(0, 16) : ''
}

/** 可持久化字段集合：快照基线与待保存补丁共用（逐字段比较，避免拼接串产生歧义 diff） */
type SavedRow = Pick<
  Task,
  'title' | 'category' | 'status' | 'priority' | 'progress' | 'hours' | 'isKey'
>

/** 当前行的可持久化字段值（diff 基线） */
function savedFields(t: Task): SavedRow {
  return {
    title: t.title,
    category: t.category,
    status: t.status,
    priority: t.priority,
    progress: t.progress,
    hours: t.hours,
    isKey: t.isKey,
  }
}

function snapshot(): Map<number, SavedRow> {
  const m = new Map<number, SavedRow>()
  const walk = (list: Task[]) =>
    list.forEach((t) => {
      m.set(t.id, savedFields(t))
      walk(t.children)
    })
  walk(tasks.value)
  return m
}

/** 逐字段 diff：只返回本操作真正改动的字段（无基线 = 全字段，兼容旧行为） */
function changedFields(t: Task, baseline?: SavedRow): Partial<SavedRow> | null {
  if (!baseline) return savedFields(t)
  const diff: Partial<SavedRow> = {}
  if (t.title !== baseline.title) diff.title = t.title
  if (t.category !== baseline.category) diff.category = t.category
  if (t.status !== baseline.status) diff.status = t.status
  if (t.priority !== baseline.priority) diff.priority = t.priority
  if (t.progress !== baseline.progress) diff.progress = t.progress
  if (t.hours !== baseline.hours) diff.hours = t.hours
  if (t.isKey !== baseline.isKey) diff.isKey = t.isKey
  return Object.keys(diff).length > 0 ? diff : null
}

/* ── 保存协调：同一任务串行排队 + 字段级补丁 + 失败保留重试 ──────────────
 * 旧实现 Promise.all 并发提交整行：同一任务的旧请求晚完成会把后一次修改覆盖回旧值
 * （实测：页面显示高优先级、库里存成低优先级）。新规则：
 *  1) 同一任务的保存按提交顺序排队（saveChains），不同任务保持并发；
 *  2) 只提交相对快照真正变化的字段（补丁）——未提交字段服务端按 NOT_NULL 保留原值；
 *  3) 请求体在发送时定格；确认时只清除与已发送值相等的字段——飞行期间用户又改过的
 *     值仍留在待保存，不被误标为已保存；
 *  4) 失败不整页 reload：字段留在 pendingSaves、行打「未保存」徽标可点击重试，
 *     旧失败回调不触碰已切换范围的新列表（epoch = scopeVersion 判定）。
 */
/** 每任务待保存字段合并（发送后保留至确认；同一字段后来者覆盖先前者） */
const pendingSaves = new Map<number, Partial<SavedRow>>()
/** 每任务保存串行链：入队顺序 = 用户操作顺序；链尾自清理，避免无界增长 */
const saveChains = new Map<number, Promise<void>>()
/** 保存失败待重试的行（响应式：标题旁「未保存」徽标） */
const failedSaves = ref(new Set<number>())
/** 保存确认版本：列表读取跨越任何一次成功写入时，必须重新读取，不能应用旧快照。 */
let confirmedSaveVersion = 0

interface SaveDiffResult {
  ok: boolean
  failedIds: number[]
}

/**
 * 把本地变更回写服务端：diff 出变更字段 → 合并进待保存 → 每任务排队发送。
 * （覆盖内联编辑、勾选级联出的父状态派生、删除后剩余父级的状态漂移。）
 * 失败不清空视图：字段保留待保存，错误提示由本函数与 request.ts 给出。
 * @param opts.warnUnsaved false = 调用方自行给出删除场景的合并提示（B1），默认 true 保持原提示
 */
async function persistDiff(
  before: Map<number, SavedRow>,
  opts: { warnUnsaved?: boolean } = {},
): Promise<SaveDiffResult> {
  const epoch = scopeVersion
  const touched: number[] = []
  const walk = (list: Task[]) =>
    list.forEach((t) => {
      const diff = changedFields(t, before.get(t.id))
      if (diff) {
        // 待保存合并：同一字段连续修改以最后一次为准；不同字段各自保留、互不覆盖
        pendingSaves.set(t.id, { ...pendingSaves.get(t.id), ...diff })
        touched.push(t.id)
      }
      walk(t.children)
    })
  walk(tasks.value)
  if (touched.length === 0) return { ok: true, failedIds: [] }

  // 同一任务串行（链式排队），不同任务并发
  const results = await Promise.all(touched.map((id) => enqueueSave(id, epoch)))
  const failedIds = results.filter((r) => !r.ok).map((r) => r.id)
  if (failedIds.length > 0 && opts.warnUnsaved !== false) {
    ElMessage.warning(
      `${failedIds.length} 项修改尚未保存，已保留在列表中；点击行内「未保存」标记或再次编辑即可重试`,
    )
  }
  return { ok: failedIds.length === 0, failedIds }
}

/** 把某任务的待保存补丁按顺序发出：同一任务同时只有一个在途请求 */
function enqueueSave(id: number, epoch: number): Promise<{ id: number; ok: boolean }> {
  const prev = saveChains.get(id) ?? Promise.resolve()
  const run = prev.then(() => flushTaskSave(id, epoch))
  const tail = run.then(() => {
    if (saveChains.get(id) === tail) {
      saveChains.delete(id)
      // 链收尾时仍有待保存字段（且没有更新的链接手）→ 视为未保存，给徽标供重试
      if (pendingSaves.has(id)) failedSaves.value.add(id)
    }
  })
  saveChains.set(id, tail)
  return run
}

/** 发送一个任务的待保存补丁；失败保留字段并打「未保存」标记（绝不整页重载） */
async function flushTaskSave(id: number, epoch: number): Promise<{ id: number; ok: boolean }> {
  const pending = pendingSaves.get(id)
  if (!pending) return { id, ok: true }
  // 发送时定格本次提交的数据：浅拷贝补丁，只含待保存字段
  const payload: Partial<SavedRow> = { ...pending }
  const body = buildUpdateBody(id, payload)
  try {
    const upd = await httpPut<ApiTask>('/tasks', body)
    confirmedSaveVersion++
    // 确认：只清除与已发送值相等的字段——飞行期间的再次修改仍留在待保存（不误标已保存）
    const remain = pendingSaves.get(id)
    if (remain) {
      for (const key of Object.keys(payload) as (keyof SavedRow)[]) {
        if (remain[key] === (payload as SavedRow)[key]) delete remain[key]
      }
      if (Object.keys(remain).length === 0) pendingSaves.delete(id)
    }
    if (epoch === scopeVersion) {
      // 回写服务端派生字段（finishTime），绝不覆盖用户随后输入的内容
      const row = findTask(id)
      if (row) {
        row.finishTime = upd?.finishTime ?? ''
        // B2：本次补丁带了状态 → 服务端派生的最终状态/进度一并同步
        //（如移出完成时进度改子任务均值——只在请求确实提交了状态时应用，避免覆盖更新的完成结果）
        if (payload.status !== undefined && upd) {
          row.status = fromApiStatus(upd.status)
          row.progress = upd.progress
        }
      }
    }
    if (!pendingSaves.has(id)) failedSaves.value.delete(id)
    return { id, ok: true }
  } catch {
    // 失败：字段原样留在 pendingSaves（发送不清除）→ 下次保存/重试都会带上
    // 不整页 reload：旧失败回调不得清掉其他行或用户新输入的未保存修改
    // B1：任务已被确认删除时缓存已清理（pendingSaves 无该 id）→ 不再打「未保存」徽标
    if (pendingSaves.has(id)) failedSaves.value.add(id)
    return { id, ok: false }
  }
}

/** 组装补丁请求体：只含待保存字段 */
function buildUpdateBody(id: number, p: Partial<SavedRow>): Record<string, unknown> {
  const body: Record<string, unknown> = { id }
  if (p.title !== undefined) body.title = p.title
  if (p.category !== undefined) body.category = p.category
  if (p.status !== undefined) body.status = STATUS_TO_API[p.status]
  if (p.priority !== undefined) body.priority = PRIORITY_TO_API[p.priority]
  if (p.progress !== undefined) body.progress = p.progress
  if (p.hours !== undefined) body.actualHours = p.hours
  if (p.isKey !== undefined) body.isKey = p.isKey
  return body
}

/** 「未保存」徽标点击：把该行仍待保存的字段立即重试发送 */
function retrySave(id: number): void {
  if (!pendingSaves.has(id)) {
    failedSaves.value.delete(id)
    return
  }
  void enqueueSave(id, scopeVersion)
}

/** 回读/恢复视图时，把未保存字段重新落回同 id 的行（失败恢复不丢草稿；其他范围的行自然匹配不到） */
function reapplyPendingSaves(): void {
  for (const [id, fields] of pendingSaves) {
    const row = findTask(id)
    if (row) Object.assign(row, fields)
  }
}

/** 拉全量组树；parentId 指向缺失父级的行降级为顶层（不丢数据） */
const loadFailed = ref(false)
const loadErrorMsg = ref('') // 具体失败原因（网络错误 toast 由 request.ts 弹；游标异常等在这里持久展示）

/* ── 任务范围切换：默认公司任务；切换重置分页/批量选择/编辑态并防旧响应覆盖新范围 ── */
const taskScope = ref<TaskScope>(SCOPE_COMPANY)
/** 最新请求守卫：范围快速切换时，晚返回的旧范围响应直接丢弃，不覆盖当前范围数据 */
const loadGuard = createLatestGuard()
/** 区分离开后再返回同一范围；旧创建请求不能恢复旧列表或编辑状态。 */
let scopeVersion = 0
/** 保存行内编辑可能异步等待，只执行用户最后一次选择的范围切换。 */
let scopeSwitchGuard = createLatestGuard()
/** B1 本会话已确认删除的任务 id 墓碑：迟到的列表加载（含切回原范围的回读）绝不得把这些任务重新插回 */
const sessionDeletedIds = new Set<number>()

async function loadTasks(): Promise<void> {
  const seq = loadGuard.begin()
  loading.value = true
  try {
    for (;;) {
      const readVersion = confirmedSaveVersion
      // 游标分页拉全量（无页数上限、按 id 去重），前端组树/筛选/级联都在内存做
      const rows = (await fetchAllTaskRows(taskScope.value)).filter(
        (r) => !sessionDeletedIds.has(r.id),
      )
      if (!loadGuard.isCurrent(seq)) return // 旧范围或旧加载不再重试，由最新加载负责收尾
      // 保存成功会清理 pendingSaves；仅重放待保存字段无法保护刚确认的新值。
      // 包括分页读取中途的确认：先丢弃整份旧快照，重新回读再恢复仍待保存的草稿。
      if (readVersion !== confirmedSaveVersion) continue
      tasks.value = buildTree(rows.map(fromApi))
      reapplyPendingSaves()
      expandedIds.value = new Set() // 新数据默认全部收起
      loadFailed.value = false
      loadErrorMsg.value = ''
      break
    }
  } catch (e) {
    if (!loadGuard.isCurrent(seq)) return // 过期请求的失败不污染新范围状态
    console.error('loadTasks failed', e)
    tasks.value = [] // 失败不展示半截数据；具体原因进空态文案
    loadFailed.value = true
    loadErrorMsg.value = e instanceof Error && e.message ? e.message : '加载失败，请检查网络后重试'
  } finally {
    if (loadGuard.isCurrent(seq)) loading.value = false
  }
}

/** 切换范围前把未保存的行内编辑尽量落库（失败则放弃草稿，随后整页重载以服务端为准） */
async function flushPendingEdit(): Promise<void> {
  const e = editing.value
  if (!e) return
  const row = findTask(e.id)
  if (e.field === 'title') {
    const draft = titleDraft.value
    titleDraft.value = ''
    editing.value = null
    if (row && draft.trim()) {
      try {
        await commitField(row, 'title', draft)
      } catch {
        // 保存失败：草稿放弃，重载后展示服务端值（request.ts 已弹错）
      }
    }
  } else if (e.field === 'category' && categoryInputMode.value && row) {
    const draft = categoryDraft.value
    categoryInputMode.value = false
    categoryDraft.value = ''
    editing.value = null
    try {
      await commitField(row, 'category', draft.trim() || 'OTHER')
    } catch {
      // 同上
    }
  } else {
    editing.value = null
  }
}

/** 切换公司/个人任务：先落未保存编辑，再重置分页、批量选择与编辑态，最后按新范围重载 */
async function switchScope(next: TaskScope): Promise<void> {
  const seq = scopeSwitchGuard.begin()
  if (next === taskScope.value) return
  await flushPendingEdit()
  if (!scopeSwitchGuard.isCurrent(seq)) return
  scopeVersion++
  taskScope.value = next
  tasks.value = []
  rowDepth.clear()
  expandedIds.value = new Set()
  page.value = 1 // 重置分页
  clearSelection() // 重置批量选择
  selectedId.value = null
  tableRef.value?.setCurrentRow()
  editing.value = null
  titleDraft.value = ''
  categoryInputMode.value = false
  categoryDraft.value = ''
  void loadTasks() // 竞态由 loadGuard 丢弃过期响应
}

/** el-segmented 更新回调：只接受合法范围值（防御外部写入），再走 switchScope */
function onScopeChange(v: unknown): void {
  if (composer.value?.busy || composer.value?.text.trim()) {
    ElMessage.warning('请先完成或取消子任务录入')
    return
  }
  composer.value = null
  if (v === 'COMPANY' || v === 'PERSONAL') void switchScope(v)
}
/** 行深度表（id → 层级：根=0，子=1，孙=2…）：rowClassName 区分「子级 / 子孙级」样式用 */
const rowDepth = new Map<number, number>()

function buildTree(items: Task[]): Task[] {
  const byId = new Map(items.map((t) => [t.id, t]))
  const roots: Task[] = []
  for (const t of items) {
    const parent = t.parentId != null ? byId.get(t.parentId) : undefined
    if (parent && parent !== t) parent.children.push(t)
    else roots.push(t)
  }
  const walk = (list: Task[], depth: number) =>
    list.forEach((t) => {
      rowDepth.set(t.id, depth)
      walk(t.children, depth + 1)
    })
  walk(roots, 0)
  return roots
}
onMounted(async () => {
  const route = router.currentRoute.value
  const { dockTask, hub, scope, ...rest } = route.query
  const record = typeof dockTask === 'string' && /^[pc][1-9]\d{0,15}$/.test(dockTask)
    && Number.isSafeInteger(Number(dockTask.slice(1))) ? dockTask : null
  if (dockTask !== undefined || hub === 'task' || scope !== undefined) {
    if (await router.replace({ query: rest, hash: route.hash }) || disposed) return
  }
  if (record ? record.startsWith('p') : scope === 'PERSONAL') taskScope.value = 'PERSONAL'
  const version = scopeVersion
  const loadingTasks = loadTasks()
  if (record) {
    await loadingTasks
    if (disposed || version !== scopeVersion || loadFailed.value) return
    const task = findTask(Number(record.slice(1)))
    if (task) openLogs(task)
    else ElMessage.info('未找到该任务，请刷新列表')
    return
  }
  if (hub !== 'task' || dockTask !== undefined) return
  const answer = await ElMessageBox.prompt('请输入任务标题', '新建任务', {
    confirmButtonText: '创建', cancelButtonText: '取消',
    inputValidator: (value: string) => !!value?.trim() || '请输入任务标题',
  }).catch(() => null)
  if (answer && !disposed && version === scopeVersion) await addTask(null, answer.value)
})

/* ── 顶部筛选：状态 + 完成日期范围 ── */
const statusFilter = ref('')
const dateRange = ref<string[] | null>(null)
// 按完成日期筛选时平铺命中行，避免未完成父任务挡住已完成子任务。保留原对象以供编辑和级联。
const byFinishTime = computed(() => dateRange.value?.length === 2)
function completedInRange(roots: Task[], range: string[]) {
  const matches: Task[] = []
  const stack = [...roots].reverse()
  while (stack.length) {
    const row = stack.pop()!
    const day = row.finishTime.slice(0, 10)
    if (row.status === 'done' && day && day >= range[0]! && day <= range[1]!) matches.push(row)
    for (let i = row.children.length - 1; i >= 0; i--) stack.push(row.children[i]!)
  }
  return matches
}
const filteredTasks = computed(() => {
  const rows = byFinishTime.value ? completedInRange(tasks.value, dateRange.value!) : tasks.value
  return unfinishedFirst(rows.filter(t => !statusFilter.value || t.status === statusFilter.value))
})
function resetFilter(): void {
  statusFilter.value = ''
  dateRange.value = null
  searchText.value = '' // 重置 = 状态 + 日期 + 关键词 一并清空（纯前端过滤，不改任何 API 参数）
}

/** 轻量统计条：基于筛选后的树统计 任务总数 / 子任务数 / 已完成数 */
const statSummary = computed(() => {
  let total = 0
  let sub = 0
  let done = 0
  const walk = (list: Task[]) =>
    list.forEach((t) => {
      total += 1
      if (t.parentId != null) sub += 1
      if (t.status === 'done') done += 1
      if (!byFinishTime.value) walk(t.children)
    })
  walk(filteredTasks.value)
  return { total, sub, done }
})

/* ── 统计卡片 / 状态 Tab / 搜索：纯展示层派生，不改动任何业务逻辑 ── */

/** 四张统计卡（全部/进行中/已完成/待处理），口径与 statSummary 一致 */
const statCards = computed(() => {
  const counts = { all: 0, doing: 0, done: 0, todo: 0 }
  const walk = (list: Task[]) =>
    list.forEach((t) => {
      counts.all += 1
      if (t.status === 'doing') counts.doing += 1
      else if (t.status === 'done') counts.done += 1
      else counts.todo += 1
      if (!byFinishTime.value) walk(t.children)
    })
  walk(filteredTasks.value)
  return [
    {
      label: '全部任务',
      value: counts.all,
      color: 'blue',
      hint: `含 ${statSummary.value.sub} 个子任务`,
      icon: List,
    },
    { label: '进行中', value: counts.doing, color: 'teal', hint: '正在推进', icon: VideoPlay },
    { label: '已完成', value: counts.done, color: 'green', hint: '累计完成', icon: CircleCheck },
    { label: '待处理', value: counts.todo, color: 'orange', hint: '需要关注', icon: Clock },
  ]
})

/** 状态 Tab 计数（全节点口径，与统计卡片一致） */
const tabCounts = computed(() => {
  const c = { all: 0, todo: 0, doing: 0, done: 0, delayed: 0 }
  const walk = (list: Task[]) =>
    list.forEach((t) => {
      c.all += 1
      if (t.status === 'doing') c.doing += 1
      else if (t.status === 'done') c.done += 1
      else if (t.status === 'delayed') c.delayed += 1
      else c.todo += 1
      if (!byFinishTime.value) walk(t.children)
    })
  walk(tasks.value)
  return c
})

/** Tab 定义（value 即现有 statusFilter 取值，行为零变化） */
const TAB_DEFS = [
  { value: '', label: '全部', key: 'all' },
  { value: 'todo', label: '待处理', key: 'todo' },
  { value: 'doing', label: '进行中', key: 'doing' },
  { value: 'done', label: '已完成', key: 'done' },
  { value: 'delayed', label: '已延期', key: 'delayed' },
] as const

/** 搜索（纯展示过滤）：标题命中，或任一子任务标题命中（保持父节点可见） */
const searchText = ref('')
const visibleTasks = computed(() => {
  const q = searchText.value.trim().toLowerCase()
  if (!q) return filteredTasks.value
  const hit = (t: Task): boolean =>
    (t.title ?? '').toLowerCase().includes(q) || (!byFinishTime.value && t.children.some(hit))
  return filteredTasks.value.filter(hit)
})

/** 列表右上「筛选」按钮：滚回筛选卡并聚焦首个控件（不隐藏任何字段） */
function jumpToFilter(): void {
  const el = document.querySelector('.filter-card')
  el?.scrollIntoView({
    behavior: prefersReduced() ? 'auto' : 'smooth',
    block: 'center',
  })
  // 滚动到位后把焦点交给第一个筛选控件，键盘用户可直接继续操作
  window.setTimeout(
    () => document.querySelector<HTMLInputElement>('.filter-card .el-select__wrapper input')?.focus(),
    prefersReduced() ? 0 : 320,
  )
}

/** 系统「减少动态效果」偏好：动画/平滑滚动据此降级 */
function prefersReduced(): boolean {
  return window.matchMedia('(prefers-reduced-motion: reduce)').matches
}

/* ── 筛选条件可视化：把当前生效的条件以可单独清除的玻璃 chip 展示（只读展示，不改查询逻辑） ── */
const hasActiveFilter = computed(
  () => Boolean(statusFilter.value) || Boolean(dateRange.value?.length) || Boolean(searchText.value.trim()),
)

interface FilterChip {
  key: 'status' | 'date' | 'keyword'
  label: string
  clear: () => void
}

const filterChips = computed<FilterChip[]>(() => {
  const chips: FilterChip[] = []
  if (statusFilter.value) {
    const hit = TAB_DEFS.find((t) => t.value === statusFilter.value)
    chips.push({
      key: 'status',
      label: `状态：${hit?.label ?? statusFilter.value}`,
      clear: () => (statusFilter.value = ''),
    })
  }
  const range = dateRange.value
  if (range && range.length === 2) {
    chips.push({
      key: 'date',
      label: `完成时间：${range[0]} ~ ${range[1]}`,
      clear: () => (dateRange.value = null),
    })
  }
  const q = searchText.value.trim()
  if (q) {
    chips.push({ key: 'keyword', label: `关键词：${q}`, clear: () => (searchText.value = '') })
  }
  return chips
})

/** 空态文案：区分「加载失败 / 搜索无结果 / 筛选无结果 / 什么都没有」，避免误导 */
const emptyText = computed(() => {
  if (loadFailed.value) return loadErrorMsg.value || '加载失败，请检查网络后重试'
  const q = searchText.value.trim()
  const hasCond = Boolean(statusFilter.value) || Boolean(dateRange.value?.length)
  if (q && hasCond) return `没有匹配「${q}」的任务，试试放宽筛选条件`
  if (q) return `没有找到包含「${q}」的任务`
  if (hasCond) return '当前筛选条件下没有任务'
  return '还没有任务，点击「新增任务」开始记录工作轨迹'
})

/** 首次加载（还没有任何数据）→ 用骨架屏占位，避免表格/统计从 0 跳到真值 */
const showSkeleton = computed(() => loading.value && tasks.value.length === 0)

/* ── 分页（纯展示层切片）：顶层任务分页，子任务随父行保留 ── */
const page = ref(1)
const pageSize = ref(10)
const pagedTasks = computed(() => {
  const start = (page.value - 1) * pageSize.value
  return visibleTasks.value.slice(start, start + pageSize.value)
})
// 筛选/搜索变化时回到第一页（避免停留在空页），并清掉批量选择（条件变了，选择无意义）
watch([statusFilter, dateRange, searchText], () => {
  page.value = 1
  if (selectedRows.value.length) clearSelection()
})

/** 父任务已完成子任务数（进度徽标用） */
function doneCount(t: Task): number {
  return t.children.filter((c) => c.status === 'done').length
}

/** 任务进度（递归）：叶子=用户手动维护的 progress；父任务=子任务进度均值 */
function progressOf(t: Task): number {
  if (t.children.length === 0) return t.progress
  return Math.round(t.children.reduce((s, c) => s + progressOf(c), 0) / t.children.length)
}

/** 进度条颜色：青绿（规范色），完成转成功绿 */
function progressColor(pct: number): string {
  return pct >= 100 ? '#22C55E' : '#13B8A6'
}

/* ── 叶子任务进度滑块：拖动中本地预览，松手一次性回写（含状态联动） ──
 * el-slider 的 change 换算的是父组件 prop，因此 update:model-value 必须
 * 把值落进 row.progress（否则 change 拿到旧值、且预览会被打回）。
 * 预览已改行值，故拖动前先记快照基线，change 时用基线算 diff 才能 PUT 出去。
 */
let progressBaseline: Map<number, SavedRow> | null = null

function clampProgress(v: unknown): number {
  return Math.max(0, Math.min(100, Math.round(Number(v ?? 0))))
}

function previewProgress(row: Task, v: unknown): void {
  if (!progressBaseline) progressBaseline = snapshot() // 首个 update：拖动前基线
  row.progress = clampProgress(v)
}

async function commitProgress(row: Task, v: unknown): Promise<void> {
  const p = clampProgress(v)
  if (batchDeleting.value || batchCompleting.value) {
    // 批量操作进行中：回滚拖动预览、不发送（防止与删除/完成交错）
    const old = progressBaseline?.get(row.id)?.progress
    progressBaseline = null
    if (old !== undefined) row.progress = old
    return
  }
  if (p === 100 && row.status !== 'done') {
    // B2：拖满 100 → 与勾选完成同一套服务端完成语义（级联 + 祖先派生）
    row.progress = progressBaseline?.get(row.id)?.progress ?? row.progress
    progressBaseline = null
    const attempt = await runCompletion(row, true)
    if (attempt.verdict === 'success') ElMessage.success('已标记为完成')
    else if (attempt.verdict === 'unknown') ElMessage.warning('任务完成结果暂时无法确认，请重新加载核实')
    return
  }
  const before = progressBaseline ?? snapshot()
  progressBaseline = null
  const wasDone = row.status === 'done'
  row.progress = p
  if (p < 100 && wasDone) row.status = 'doing' // 拖离 100 → 移出完成（服务端节点取消 + 祖先回退）
  await persistDiff(before)
  // B2：移出完成会让服务端回退祖先 → 本地镜像显示（服务端已持久化同规则，不再 PUT 父状态）
  if (p < 100 && wasDone) syncParents(tasks.value)
}

/* ── 跟进记录抽屉（工作留痕时间线） ──
 * 快速切换任务时旧请求回调会晚返回：读取/新增/删除的回调必须校验
 * 「发起时的抽屉版本 + 任务 ID + 抽屉仍打开」，否则旧响应会把 A 的记录
 * 写进 B 的列表、清掉 B 的草稿或加载状态（A2）。
 */
const logDrawer = ref(false)
const logTask = ref<Task | null>(null)
const logs = ref<TaskLog[]>([])
const logsLoading = ref(false)
const logsError = ref(false)
const logForm = ref<{ logType: TaskLogType; content: string }>({ logType: 'NOTE', content: '' })
const logSaving = ref(false)
/** 抽屉版本：每次打开递增——同任务关闭后重开（A→关→A）也换代，旧回调一律失效 */
let logEpoch = 0
/** 本次打开期间本地已确认的增删：用于把迟到的读取快照与本地事实对齐 */
let sessionAdded: TaskLog[] = []
let sessionRemoved = new Set<number>()

/** 回调发起时的抽屉上下文是否仍是当前抽屉（版本 + 任务 + 开启状态三重校验） */
function isLogCtxCurrent(epoch: number, taskId: number): boolean {
  return logDrawer.value && epoch === logEpoch && logTask.value?.id === taskId
}

/** 打开某任务的跟进记录抽屉并拉取历史 */
function openLogs(t: Task): void {
  logEpoch += 1 // 使全部在途回调失效（覆盖 A→B→A 与关闭后重开）
  logTask.value = t
  logs.value = [] // 立即清除上一任务记录，不给旧列表留展示窗口
  logsError.value = false
  logForm.value = { logType: 'NOTE', content: '' } // 输入状态一并重置
  logSaving.value = false // 上一任务在途提交不再持有本抽屉的提交状态
  sessionAdded = []
  sessionRemoved = new Set()
  logDrawer.value = true
  void loadLogs(t)
}

async function loadLogs(t: Task): Promise<void> {
  const epoch = logEpoch
  const taskId = t.id
  logsLoading.value = true
  logsError.value = false
  try {
    const rows = (await httpGet<TaskLog[]>('/tasks/logs', { taskId })) ?? []
    if (!isLogCtxCurrent(epoch, taskId)) return // 迟到的旧读取：丢弃
    // 本地已确认的增删对齐：读取请求先于新增/删除发出时，服务端快照
    // 可能缺新记录或仍含已删记录——按本地事实修正，防止回退。
    // 删除优先于新增缓存：sessionRemoved 里的 id 即使还在 sessionAdded
    // （先增后删）也绝不再补回；补回时按 id 去重，保持服务端时间线顺序。
    let merged = rows.filter((l) => !sessionRemoved.has(l.id))
    for (const rec of sessionAdded) {
      if (sessionRemoved.has(rec.id)) continue // 已确认删除 → 不补回
      if (!merged.some((l) => l.id === rec.id)) merged.push(rec) // 按 id 唯一
    }
    logs.value = merged
  } catch {
    if (!isLogCtxCurrent(epoch, taskId)) return // 旧请求失败不得标脏当前抽屉
    logsError.value = true
    // 错误提示已由 request.ts 统一弹
  } finally {
    if (isLogCtxCurrent(epoch, taskId)) logsLoading.value = false
  }
}

/** 读取失败后的重试（仅当前抽屉） */
function retryLogs(): void {
  if (logTask.value) void loadLogs(logTask.value)
}

async function addLog(): Promise<void> {
  const t = logTask.value
  if (!t) return
  if (logSaving.value) return // 提交期间防重复点击
  const content = logForm.value.content.trim()
  if (!content) {
    ElMessage.warning('请填写跟进内容')
    return
  }
  const epoch = logEpoch
  const taskId = t.id
  const logType = logForm.value.logType // 冻结任务 ID、类型与内容
  logSaving.value = true
  try {
    const created = await httpPost<TaskLog>('/tasks/logs', { taskId, logType, content })
    if (!isLogCtxCurrent(epoch, taskId)) return // 已切换/关闭/重开：不插入、不清草稿、不动加载与提交状态
    // 按 id 唯一：POST 在途期间 GET 可能已先返回包含该记录的服务端快照，
    // 迟到的 POST 成功回调不得对同一 id 再追加一条
    if (!sessionRemoved.has(created.id) && !logs.value.some((l) => l.id === created.id)) {
      logs.value.push(created)
    }
    if (!sessionAdded.some((r) => r.id === created.id)) sessionAdded.push(created)
    // 类型与内容都仍是提交时的值才清空——请求期间只改类型、只改内容或
    // 两者都改，草稿一律保留（提交体始终用发起时冻结的值）
    if (logForm.value.logType === logType && logForm.value.content.trim() === content) {
      logForm.value.content = ''
    }
    ElMessage.success('已记录')
  } catch {
    if (!isLogCtxCurrent(epoch, taskId)) return
    ElMessage.error('跟进保存失败，草稿已保留') // 草稿原样保留，可直接重试
  } finally {
    if (isLogCtxCurrent(epoch, taskId)) logSaving.value = false
  }
}

async function removeLog(log: TaskLog): Promise<void> {
  const t = logTask.value
  if (!t) return
  const epoch = logEpoch
  const taskId = t.id
  try {
    await httpDelete(`/tasks/logs/${log.id}`)
  } catch {
    return // 失败已由 request.ts 弹错，草稿与列表不动
  }
  sessionRemoved.add(log.id) // 供迟到读取对齐（id 全局唯一，跨任务过滤是无害空操作）
  // 列表只在「抽屉仍打开且是同一任务」时动——跨任务的新抽屉不受旧删除回调影响；
  // 同任务重开（版本已换）仍过滤，防止服务端已删的记录因迟到读取重新出现
  if (logDrawer.value && logTask.value?.id === taskId) {
    logs.value = logs.value.filter((l) => l.id !== log.id)
    if (epoch === logEpoch) ElMessage.success('已删除') // 提示只给当前这次操作
  }
}

/* ── 层级派生（B2：本地镜像）——服务端在完成/新增/删除事务内按同一规则持久化父状态，
 * 本地只做显示镜像（绝不 PUT 父状态）：完成方向的新 finishTime 以服务端确认结果
 * （完成接口 VO / 删除接口 VO）为准，镜像不伪造时间；回退方向清空时间与进度修正
 * 与服务端规则一致（回退只会清时间、不会新造时间，镜像安全）。
 * 父任务手动设置的状态（待办/进行中）在子任务未全完成时不被覆盖。 ── */
function syncParents(list: Task[], affected?: Set<number>): void {
  for (const t of list) {
    if (t.children.length === 0) continue
    syncParents(t.children, affected)
    if (affected) {
      if (!affected.has(t.id)) continue
      if (t.parentId != null) affected.add(t.parentId)
    }
    const done = t.children.filter((c) => c.status === 'done').length
    if (done === t.children.length) {
      t.status = 'done' // 子任务全完成 → 父自动完成
      t.progress = 100 // 完成态进度 100（finishTime 由服务端确认结果负责）
    } else if (t.status === 'done') {
      t.status = 'doing' // 原已完成但子任务又有未完成的 → 回落进行中
      t.finishTime = '' // 与服务端同规则：回退清空完成时间
      if (t.progress === 100) {
        // 与服务端同规则：进度改子任务均值且未完成态封顶 99（消除 100%×未完成矛盾）
        const avg = Math.round(t.children.reduce((s, c) => s + c.progress, 0) / t.children.length)
        t.progress = Math.min(avg, 99)
      }
    }
  }
}
function setLeaf(t: Task, done: boolean): void {
  if (t.children.length === 0) {
    t.status = done ? 'done' : 'todo'
    if (done) t.progress = 100 // 勾完成 → 进度拉满
    else if (t.progress === 100) t.progress = 0 // 取消完成 → 回到未开始（与待办一致）
    return
  }
  for (const c of t.children) setLeaf(c, done)
}

/* ── B2 统一完成：首页 / 勾选 / 批量 / 状态下拉 / 进度拖满 共用服务端完成接口 ── */

type CompletionVerdict = 'success' | 'failed' | 'unknown' | 'inflight'
interface CompletionAttempt {
  verdict: CompletionVerdict
  code: number // 服务端/网络状态码（-1=无响应，-2=同任务在途）
  appliedIds: number[] // 本次确认结果应用到本地的任务 id（批量按其取消勾选）
}

/** API 状态码 → 本地状态字符串（与 fromApi 同一映射口径） */
function fromApiStatus(s: number): TaskStatus {
  return s === 1 ? 'doing' : s === 2 ? 'done' : s === 3 ? 'delayed' : 'todo'
}

/** 应用服务端确认的受影响任务（状态/进度/完成时间以服务端为准；清同字段待保存补丁防旧值回刷） */
function applyAffectedTasks(list?: AffectedTask[] | null): void {
  if (!list?.length) return
  const local = new Map<number, Task>()
  const stack = [...tasks.value]
  while (stack.length) {
    const row = stack.pop()!
    if (local.has(row.id)) continue
    local.set(row.id, row)
    for (const child of row.children) stack.push(child)
  }
  for (const a of list) {
    const t = local.get(a.id)
    if (!t) continue
    t.status = fromApiStatus(a.status)
    t.progress = a.progress
    t.finishTime = a.finishTime ?? ''
    const pending = pendingSaves.get(a.id)
    if (pending) {
      delete pending.status
      delete pending.progress
      if (Object.keys(pending).length === 0) {
        pendingSaves.delete(a.id)
        failedSaves.value.delete(a.id)
      }
    }
  }
}

/** 只同步目标子树及祖先的完成字段，保留兄弟节点和其它字段的草稿。 */
function applyChainFromRows(rows: TaskRow[], startId: number, expected: boolean) {
  const byId = new Map<number, TaskRow>()
  const children = new Map<number, number[]>()
  for (const row of rows) {
    if (row.taskScope !== taskScope.value) continue
    byId.set(row.id, row)
    if (row.parentId == null) continue
    const group = children.get(row.parentId) ?? []
    group.push(row.id)
    children.set(row.parentId, group)
  }
  const target = byId.get(startId)
  if (!target) return undefined
  const related = new Map<number, TaskRow>()
  const stack = [startId]
  let matches = true
  while (stack.length) {
    const id = stack.pop()!
    if (related.has(id)) continue
    const row = byId.get(id)!
    related.set(id, row)
    if ((row.status === 2) !== expected) matches = false
    for (const child of children.get(id) ?? []) stack.push(child)
  }
  const appliedIds = [...related.keys()]
  let parent = target.parentId
  while (parent != null && !related.has(parent)) {
    const row = byId.get(parent)
    if (!row) break
    related.set(parent, row)
    parent = row.parentId
  }
  applyAffectedTasks([...related.values()])
  confirmedSaveVersion++
  return { matches, appliedIds }
}

/** 超时或幂等零变更时核实当前状态，绝不自动重发写请求。 */
async function verifyCompletionOutcome(
  expected: boolean, targetId: number, epoch: number,
): Promise<CompletionAttempt> {
  const unknown: CompletionAttempt = { verdict: 'unknown', code: -1, appliedIds: [] }
  try {
    const rows = await fetchAllTaskRows(taskScope.value)
    if (epoch !== scopeVersion || disposed) return unknown
    const result = applyChainFromRows(rows, targetId, expected)
    if (!result || !result.matches) return unknown
    return { verdict: 'success', code: 200, appliedIds: result.appliedIds }
  } catch {
    return unknown
  }
}

/** 同树操作按点击顺序执行到回读结束，独立任务树可并行。 */
async function runCompletion(task: Task, done: boolean): Promise<CompletionAttempt> {
  if (completingIds.has(task.id)) return { verdict: 'inflight', code: -2, appliedIds: [] }
  let root = task
  const seen = new Set<number>()
  while (root.parentId != null && !seen.has(root.id)) {
    seen.add(root.id)
    const parent = findTask(root.parentId)
    if (!parent) break
    root = parent
  }
  const key = root.id
  const previous = completionQueues.get(key)
  let release!: () => void
  const tail = new Promise<void>((resolve) => { release = resolve })
  completionQueues.set(key, tail)
  completingIds.add(task.id)
  const epoch = scopeVersion
  const stale: CompletionAttempt = { verdict: 'unknown', code: -1, appliedIds: [] }
  try {
    if (previous) await previous
    if (epoch !== scopeVersion || disposed || !findTask(task.id)) return stale
    const res = await setCompletion(task.id, done)
    if (epoch !== scopeVersion || disposed) return stale
    if (!res?.affectedTasks?.some((a) => a.id === task.id)) {
      return await verifyCompletionOutcome(done, task.id, epoch)
    }
    applyAffectedTasks(res.affectedTasks)
    confirmedSaveVersion++
    return { verdict: 'success', code: 200, appliedIds: res.affectedTasks.map((a) => a.id) }
  } catch (e) {
    const code = apiErrorCode(e)
    if (code === -1) {
      if (epoch !== scopeVersion || disposed) return stale
      return await verifyCompletionOutcome(done, task.id, epoch)
    }
    return { verdict: 'failed', code, appliedIds: [] }
  } finally {
    completingIds.delete(task.id)
    if (completionQueues.get(key) === tail) completionQueues.delete(key)
    release()
  }
}

/** 勾选完成/取消完成（行内复选框）：统一服务端完成语义，确认结果同步本地 */
async function toggleDone(task: Task, done: boolean): Promise<void> {
  if (batchDeleting.value || batchCompleting.value) return // 与批量操作互斥（防冲突）
  const attempt = await runCompletion(task, done)
  if (attempt.verdict === 'inflight') return // 快速连点：在途请求负责结果
  if (attempt.verdict === 'success') ElMessage.success(done ? '已标记为完成' : '已标记为未完成')
  else if (attempt.verdict === 'unknown') ElMessage.warning('任务完成结果暂时无法确认，请重新加载核实')
  // failed：request.ts 已提示具体原因
}

/** 重点标记切换：首页「重点任务」卡的数据源（走快照 diff 持久化） */
async function toggleKey(row: Task): Promise<void> {
  const before = snapshot()
  row.isKey = row.isKey === 1 ? 0 : 1
  const saved = await persistDiff(before)
  // 星标轻微弹跳反馈（响应式类名，随行样式一起下发）
  starPopId.value = row.id
  window.setTimeout(() => {
    if (starPopId.value === row.id) starPopId.value = null
  }, 320)
  if (saved.ok) ElMessage.success(row.isKey === 1 ? '已设为重点，首页可见' : '已取消重点')
}
function findTask(id: number): Task | undefined {
  const walk = (list: Task[]): Task | undefined => {
    for (const t of list) {
      if (t.id === id) return t
      const hit = walk(t.children)
      if (hit) return hit
    }
    return undefined
  }
  return walk(tasks.value)
}

/** 行级样式：父 / 子级 / 子孙级（深度≥2）三层分层 + 已完成行整行淡出
 *  row-id-*：供动画/星标定位；is-collapsing：收起动画；row-star-pop：星标弹跳 */
function rowClassName({ row }: { row: Task }): string {
  const level =
    row.parentId == null
      ? 'row-parent'
      : `row-child${(rowDepth.get(row.id) ?? 1) >= 2 ? ' row-grand' : ''}`
  const classes = [level, `row-id-${row.id}`]
  if (row.status === 'done') classes.push('row-done')
  if (collapsingIds.value.has(row.id)) classes.push('is-collapsing')
  if (enteringIds.value.has(row.id)) classes.push('is-entering')
  if (starPopId.value === row.id) classes.push('row-star-pop')
  return classes.join(' ')
}

/* ── 树展开：EP 原生缩进/箭头渲染在首列（复选框列）且按深度溢出到标题列，
 * 深层箭头会被标题文字盖住（点击误触行内编辑）——隐藏之，
 * 由标题列自制的 tree-indent（深度×64px 缩进）+ tree-toggle 箭头接管 ── */
const expandedIds = ref(new Set<number>())
/** 正在播收起动画的行（父行 + 全部子孙）：rowClassName 读它 → 触发表体重渲染打类 */
const collapsingIds = ref(new Set<number>())
/** 展开时播入场动画的行（父行 + 全部子孙），动画结束即清空 */
const enteringIds = ref(new Set<number>())
/** 重点星标点击后的短暂弹跳标记（同一套「响应式类名」机制，避免 DOM 类被重渲染冲掉） */
const starPopId = ref<number | null>(null)

/** 收集某行的全部子孙 id（含多层） */
function descendantIds(row: Task): number[] {
  const out: number[] = []
  const walk = (list: Task[]) =>
    list.forEach((t) => {
      out.push(t.id)
      walk(t.children)
    })
  walk(row.children)
  return out
}

const COLLAPSE_MS = 170 // 收起动画时长（150~250ms 规范内）
const ENTER_MS = 200 // 入场动画时长（略长于动画本身，避免中途摘类闪回）

function toggleExpand(row: Task): void {
  const next = !expandedIds.value.has(row.id)
  if (next) {
    expandedIds.value.add(row.id)
    collapsingIds.value.delete(row.id)
    tableRef.value?.toggleRowExpansion(row, true) // 显式传目标态，避免父子组件状态漂移
    // EP 用 display 切换显示（行元素常驻 DOM），因此入场动画必须靠「加类」触发；
    // 只给子孙行打类，父行本身不能动（否则展开时父行会闪一下）
    if (!prefersReduced()) {
      enteringIds.value = new Set(descendantIds(row))
      window.setTimeout(() => {
        enteringIds.value = new Set()
      }, ENTER_MS)
    }
    return
  }
  // 收起：先让子树行播完收起动画（行高/透明度过渡），结束再真正收起
  if (collapsingIds.value.has(row.id)) return // 动画进行中不重复触发
  expandedIds.value.delete(row.id) // 目标态立即生效（箭头转回）；也用于动画期间再次展开的守卫
  if (prefersReduced()) {
    tableRef.value?.toggleRowExpansion(row, false)
    return
  }
  collapsingIds.value = new Set(descendantIds(row)) // 同样只动子孙行，父行保持稳定
  window.setTimeout(() => {
    // 动画期间若用户又点了展开（expandedIds 被加回），跳过移除，交还给展开态
    if (!expandedIds.value.has(row.id)) tableRef.value?.toggleRowExpansion(row, false)
    collapsingIds.value = new Set()
  }, COLLAPSE_MS)
}

/* ── 行选中（判断"选中大任务 → 加子任务"） ── */
const tableRef = ref<TableInstance>()
const selectedId = ref<number | null>(null)
function onCurrentChange(row: Task | null): void {
  selectedId.value = row?.id ?? null
}

/* ── 内联编辑：点击单元格直接修改 ── */
const editing = ref<{ id: number; field: TaskField } | null>(null)
const titleDraft = ref('')
/** 类型编辑子态：false=下拉选已知类型；true=自定义输入框（选“其他”进入） */
const categoryInputMode = ref(false)
const categoryDraft = ref('')

function isEditing(row: Task, field: TaskField): boolean {
  return editing.value?.id === row.id && editing.value.field === field
}
function startEdit(row: Task, field: TaskField): void {
  if (editing.value?.id === row.id && editing.value.field === field) return
  editing.value = { id: row.id, field }
  if (field === 'title') titleDraft.value = String(row.title ?? '')
  if (field === 'category') {
    // 已知类型 → 下拉；纯“其他”或自定义文本 → 直接进输入框（自定义可就地改）
    categoryInputMode.value = !(isKnownCategory(row.category) && row.category !== 'OTHER')
    categoryDraft.value = categoryInputMode.value ? row.category : ''
  }
}

/** 下拉选类型：选“其他”转入自定义输入（预填原自定义文本便于修改），其余直接提交 */
function onCategoryPick(row: Task, v: unknown): void {
  const value = String(v ?? '')
  if (value === 'OTHER') {
    categoryInputMode.value = true
    categoryDraft.value = isKnownCategory(row.category) ? '' : row.category
    return
  }
  if (value) void commitField(row, 'category', value)
}
/** 输入框提交：空值回落为“其他”；enter 与 blur 连发靠 mode 守卫防重 */
async function commitCategoryCustom(row: Task): Promise<void> {
  if (!categoryInputMode.value) return
  const value = categoryDraft.value.trim() || 'OTHER'
  categoryInputMode.value = false
  await commitField(row, 'category', value)
}
/** 输入框 → 返回下拉（mousedown.prevent 挡掉 blur 提交，取消修改） */
function backToCategorySelect(): void {
  categoryDraft.value = ''
  categoryInputMode.value = false
}

/** 把编辑值写回任务字段并回写服务端（value 来自组件事件，在此按字段收窄类型） */
async function commitField(row: Task, field: TaskField, value: unknown): Promise<void> {
  // B2：下拉/勾选选择「已完成」→ 统一走服务端完成接口（级联 + 祖先派生），
  // 不再由前端逐条 PUT 父子状态；其余状态（待办/进行中）仍是普通字段补丁。
  if (field === 'status' && (value as TaskStatus) === 'done' && row.status !== 'done') {
    editing.value = null
    const attempt = await runCompletion(row, true)
    if (attempt.verdict === 'inflight') return
    if (attempt.verdict === 'success') ElMessage.success('已标记为完成')
    else if (attempt.verdict === 'unknown') ElMessage.warning('任务完成结果暂时无法确认，请重新加载核实')
    return
  }
  const before = snapshot()
  switch (field) {
    case 'title': {
      const s = String(value ?? '').trim()
      if (s) row.title = s
      break
    }
    case 'category':
      // 自由字符串：已知枚举或自定义文本；空值兜底为 OTHER（显示“其他”）
      row.category = String(value ?? '').trim() || 'OTHER'
      break
    case 'status':
      row.status = value as TaskStatus
      if (row.status === 'done') row.progress = 100 // 无变化的重复设置（已有 done）保持进度 100
      else if (row.progress === 100) row.progress = 0 // 移出完成 → 避免待办/进行中却显示 100%
      break
    case 'priority':
      row.priority = value as TaskPriority
      break
  }
  editing.value = null
  await persistDiff(before) // 只回写本行补丁（服务端对状态迁移自行派生祖先，见 update）
  // B2：状态迁移可能让服务端回退祖先（如手动移出完成）——本地镜像显示，绝不 PUT 父状态
  if (field === 'status') syncParents(tasks.value)
}

/* 子任务输入行独立于任务树，保存前不创建占位记录。 */
const composer = ref<{ parentId: number; parent: string; text: string; busy: boolean; warning: string; uncertain: boolean } | null>(null)

// 父行移出筛选、分页或收起后，保留输入框及尚未提交的内容。
const composerInline = computed(() => {
  const state = composer.value
  if (!state) return false
  let row = findTask(state.parentId)
  while (row && !byFinishTime.value && row.parentId != null) {
    if (!expandedIds.value.has(row.parentId)) return false
    row = findTask(row.parentId)
  }
  return !!row && pagedTasks.value.some(t => t.id === row!.id)
})

async function openComposer(id: number | null) {
  if (id == null || composer.value?.busy) return
  const previous = composer.value
  if (previous && previous.parentId !== id && previous.text.trim()) {
    ElMessage.warning('请先保存或取消正在输入的子任务')
    return
  }
  const parent = findTask(id)
  if (!parent) return
  await flushPendingEdit()
  if (disposed || composer.value !== previous || !findTask(id)) return
  if (previous?.parentId !== id) {
    composer.value = { parentId: id, parent: parent.title, text: '', busy: false, warning: '', uncertain: false }
  }
  if (!byFinishTime.value && parent.children.length && !expandedIds.value.has(id)) toggleExpand(parent)
  await nextTick()
  document.querySelector<HTMLTextAreaElement>('.child-editor textarea')?.focus()
}

async function saveChildren(keepOpen: boolean) {
  const state = composer.value
  if (!state || state.busy) return
  const titles = state.text.split(/\r?\n/).map(line => line.trim()).filter(Boolean)
  if (!titles.length) return
  const invalid = titles.findIndex(title => title.length > 100)
  if (invalid >= 0) {
    state.warning = '第 ' + (invalid + 1) + ' 项标题超过 100 字，请缩短后保存'
    return
  }
  const version = scopeVersion
  state.busy = true
  try {
    if (state.uncertain) {
      const retry = await ElMessageBox.confirm('上次请求的结果未知。请先核对任务列表，确认没有重复后再提交。', '确认重新提交',
        { confirmButtonText: '已核对，继续', cancelButtonText: '返回' }).then(() => true, () => false)
      if (!retry) return
      state.uncertain = false
    }
    state.warning = ''
    for (const [i, title] of titles.entries()) {
      if (disposed || version !== scopeVersion || composer.value !== state) return
      if (!findTask(state.parentId)) {
        state.warning = '父任务已不在当前列表，已停止添加，请复制保留未保存的标题。'
        return
      }
      try {
        if (!await addTask(state.parentId, title)) return
      } catch (error) {
        const code = apiErrorCode(error)
        state.uncertain = code <= 0 || code >= 500 || code === 408
        state.warning = '已保存 ' + i + ' 项。' + (state.uncertain ? '本次请求结果未知，请核对后再试。' : '剩余标题已保留，请检查后重试。')
        if (state.uncertain && !disposed && version === scopeVersion) await loadTasks()
        return
      }
      state.text = titles.slice(i + 1).join('\n')
    }
    if (disposed || version !== scopeVersion || composer.value !== state) return
    if (!keepOpen) composer.value = null
    if (titles.length > 1 || !composerInline.value && keepOpen || byFinishTime.value) {
      ElMessage.success('已添加 ' + titles.length + ' 条子任务')
    }
  } finally {
    state.busy = false
  }
}

async function addTask(parentId: number | null, title = ''): Promise<boolean> {
  const requestScope = taskScope.value
  const requestVersion = scopeVersion
  if (parentId != null && (!title.trim() || !findTask(parentId))) return false
  if (parentId == null) editing.value = null
  const created = await httpPost<ApiTask>('/tasks', {
    title: title.trim() || '新任务',
    category: 'FEATURE', status: 0, priority: 1, progress: 0, actualHours: 0,
    parentId, isKey: 0,
    ...(parentId == null ? { taskScope: requestScope } : {}),
  }).catch(error => {
    if (parentId != null) throw error
    return null // 顶层任务沿用请求拦截器的错误提示
  })
  if (!created || disposed) return false
  confirmedSaveVersion++
  if (requestVersion !== scopeVersion || created.taskScope !== requestScope) {
    if (requestScope === taskScope.value) await loadTasks()
    if (created.taskScope !== requestScope) ElMessage.warning('父任务范围已变更，请在对应范围核对新增结果')
    return false
  }
  const draft = fromApi(created)
  if (parentId != null) {
    const parent = findTask(parentId)
    if (!parent || draft.parentId !== parentId) {
      await loadTasks()
      return true
    }
    if (!parent.children.some(child => child.id === draft.id)) parent.children.unshift(draft)
    rowDepth.set(draft.id, (rowDepth.get(parent.id) ?? 0) + 1)
    syncParents(tasks.value, new Set([parent.id]))
    expandedIds.value.add(parent.id)
    collapsingIds.value.delete(parent.id)
    // 第一条子任务插入后，等待表格创建树节点再展开。
    await nextTick()
    if (!disposed && requestVersion === scopeVersion && !byFinishTime.value) {
      tableRef.value?.toggleRowExpansion(parent, true)
    }
  } else {
    tasks.value.unshift(draft)
    rowDepth.set(draft.id, 0)
    selectedId.value = draft.id
    tableRef.value?.setCurrentRow(draft)
    if (!title.trim()) {
      editing.value = { id: draft.id, field: 'title' }
      titleDraft.value = ''
    }
  }
  return true
}

/* ── 删除结果处理（B1）：逐目标任务记录明确结果——只有【确认成功】的任务才会从本地树移除。
 * 明确失败：原任务（含子树/草稿/选中/跟进关联）原位保留，可重试；
 * 结果未知（超时/断网/404 等）：先经受保护的服务端重读核实，绝不假定成功或失败；
 * 尚未执行（会话失效中断）：保留任务并停止后续无效请求。 ── */

/** 删除结果：原范围缺失并不等于已删除，可能已迁移 */
type DeleteOutcome = 'success' | 'failed' | 'unknown' | 'skipped' | 'moved'

/** 从错误对象取业务/HTTP 状态码；无数字 code（纯网络错误等）→ -1 */
function apiErrorCode(e: unknown): number {
  const c = (e as { code?: unknown } | null | undefined)?.code
  return typeof c === 'number' ? c : -1
}

/**
 * 删除请求错误分类（结合后端语义，绝不统一视为成功）：
 * - 无响应（超时/断网/中断，code=-1）→ 结果未知，必须核实；
 * - 404（任务不存在/他端已删/权限不足）→ 结果未知，交服务端重读核实，不直接当成功；
 * - 401 会话失效 → 明确失败（请求未被执行，任务保留），调用方停止后续请求；
 * - 其余业务/HTTP 错误（400/403/500…）→ 明确失败，任务保留。
 */
function classifyDeleteError(e: unknown): DeleteOutcome {
  const code = apiErrorCode(e)
  if (code === -1 || code === 404) return 'unknown'
  return 'failed'
}

/** 父子同时选中 → 只保留最外层目标（后端级联删除/完成整棵子树；避免对同一子树重复请求） */
function dedupeTopTargets(rows: Task[]): Task[] {
  const picked = new Set(rows.map((r) => r.id))
  const hasSelectedAncestor = (r: Task): boolean => {
    let pid = r.parentId
    while (pid != null) {
      if (picked.has(pid)) return true
      pid = findTask(pid)?.parentId ?? null
    }
    return false
  }
  return rows.filter((r) => !hasSelectedAncestor(r))
}

/** 收集任务及其全部后代 id（与后端级联删除范围一致：本地清理与墓碑同口径） */
function collectSubtreeIds(root: Task): number[] {
  const ids = [root.id]
  const walk = (list: Task[]): void => {
    for (const t of list) {
      ids.push(t.id)
      walk(t.children)
    }
  }
  walk(root.children)
  return ids
}

/** 按 id 从树中移除节点（连同其子树）；找到返回 true */
function removeById(list: Task[], id: number): boolean {
  const i = list.findIndex((t) => t.id === id)
  if (i !== -1) {
    list.splice(i, 1)
    return true
  }
  return list.some((t) => removeById(t.children, id))
}

/** 只核实结果未知的目标，不重发 DELETE。任一必要读取失败时保留 unknown。 */
async function resolveUnknownOutcomes(
  outcomes: Map<number, DeleteOutcome>,
  scope: TaskScope,
): Promise<void> {
  const missing = new Set<number>()
  for (const [id, result] of outcomes) if (result === 'unknown') missing.add(id)
  if (!missing.size) return
  try {
    for (const row of await fetchAllTaskRows(scope)) {
      if (missing.delete(row.id)) outcomes.set(row.id, 'failed')
    }
    if (!missing.size) return
    const other = scope === 'COMPANY' ? 'PERSONAL' : 'COMPANY'
    for (const row of await fetchAllTaskRows(other)) {
      if (missing.delete(row.id)) outcomes.set(row.id, 'moved')
    }
    for (const id of missing) outcomes.set(id, 'success')
  } catch {
    // 未核实的目标保持 unknown，由调用方提示刷新。
  }
}

/**
 * 删除结果落地（B2）：墓碑 + 未知核实 + 移除确认成功任务 + <b>应用服务端返回的父状态确认结果</b>。
 * 父任务状态由后端删除事务同派生并随 VO 返回——前端只应用确认值，不再本地 PUT 父状态
 * （后端原子派生后，「已删子任务但父状态保存失败」的半截状态不复存在）。
 */
async function applyDeleteResults(
  targets: Task[], outcomes: Map<number, DeleteOutcome>, scope: TaskScope,
  affectedFromServer: AffectedTask[],
): Promise<void> {
  const confirmed = targets.filter(r => outcomes.get(r.id) === 'success')
  for (const root of confirmed) {
    for (const id of collectSubtreeIds(root)) sessionDeletedIds.add(id)
  }
  await resolveUnknownOutcomes(outcomes, scope)
  if (disposed || taskScope.value !== scope) return

  // 切走又切回时以当前树为准，不能操作旧对象，也不能因版本变化漏掉已完成的删除。
  const roots = targets.filter(r => outcomes.get(r.id) === 'success')
  if (roots.length) {
    confirmedSaveVersion++
    const current = roots.map(r => findTask(r.id) ?? r)
    removeDeletedTasks(current)
    // B2：服务端同事务派生的父状态（含完成打戳）随 DELETE 响应返回 → 只应用确认结果
    applyAffectedTasks(affectedFromServer)
  }
  if (!disposed && taskScope.value === scope && targets.some(r => outcomes.get(r.id) === 'moved')) {
    await loadTasks() // 整树迁移后重读原范围，不把迁移当作删除，不清除草稿
  }
}

/**
 * 把【确认删除成功】的任务（含其全部后代）从本地移除，并同步选中/编辑/展开/
 * 保存缓存/跟进抽屉/分页——失败与未知任务的 id 不在返回集合中，一律原位保留
 * （含未保存草稿、失败徽标与勾选状态）。
 * @returns 被移除的全部任务 id（含后代）
 */
function removeDeletedTasks(roots: Task[]): Set<number> {
  const removedIds = new Set<number>()
  for (const r of roots) for (const id of collectSubtreeIds(r)) removedIds.add(id)

  // 先记下「仍应保持选中」的行（失败/未执行任务）——el-table 在 data 换新数组实例时会
  // 整体清空内部勾选（reserveSelection=false 的 setData 行为），必须在渲染落定后重新勾回
  const selectionEpoch = scopeVersion
  const keepSelected = selectedRows.value.filter((r) => !removedIds.has(r.id))
  // el-table 内部勾选先显式取消将移除的行（同步层；后续 EP 清理为兜底）
  for (const r of [...selectedRows.value]) {
    if (removedIds.has(r.id)) tableRef.value?.toggleRowSelection(r, false)
  }
  selectedRows.value = keepSelected

  for (const r of roots) removeById(tasks.value, r.id)

  if (selectedId.value != null && removedIds.has(selectedId.value)) selectedId.value = null
  // 正在编辑的任务被删 → 退出编辑并清草稿（编辑态字段不残留）
  if (editing.value && removedIds.has(editing.value.id)) {
    editing.value = null
    titleDraft.value = ''
    categoryInputMode.value = false
    categoryDraft.value = ''
  }
  for (const id of removedIds) {
    expandedIds.value.delete(id)
    rowDepth.delete(id)
    pendingSaves.delete(id) // 已删任务的保存缓存清理（迟到保存链因无 pending 不再发 PUT）
    failedSaves.value.delete(id)
  }
  // 跟进抽屉属于被删任务 → 关闭并换代（迟到的读取/增删回调全部失效，不得重开/污染）
  if (logDrawer.value && logTask.value && removedIds.has(logTask.value.id)) {
    logEpoch += 1
    logDrawer.value = false
    logTask.value = null
    logs.value = []
    logsLoading.value = false
    logsError.value = false
    logForm.value = { logType: 'NOTE', content: '' }
    logSaving.value = false
    sessionAdded = []
    sessionRemoved = new Set()
  }
  // 删除当前页最后一条 → 回退到有效页码（纯展示切片；不动搜索与筛选条件）
  const maxPage = Math.max(1, Math.ceil(visibleTasks.value.length / pageSize.value))
  if (page.value > maxPage) page.value = maxPage
  // EP 在渲染微任务里对新 data 数组执行 clearSelection（整表勾选清空并回抛 []）——
  // 待其落定后把仍保留的选中行重新勾回：删除失败的任务保持选中，可直接再次批量删除
  void nextTick(() => {
    if (disposed || scopeVersion !== selectionEpoch) return
    for (const r of keepSelected) {
      if (findTask(r.id)) tableRef.value?.toggleRowSelection(r, true)
    }
    selectedRows.value = keepSelected.filter((r) => findTask(r.id) != null)
  })
  return removedIds
}

/** 批量删除结果提示：按真实结果分型；部分/全部失败绝不 success；统计口径=删除目标数（非级联子任务数） */
function announceDeleteOutcome(
  okCount: number,
  failCount: number,
  unknownCount: number,
  movedCount: number,
): void {
  if (movedCount > 0) {
    const unknown = unknownCount ? '另有' + unknownCount + '个结果尚未确认，请重新加载核实。' : ''
    ElMessage.warning('已删除' + okCount + '个任务，' + movedCount + '个任务已迁移到另一范围，'
      + failCount + '个删除失败或未执行。' + unknown)
    return
  }
  if (unknownCount > 0) {
    ElMessage.warning('部分任务删除结果暂时无法确认，请重新加载核实。')
    return
  }
  if (failCount > 0) {
    if (okCount === 0) {
      ElMessage.error(`删除失败，${failCount}个任务均已保留，请稍后重试。`)
      return
    }
    ElMessage.warning(`成功删除${okCount}个任务，${failCount}个删除失败，失败任务已保留，可重新尝试。`)
    return
  }
  ElMessage.success(`已成功删除${okCount}个任务。`)
}

async function handleDelete(row: Task): Promise<void> {
  if (batchDeleting.value || batchCompleting.value || deletingIds.has(row.id)) {
    return // 与批量删除/完成互斥 + 同任务防重复请求
  }
  const epoch = scopeVersion
  deletingIds.add(row.id) // 确认弹窗期间即锁定，防双击连开两个确认框
  try {
    try {
      await ElMessageBox.confirm(`确定删除「${row.title || '未命名任务'}」及其子任务吗？`, '删除任务', {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
      })
    } catch {
      return // 取消：不发送任何请求
    }
    if (disposed || scopeVersion !== epoch) return
    const scopeAtStart = taskScope.value
    const outcomes = new Map<number, DeleteOutcome>()
    const affected: AffectedTask[] = []
    try {
      const res = await httpDelete<{ affectedTasks?: AffectedTask[] }>(`/tasks/${row.id}`) // 后端级联删除全部后代 + 父状态确认结果
      outcomes.set(row.id, 'success')
      if (res?.affectedTasks?.length) affected.push(...res.affectedTasks)
    } catch (e) {
      outcomes.set(row.id, classifyDeleteError(e))
    }
    await applyDeleteResults([row], outcomes, scopeAtStart, affected)
    if (disposed) return
    const outcome = outcomes.get(row.id)
    if (outcome === 'moved') ElMessage.warning('任务已迁移到另一范围，未删除。')
    else if (outcome === 'unknown') ElMessage.warning('任务删除结果暂时无法确认，请重新加载核实。')
    else if (outcome !== 'success') return
    else ElMessage.success('已删除')
  } finally {
    deletingIds.delete(row.id)
  }
}

/* ── 调整任务范围：定位所在顶层任务 → 确认（提示影响数量）→ 整棵树迁移 → 本地移除。
   前端定位顶层任务后提交；后端拒绝直接传子任务 id，整棵任务树一起迁移 ── */

/** 向上找所在顶层任务（seen 防脏数据成环） */
function findRoot(row: Task): Task {
  let cur = row
  const seen = new Set<number>([cur.id])
  for (;;) {
    const p = cur.parentId != null ? findTask(cur.parentId) : undefined
    if (!p || seen.has(p.id)) return cur
    seen.add(p.id)
    cur = p
  }
}

/** 子树任务数（含自身）——迁移前提示影响数量用 */
function countSubtree(row: Task): number {
  let n = 1
  const walk = (list: Task[]): void => {
    for (const t of list) {
      n++
      walk(t.children)
    }
  }
  walk(row.children)
  return n
}

async function handleMigrateScope(row: Task): Promise<void> {
  if (batchDeleting.value || batchCompleting.value) return // 删除/完成进行中：避免与同批任务的范围迁移冲突
  const root = findRoot(row)
  const target: TaskScope = taskScope.value === 'COMPANY' ? 'PERSONAL' : 'COMPANY'
  const count = countSubtree(root)
  try {
    await ElMessageBox.confirm(
      `将把「${root.title || '未命名'}」及其全部子任务（共 ${count} 个任务）整体迁移到${scopeLabel(target)}。子任务不会单独移动。`,
      '调整任务范围',
      { type: 'warning', confirmButtonText: '迁移', cancelButtonText: '取消' },
    )
  } catch {
    return // 取消
  }
  try {
    const res = await httpPut<{ migrated: number }>(`/tasks/${root.id}/scope`, { scope: target })
    ElMessage.success(`已迁移 ${res.migrated} 个任务到${scopeLabel(target)}`)
  } catch {
    return // 失败已由 request.ts 弹错，本地视图不动
  }
  // 当前范围视图移除整棵树（服务端已迁走，服务端为准）
  const walk = (list: Task[]): boolean => {
    const i = list.findIndex((t) => t.id === root.id)
    if (i !== -1) {
      list.splice(i, 1)
      return true
    }
    return list.some((t) => walk(t.children))
  }
  if (walk(tasks.value)) {
    if (selectedId.value === root.id) selectedId.value = null
    if (selectedRows.value.some((r) => r.id === root.id || findRoot(r).id === root.id)) clearSelection()
    syncParents(tasks.value)
  }
}

/* ── 批量操作（el-table 原生 selection 列）：
 * 全部复用现有单行能力 —— setLeaf/syncParents/persistDiff（同一套快照 diff 回写）、
 * DELETE /tasks/{id}（后端级联），不新增任何接口与数据结构 ── */
const selectedRows = ref<Task[]>([])

function onSelectChange(rows: Task[]): void {
  selectedRows.value = rows
}

function clearSelection(): void {
  tableRef.value?.clearSelection()
  selectedRows.value = []
}

/** B1 批量删除进行中：从点击起锁定（含确认弹窗期间），finally 必然释放——防重复点击/重复确认 */
const batchDeleting = ref(false)
/** B2 批量完成/取消完成进行中：与删除、迁移、单条完成互斥，finally 必然释放 */
const batchCompleting = ref(false)
/** B1 在途删除任务 id（单条与批量共用）：防同一任务重复 DELETE；批量中途的单条删除互斥 */
const deletingIds = new Set<number>()
/** B2 在途完成任务 id（单条与批量共用）：防同一任务重复完成请求（快速连点） */
const completingIds = new Set<number>()
const completionQueues = new Map<number, Promise<void>>()

/** 批量完成 / 取消完成（B2）：父子同选去重 → 串行调用统一完成接口 → 逐目标结果集
 * （成功/失败/未知/尚未执行）→ 未知经一次受保护回读核实 → 只按确认结果同步本地与提示。 */
async function batchSetDone(done: boolean): Promise<void> {
  if (batchDeleting.value || batchCompleting.value) return // 与删除/重复完成互斥
  const rows = [...selectedRows.value]
  if (!rows.length) return
  const targets = dedupeTopTargets(rows) // 父子同选只处理最外层目标（不重复更新同一子树）
  batchCompleting.value = true
  try {
    const epoch = scopeVersion
    const outcomes = new Map<number, 'success' | 'failed' | 'unknown' | 'skipped'>()
    const appliedIds = new Set<number>() // 成功确认应用到本地的行（目标 + VO 受影响祖先/后代）
    let authExpired = false
    for (const r of targets) { // 串行执行：不引入无界并发 Promise.all
      if (authExpired || disposed || epoch !== scopeVersion) {
        outcomes.set(r.id, 'skipped') // 会话失效：停止后续无效请求（尚未执行 ≠ 已完成）
        continue
      }
      const attempt = await runCompletion(r, done)
      if (attempt.verdict === 'inflight') {
        outcomes.set(r.id, 'unknown') // 同任务另有在途完成 → 结果交核实
        continue
      }
      outcomes.set(r.id, attempt.verdict)
      if (attempt.verdict === 'success') for (const id of attempt.appliedIds) appliedIds.add(id)
      if (attempt.code === 401) authExpired = true
    }

    if (disposed || epoch !== scopeVersion) return
    // 结果未知时按目标子树和祖先核实，不重发写请求。
    const unknownIds: number[] = []
    for (const [id, v] of outcomes) if (v === 'unknown') unknownIds.push(id)
    if (unknownIds.length) {
      try {
        const rowsNow = await fetchAllTaskRows(taskScope.value)
        if (epoch === scopeVersion) {
          for (const id of unknownIds) {
            const result = applyChainFromRows(rowsNow, id, done)
            if (!result?.matches) continue
            outcomes.set(id, 'success')
            for (const applied of result.appliedIds) appliedIds.add(applied)
          }
        }
      } catch {
        // 核实失败 → 保持 unknown，由提示引导刷新
      }
    }

    if (disposed || epoch !== scopeVersion) return
    let ok = 0
    let fail = 0
    let unknown = 0
    let skipped = 0
    for (const [id, v] of outcomes) {
      if (v === 'success') ok++
      else if (v === 'unknown') unknown++
      else if (v === 'skipped') skipped++
      else fail++
    }

    // 成功确认涉及的行（目标 + VO 受影响祖先/后代）取消勾选；
    // 失败/未知/未执行保留选中，便于直接重试（十三.7）
    for (const r of [...selectedRows.value]) {
      if (appliedIds.has(r.id)) tableRef.value?.toggleRowSelection(r, false)
    }
    selectedRows.value = selectedRows.value.filter((r) => !appliedIds.has(r.id))

    // 分型提示（十三.6-8）：统计口径 = 去重后的删除/完成目标数，未执行绝不计为成功
    const failTotal = fail + skipped
    if (unknown > 0) {
      ElMessage.warning(
        `部分任务完成结果暂时无法确认（已确认成功${ok}个），请重新加载核实。`,
      )
    } else if (failTotal > 0 && ok > 0) {
      ElMessage.warning(
        `成功${done ? '标记完成' : '取消完成'}${ok}个任务，${failTotal}个失败或未执行，失败任务已保留，可重试。`,
      )
    } else if (failTotal > 0) {
      ElMessage.error(`操作失败，${failTotal}个任务均已保留，请稍后重试。`)
    } else if (ok > 0) {
      ElMessage.success(`已将${ok}个任务标记为${done ? '完成' : '未完成'}`)
    }
  } finally {
    batchCompleting.value = false // 无论成功/失败/异常都释放（按钮不永久 loading）
  }
}

/** 批量设 / 取消重点（首页「重点任务」卡同源数据） */
async function batchSetKey(key: 0 | 1): Promise<void> {
  if (batchDeleting.value || batchCompleting.value) return // 删除/完成进行中：避免并发冲突
  const rows = [...selectedRows.value]
  if (!rows.length) return
  const before = snapshot()
  rows.forEach((r) => (r.isKey = key))
  const saved = await persistDiff(before)
  if (saved.ok) {
    ElMessage.success(key === 1 ? `已将 ${rows.length} 个任务设为重点` : `已取消 ${rows.length} 个重点`)
  }
  clearSelection()
}

/**
 * 批量删除（B1）：必须二次确认；父子同时选中只删最外层；【逐目标记录结果】——
 * 只移除确认成功的任务及其实际后代，明确失败整棵保留，结果未知先服务端核实；
 * 只有存在成功目标时才 syncParents + persistDiff（全部失败绝不回写父状态）。
 */
async function batchDelete(): Promise<void> {
  if (batchDeleting.value || batchCompleting.value) return // 防重复点击/重复确认弹窗；与批量完成互斥
  batchDeleting.value = true // 从点击起锁定（含确认弹窗期间），取消也经 finally 释放
  try {
    const epoch = scopeVersion
    const rows = [...selectedRows.value] // 冻结本次删除目标（执行期间选择变化不影响）
    const n = rows.length
    if (!n) return
    try {
      await ElMessageBox.confirm(
        `确定删除选中的 ${n} 个任务吗？各自的子任务将一并删除，且不可恢复。`,
        '批量删除任务',
        { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
      )
    } catch {
      return // 取消：不发送任何请求
    }

    if (disposed || scopeVersion !== epoch) return
    const scopeAtStart = taskScope.value
    const targets = dedupeTopTargets(rows) // 父子去重：只保留最外层目标
    const outcomes = new Map<number, DeleteOutcome>()
    const affected: AffectedTask[] = []
    let authExpired = false
    for (const r of targets) {
      if (authExpired) {
        outcomes.set(r.id, 'skipped') // 会话失效：停止后续无效请求（尚未执行 ≠ 已删除）
        continue
      }
      if (deletingIds.has(r.id)) {
        outcomes.set(r.id, 'unknown') // 同任务另有在途删除（单条）→ 结果交核实
        continue
      }
      deletingIds.add(r.id)
      try {
        const res = await httpDelete<{ affectedTasks?: AffectedTask[] }>(`/tasks/${r.id}`) // 与单行删除同一接口（后端级联全部后代 + 父状态确认结果）
        outcomes.set(r.id, 'success')
        if (res?.affectedTasks?.length) affected.push(...res.affectedTasks)
      } catch (e) {
        outcomes.set(r.id, classifyDeleteError(e))
        if (apiErrorCode(e) === 401) authExpired = true
      } finally {
        deletingIds.delete(r.id)
      }
    }

    await applyDeleteResults(targets, outcomes, scopeAtStart, affected)
    if (disposed) return
    let okCount = 0
    let failCount = 0
    let unknownCount = 0
    let movedCount = 0
    for (const v of outcomes.values()) {
      if (v === 'success') okCount++
      else if (v === 'unknown') unknownCount++
      else if (v === 'moved') movedCount++
      else failCount++
    }
    announceDeleteOutcome(okCount, failCount, unknownCount, movedCount)
  } finally {
    batchDeleting.value = false // 无论成功/失败/异常/取消都释放按钮状态
  }
}
const splitParent=ref<{parent:number;scope:string;title:string}>()
watch(taskScope,()=>{splitParent.value=undefined})
function splitTask(row:Task){
  if(composer.value||pendingSaves.has(row.id)){
    ElMessage.warning('请先保存当前修改，再拆解任务')
    return
  }
  splitParent.value={parent:row.id,scope:taskScope.value,title:row.title}
}
async function refreshSplit(id:number){
  const epoch=scopeVersion
  await loadTasks()
  if(disposed||epoch!==scopeVersion||loadFailed.value||byFinishTime.value)return
  const parent=findTask(id)
  if(parent?.children.length&&!expandedIds.value.has(id))toggleExpand(parent)
}
</script>

<template>
  <SplitTask v-if="splitParent" v-bind="splitParent" @close="splitParent=undefined" @refresh="refreshSplit" />
  <div class="task-page">
    <div class="page-header">
      <div class="page-header__text">
        <h1>任务管理</h1>
        <p>
          点击标题旁的 ＋ 添加子任务 · 支持连续输入和多行粘贴
          <template v-if="selectedId != null">（当前选中：{{ findTask(selectedId)?.title || '未命名' }}）</template>
        </p>
        <!-- 范围切换：默认公司任务；切换后树/统计/筛选/分页/批量/空态全部只作用于当前范围 -->
        <div class="scope-switch" role="tablist" aria-label="任务范围切换">
          <el-segmented
            :model-value="taskScope"
            :options="SCOPE_OPTIONS"
            @update:model-value="onScopeChange"
          />
          <span class="scope-switch__hint">当前范围：{{ scopeLabel(taskScope) }}</span>
        </div>
      </div>
      <div class="page-header__actions">
        <el-button size="large" class="btn-ghost" @click="goReport">AI 生成报告</el-button>
        <el-button size="large" class="btn-accent" :icon="Plus" @click="addTask(null)">新增任务</el-button>
        <!-- 未选中任务时给出入口提示（复用现有「选中行 → 加子任务」能力，不新增功能） -->
        <el-tooltip
          content="请先在表格中选中一个任务，再为它添加子任务"
          placement="top"
          :disabled="selectedId != null"
        >
          <span class="header-btn-wrap">
            <el-button
              size="large"
              class="btn-ghost"
              :icon="Plus"
              :disabled="selectedId == null"
              @click="openComposer(selectedId)"
            >
              新增子任务
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </div>

    <el-card class="filter-card" shadow="never">
      <el-form inline @submit.prevent>
        <el-form-item label="任务状态">
          <el-select
            v-model="statusFilter"
            placeholder="全部状态"
            clearable
            style="width: 150px"
            popper-class="wt-select-glass"
            @change="(v) => (statusFilter = v ?? '')"
          >
            <el-option v-for="o in STATUS_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="完成时间">
          <el-date-picker
            v-model="dateRange"
            type="daterange"
            value-format="YYYY-MM-DD"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            range-separator="至"
            style="width: 270px"
            popper-class="wt-date-glass"
          />
        </el-form-item>
        <el-form-item>
          <el-button class="btn-ghost" :icon="Refresh" @click="resetFilter">重置</el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <!-- 任务统计卡片：口径与原统计条一致（基于当前筛选结果的真实数据）
         材质 / 图标底座 / 字号与首页 KPI 卡同源（tokens.css 规范），不加任何虚构数据 -->
    <section class="stat-row">
      <div v-for="s in statCards" :key="s.label" class="stat-card" :class="`is-${s.color}`">
        <span class="stat-card__icon" aria-hidden="true">
          <span class="stat-card__orb">
            <el-icon :size="22"><component :is="s.icon" /></el-icon>
          </span>
        </span>
        <div class="stat-card__body">
          <div class="stat-card__label">{{ s.label }}</div>
          <div class="stat-card__value">
            <!-- 首次加载用骨架数字占位，避免 0 → 真值的跳动 -->
            <el-skeleton-item v-if="showSkeleton" variant="text" class="stat-skel" />
            <template v-else>{{ s.value }}</template>
          </div>
          <div class="stat-card__hint">{{ s.hint }}</div>
        </div>
      </div>
    </section>

    <!-- 任务树：默认只显示大任务；点击单元格内联编辑 -->
    <el-card
      v-loading="loading && !showSkeleton"
      class="table-card"
      shadow="never"
      element-loading-text="加载任务中…"
      element-loading-background="rgba(255, 255, 255, 0.78)"
    >
      <div class="list-head">
        <div class="list-tabs" role="tablist">
          <button
            v-for="tab in TAB_DEFS"
            :key="tab.value"
            type="button"
            class="list-tab"
            :class="{ 'is-active': statusFilter === tab.value }"
            @click="statusFilter = tab.value"
          >
            {{ tab.label }}
            <span class="list-tab__count">{{ tabCounts[tab.key] }}</span>
          </button>
        </div>
        <div class="list-tools">
          <el-input
            v-model="searchText"
            class="list-search"
            placeholder="搜索任务标题"
            :prefix-icon="Search"
            clearable
          />
          <el-button class="btn-ghost" :icon="Filter" @click="jumpToFilter">筛选</el-button>
        </div>
      </div>
      <div class="table-meta">
        <span>
          共 <span class="table-meta__num">{{ statSummary.total }}</span> 个任务（含
          <span class="table-meta__num">{{ statSummary.sub }}</span> 个子任务）· 已完成
          <span class="table-meta__num table-meta__num--done">{{ statSummary.done }}</span>
        </span>
        <!-- 当前生效的筛选条件：可单独清除，纯展示层 -->
        <span v-if="filterChips.length" class="filter-chips">
          <span v-for="c in filterChips" :key="c.key" class="filter-chip">
            {{ c.label }}
            <button
              type="button"
              class="filter-chip__x"
              :aria-label="`清除筛选条件：${c.label}`"
              @click="c.clear()"
            >
              <el-icon :size="11"><Close /></el-icon>
            </button>
          </span>
        </span>
      </div>

      <div v-if="composer && !composerInline" class="detached-composer">
        添加到「{{ composer.parent }}」
        <SubtaskComposer v-model="composer.text" :busy="composer.busy" :parent="composer.parent"
                :warning="composer.warning" @cancel="composer = null" @save="saveChildren" />
      </div>
      <!-- 首次加载：骨架屏占位（与表头/行高接近，避免内容突然跳动） -->
      <el-skeleton v-if="showSkeleton" class="table-skeleton" animated :rows="8" />

      <el-table
        v-else
        ref="tableRef"
        :data="pagedTasks"
        row-key="id"
        :tree-props="{ children: byFinishTime ? 'noChildren' : 'displayChildren' }"
        :row-class-name="rowClassName"
        highlight-current-row
        style="width: 100%"
        @current-change="onCurrentChange"
        @selection-change="onSelectChange"
      >
        <!-- 批量选择：勾选后底部弹出悬浮批量操作栏（取消勾选即收起） -->
        <el-table-column type="selection" width="46" align="center" fixed />

        <el-table-column label="完成" width="64" align="center">
          <template #default="{ row }">
            <el-checkbox
              :model-value="row.status === 'done'"
              @change="(checked) => toggleDone(row as Task, !!checked)"
            />
          </template>
        </el-table-column>

        <!-- 标题：内联文本编辑（父任务：状态色条+加粗+进度徽标；子任务：肘线引导+降级字重） -->
        <el-table-column label="任务标题" min-width="300" show-overflow-tooltip>
          <template #default="{ row }">
            <el-input
              v-if="isEditing(row as Task, 'title')"
              v-model="titleDraft"
              size="small"
              placeholder="输入任务标题"
              :style="{ marginLeft: `${byFinishTime ? 0 : (rowDepth.get((row as Task).id) ?? 0) * 64}px` }"
              @update:model-value="(v) => (titleDraft = String(v))"
              @keyup.enter="commitField(row as Task, 'title', titleDraft)"
              @blur="commitField(row as Task, 'title', titleDraft)"
            />
            <div
              v-else
              class="cell-editable task-title-wrap"
              :class="{ 'is-done': row.status === 'done' }"
              @click="startEdit(row as Task, 'title')"
            >
              <div class="task-title">
                <!-- 层级缩进占位：深度 × 64px（EP 原生缩进渲染在首列、不位移标题，此处自制） -->
                <span class="tree-indent" :style="{ width: `${byFinishTime ? 0 : (rowDepth.get((row as Task).id) ?? 0) * 64}px` }" />
                <!-- 展开箭头：有子任务才显示（EP 原生箭头深层会被标题盖住，自制接管） -->
                <span
                  v-if="!byFinishTime && (row as Task).children.length > 0"
                  class="tree-toggle"
                  :class="{ 'is-expanded': expandedIds.has((row as Task).id) }"
                  @click.stop="toggleExpand(row as Task)"
                >
                  <el-icon :size="12"><ArrowRight /></el-icon>
                </span>
                <!-- 重点星标：「设重点」后显示（首页「重点任务」卡同源数据） -->
                <el-icon v-if="(row as Task).isKey === 1" class="task-title__star"><StarFilled /></el-icon>
                <!-- 子任务：层级引导肘线；父任务：状态色条 -->
                <span v-if="(row as Task).parentId != null" class="task-title__prefix" />
                <span v-else class="task-title__bar" :class="`is-${row.status}`" />
                <span class="task-title__text">{{ row.title || '点击输入标题' }}</span>
                <el-tag
                  v-if="(row as Task).children.length > 0"
                  class="task-title__count"
                  size="small"
                  :type="doneCount(row as Task) === (row as Task).children.length ? 'success' : 'info'"
                  effect="plain"
                  round
                >
                  {{ doneCount(row as Task) }}/{{ (row as Task).children.length }} 子任务
                </el-tag>
                <el-button link type="primary" size="small" :aria-label="'拆解任务 '+row.title" @click.stop="splitTask(row as Task)">AI 拆解</el-button>
                <button type="button" class="quick-add" title="添加子任务"
                  :aria-label="'为' + row.title + '添加子任务'" :disabled="composer?.busy"
                  @click.stop="openComposer(row.id)">
                  <el-icon :size="16"><Plus /></el-icon>
                </button>
                <!-- 保存失败待重试标记：点击立即重发该行仍未保存的字段（不吞失败、不丢草稿） -->
                <el-tag
                  v-if="failedSaves.has((row as Task).id)"
                  class="task-title__unsaved"
                  size="small"
                  type="warning"
                  effect="dark"
                  round
                  title="有修改尚未保存，点击重试"
                  @click.stop="retrySave((row as Task).id)"
                >
                  未保存
                </el-tag>
              </div>
            </div>
            <SubtaskComposer v-if="composer && composerInline && composer.parentId === row.id" v-model="composer.text" :busy="composer.busy" :parent="composer.parent"
                :warning="composer.warning" @cancel="composer = null" @save="saveChildren" />
          </template>
        </el-table-column>

        <!-- 类型：已知类型下拉；选“其他”→ 自定义输入框（可输自定义类型并显示） -->
        <el-table-column label="类型" width="104" align="center" class-name="col-category">
          <template #default="{ row }">
            <el-input
              v-if="isEditing(row as Task, 'category') && categoryInputMode"
              v-model="categoryDraft"
              size="small"
              maxlength="32"
              placeholder="输入类型名称"
              @keyup.enter="commitCategoryCustom(row as Task)"
              @blur="commitCategoryCustom(row as Task)"
              @click.stop
            >
              <template #append>
                <el-button @mousedown.prevent @click="backToCategorySelect">选类型</el-button>
              </template>
            </el-input>
            <el-select
              v-else-if="isEditing(row as Task, 'category')"
              :model-value="row.category"
              size="small"
              @update:model-value="(v) => onCategoryPick(row as Task, v)"
              @click.stop
            >
              <el-option v-for="o in TASK_CATEGORY_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
              <!-- 当前是自定义文本：合成一项让它可被选中显示（借此可切回已知类型） -->
              <el-option
                v-if="row.category && !isKnownCategory(row.category)"
                :value="row.category"
                :label="row.category"
              />
            </el-select>
            <el-tag
              v-else
              class="cell-editable"
              :type="categoryType(row.category)"
              @click="startEdit(row as Task, 'category')"
            >
              {{ categoryLabel(row.category) }}
            </el-tag>
          </template>
        </el-table-column>

        <!-- 状态 -->
        <el-table-column label="状态" width="96" align="center">
          <template #default="{ row }">
            <el-select
              v-if="isEditing(row as Task, 'status')"
              :model-value="row.status"
              size="small"
              @update:model-value="(v) => commitField(row as Task, 'status', v)"
              @click.stop
            >
              <el-option v-for="o in STATUS_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
              <!-- 当前值不在下拉集中（如已延期）：合成一项保证能显示、可原样提交 -->
              <el-option
                v-if="row.status && !STATUS_OPTIONS.some((o) => o.value === row.status)"
                :value="row.status"
                :label="STATUS_LABEL[row.status as TaskStatus]"
              />
            </el-select>
            <el-tag v-else class="cell-editable" :type="STATUS_TYPE[row.status as TaskStatus]" @click="startEdit(row as Task, 'status')">
              {{ STATUS_LABEL[row.status as TaskStatus] }}
            </el-tag>
          </template>
        </el-table-column>

        <!-- 优先级 -->
        <el-table-column label="优先级" width="88" align="center">
          <template #default="{ row }">
            <el-select
              v-if="isEditing(row as Task, 'priority')"
              :model-value="row.priority"
              size="small"
              @update:model-value="(v) => commitField(row as Task, 'priority', v)"
              @click.stop
            >
              <el-option v-for="o in PRIORITY_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
            </el-select>
            <el-tag v-else class="cell-editable" :type="PRIORITY_TYPE[row.priority as TaskPriority]" @click="startEdit(row as Task, 'priority')">
              {{ PRIORITY_LABEL[row.priority as TaskPriority] }}
            </el-tag>
          </template>
        </el-table-column>

        <!-- 进度：叶子=手动滑块（用户直接拖），父任务=子任务进度均值派生 -->
        <el-table-column label="进度" width="132" align="center">
          <template #default="{ row }">
            <el-slider
              v-if="(row as Task).children.length === 0"
              class="progress-slider"
              :model-value="row.progress"
              :min="0"
              :max="100"
              :step="5"
              size="small"
              @update:model-value="(v) => previewProgress(row as Task, v)"
              @change="(v) => commitProgress(row as Task, v)"
            />
            <div v-else class="progress-derived">
              <el-progress
                :percentage="progressOf(row as Task)"
                :stroke-width="6"
                :color="progressColor"
              />
            </div>
          </template>
        </el-table-column>

        <!-- 完成时间：后端派生（状态→已完成时打戳，移出清空），只读展示 -->
        <el-table-column label="完成时间" width="140" align="center">
          <template #default="{ row }">
            <span :class="{ 'finish-time': (row as Task).finishTime }">
              {{ fmtTime((row as Task).finishTime) || '—' }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="272" align="center" fixed="right">
          <template #default="{ row }">
            <el-button
              link
              class="btn-key"
              :class="{ 'is-key': (row as Task).isKey === 1 }"
              :icon="(row as Task).isKey === 1 ? StarFilled : Star"
              @click="toggleKey(row as Task)"
            >
              {{ (row as Task).isKey === 1 ? '取消重点' : '设重点' }}
            </el-button>
            <el-button link type="primary" :icon="Memo" @click="openLogs(row as Task)">记录</el-button>
            <el-button link type="primary" :icon="Switch" @click="handleMigrateScope(row as Task)">
              调范围
            </el-button>
            <el-button link class="btn-delete" :icon="Delete" @click="handleDelete(row as Task)">删除</el-button>
          </template>
        </el-table-column>

        <template #empty>
          <!-- 空状态：轻拟物 3D 插画 + 场景化文案 + 现有功能入口（不新增业务） -->
          <div class="empty-state">
            <div class="empty-art" aria-hidden="true">
              <span class="empty-art__ring" />
              <span class="empty-art__card">
                <span class="empty-art__badge">
                  <el-icon :size="14"><CircleCheck /></el-icon>
                </span>
                <span class="empty-art__line empty-art__line--1" />
                <span class="empty-art__line empty-art__line--2" />
                <span class="empty-art__line empty-art__line--3" />
              </span>
              <span class="empty-art__orb empty-art__orb--1" />
              <span class="empty-art__orb empty-art__orb--2" />
            </div>
            <p class="empty-state__text">{{ emptyText }}</p>
            <div class="empty-state__actions">
              <el-button
                v-if="loadFailed"
                class="btn-accent"
                :icon="Refresh"
                @click="loadTasks"
              >
                重新加载
              </el-button>
              <el-button
                v-else-if="hasActiveFilter"
                class="btn-ghost"
                :icon="Refresh"
                @click="resetFilter"
              >
                清除筛选条件
              </el-button>
              <el-button v-else class="btn-accent" :icon="Plus" @click="addTask(null)">
                新增任务
              </el-button>
            </div>
          </div>
        </template>
      </el-table>

      <!-- 分页：顶层任务分页，子任务随父行展开；纯展示切片，不改任何业务数据 -->
      <div class="pagination">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          :total="visibleTasks.length"
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next, jumper"
          background
          size="small"
        />
      </div>
    </el-card>

    <!-- 批量操作悬浮栏：有勾选才出现，取消选择自动收起（动画 200ms） -->
    <transition name="batch-bar">
      <div v-if="selectedRows.length" class="batch-bar" role="region" aria-label="批量操作">
        <span class="batch-bar__count">已选 <b>{{ selectedRows.length }}</b> 项</span>
        <span class="batch-bar__sep" aria-hidden="true" />
        <button
          type="button"
          class="batch-btn batch-btn--done"
          :disabled="batchDeleting || batchCompleting"
          @click="batchSetDone(true)"
        >
          <el-icon :size="14"><CircleCheck /></el-icon>
          {{ batchCompleting ? '处理中…' : '批量完成' }}
        </button>
        <button
          type="button"
          class="batch-btn"
          :disabled="batchDeleting || batchCompleting"
          @click="batchSetDone(false)"
        >
          <el-icon :size="14"><RefreshLeft /></el-icon>
          {{ batchCompleting ? '处理中…' : '取消完成' }}
        </button>
        <button
          type="button"
          class="batch-btn"
          :disabled="batchDeleting || batchCompleting"
          @click="batchSetKey(1)"
        >
          <el-icon :size="14"><Star /></el-icon>
          设为重点
        </button>
        <button
          type="button"
          class="batch-btn batch-btn--danger"
          :class="{ 'is-busy': batchDeleting }"
          :disabled="batchDeleting || batchCompleting"
          :aria-busy="batchDeleting"
          @click="batchDelete"
        >
          <el-icon :size="14"><Delete /></el-icon>
          {{ batchDeleting ? '删除中…' : '删除' }}
        </button>
        <span class="batch-bar__sep" aria-hidden="true" />
        <button
          type="button"
          class="batch-btn batch-btn--ghost"
          :disabled="batchDeleting || batchCompleting"
          @click="clearSelection"
        >
          取消选择
        </button>
      </div>
    </transition>

    <!-- 跟进记录抽屉：工作留痕时间线（项目现有的唯一“详情”入口，沿用不替换） -->
    <el-drawer v-model="logDrawer" size="440px" :title="`跟进记录 · ${logTask?.title || '未命名任务'}`">
      <div class="log-form">
        <el-select v-model="logForm.logType" style="width: 150px">
          <el-option v-for="o in LOG_TYPE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
        </el-select>
        <el-input
          v-model="logForm.content"
          type="textarea"
          :rows="2"
          maxlength="500"
          show-word-limit
          resize="none"
          placeholder="记录跟进内容…"
        />
        <el-button type="primary" :loading="logSaving" @click="addLog">保存记录</el-button>
      </div>

      <el-divider />

      <div
        v-loading="logsLoading && logs.length > 0"
        element-loading-text="加载记录中…"
        element-loading-background="rgba(255, 255, 255, 0.75)"
      >
        <!-- 读取失败：明确报错 + 重试，不把失败伪装成「暂无记录」空态 -->
        <el-alert
          v-if="logsError"
          type="error"
          :closable="false"
          show-icon
          title="跟进记录加载失败"
        >
          <template #default>
            <el-button link type="primary" @click="retryLogs">重试</el-button>
          </template>
        </el-alert>
        <!-- 详情（跟进记录）首次加载：骨架屏占位 -->
        <el-skeleton v-else-if="logsLoading && !logs.length" class="log-skeleton" animated :rows="4" />
        <el-timeline v-else-if="logs.length > 0" class="log-timeline">
          <el-timeline-item
            v-for="l in logs"
            :key="l.id"
            :timestamp="fmtTime(l.createTime)"
            :color="LOG_TYPE_COLOR[l.logType]"
            placement="top"
          >
            <div class="log-item">
              <el-tag size="small" effect="plain" :color="LOG_TYPE_COLOR[l.logType]" class="log-item__type">
                {{ LOG_TYPE_LABEL[l.logType] }}
              </el-tag>
              <span class="log-item__content">{{ l.content }}</span>
              <el-button link class="btn-delete" :icon="Delete" size="small" @click="removeLog(l)" />
            </div>
          </el-timeline-item>
        </el-timeline>
        <el-empty v-else description="暂无跟进记录，上方写下第一条" :image-size="60" />
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.task-page {
  /* 页面私有调色板：EP 组件与表格/标签沿用；文字色、背景、圆角、阴影
     统一走 src/styles/tokens.css（:root），与首页同源 */
  --wt-blue: #3988e8;
  --wt-teal: #13b8a6;
  --wt-green: #22c55e;
  --wt-orange: #d99543;
  --wt-border: #e5eaf0;

  --el-color-primary: #3988e8;
  --el-color-primary-light-3: color-mix(in srgb, #3988e8 70%, #fff);
  --el-color-primary-light-5: color-mix(in srgb, #3988e8 50%, #fff);
  --el-color-primary-light-7: color-mix(in srgb, #3988e8 30%, #fff);
  --el-color-primary-light-8: color-mix(in srgb, #3988e8 20%, #fff);
  --el-color-primary-light-9: color-mix(in srgb, #3988e8 10%, #fff);
  --el-color-primary-dark-2: color-mix(in srgb, #3988e8 80%, #000);
  /* 表格悬停极浅蓝、行分隔线弱化 */
  --el-table-row-hover-bg-color: #f2f7ff;
  --el-table-border-color: #eef1f6;

  position: relative;
  display: flex;
  flex: 1 0 auto; /* 与首页一致：填满导航以下的剩余视口，避免 100vh 造成多余滚动 */
  flex-direction: column;
  gap: var(--wt-gap);
  padding: 20px 24px 28px;
  box-sizing: border-box;
  /* 浅蓝灰底 + 极轻的蓝/青环境光（静态渐变，不加粒子与复杂装饰） */
  background:
    radial-gradient(1000px 560px at 6% -10%, rgba(120, 168, 255, 0.2), transparent 62%),
    radial-gradient(860px 520px at 98% 4%, rgba(32, 197, 193, 0.13), transparent 62%),
    radial-gradient(760px 460px at 50% 104%, rgba(124, 108, 240, 0.05), transparent 64%),
    var(--wt-bg);
}

.page-header {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.page-header__text h1 {
  margin: 0;
  color: var(--wt-text);
  font-size: 26px;
  font-weight: 800;
  line-height: 1.25;
  letter-spacing: -0.02em;
}

.page-header__text p {
  margin: 8px 0 0;
  color: var(--wt-muted);
  font-size: 14px;
  line-height: 1.6;
}

/* 范围切换：公司 / 个人（默认公司任务） */
.scope-switch {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 10px;
}

.scope-switch :deep(.el-segmented) {
  --el-segmented-bg-color: rgba(255, 255, 255, 0.72);
}

.scope-switch__hint {
  color: var(--wt-muted);
  font-size: 12px;
  white-space: nowrap;
}

.page-header__actions {
  display: flex;
  gap: 12px;
}

/* flex + gap 下抵消 EP 相邻按钮的默认 margin，避免间距叠加
   （新增子任务外包了一层 tooltip span，故直接归零所有按钮的左 margin） */
.page-header__actions :deep(.el-button) {
  margin-left: 0;
}

/* tooltip 包裹层：只负责占位，不引入额外间距 */
.header-btn-wrap {
  display: inline-flex;
}

/* 主操作：蓝青渐变 3D 立体按钮（与首页「新增任务」同款）；次要操作：轻玻璃质感
   —— 统一高度 var(--wt-btn-h)，hover 上浮 + 阴影变化，active 按压反馈 */
.btn-accent.el-button {
  height: var(--wt-btn-h);
  padding: 0 20px;
  border: 1px solid rgba(255, 255, 255, 0.22);
  border-radius: 13px;
  background: linear-gradient(135deg, var(--wt-cyan) 0%, var(--wt-primary) 100%);
  color: #fff;
  font-weight: 650;
  letter-spacing: 0.01em;
  box-shadow:
    0 10px 22px -10px rgba(57, 120, 246, 0.5),
    0 4px 10px -6px rgba(32, 197, 193, 0.35),
    inset 0 1px 0 rgba(255, 255, 255, 0.35),
    inset 0 -2px 4px rgba(20, 60, 120, 0.15);
  transition:
    transform 0.18s ease,
    box-shadow 0.18s ease,
    background 0.18s ease;
}

.btn-accent.el-button:hover,
.btn-accent.el-button:focus {
  border-color: rgba(255, 255, 255, 0.4);
  background: linear-gradient(135deg, #2ad5d1 0%, #4a86fa 100%);
  color: #fff;
  transform: translateY(-1px);
  box-shadow:
    0 14px 28px -12px rgba(57, 120, 246, 0.6),
    0 6px 14px -6px rgba(32, 197, 193, 0.4),
    inset 0 1px 0 rgba(255, 255, 255, 0.4);
}

.btn-accent.el-button:active {
  transform: translateY(1px) scale(0.99);
  box-shadow:
    0 6px 14px -8px rgba(57, 120, 246, 0.45),
    inset 0 2px 5px rgba(20, 60, 120, 0.18);
}

.btn-ghost.el-button {
  height: var(--wt-btn-h);
  padding: 0 18px;
  border: 1px solid rgba(255, 255, 255, 0.9);
  border-radius: 13px;
  background: rgba(255, 255, 255, 0.72);
  color: var(--wt-text);
  font-weight: 600;
  box-shadow:
    inset 0 1px 0 #fff,
    0 8px 18px -14px rgba(36, 50, 74, 0.35);
  transition:
    transform 0.18s ease,
    box-shadow 0.18s ease,
    background 0.18s ease,
    color 0.18s ease,
    border-color 0.18s ease;
}

.btn-ghost.el-button:hover,
.btn-ghost.el-button:focus {
  border-color: rgba(57, 120, 246, 0.28);
  background: rgba(255, 255, 255, 0.95);
  color: var(--wt-primary);
  transform: translateY(-1px);
  box-shadow:
    inset 0 1px 0 #fff,
    0 12px 22px -14px rgba(57, 120, 246, 0.45);
}

.btn-ghost.el-button:active {
  transform: translateY(1px) scale(0.99);
}

/* 禁用态（如「新增子任务」未选中任务）：仍走玻璃底但明显降权 */
.btn-ghost.el-button:disabled {
  border-color: var(--wt-card-border);
  background: rgba(255, 255, 255, 0.5);
  color: #9aa8b8;
  box-shadow: none;
  transform: none;
}

/* ── 筛选区：玻璃拟态悬浮面板（白半透明 + 18px 圆角 + 细边框 + 柔和环境阴影）
      控件统一圆角、清晰的 hover/focus 状态，筛选逻辑与字段完全不变 ── */
.filter-card {
  border: 1px solid var(--wt-card-border);
  border-radius: 18px;
  background: rgba(255, 255, 255, 0.82);
  box-shadow: var(--wt-shadow-card);
  backdrop-filter: blur(18px) saturate(1.08);
  -webkit-backdrop-filter: blur(18px) saturate(1.08);
}

.filter-card :deep(.el-card__body) {
  padding: 18px 20px;
}

.filter-card :deep(.el-form-item) {
  margin: 0 24px 0 0;
}

.filter-card :deep(.el-form-item__label) {
  color: var(--wt-muted);
  font-size: 13px;
  font-weight: 600;
}

.filter-card :deep(.el-input__wrapper),
.filter-card :deep(.el-select__wrapper) {
  min-height: 38px;
  padding: 1px 12px;
  border: 1px solid var(--wt-border);
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.9);
  box-shadow: none;
  transition:
    border-color 0.18s ease,
    box-shadow 0.18s ease,
    background 0.18s ease;
}

.filter-card :deep(.el-input__wrapper:hover),
.filter-card :deep(.el-select__wrapper:hover) {
  border-color: rgba(57, 120, 246, 0.45);
  background: #fff;
}

/* 聚焦：品牌蓝描边 + 柔和光圈（EP 聚焦内阴影已被上方 box-shadow:none 收掉，由本层承担反馈） */
.filter-card :deep(.el-input__wrapper.is-focus),
.filter-card :deep(.el-select__wrapper.is-focused) {
  border-color: var(--wt-blue);
  background: #fff;
  box-shadow: 0 0 0 3px rgba(57, 120, 246, 0.14);
}

/* 统一筛选区控件高度：下拉框 / 日期选择器 / 重置按钮同 38px */
.filter-card :deep(.el-button) {
  height: 38px;
  border-radius: 10px;
}

/* 重置：图标 + 文字组合的轻玻璃小按钮 */
.filter-card :deep(.el-button.btn-ghost) {
  border-color: rgba(255, 255, 255, 0.9);
  background: rgba(255, 255, 255, 0.78);
  font-weight: 600;
  box-shadow: inset 0 1px 0 #fff;
}

/* ── 任务统计卡片：与首页 KPI 卡同源（材质 / 圆角 / 阴影 / 图标底座 / 字号）
      数据口径不变，仍来自筛选后的真实统计，不加任何虚构柱状图 ── */
.stat-row {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--wt-gap);
}

.stat-card {
  --accent: var(--wt-primary);
  --accent-soft: #78a8ff;
  --glow: rgba(57, 120, 246, 0.24);
  position: relative;
  display: flex;
  align-items: center;
  gap: 15px;
  min-height: 126px;
  padding: 18px 20px;
  overflow: hidden;
  border: 1px solid var(--wt-card-border);
  border-radius: var(--wt-radius);
  background:
    radial-gradient(190px 130px at 100% 0%, var(--glow), transparent 72%),
    linear-gradient(150deg, rgba(255, 255, 255, 0.92), rgba(255, 255, 255, 0.66));
  box-shadow: var(--wt-shadow-card);
  transition:
    transform 0.32s cubic-bezier(0.2, 0.8, 0.2, 1),
    box-shadow 0.32s ease,
    border-color 0.32s ease;
}

.stat-card:hover {
  transform: translateY(-5px);
  border-color: rgba(255, 255, 255, 0.95);
  box-shadow: var(--wt-shadow-hover);
  will-change: transform;
}

/* 四态主题色（与首页 KPI 一致：蓝 / 青 / 绿 / 橙） */
.stat-card.is-blue {
  --accent: var(--wt-primary);
  --accent-soft: #78a8ff;
  --glow: rgba(57, 120, 246, 0.24);
}

.stat-card.is-teal {
  --accent: var(--wt-cyan);
  --accent-soft: #8ff3ee;
  --glow: rgba(32, 197, 193, 0.22);
}

.stat-card.is-green {
  --accent: var(--wt-green);
  --accent-soft: #7be0b4;
  --glow: rgba(37, 185, 120, 0.2);
}

.stat-card.is-orange {
  --accent: var(--wt-orange);
  --accent-soft: #ffd39a;
  --glow: rgba(255, 166, 61, 0.22);
}

/* 立体圆形图标底座：58px 白底圆 + 44px 渐变球（与首页 KPI 同规格） */
.stat-card__icon {
  position: relative;
  flex: none;
  display: grid;
  place-items: center;
  width: 58px;
  height: 58px;
  border-radius: 50%;
  background: linear-gradient(145deg, rgba(255, 255, 255, 0.96), rgba(232, 240, 252, 0.62));
  box-shadow:
    inset 0 1px 0 #fff,
    inset 0 -1px 0 rgba(120, 168, 255, 0.12),
    0 8px 18px -14px rgba(36, 50, 74, 0.24);
}

.stat-card__icon::after {
  content: '';
  position: absolute;
  inset: 1px;
  border-radius: 50%;
  background: linear-gradient(145deg, rgba(255, 255, 255, 0.7), transparent 45%);
  pointer-events: none;
}

.stat-card__orb {
  display: grid;
  place-items: center;
  width: 44px;
  height: 44px;
  border-radius: 50%;
  color: #fff;
  background: linear-gradient(145deg, var(--accent-soft) 0%, var(--accent) 62%, var(--accent) 100%);
  box-shadow:
    inset 0 1px 1px rgba(255, 255, 255, 0.72),
    inset 0 -3px 6px rgba(20, 40, 80, 0.16),
    0 6px 14px -8px var(--glow);
}

.stat-card:hover .stat-card__orb {
  animation: statIconFloat 2.4s ease-in-out infinite;
}

@keyframes statIconFloat {
  0%,
  100% {
    transform: translateY(0);
  }
  50% {
    transform: translateY(-4px);
  }
}

.stat-card__body {
  flex: 1;
  min-width: 0;
}

.stat-card__label {
  color: #44546c;
  font-size: 13px;
  font-weight: 700;
  letter-spacing: 0.02em;
}

.stat-card__value {
  margin: 3px 0 4px;
  color: #1f2d43;
  font-size: 44px;
  font-weight: 800;
  line-height: 1;
  letter-spacing: -0.045em;
  font-variant-numeric: tabular-nums;
  text-shadow: 0 2px 10px rgba(36, 50, 74, 0.05);
}

.stat-card__hint {
  color: #74839a;
  font-size: 12px;
  font-weight: 500;
}

/* ── 任务表容器：与首页卡片同一套圆角 / 描边 / 阴影规范（表格内部不动）
      不加 backdrop-filter：整块大面积模糊收益极低、滚动时开销明显 ── */
.table-card {
  border: 1px solid var(--wt-card-border);
  border-radius: var(--wt-radius);
  background: rgba(255, 255, 255, 0.94);
  box-shadow: var(--wt-shadow-card);
}

/* ── 列表头：状态 Tab（品牌蓝文字 + 底部指示线）+ 右侧搜索/筛选 ── */
.list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  margin-bottom: 4px;
}

.list-tabs {
  display: flex;
  gap: 24px;
}

.list-tab {
  position: relative;
  padding: 8px 2px 10px;
  border: 0;
  border-bottom: 3px solid transparent;
  background: none;
  color: var(--wt-muted);
  font-size: 14px;
  cursor: pointer;
  transition: color 0.15s;
}

.list-tab:hover {
  color: var(--wt-blue);
}

.list-tab.is-active {
  border-bottom-color: var(--wt-blue);
  color: var(--wt-blue);
  font-weight: 600;
}

.list-tab__count {
  display: inline-block;
  min-width: 22px;
  margin-left: 6px;
  padding: 1px 7px;
  border-radius: 999px;
  background: #f2f4f7;
  color: var(--wt-muted);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.list-tab.is-active .list-tab__count {
  background: var(--el-color-primary-light-9);
  color: var(--wt-blue);
}

.list-tools {
  display: flex;
  align-items: center;
  gap: 10px;
}

.list-search {
  width: 240px;
}

.list-search :deep(.el-input__wrapper) {
  min-height: 38px;
  border: 1px solid var(--wt-border);
  border-radius: 8px;
  box-shadow: none;
}

.list-search :deep(.el-input__wrapper:hover),
.list-search :deep(.el-input__wrapper.is-focus) {
  border-color: var(--wt-blue);
}

.list-tools .btn-ghost {
  height: 38px;
  padding: 0 14px;
}

.table-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

.table-meta__num {
  color: var(--el-color-primary);
  font-weight: 600;
}

.table-meta__num--done {
  color: var(--el-color-success);
}

/* 完成时间：有值时用成功色，与状态徽标呼应 */
.finish-time {
  color: var(--el-color-success);
  font-variant-numeric: tabular-nums;
}

.cell-editable {
  display: inline-block;
  min-width: 40px;
  padding: 2px 6px;
  margin: -2px -6px;
  border-radius: 4px;
  cursor: text;
}

.cell-editable:hover {
  background: var(--el-fill-color);
}

.is-done {
  color: var(--el-text-color-placeholder);
  text-decoration: line-through;
}

/* ── 子任务层级感 ─────────────────────────────
 * 父行：浅底色 + 标题加粗 + 状态色条 + 进度徽标；
 * 子行：白底 + 降级字色字号 + CSS 肘线引导。
 * 树形缩进由 el-table 的 tree-props + :indent 提供。
 */

/* ── 分层：父行=浅蓝底 + 左缘品牌蓝条（视觉上的“分组条”）；子行=白底 + 更深缩进 ── */
:deep(.el-table .el-table__row.row-parent > td.el-table__cell) {
  background-color: #dfeaf8;
}

/* 左缘品牌蓝条打在首列上，随行纵向贯穿 */
:deep(.el-table .el-table__row.row-parent > td.el-table__cell:first-child) {
  box-shadow: inset 4px 0 0 var(--wt-blue);
}

/* 父行 hover 深一档（全局 hover #f2f7ff 比父行底色浅，需单独覆盖才可见） */
:deep(.el-table .el-table__row.row-parent:hover > td.el-table__cell) {
  background-color: #d3e4f6;
}

/* 当前选中高亮：比父行底色明显更深，置于 hover 之后（同特异性后者胜） */
:deep(.el-table .el-table__row.row-parent.current-row > td.el-table__cell) {
  background-color: #c8ddf3;
}

/* 父任务标题：加粗、字号略大（分组头质感） */
:deep(.el-table .row-parent .task-title__text) {
  font-weight: 700;
  font-size: 14px;
}

/* 子任务标题：降饱和、略小 */
:deep(.el-table .row-child .task-title__text) {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

/* ── 子孙级（深度≥2）：与直接子级拉开明显区隔 ──
 * 可见浅蓝底 + 左缘浅蓝条 + 标题降一档 + 引导线更淡——越深层越“退后” */
:deep(.el-table .el-table__row.row-grand > td.el-table__cell) {
  background-color: #eaf1f9;
}

/* 左缘浅蓝条：比父行的品牌蓝条浅一档，标记“深层区” */
:deep(.el-table .el-table__row.row-grand > td.el-table__cell:first-child) {
  box-shadow: inset 3px 0 0 #b5d0ec;
}

:deep(.el-table .el-table__row.row-grand:hover > td.el-table__cell) {
  background-color: #dfeaf6;
}

:deep(.el-table .row-grand .task-title__text) {
  color: #7e8ea0;
  font-weight: 400;
}

:deep(.el-table .row-grand .task-title__prefix) {
  border-color: #ccd9e6;
}

/* 已完成任务标题：删除线优先级最高 */
:deep(.el-table .task-title-wrap.is-done .task-title__text) {
  color: var(--el-text-color-placeholder);
  text-decoration: line-through;
}

/* 已完成行整行淡出（跳过勾选列，保持可点） */
:deep(.el-table .el-table__row.row-done > td.el-table__cell:not(:first-child) .cell) {
  opacity: 0.55;
}

/* 子任务：全高树形引导线——竖线顶满行高，同层兄弟 x 对齐连成“主干”，横臂指向标题（经典文件树视觉） */
.task-title__prefix {
  box-sizing: border-box;
  flex-shrink: 0;
  align-self: stretch;
  width: 12px;
  /* 上下顶满行高（抵消子行 9px 垂直 padding），竖线贯穿行间 */
  margin: -9px 8px -9px 0;
  border-left: 2px solid #b9c8d9;
  border-bottom: 2px solid #b9c8d9;
}

/* 父任务状态色条：颜色跟随任务状态 */
.task-title__bar {
  flex-shrink: 0;
  width: 4px;
  height: 14px;
  margin-right: 8px;
  border-radius: 2px;
}

.task-title__bar.is-todo {
  background: var(--el-color-info-light-3);
}

.task-title__bar.is-doing {
  background: var(--el-color-primary);
}

.task-title__bar.is-done {
  background: var(--el-color-success);
}

/* 进度徽标（完成数/总数）：不参与换行截断 */
.task-title__count {
  flex-shrink: 0;
  margin-left: 8px;
  font-weight: 400;
}

/* 「未保存」徽标：保存失败待重试，点击重发该行待保存字段 */
.task-title__unsaved {
  flex-shrink: 0;
  margin-left: 8px;
  font-weight: 400;
  cursor: pointer;
}

.task-title__unsaved:hover {
  filter: brightness(1.1);
}

/* ── 密度与交互细节 ──────────────────────── */

:deep(.el-table) {
  font-size: 13px;
}

/* 表头：浅灰底 + 弱化文字 */
:deep(.el-table th.el-table__cell) {
  background: #f7f9fc;
  color: var(--wt-muted);
  font-size: 12px;
  font-weight: 600;
}

:deep(.el-table .el-table__cell) {
  padding: 12px 0;
}

/* 分层行距：父行更舒展、子行更紧凑（强化“组与成员”的视觉差） */
:deep(.el-table .el-table__row.row-parent .el-table__cell) {
  padding: 14px 0;
}

:deep(.el-table .el-table__row.row-child .el-table__cell) {
  padding: 9px 0;
}

/* 行间浅灰细分隔线 */
:deep(.el-table td.el-table__cell) {
  border-bottom: 1px solid #eef1f6;
}

/* 标题外辅助信息弱化 */
:deep(.el-table .el-table__cell .cell) {
  color: var(--wt-text);
}

/* EP 的树缩进/箭头渲染在首列（复选框列）且按深度向右溢出到标题列，
   深层箭头会被标题文字盖住（真实点击落不到箭头上，反而误触行内编辑）。
   隐藏之，由标题列自制的 tree-indent（深度×64px）+ tree-toggle 接管缩进与展开 */
:deep(.el-table__expand-icon),
:deep(.el-table__indent) {
  display: none !important;
}

/* 自制展开箭头：紧跟缩进占位，展开时旋转 90° 朝下 */
.tree-toggle {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 20px;
  height: 20px;
  margin-right: 4px;
  border-radius: 4px;
  color: var(--wt-muted);
  cursor: pointer;
  transition: transform 0.15s, background-color 0.15s, color 0.15s;
}

.tree-toggle:hover {
  background-color: var(--el-fill-color);
  color: var(--wt-blue);
}

.tree-toggle.is-expanded {
  transform: rotate(90deg);
  color: var(--wt-blue);
}

/* 缩进占位：宽度由模板按行深度内联给定 */
.tree-indent {
  flex-shrink: 0;
}

/* 删除按钮降噪：默认灰，hover 才变红 */
:deep(.btn-delete) {
  color: var(--el-text-color-secondary);
}

:deep(.btn-delete:hover) {
  color: var(--el-color-danger);
}

/* 重点按钮：默认灰，已标记时橙色星+加粗（与删除的降噪风格一致） */
:deep(.btn-key) {
  color: var(--el-text-color-secondary);
}

:deep(.btn-key:hover) {
  color: var(--wt-orange);
}

:deep(.btn-key.is-key) {
  color: var(--wt-orange);
  font-weight: 600;
}

/* 标题前的重点星标 */
.task-title__star {
  flex-shrink: 0;
  margin-right: 4px;
  color: var(--wt-orange);
}

/* 操作列三个文字按钮间距收紧（列宽 212 内放下） */
:deep(.el-table .el-table__cell .el-button + .el-button) {
  margin-left: 6px;
}

/* 小屏：页边距收窄，给表格让出宽度 */
@media (max-width: 1280px) {
  .task-page {
    padding: 16px;
  }
}

/* 统计卡断点：与首页 KPI 一致（≤1180 两列、≤640 单列），
   否则四列在窄屏会把图标底座之外的文字挤成 0 宽而“消失” */
@media (max-width: 1180px) {
  .stat-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 640px) {
  .stat-row {
    grid-template-columns: 1fr;
    gap: 14px;
  }

  .stat-card {
    min-height: 112px;
    padding: 16px;
  }

  .stat-card__value {
    font-size: 36px;
  }

  .page-header__text h1 {
    font-size: 23px;
  }
}

/* 标题外层：点击编辑热区 + hover 底色 */
.task-title-wrap {
  padding: 2px 6px;
  margin: -2px -6px;
  border-radius: 4px;
  cursor: text;
  text-align: left;
}

/* 标题行：flex 对齐色条/肘线/文本/徽标，文本超长省略、徽标永不截断 */
.task-title {
  display: flex;
  align-items: center;
  width: 100%;
  min-width: 0;
}

.task-title__text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.quick-add {
  display: inline-flex; align-items: center; justify-content: center; flex: 0 0 28px;
  height: 28px; margin-left: 5px; padding: 0; color: #2169bd; background: #e6f1ff;
  border: 0; border-radius: 8px; cursor: pointer; transition: opacity .15s;
}
.quick-add:hover, .quick-add:focus-visible { background: #226ac2; color: white; }
@media (hover: hover) and (pointer: fine) {
  .quick-add { opacity: 0; }
  :deep(.el-table__row:hover) .quick-add, .quick-add:focus-visible { opacity: 1; }
}
@media (pointer: coarse) {
  .quick-add { flex-basis: 36px; height: 36px; }
}
.detached-composer { max-width: 480px; margin: 8px 0; font-size: 14px; overflow-wrap: anywhere; }
.tree-indent { max-width: 24%; }

/* 进度列：叶子手动滑块（青绿）/ 父任务派生进度条 */
.progress-slider {
  padding: 0 10px;
}

/* 进度条使用青绿色（规范色） */
.progress-slider :deep(.el-slider__bar) {
  background-color: var(--wt-teal);
}

.progress-slider :deep(.el-slider__button) {
  border-color: var(--wt-teal);
}

.progress-derived {
  padding: 0 4px;
}

:deep(.el-progress-bar__inner) {
  background-color: var(--wt-teal);
}

:deep(.el-progress.is-success .el-progress-bar__inner) {
  background-color: var(--wt-green);
}

/* ── 标签：现代轻量风 ──
 * 状态/优先级：药丸形 + 同色圆点；类型列：圆角芯片（分类不是状态，无点）。
 * 浅底精确色 + 同色加深文字 + 同色细描边——在父/孙行的浅底色上也读得清。
 * plain 徽标（子任务计数）与带内联 color 的跟进类型标签不受影响 */
/* cell-editable 的 inline-block 会覆写 EP 的 inline-flex，导致药丸内文字/圆点不居中——显式恢复 */
:deep(.el-tag) {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 22px;
  padding: 0 9px;
  border: 0;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 500;
}

:deep(.el-tag:not(.el-tag--plain))::before {
  content: '';
  flex-shrink: 0;
  width: 6px;
  height: 6px;
  margin-right: 5px;
  border-radius: 999px;
  background: currentColor;
}

/* 类型列：方圆角芯片、无圆点（tag 元素在本组件模板内，普通 scoped 选择器即可命中） */
.col-category .el-tag {
  border-radius: 6px;
}

.col-category .el-tag::before {
  display: none;
}

/* 白底芯片：彩色浅底压在父行蓝带/孙行浅蓝底上会色叠色出“错层”，
   改白底 + 同色细描边 + 圆点 + 加深文字，任何行底色上都干净 */
:deep(.el-tag--primary:not(.el-tag--plain)) {
  background: #fff;
  color: #2e71c2;
  box-shadow: inset 0 0 0 1px rgb(46 113 194 / 32%);
}

:deep(.el-tag--success:not(.el-tag--plain)) {
  background: #fff;
  color: #0e9f6e;
  box-shadow: inset 0 0 0 1px rgb(14 159 110 / 34%);
}

:deep(.el-tag--warning:not(.el-tag--plain)) {
  background: #fff;
  color: #c97a1f;
  box-shadow: inset 0 0 0 1px rgb(201 122 31 / 34%);
}

:deep(.el-tag--danger:not(.el-tag--plain)) {
  background: #fff;
  color: #d93843;
  box-shadow: inset 0 0 0 1px rgb(217 56 67 / 32%);
}

:deep(.el-tag--info:not(.el-tag--plain)) {
  background: #fff;
  color: #64748b;
  box-shadow: inset 0 0 0 1px rgb(100 116 139 / 32%);
}

/* ── 分页区：品牌蓝当前页，白底浅灰边框页码 ── */
/* ── 空状态：轻拟物 3D 插画 + 场景化文案 + 现有功能入口 ── */
.empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  padding: 26px 0 30px;
  text-align: center;
}

.empty-art {
  position: relative;
  width: 148px;
  height: 96px;
  margin-bottom: 8px;
}

.empty-art__ring {
  position: absolute;
  left: 50%;
  top: 54%;
  width: 92px;
  height: 92px;
  border: 1px solid rgba(57, 120, 246, 0.16);
  border-radius: 50%;
  box-shadow: inset 0 0 24px rgba(255, 255, 255, 0.7);
  transform: translate(-50%, -50%);
}

.empty-art__card {
  position: absolute;
  left: 50%;
  top: 50%;
  width: 104px;
  height: 68px;
  border: 1px solid rgba(255, 255, 255, 0.92);
  border-radius: 16px;
  background: linear-gradient(150deg, rgba(255, 255, 255, 0.98), rgba(238, 245, 255, 0.94));
  box-shadow:
    0 18px 34px -22px rgba(57, 120, 246, 0.45),
    inset 0 1px 0 #fff,
    inset 0 -12px 22px -20px rgba(57, 120, 246, 0.4);
  transform: translate(-50%, -50%) rotate(-4deg);
  animation: wt-empty-card 4.6s ease-in-out infinite;
}

.empty-art__badge {
  position: absolute;
  top: -9px;
  right: -9px;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  color: #fff;
  background: linear-gradient(145deg, #8ff3ee, var(--wt-teal));
  box-shadow:
    inset 0 1px 1px rgba(255, 255, 255, 0.7),
    0 6px 12px -6px rgba(19, 184, 166, 0.6);
}

.empty-art__line {
  position: absolute;
  left: 14px;
  height: 5px;
  border-radius: 999px;
  background: rgba(137, 151, 172, 0.2);
}

.empty-art__line--1 {
  top: 24px;
  width: 40px;
}

.empty-art__line--2 {
  top: 37px;
  width: 58px;
}

.empty-art__line--3 {
  top: 50px;
  width: 32px;
  background: rgba(57, 120, 246, 0.26);
}

.empty-art__orb {
  position: absolute;
  border-radius: 50%;
  background: radial-gradient(circle at 30% 30%, #fff, rgba(120, 168, 255, 0.42));
  box-shadow: 0 8px 16px -8px rgba(57, 120, 246, 0.5);
  animation: wt-orb-float 5.2s ease-in-out infinite;
}

.empty-art__orb--1 {
  right: 8px;
  bottom: 10px;
  width: 14px;
  height: 14px;
}

.empty-art__orb--2 {
  left: 10px;
  top: 12px;
  width: 9px;
  height: 9px;
  animation-delay: 0.9s;
}

.empty-state__text {
  margin: 0;
  color: var(--wt-text);
  font-size: 14px;
  font-weight: 600;
  line-height: 1.7;
}

.empty-state__actions {
  margin-top: 12px;
}

@keyframes wt-empty-card {
  0%,
  100% {
    transform: translate(-50%, -50%) rotate(-4deg) translateY(0);
  }
  50% {
    transform: translate(-50%, -50%) rotate(-4deg) translateY(-5px);
  }
}

@keyframes wt-orb-float {
  0%,
  100% {
    transform: translateY(0);
  }
  50% {
    transform: translateY(-5px);
  }
}

/* ── 骨架屏：与页面同色系的浅蓝占位（首屏 / 抽屉详情） ── */
.table-skeleton {
  padding: 14px 4px 6px;
  --el-skeleton-color: #eef3fb;
  --el-skeleton-to-color: #e3ecf9;
}

.stat-skel {
  width: 68px;
  height: 36px;
  border-radius: 8px;
  --el-skeleton-color: #eef3fb;
  --el-skeleton-to-color: #e3ecf9;
}

.log-skeleton {
  --el-skeleton-color: #eef3fb;
  --el-skeleton-to-color: #e3ecf9;
}

.pagination {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

/* ── 分页：统一圆角 / 浅底 / 轻量 hover，当前页渐变高亮 ── */
.pagination :deep(.el-pagination) {
  --el-pagination-bg-color: transparent;
  --el-pagination-button-width: 32px;
  --el-pagination-button-height: 32px;
  --el-pagination-text-color: var(--wt-text);
  --el-pagination-button-color: var(--wt-text);
  gap: 6px;
}

.pagination :deep(.el-pager li) {
  min-width: 32px;
  height: 32px;
  border: 1px solid var(--wt-card-border);
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.78);
  color: var(--wt-text);
  font-size: 13px;
  font-weight: 600;
  line-height: 30px;
  transition:
    background-color 0.16s ease,
    border-color 0.16s ease,
    color 0.16s ease,
    box-shadow 0.16s ease,
    transform 0.15s ease;
}

.pagination :deep(.el-pager li:hover) {
  border-color: rgba(57, 120, 246, 0.4);
  background: rgba(57, 120, 246, 0.08);
  color: var(--wt-blue);
}

.pagination :deep(.el-pager li:active) {
  transform: scale(0.96);
}

.pagination :deep(.el-pager li.is-active),
.pagination :deep(.el-pager li.is-active:hover) {
  border-color: transparent;
  background: linear-gradient(135deg, #78a8ff 0%, var(--wt-blue) 100%);
  color: #fff;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.35),
    0 5px 12px -6px rgba(57, 120, 246, 0.55);
}

.pagination :deep(.el-pagination button) {
  border: 1px solid var(--wt-card-border);
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.78);
  color: var(--wt-text);
  transition:
    background-color 0.16s ease,
    border-color 0.16s ease,
    color 0.16s ease,
    transform 0.15s ease;
}

.pagination :deep(.el-pagination button:hover) {
  border-color: rgba(57, 120, 246, 0.4);
  background: rgba(57, 120, 246, 0.08);
  color: var(--wt-blue);
}

.pagination :deep(.el-pagination button:active) {
  transform: scale(0.96);
}

.pagination :deep(.el-pagination button:disabled),
.pagination :deep(.el-pager li.is-disabled) {
  opacity: 0.45;
  cursor: not-allowed;
}

.pagination :deep(.el-pagination__total),
.pagination :deep(.el-pagination__jump) {
  color: var(--wt-muted);
  font-size: 13px;
}

/* 每页数量选择 / 跳页输入：与筛选控件同语言的浅底圆角 + 聚焦光圈 */
.pagination :deep(.el-select__wrapper),
.pagination :deep(.el-input__wrapper) {
  min-height: 32px;
  border: 1px solid var(--wt-card-border);
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.78);
  box-shadow: none;
  transition:
    border-color 0.16s ease,
    box-shadow 0.16s ease;
}

.pagination :deep(.el-select__wrapper:hover),
.pagination :deep(.el-input__wrapper:hover) {
  border-color: rgba(57, 120, 246, 0.4);
}

.pagination :deep(.el-input__wrapper.is-focus),
.pagination :deep(.el-select__wrapper.is-focused) {
  border-color: var(--wt-blue);
  box-shadow: 0 0 0 3px rgba(57, 120, 246, 0.14);
}

/* ── 跟进记录抽屉 ── */
.log-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.log-timeline {
  padding-left: 4px;
}

.log-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

/* el-tag 传入 color 属性即为背景色，文字固定白色 */
.log-item__type {
  flex-shrink: 0;
  border: none;
  color: #fff;
}

.log-item__content {
  flex: 1;
  min-width: 0;
  word-break: break-word;
  font-size: 13px;
  line-height: 1.6;
}

/* ═══════════════════════════════════════════════════════════════
   第三阶段：交互体验
   过渡统一 150~250ms；所有动画在 prefers-reduced-motion 下降级
   ═══════════════════════════════════════════════════════════════ */

/* 本页 EP 组件（抽屉滑入、淡入淡出等）统一 0.22s */
.task-page {
  --el-transition-duration: 0.22s;
}

/* ── 任务行 hover：底色柔和过渡（行高/透明度过渡同时供收起动画复用） ── */
:deep(.el-table td.el-table__cell) {
  transition:
    background-color 0.18s ease,
    padding-top 0.17s ease,
    padding-bottom 0.17s ease,
    opacity 0.17s ease;
}

/* 收起：行高（上下 padding）+ 透明度一起过渡 → 平滑高度收起 */
:deep(.el-table .el-table__row.is-collapsing > td.el-table__cell) {
  padding-top: 0;
  padding-bottom: 0;
  opacity: 0;
}

/* 展开：子任务行入场滑入（EP 用 display 切换显示、行元素常驻 DOM，
   故由 toggleExpand 打 is-entering 类触发；180ms 后摘类不复播） */
:deep(.el-table .el-table__row.is-entering) {
  animation: wt-row-in 0.18s cubic-bezier(0.2, 0.8, 0.2, 1) both;
}

@keyframes wt-row-in {
  from {
    opacity: 0;
    transform: translateY(-6px);
  }
  to {
    opacity: 1;
    transform: none;
  }
}

/* ── 完成复选框：hover 轻放大、按压回弹、勾选瞬间弹性反馈 ── */
:deep(.el-table .el-checkbox) {
  transition: transform 0.18s ease;
}

:deep(.el-table .el-checkbox:hover) {
  transform: scale(1.08);
}

:deep(.el-table .el-checkbox:active) {
  transform: scale(0.9);
}

:deep(.el-table .el-checkbox.is-checked .el-checkbox__inner) {
  animation: wt-check-pop 0.22s ease;
}

@keyframes wt-check-pop {
  0% {
    transform: scale(0.7);
  }
  60% {
    transform: scale(1.12);
  }
  100% {
    transform: scale(1);
  }
}

/* ── 重点星标：点击后轻微弹跳（行类 row-star-pop 由 toggleKey 下发） ── */
:deep(.el-table .row-star-pop .task-title__star),
:deep(.el-table .row-star-pop .btn-key) {
  display: inline-flex;
  transform-origin: center;
  animation: wt-star-pop 0.3s ease;
}

@keyframes wt-star-pop {
  0% {
    transform: scale(1);
  }
  40% {
    transform: scale(1.35);
  }
  100% {
    transform: scale(1);
  }
}

/* ── 表内文字按钮 / Tab：轻微按压反馈 ── */
:deep(.el-table .el-button) {
  transition:
    transform 0.15s ease,
    color 0.18s ease,
    background-color 0.18s ease;
}

:deep(.el-table .el-button:active) {
  transform: scale(0.96);
}

.list-tab:active {
  transform: scale(0.97);
}

/* ── 筛选条件 chip：可单独清除 ── */
.filter-chips {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-left: auto;
}

.filter-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 4px 3px 11px;
  border: 1px solid rgba(255, 255, 255, 0.9);
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.8);
  color: var(--wt-text);
  font-size: 12px;
  box-shadow:
    inset 0 1px 0 #fff,
    0 4px 10px -8px rgba(36, 50, 74, 0.35);
}

.filter-chip__x {
  display: grid;
  place-items: center;
  width: 16px;
  height: 16px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: rgba(137, 151, 172, 0.16);
  color: var(--wt-muted);
  cursor: pointer;
  transition:
    background-color 0.16s ease,
    color 0.16s ease,
    transform 0.15s ease;
}

.filter-chip__x:hover {
  background: rgba(245, 63, 63, 0.14);
  color: var(--el-color-danger);
}

.filter-chip__x:active {
  transform: scale(0.9);
}

.filter-chip__x:focus-visible {
  outline: 2px solid rgba(57, 120, 246, 0.5);
  outline-offset: 1px;
}

/* ── 搜索框聚焦光圈（与筛选控件同语言） ── */
.list-search :deep(.el-input__wrapper.is-focus) {
  border-color: var(--wt-blue);
  box-shadow: 0 0 0 3px rgba(57, 120, 246, 0.14);
}

/* ── 批量操作悬浮栏（有勾选才出现；transition 由 Vue 的 batch-bar 名驱动） ── */
.batch-bar {
  position: fixed;
  left: 50%;
  bottom: 26px;
  z-index: 20;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid rgba(255, 255, 255, 0.9);
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.86);
  box-shadow:
    inset 0 1px 0 #fff,
    0 20px 44px -24px rgba(36, 50, 74, 0.5);
  backdrop-filter: blur(18px) saturate(1.1);
  -webkit-backdrop-filter: blur(18px) saturate(1.1);
  transform: translateX(-50%);
}

.batch-bar__count {
  padding: 0 8px;
  color: var(--wt-text);
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
}

.batch-bar__count b {
  color: var(--wt-primary);
  font-size: 16px;
  font-variant-numeric: tabular-nums;
}

.batch-bar__sep {
  width: 1px;
  height: 20px;
  background: rgba(137, 151, 172, 0.26);
}

.batch-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 34px;
  padding: 0 12px;
  border: 1px solid transparent;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.7);
  color: var(--wt-text);
  font-family: inherit;
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
  transition:
    background-color 0.18s ease,
    color 0.18s ease,
    border-color 0.18s ease,
    box-shadow 0.18s ease,
    transform 0.15s ease;
}

/* B1 批量删除进行中：按钮禁用 + loading 文案（pointer-events 同时屏蔽 hover/active 反馈） */
.batch-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
  pointer-events: none;
}

.batch-btn:hover {
  border-color: rgba(57, 120, 246, 0.28);
  background: #fff;
  color: var(--wt-primary);
  box-shadow: 0 8px 16px -12px rgba(57, 120, 246, 0.55);
}

.batch-btn:active {
  transform: translateY(1px) scale(0.97);
}

.batch-btn:focus-visible {
  outline: 2px solid rgba(57, 120, 246, 0.5);
  outline-offset: 2px;
}

.batch-btn--done:hover {
  border-color: rgba(37, 185, 120, 0.3);
  color: var(--wt-green);
  box-shadow: 0 8px 16px -12px rgba(37, 185, 120, 0.5);
}

.batch-btn--danger:hover {
  border-color: rgba(245, 63, 63, 0.3);
  color: var(--el-color-danger);
  box-shadow: 0 8px 16px -12px rgba(245, 63, 63, 0.45);
}

.batch-btn--ghost {
  color: var(--wt-muted);
}

.batch-bar-enter-active,
.batch-bar-leave-active {
  transition:
    opacity 0.2s ease,
    transform 0.2s ease;
}

.batch-bar-enter-from,
.batch-bar-leave-to {
  opacity: 0;
  transform: translate(-50%, 14px);
}

/* 小屏：批量栏改通栏换行（必须写在基础规则之后，同特异性后者胜） */
@media (max-width: 640px) {
  .batch-bar {
    left: 12px;
    right: 12px;
    bottom: 14px;
    flex-wrap: wrap;
    justify-content: center;
    gap: 5px;
    transform: none;
  }

  .batch-bar__sep {
    display: none;
  }

  .batch-btn {
    padding: 0 10px;
    font-size: 12.5px;
  }

  .batch-bar-enter-from,
  .batch-bar-leave-to {
    transform: translateY(14px);
  }
}

/* ── 跟进记录抽屉：统一卡片层级 + 玻璃拟态（抽屉未 teleport，scoped 可命中） ── */
:deep(.el-drawer) {
  border-left: 1px solid var(--wt-card-border);
  background:
    radial-gradient(420px 300px at 100% 0%, rgba(57, 120, 246, 0.08), transparent 70%),
    linear-gradient(160deg, rgba(255, 255, 255, 0.97), rgba(246, 250, 255, 0.93));
  box-shadow: -30px 0 70px -46px rgba(36, 50, 74, 0.6);
  backdrop-filter: blur(18px) saturate(1.1);
  -webkit-backdrop-filter: blur(18px) saturate(1.1);
}

:deep(.el-drawer__header) {
  margin-bottom: 14px;
  padding-bottom: 14px;
  border-bottom: 1px solid rgba(137, 151, 172, 0.16);
  color: var(--wt-text);
  font-weight: 700;
}

:deep(.el-drawer__body) {
  padding: 18px 20px;
}

:deep(.el-drawer__close-btn) {
  border-radius: 8px;
}

/* ── 减少动态效果：尊重系统设置 ── */
@media (prefers-reduced-motion: reduce) {
  .task-page {
    --el-transition-duration: 0.01ms;
  }

  :deep(.el-table .el-table__row.is-entering),
  :deep(.el-table .row-star-pop .task-title__star),
  :deep(.el-table .row-star-pop .btn-key),
  :deep(.el-table .el-checkbox.is-checked .el-checkbox__inner),
  .empty-art__card,
  .empty-art__orb,
  .table-skeleton,
  .stat-skel,
  .log-skeleton,
  .table-skeleton *,
  .log-skeleton * {
    animation: none !important;
  }

  :deep(.el-table td.el-table__cell),
  :deep(.el-table .el-checkbox),
  .batch-btn,
  .filter-chip__x,
  .list-tab,
  .pagination :deep(.el-pager li),
  .pagination :deep(.el-pagination button) {
    transition: none !important;
  }

  :deep(.el-table .el-checkbox:hover),
  :deep(.el-table .el-button:active),
  .batch-btn:active,
  .list-tab:active,
  .pagination :deep(.el-pager li:active),
  .pagination :deep(.el-pagination button:active) {
    transform: none !important;
  }

  .batch-bar-enter-active,
  .batch-bar-leave-active {
    transition: none;
  }
}

/* ── 性能：小屏关闭毛玻璃（backdrop-filter 在滚动/低端机上开销明显，视觉差异极小） ── */
@media (max-width: 768px) {
  .filter-card,
  .batch-bar,
  .btn-ghost.el-button,
  :deep(.el-drawer) {
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}
</style>

<style>
/* ── 筛选下拉 / 日期面板的玻璃拟态：
      由 popper-class 命名空间限定（teleport 到 body，scoped 样式命中不到），
      只作用于本页这两个弹层，不影响其它页面的 EP 下拉 ── */
.wt-select-glass.el-select__popper,
.wt-date-glass.el-popper {
  padding: 6px;
  border: 1px solid rgba(227, 235, 247, 0.9);
  border-radius: 14px;
  background: rgba(255, 255, 255, 0.92);
  box-shadow: 0 20px 44px -26px rgba(36, 50, 74, 0.5);
  backdrop-filter: blur(18px) saturate(1.1);
  -webkit-backdrop-filter: blur(18px) saturate(1.1);
}

.wt-select-glass .el-select-dropdown__item {
  margin: 3px 6px;
  border-radius: 9px;
  transition:
    background-color 0.16s ease,
    color 0.16s ease;
}

.wt-select-glass .el-select-dropdown__item.is-hovering {
  background: rgba(57, 120, 246, 0.1);
  color: var(--wt-primary);
}

.wt-select-glass .el-select-dropdown__item.is-selected {
  color: var(--wt-primary);
  font-weight: 700;
}

.wt-date-glass .el-picker-panel {
  border: none;
  background: transparent;
  color: var(--wt-text);
}
</style>
