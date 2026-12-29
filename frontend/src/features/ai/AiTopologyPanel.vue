<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  aiStageLabel,
  assignAiJobNode,
  createAiIdempotencyKey,
  transferAiJobNode,
  unassignAiJobNode,
  type AiExecutorNode,
  type AiGlobalConfig,
  type AiJob,
  type AiJobStatus,
} from '@/api/ai'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import SparklineChart from '@/components/ui/SparklineChart.vue'
import {
  TIME_RANGE_OPTIONS,
  buildRealtimeFeed,
  buildStageAvgDurations,
  filterJobsByRange,
  jobElapsedSeconds,
  jobPipelineProgress,
  nodeSlotCapacity,
  type ErrorDisplayMeta,
  type TimeRangeKey,
} from '@/features/ai/aiDashboardMetrics'
import {
  formatAiDuration,
  formatJobElapsed,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import {
  buildCubicBezierPath,
  executorNodeRejectReason,
  executorNodeStatusLabel,
  findExecutorNodeByToken,
  hitTestExecutorNodeId,
  isExecutorNodeAssignable,
  resolveEffectiveTargetNode,
  type TopologyBoxRect,
} from '@/features/ai/aiTopologyInteraction'
import {
  buildTopologyGraph,
  normalizeNodeToken,
  resolveTargetExecutorKey,
  type TopologyBranch,
  type TopologyGraph,
  type TopologyLinkMode,
  type TopologyRect,
  type TopologyTrunk,
} from '@/features/ai/aiTopologyGraph'
import { formatRelativeTime } from '@/features/notification/notificationFormat'

/**
 * AI 自动化 · 执行拓扑（STEADTRACK-59 v3.0）：
 * - 顶部轻提示条指引业务看板已移至工作台 Dashboard；
 * - 4 张运维 KPI（在线执行器 / 槽位占用率 / 平均耗时 / 当前排队）；
 * - 任务 ⇄ 执行器实时链路拓扑卡（无独立深/浅色切换按钮，完全跟随全局 [data-theme]）；
 * - 底部双栏：各阶段平均耗时条形图（高亮瓶颈阶段）+ 实时事件流（带 LIVE 胶囊徽标）。
 */
const props = defineProps<{
  config: AiGlobalConfig | null
  jobs: AiJob[]
  loading: boolean
  error: ErrorDisplayMeta | null
  featureDisabled: boolean
}>()

const emit = defineEmits<{
  (e: 'retry'): void
  (e: 'open-agents'): void
  (e: 'open-queued'): void
  (e: 'select-job', job: AiJob): void
  (e: 'jobs-changed'): void
}>()

const router = useRouter()
const timeRange = ref<TimeRangeKey>('today')

const timeRangeOptions = computed<SegmentOption[]>(() =>
  TIME_RANGE_OPTIONS.map((item) => ({
    value: item.value,
    label: item.label,
    dataTest: `topo-range-${item.value}`,
  })),
)

function onTimeRangeChange(val: string): void {
  if (val === 'today' || val === 'd7' || val === 'd30') {
    timeRange.value = val
  }
}

const nodes = computed<AiExecutorNode[]>(() => props.config?.executorNodes ?? [])
const onlineNodes = computed(() => nodes.value.filter((node) => node.online))
const offlineCount = computed(() => Math.max(0, nodes.value.length - onlineNodes.value.length))

const runningJobs = computed(() =>
  props.jobs.filter((job) => job.status === 'RUNNING' || job.status === 'PRECHECKING'),
)
const queuedJobs = computed(() => props.jobs.filter((job) => job.status === 'QUEUED'))
const displayedRunningJobs = computed(() => runningJobs.value.slice(0, 5))
const displayedQueuedJobs = computed(() => queuedJobs.value.slice(0, 3))

const totalOnlineSlots = computed(() =>
  onlineNodes.value.reduce((sum, node) => sum + nodeSlotCapacity(node, props.config), 0),
)
const totalActiveSlots = computed(() =>
  nodes.value.reduce((sum, node) => sum + Math.max(0, Number(node.activeJobs) || 0), 0),
)
const slotUtilization = computed(() =>
  totalOnlineSlots.value > 0
    ? Math.min(100, Math.round((totalActiveSlots.value / totalOnlineSlots.value) * 100))
    : 0,
)

const scopedJobs = computed(() => filterJobsByRange(props.jobs, timeRange.value))

const avgDurationMetrics = computed(() => {
  const source = scopedJobs.value.length > 0 ? scopedJobs.value : props.jobs
  const durations: number[] = []
  for (const job of source) {
    const seconds = jobElapsedSeconds(job)
    if (seconds !== null && seconds > 0) {
      durations.push(seconds)
    }
  }
  const avgSec =
    durations.length > 0
      ? Math.round(durations.reduce((sum, v) => sum + v, 0) / durations.length)
      : null
  return {
    text: avgSec !== null ? formatAiDuration(avgSec) : '—',
    sampleCount: durations.length,
    sparkValues: durations.slice(-12).map((sec) => Math.round((sec / 60) * 10) / 10),
  }
})

const stageDurations = computed(() => {
  const source = scopedJobs.value.length > 0 ? scopedJobs.value : props.jobs
  return buildStageAvgDurations(source)
})
const hasStageDurations = computed(() =>
  stageDurations.value.some((item) => item.sampleCount > 0 && item.avgMinutes > 0),
)
const bottleneckStage = computed(() => stageDurations.value.find((item) => item.isBottleneck) ?? null)
const maxStageMinutes = computed(() =>
  Math.max(...stageDurations.value.map((item) => item.avgMinutes), 1),
)

const realtimeFeed = computed(() => buildRealtimeFeed(props.jobs, 6))

const isEmptyTopology = computed(
  () =>
    !props.loading &&
    !props.featureDisabled &&
    !props.error &&
    nodes.value.length === 0 &&
    props.jobs.length === 0,
)

// ---------------------------------------------------------------------------
// 任务 ⇄ 执行器 SVG 贝塞尔连线与交互状态（STEADTRACK-81 汇流图 + STEADTRACK-82 指派交互）
// ---------------------------------------------------------------------------
interface TopoLine {
  key: string
  jobId: string
  itemKey: string
  jobStatus: AiJobStatus
  execKey: string
  execName: string
  path: string
  midX: number
  midY: number
  waiting: boolean
  interactive: boolean
  durationSec: string
}

interface FloatingPosition {
  left: number
  top: number
}

interface DragState {
  job: AiJob
  startClientX: number
  startClientY: number
  originX: number
  originY: number
  curX: number
  curY: number
  active: boolean
  hoverExecId: string | null
}

const DRAG_THRESHOLD_PX = 6

// ---------------------------------------------------------------------------
const topoBodyRef = ref<HTMLElement | null>(null)
const anchorMenuRef = ref<HTMLElement | null>(null)
const lineMenuRef = ref<HTMLElement | null>(null)
const taskRefs = new Map<string, HTMLElement>()
const anchorRefs = new Map<string, HTMLElement>()
const execRefs = new Map<string, HTMLElement>()
const lineHitRefs = new Map<string, SVGPathElement>()
const svgSize = ref({ width: 0, height: 0 })
const topoGraph = ref<TopologyGraph>({ branches: [], trunks: [] })
const hoveredJobId = ref<string | null>(null)
const hoveredExecKey = ref<string | null>(null)
const hoveredLineKey = ref<string | null>(null)

/** 本地乐观覆盖：记录指派/改派/取消指派请求进行中或刚成功时的目标节点（null 表示已取消指派）。 */
const optimisticTargets = ref<Record<string, string | null>>({})
const pendingJobIds = ref<Record<string, boolean>>({})
const actionError = ref('')

/** 锚点点击弹出的目标执行器选择菜单状态。 */
const anchorMenuJobId = ref<string | null>(null)
const anchorMenuPos = ref<FloatingPosition>({ left: 0, top: 0 })

/** 点击已指派 QUEUED 连线弹出的管理菜单状态。 */
const lineMenuJobId = ref<string | null>(null)
const lineMenuPos = ref<FloatingPosition>({ left: 0, top: 0 })

/** 拖拽连线实时状态。 */
const dragState = ref<DragState | null>(null)
let suppressNextClickAfterDrag = false

/** 点击 RUNNING 连线弹出的风险提醒与二次确认转移弹窗状态。 */
const transferDialogVisible = ref(false)
const transferJob = ref<AiJob | null>(null)
const transferTargetNode = ref('')
const transferReason = ref('')
const transferError = ref('')
const transferSubmitting = ref(false)

const hasTopoLinks = computed(
  () => topoGraph.value.branches.length > 0 || topoGraph.value.trunks.length > 0,
)
const runningBranches = computed(() =>
  topoGraph.value.branches.filter((branch) => branch.mode === 'running'),
)

function setTaskRef(id: string, el: unknown): void {
  if (el instanceof HTMLElement) {
    taskRefs.set(id, el)
  } else {
    taskRefs.delete(id)
  }
}

function setAnchorRef(id: string, el: unknown): void {
  if (el instanceof HTMLElement) {
    anchorRefs.set(id, el)
  } else {
    anchorRefs.delete(id)
  }
}

function setExecRef(key: string, el: unknown): void {
  if (el instanceof HTMLElement) {
    execRefs.set(key, el)
  } else {
    execRefs.delete(key)
  }
}

function setLineHitRef(jobId: string, el: unknown): void {
  if (el instanceof SVGPathElement) {
    lineHitRefs.set(jobId, el)
  } else {
    lineHitRefs.delete(jobId)
  }
}

function targetExecutorKeyFor(job: AiJob): string | null {
  if (normalizeNodeToken(job.leaseOwner)) {
    return resolveTargetExecutorKey(job, nodes.value)
  }
  const effective = effectiveTargetNodeOf(job)
  return findExecutorNodeByToken(nodes.value, effective)?.id ?? null
}

interface TaskTargetDisplay {
  execKey: string | null
  assigned: boolean
  badgeText: string | null
  label: string
  queueHint: string
}

const taskTargetDisplayMap = computed<ReadonlyMap<string, TaskTargetDisplay>>(() => {
  const map = new Map<string, TaskTargetDisplay>()
  const visibleJobs = [...displayedRunningJobs.value, ...displayedQueuedJobs.value]
  for (const job of visibleJobs) {
    const execKey = targetExecutorKeyFor(job)
    if (execKey) {
      const matched = nodes.value.find((node) => node.id === execKey)
      map.set(job.id, {
        execKey,
        assigned: true,
        badgeText: null,
        label: matched?.name || matched?.id || execKey,
        queueHint: '等待空闲槽位',
      })
      continue
    }
    const explicitTarget = normalizeNodeToken(job.leaseOwner) ?? effectiveTargetNodeOf(job)
    if (explicitTarget) {
      map.set(job.id, {
        execKey: null,
        assigned: false,
        badgeText: '目标未知',
        label: `${explicitTarget}（未找到）`,
        queueHint: '目标节点未注册',
      })
      continue
    }
    map.set(job.id, {
      execKey: null,
      assigned: false,
      badgeText: '未指派',
      label: '未指派',
      queueHint: '待指派节点',
    })
  }
  return map
})

const EMPTY_TASK_TARGET_DISPLAY: TaskTargetDisplay = {
  execKey: null,
  assigned: false,
  badgeText: '未指派',
  label: '未指派',
  queueHint: '待指派节点',
}

function taskTargetDisplayFor(job: AiJob): TaskTargetDisplay {
  return taskTargetDisplayMap.value.get(job.id) ?? EMPTY_TASK_TARGET_DISPLAY
}

function isJobMutating(jobId: string): boolean {
  return Boolean(pendingJobIds.value[jobId])
}

function effectiveTargetNodeOf(job: AiJob): string | null {
  return resolveEffectiveTargetNode(job, optimisticTargets.value)
}

function setOptimisticTarget(jobId: string, target: string | null): void {
  optimisticTargets.value = {
    ...optimisticTargets.value,
    [jobId]: target,
  }
}

function clearOptimisticTarget(jobId: string): void {
  if (!Object.prototype.hasOwnProperty.call(optimisticTargets.value, jobId)) {
    return
  }
  const next = { ...optimisticTargets.value }
  delete next[jobId]
  optimisticTargets.value = next
}

function setJobPending(jobId: string, pending: boolean): void {
  const next = { ...pendingJobIds.value }
  if (pending) {
    next[jobId] = true
  } else {
    delete next[jobId]
  }
  pendingJobIds.value = next
}

const visibleQueuedJobs = displayedQueuedJobs

const anchorMenuJob = computed<AiJob | null>(() =>
  anchorMenuJobId.value
    ? visibleQueuedJobs.value.find((job) => job.id === anchorMenuJobId.value) ?? null
    : null,
)

const lineMenuJob = computed<AiJob | null>(() =>
  lineMenuJobId.value
    ? visibleQueuedJobs.value.find((job) => job.id === lineMenuJobId.value) ?? null
    : null,
)

const lineMenuOtherNodes = computed<AiExecutorNode[]>(() => {
  const job = lineMenuJob.value
  if (!job) {
    return []
  }
  const currentTarget = effectiveTargetNodeOf(job)
  return nodes.value.filter((item) => (item.name || item.id) !== currentTarget)
})

const transferCurrentExecutor = computed(() => transferJob.value?.leaseOwner || '未知执行器')

const transferCandidateNodes = computed<AiExecutorNode[]>(() => {
  const currentOwner = transferJob.value?.leaseOwner ?? null
  return nodes.value.filter(
    (node) => isExecutorNodeAssignable(node) && node.name !== currentOwner && node.id !== currentOwner,
  )
})

const dragPreviewPath = computed<string | null>(() => {
  const state = dragState.value
  if (!state || !state.active) {
    return null
  }
  return buildCubicBezierPath(state.originX, state.originY, state.curX, state.curY)
})

const dragHoverNode = computed<AiExecutorNode | null>(() => {
  const execId = dragState.value?.hoverExecId
  if (!execId) {
    return null
  }
  return nodes.value.find((node) => node.id === execId) ?? null
})

const dragTargetStatus = computed<'none' | 'valid' | 'invalid'>(() => {
  const state = dragState.value
  if (!state || !state.active || !dragHoverNode.value) {
    return 'none'
  }
  return isExecutorNodeAssignable(dragHoverNode.value) ? 'valid' : 'invalid'
})

function recomputeLines(): void {
  const container = topoBodyRef.value
  if (!container) {
    topoGraph.value = { branches: [], trunks: [] }
    return
  }
  const rect = container.getBoundingClientRect()
  const width = Math.round(rect.width || container.offsetWidth)
  const height = Math.round(rect.height || container.offsetHeight)
  if (width <= 0) {
    svgSize.value = { width: 0, height: 0 }
    topoGraph.value = { branches: [], trunks: [] }
    return
  }
  svgSize.value = { width, height }

  const activeTasks = [...displayedRunningJobs.value, ...displayedQueuedJobs.value].map(
    effectiveGraphJob,
  )
  const taskRects = new Map<string, TopologyRect>()
  for (const job of activeTasks) {
    const el = taskRefs.get(job.id)
    if (el) {
      taskRects.set(job.id, el.getBoundingClientRect())
    }
  }

  const execRects = new Map<string, TopologyRect>()
  for (const node of nodes.value) {
    const el = execRefs.get(node.id)
    if (el) {
      execRects.set(node.id, el.getBoundingClientRect())
    }
  }

  topoGraph.value = buildTopologyGraph({
    containerRect: rect,
    jobs: activeTasks,
    nodes: nodes.value,
    taskRects,
    execRects,
  })
}

function effectiveGraphJob(job: AiJob): AiJob {
  if (!Object.prototype.hasOwnProperty.call(optimisticTargets.value, job.id)) {
    return job
  }
  const target = effectiveTargetNodeOf(job)
  const payload = { ...(job.payload ?? {}) }
  if (target === null) {
    delete payload.targetNode
  } else {
    payload.targetNode = target
  }
  return { ...job, targetNode: target, payload }
}

function pathEndpointMidpoint(path: string): { x: number; y: number } {
  const nums = path.match(/-?\d+(?:\.\d+)?/g)?.map(Number) ?? []
  if (nums.length < 4) {
    return { x: 0, y: 0 }
  }
  return {
    x: (nums[0]! + nums[nums.length - 2]!) / 2,
    y: (nums[1]! + nums[nums.length - 1]!) / 2,
  }
}

const topoLines = computed<TopoLine[]>(() => {
  const visibleJobs = [...displayedRunningJobs.value, ...displayedQueuedJobs.value]
  const lines: TopoLine[] = []
  for (const branch of topoGraph.value.branches) {
    const job = visibleJobs.find((item) => item.id === branch.jobId)
    if (!job || (job.status !== 'QUEUED' && job.status !== 'RUNNING')) {
      continue
    }
    const node = nodes.value.find((item) => item.id === branch.execKey)
    const mid = pathEndpointMidpoint(branch.path)
    lines.push({
      key: branch.key,
      jobId: job.id,
      itemKey: job.itemKey,
      jobStatus: job.status,
      execKey: branch.execKey,
      execName: node?.name || node?.id || branch.execKey,
      path: branch.path,
      midX: mid.x,
      midY: mid.y,
      waiting: job.status === 'QUEUED',
      interactive: true,
      durationSec: branch.durationSec,
    })
  }
  return lines
})

const isFocused = computed(
  () => hoveredJobId.value !== null || hoveredExecKey.value !== null || hoveredLineKey.value !== null,
)

function isBranchHighlighted(branch: TopologyBranch): boolean {
  if (!isFocused.value) {
    return false
  }
  if (hoveredLineKey.value !== null) {
    return branch.key === hoveredLineKey.value
  }
  if (hoveredJobId.value !== null) {
    return branch.jobId === hoveredJobId.value
  }
  return branch.execKey === hoveredExecKey.value
}

function isTrunkHighlighted(trunk: TopologyTrunk): boolean {
  if (!isFocused.value) {
    return false
  }
  if (hoveredJobId.value !== null) {
    return trunk.jobIds.includes(hoveredJobId.value)
  }
  return trunk.execKey === hoveredExecKey.value
}

function isTrunkTrackHighlighted(trunk: TopologyTrunk, track: TopologyLinkMode): boolean {
  if (!isFocused.value) {
    return false
  }
  if (hoveredExecKey.value !== null) {
    return trunk.execKey === hoveredExecKey.value
  }
  if (hoveredJobId.value !== null) {
    const activeBranch = topoGraph.value.branches.find(
      (branch) => branch.jobId === hoveredJobId.value && branch.execKey === trunk.execKey,
    )
    return activeBranch?.mode === track
  }
  return false
}

function isTaskHighlighted(jobId: string): boolean {
  if (hoveredJobId.value === jobId) {
    return true
  }
  if (hoveredLineKey.value !== null) {
    return topoLines.value.some(
      (line) => line.key === hoveredLineKey.value && line.jobId === jobId,
    )
  }
  if (hoveredExecKey.value !== null) {
    return topoGraph.value.branches.some(
      (branch) => branch.execKey === hoveredExecKey.value && branch.jobId === jobId,
    )
  }
  return false
}

function isExecHighlighted(execId: string): boolean {
  if (hoveredExecKey.value === execId) {
    return true
  }
  if (hoveredLineKey.value !== null) {
    return topoLines.value.some(
      (line) => line.key === hoveredLineKey.value && line.execKey === execId,
    )
  }
  if (hoveredJobId.value !== null) {
    return topoGraph.value.branches.some(
      (branch) => branch.jobId === hoveredJobId.value && branch.execKey === execId,
    )
  }
  return false
}

function closeFloatingMenus(restoreFocus = false): void {
  const prevAnchorJobId = anchorMenuJobId.value
  const prevLineJobId = lineMenuJobId.value
  anchorMenuJobId.value = null
  lineMenuJobId.value = null
  if (!restoreFocus) {
    return
  }
  if (prevAnchorJobId) {
    anchorRefs.get(prevAnchorJobId)?.focus()
  } else if (prevLineJobId) {
    lineHitRefs.get(prevLineJobId)?.focus()
  }
}

function focusFirstMenuControl(menuEl: HTMLElement | null): void {
  if (!menuEl) {
    return
  }
  const firstAction =
    menuEl.querySelector<HTMLButtonElement>(
      'button[role="menuitem"]:not(:disabled), button.topo-float-danger:not(:disabled)',
    ) ?? menuEl.querySelector<HTMLButtonElement>('button:not(:disabled)')
  firstAction?.focus()
}

function onFloatingMenuKeyDown(event: KeyboardEvent): void {
  if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
    return
  }
  const menuEl = anchorMenuJobId.value ? anchorMenuRef.value : lineMenuRef.value
  if (!menuEl) {
    return
  }
  const items = Array.from(
    menuEl.querySelectorAll<HTMLButtonElement>(
      'button[role="menuitem"]:not(:disabled), button.topo-float-danger:not(:disabled)',
    ),
  )
  if (items.length === 0) {
    return
  }
  event.preventDefault()
  const activeIndex = items.findIndex((item) => item === document.activeElement)
  if (event.key === 'Home') {
    items[0]?.focus()
    return
  }
  if (event.key === 'End') {
    items[items.length - 1]?.focus()
    return
  }
  const delta = event.key === 'ArrowDown' ? 1 : -1
  const nextIndex =
    activeIndex === -1
      ? delta > 0
        ? 0
        : items.length - 1
      : (activeIndex + delta + items.length) % items.length
  items[nextIndex]?.focus()
}

function clampFloatingPos(
  x: number,
  y: number,
  menuWidth = 268,
  estimatedHeight = 220,
): FloatingPosition {
  const container = topoBodyRef.value
  if (!container) {
    return { left: Math.max(8, x), top: Math.max(8, y) }
  }
  const rect = container.getBoundingClientRect()
  const width = rect.width || container.offsetWidth || 640
  const height = rect.height || container.offsetHeight || 360
  const maxLeft = Math.max(8, width - menuWidth - 8)
  const maxTop = Math.max(8, height - estimatedHeight - 8)
  return {
    left: Math.min(Math.max(8, Math.round(x)), Math.round(maxLeft)),
    top: Math.min(Math.max(8, Math.round(y)), Math.round(maxTop)),
  }
}

function anchorAriaLabel(job: AiJob): string {
  const current = effectiveTargetNodeOf(job)
  if (current) {
    return `排队任务 ${job.itemKey} 已指派给 ${current}，点击打开节点菜单或拖动连线改派`
  }
  return `排队任务 ${job.itemKey} 尚未指派节点，点击选择执行器或拖动连线指派`
}

function lineAriaLabel(line: TopoLine): string {
  if (line.jobStatus === 'QUEUED') {
    return `排队任务 ${line.itemKey} 指派到 ${line.execName} 的连线，点击取消指派或改派其他节点`
  }
  if (line.jobStatus === 'RUNNING') {
    return `执行中任务 ${line.itemKey} 运行于 ${line.execName} 的连线，点击停止并转移到其他执行器`
  }
  return `任务 ${line.itemKey} 与 ${line.execName} 的连线`
}

function openAnchorMenu(job: AiJob): void {
  lineMenuJobId.value = null
  if (anchorMenuJobId.value === job.id) {
    anchorMenuJobId.value = null
    return
  }
  const container = topoBodyRef.value
  const anchorEl = anchorRefs.get(job.id) ?? taskRefs.get(job.id)
  if (container && anchorEl) {
    const cr = container.getBoundingClientRect()
    const ar = anchorEl.getBoundingClientRect()
    anchorMenuPos.value = clampFloatingPos(ar.right - cr.left + 12, ar.top - cr.top - 10)
  } else {
    anchorMenuPos.value = { left: 16, top: 16 }
  }
  anchorMenuJobId.value = job.id
  void nextTick(() => focusFirstMenuControl(anchorMenuRef.value))
}

function onTaskCardClick(job: AiJob): void {
  if (suppressNextClickAfterDrag) {
    suppressNextClickAfterDrag = false
    return
  }
  emit('select-job', job)
}

function onAnchorClick(job: AiJob): void {
  if (suppressNextClickAfterDrag) {
    suppressNextClickAfterDrag = false
    return
  }
  if (isJobMutating(job.id)) {
    return
  }
  openAnchorMenu(job)
}

function collectExecClientRects(): Map<string, TopologyBoxRect> {
  const map = new Map<string, TopologyBoxRect>()
  for (const [execId, el] of execRefs.entries()) {
    const r = el.getBoundingClientRect()
    map.set(execId, {
      left: r.left,
      top: r.top,
      right: r.right,
      bottom: r.bottom,
      width: r.width,
      height: r.height,
    })
  }
  return map
}

function cleanupDragListeners(): void {
  window.removeEventListener('mousemove', onDragMouseMove)
  window.removeEventListener('mouseup', onDragMouseUp)
  window.removeEventListener('keydown', onDragKeyDown)
}

function cancelDrag(): void {
  cleanupDragListeners()
  dragState.value = null
}

function onAnchorMouseDown(job: AiJob, event: MouseEvent): void {
  if (event.button !== 0 || isJobMutating(job.id)) {
    return
  }
  const container = topoBodyRef.value
  if (!container) {
    return
  }
  const cr = container.getBoundingClientRect()
  const anchorEl = anchorRefs.get(job.id) ?? taskRefs.get(job.id)
  const ar = anchorEl?.getBoundingClientRect()
  const originX = ar ? ar.left - cr.left + ar.width / 2 : event.clientX - cr.left
  const originY = ar ? ar.top - cr.top + ar.height / 2 : event.clientY - cr.top

  dragState.value = {
    job,
    startClientX: event.clientX,
    startClientY: event.clientY,
    originX,
    originY,
    curX: originX,
    curY: originY,
    active: false,
    hoverExecId: null,
  }
  window.addEventListener('mousemove', onDragMouseMove)
  window.addEventListener('mouseup', onDragMouseUp)
  window.addEventListener('keydown', onDragKeyDown)
}

function onDragMouseMove(event: MouseEvent): void {
  const state = dragState.value
  const container = topoBodyRef.value
  if (!state || !container) {
    return
  }
  const moved = Math.hypot(event.clientX - state.startClientX, event.clientY - state.startClientY)
  if (!state.active && moved < DRAG_THRESHOLD_PX) {
    return
  }
  if (!state.active) {
    closeFloatingMenus()
  }
  const cr = container.getBoundingClientRect()
  const hoverExecId = hitTestExecutorNodeId(event.clientX, event.clientY, collectExecClientRects())
  dragState.value = {
    ...state,
    active: true,
    curX: event.clientX - cr.left,
    curY: event.clientY - cr.top,
    hoverExecId,
  }
}

function onDragMouseUp(event: MouseEvent): void {
  const state = dragState.value
  cleanupDragListeners()
  dragState.value = null
  if (!state || !state.active) {
    return
  }
  suppressNextClickAfterDrag = true
  window.setTimeout(() => {
    suppressNextClickAfterDrag = false
  }, 0)

  const dropExecId =
    hitTestExecutorNodeId(event.clientX, event.clientY, collectExecClientRects()) ?? state.hoverExecId
  if (!dropExecId) {
    return
  }
  const targetNode = nodes.value.find((node) => node.id === dropExecId)
  if (!targetNode) {
    return
  }
  const rejectReason = executorNodeRejectReason(targetNode)
  if (rejectReason) {
    actionError.value = rejectReason
    ElMessage.warning(rejectReason)
    return
  }
  const targetName = targetNode.name || targetNode.id
  if (effectiveTargetNodeOf(state.job) === targetName) {
    ElMessage.info(`任务 ${state.job.itemKey} 已指派给节点 ${targetName}`)
    return
  }
  void executeAssignNode(state.job, targetNode, '拓扑拖拽连线指派')
}

function onDragKeyDown(event: KeyboardEvent): void {
  if (event.key === 'Escape') {
    cancelDrag()
  }
}

async function executeAssignNode(
  job: AiJob,
  node: AiExecutorNode,
  reason: string,
): Promise<void> {
  if (isJobMutating(job.id)) {
    return
  }
  const rejectReason = executorNodeRejectReason(node)
  if (rejectReason) {
    actionError.value = rejectReason
    ElMessage.warning(rejectReason)
    return
  }
  const targetName = node.name || node.id
  if (effectiveTargetNodeOf(job) === targetName) {
    closeFloatingMenus()
    ElMessage.info(`任务 ${job.itemKey} 已指派给节点 ${targetName}`)
    return
  }
  const hadPrevious = Object.prototype.hasOwnProperty.call(optimisticTargets.value, job.id)
  const previousOverride = hadPrevious ? optimisticTargets.value[job.id] ?? null : undefined

  closeFloatingMenus()
  actionError.value = ''
  setJobPending(job.id, true)
  setOptimisticTarget(job.id, targetName)
  void nextTick(recomputeLines)

  try {
    const updated = await assignAiJobNode(job.id, {
      targetNode: targetName,
      reason,
      idempotencyKey: createAiIdempotencyKey('topo-assign'),
    })
    setOptimisticTarget(job.id, updated.targetNode ?? targetName)
    ElMessage.success(`已将 ${job.itemKey} 指派给执行器 ${targetName}`)
    emit('jobs-changed')
  } catch (error) {
    if (previousOverride !== undefined) {
      setOptimisticTarget(job.id, previousOverride)
    } else {
      clearOptimisticTarget(job.id)
    }
    const message = resolveAiErrorMessage(error, `指派节点 ${targetName} 失败，已恢复原连线`)
    actionError.value = message
    ElMessage.error(message)
    void nextTick(recomputeLines)
  } finally {
    setJobPending(job.id, false)
  }
}

async function executeUnassignNode(job: AiJob): Promise<void> {
  if (isJobMutating(job.id)) {
    return
  }
  const hadPrevious = Object.prototype.hasOwnProperty.call(optimisticTargets.value, job.id)
  const previousOverride = hadPrevious ? optimisticTargets.value[job.id] ?? null : undefined

  closeFloatingMenus()
  actionError.value = ''
  setJobPending(job.id, true)
  setOptimisticTarget(job.id, null)
  void nextTick(recomputeLines)

  try {
    await unassignAiJobNode(job.id, '拓扑连线取消指派')
    setOptimisticTarget(job.id, null)
    ElMessage.success(`已取消 ${job.itemKey} 的节点指派，恢复自动调度`)
    emit('jobs-changed')
  } catch (error) {
    if (previousOverride !== undefined) {
      setOptimisticTarget(job.id, previousOverride)
    } else {
      clearOptimisticTarget(job.id)
    }
    const message = resolveAiErrorMessage(error, '取消节点指派失败，已恢复原连线')
    actionError.value = message
    ElMessage.error(message)
    void nextTick(recomputeLines)
  } finally {
    setJobPending(job.id, false)
  }
}

function onLineMouseEnter(line: TopoLine): void {
  hoveredLineKey.value = line.key
}

function onLineMouseLeave(): void {
  hoveredLineKey.value = null
}

function onLineActivate(line: TopoLine): void {
  if (!line.interactive || isJobMutating(line.jobId)) {
    return
  }
  const job = props.jobs.find((item) => item.id === line.jobId)
  if (!job) {
    return
  }
  if (job.status === 'QUEUED') {
    anchorMenuJobId.value = null
    if (lineMenuJobId.value === job.id) {
      lineMenuJobId.value = null
      return
    }
    lineMenuPos.value = clampFloatingPos(line.midX - 132, line.midY - 24)
    lineMenuJobId.value = job.id
    void nextTick(() => focusFirstMenuControl(lineMenuRef.value))
    return
  }
  if (job.status === 'RUNNING') {
    closeFloatingMenus()
    openTransferDialog(job)
  }
}

function openTransferDialog(job: AiJob): void {
  transferJob.value = job
  transferReason.value = ''
  transferError.value = ''
  const firstCandidate = nodes.value.find(
    (node) =>
      isExecutorNodeAssignable(node) &&
      node.name !== job.leaseOwner &&
      node.id !== job.leaseOwner,
  )
  transferTargetNode.value = firstCandidate ? firstCandidate.name || firstCandidate.id : ''
  transferDialogVisible.value = true
}

function closeTransferDialog(): void {
  if (transferSubmitting.value) {
    return
  }
  transferDialogVisible.value = false
  transferError.value = ''
}

async function confirmTransferRunningJob(): Promise<void> {
  const job = transferJob.value
  const target = transferTargetNode.value.trim()
  if (!job || !target || transferSubmitting.value) {
    return
  }
  const targetStillAvailable = transferCandidateNodes.value.some(
    (node) => (node.name || node.id) === target,
  )
  if (!targetStillAvailable) {
    transferError.value = `目标执行器节点 ${target} 当前不可用，请重新选择其他在线节点`
    return
  }
  const reason = transferReason.value.trim()
  if (reason.length > 500) {
    transferError.value = '转移原因不能超过 500 字'
    return
  }
  transferSubmitting.value = true
  transferError.value = ''
  actionError.value = ''
  try {
    await transferAiJobNode(job.id, {
      targetNode: target,
      reason: reason || null,
      idempotencyKey: createAiIdempotencyKey('topo-transfer'),
    })
    transferDialogVisible.value = false
    ElMessage.success(`已请求停止原执行器并将 ${job.itemKey} 转移至 ${target}`)
    emit('jobs-changed')
  } catch (error) {
    const message = resolveAiErrorMessage(error, `转移任务到 ${target} 失败，请稍后重试`)
    transferError.value = message
    actionError.value = message
    ElMessage.error(message)
  } finally {
    transferSubmitting.value = false
  }
}

function execDropState(node: AiExecutorNode): 'valid' | 'invalid' | null {
  const state = dragState.value
  if (!state || !state.active) {
    return null
  }
  if (state.hoverExecId === node.id) {
    return isExecutorNodeAssignable(node) ? 'valid' : 'invalid'
  }
  return null
}

function isExecDropCandidate(node: AiExecutorNode): boolean {
  return Boolean(dragState.value?.active && isExecutorNodeAssignable(node))
}

function onGlobalDocumentClick(event: MouseEvent): void {
  if (!anchorMenuJobId.value && !lineMenuJobId.value) {
    return
  }
  const target = event.target as HTMLElement | null
  if (
    target?.closest('[data-test="ai-topo-anchor-menu"]') ||
    target?.closest('[data-test="ai-topo-line-menu"]') ||
    target?.closest('[data-test="ai-topo-task-anchor"]') ||
    target?.closest('[data-test="ai-topo-line-hit"]')
  ) {
    return
  }
  closeFloatingMenus()
}

function onGlobalKeyDown(event: KeyboardEvent): void {
  if (event.key === 'Escape') {
    if (anchorMenuJobId.value || lineMenuJobId.value) {
      closeFloatingMenus(true)
    }
  }
}

function handleWindowResize(): void {
  recomputeLines()
}

let resizeObserver: ResizeObserver | null = null

function bindResizeObserver(el: HTMLElement | null): void {
  resizeObserver?.disconnect()
  resizeObserver = null
  if (el && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      recomputeLines()
    })
    resizeObserver.observe(el)
  }
}

watch(
  topoBodyRef,
  (el) => {
    bindResizeObserver(el)
    if (el) {
      void nextTick(recomputeLines)
    } else {
      topoGraph.value = { branches: [], trunks: [] }
    }
  },
  { flush: 'post' },
)

watch(
  () => [props.jobs, props.config?.executorNodes] as const,
  ([nextJobs]) => {
    // 后端新数据已同步到一致目标节点，或任务已离开排队状态时清理对应乐观覆盖
    const nextOverrides: Record<string, string | null> = {}
    for (const [jobId, overrideTarget] of Object.entries(optimisticTargets.value)) {
      const matched = nextJobs.find((item) => item.id === jobId)
      if (!matched || matched.status !== 'QUEUED') {
        continue
      }
      const persisted = resolveEffectiveTargetNode(matched, {})
      if (persisted !== overrideTarget) {
        nextOverrides[jobId] = overrideTarget
      }
    }
    optimisticTargets.value = nextOverrides
    if (
      hoveredJobId.value !== null &&
      !displayedRunningJobs.value.some((job) => job.id === hoveredJobId.value) &&
      !displayedQueuedJobs.value.some((job) => job.id === hoveredJobId.value)
    ) {
      hoveredJobId.value = null
    }
    if (
      hoveredExecKey.value !== null &&
      !nodes.value.some((node) => node.id === hoveredExecKey.value)
    ) {
      hoveredExecKey.value = null
    }
    void nextTick(recomputeLines)
  },
  { deep: true },
)

onMounted(() => {
  bindResizeObserver(topoBodyRef.value)
  void nextTick(recomputeLines)
  if (typeof window !== 'undefined') {
    window.addEventListener('resize', handleWindowResize)
  }
  document.addEventListener('click', onGlobalDocumentClick)
  document.addEventListener('keydown', onGlobalKeyDown)
})

onBeforeUnmount(() => {
  cancelDrag()
  resizeObserver?.disconnect()
  resizeObserver = null
  if (typeof window !== 'undefined') {
    window.removeEventListener('resize', handleWindowResize)
  }
  document.removeEventListener('click', onGlobalDocumentClick)
  document.removeEventListener('keydown', onGlobalKeyDown)
})

function nodeCapabilitiesTags(node: AiExecutorNode): string[] {
  const tags: string[] = []
  const caps = node.capabilities ?? {}
  if (Array.isArray(caps.stages)) {
    for (const stage of caps.stages.slice(0, 2)) {
      tags.push(String(stage))
    }
  }
  if (typeof caps.platform === 'string' && caps.platform.trim()) {
    tags.push(caps.platform.trim())
  }
  if (caps.claude === true) {
    tags.push('Claude')
  }
  return tags.slice(0, 3)
}

function taskPercent(job: AiJob): number {
  return Math.round((jobPipelineProgress(job).step / 5) * 100)
}

function goHomeDashboard(): void {
  void router.push({ name: 'home' })
}
</script>

<template>
  <section class="topo-panel" data-test="ai-subtab-panel-topology">
    <!-- 顶部轻提示条：指引业务看板已移至工作台 Dashboard -->
    <div class="move-tip" data-test="ai-topo-move-tip">
      <span class="move-tip__dot" aria-hidden="true" />
      <span class="move-tip__text">
        <b>AI 任务吞吐、成功率与「需要你处理」</b> 已移至工作台 Dashboard，这里聚焦实时执行拓扑与运维监控。
      </span>
      <button type="button" class="v3-btn is-ghost is-sm" @click="goHomeDashboard">
        前往查看 →
      </button>
    </div>

    <!-- 功能未启用 -->
    <div
      v-if="featureDisabled"
      class="v3-card state-block is-off"
      data-test="ai-topology-feature-disabled"
    >
      <div class="state-block__icon"><span class="i-carbon-locked text-[26px]" /></div>
      <h3>AI 自动化功能未启用</h3>
      <p>
        后端功能开关 STEADTRACK_AI_ENABLED 当前为关闭状态（默认关闭）。如需启用，请联系管理员配置环境变量并重启服务。
      </p>
    </div>

    <!-- 加载骨架屏 -->
    <div v-else-if="loading" class="sk-wrap" data-test="ai-topology-loading">
      <div class="kpi-grid">
        <div v-for="idx in 4" :key="idx" class="v3-card sk-card">
          <div class="sk-line" style="width: 42%; height: 12px" />
          <div class="sk-line" style="width: 55%; height: 30px" />
          <div class="sk-line" style="width: 100%; height: 24px" />
        </div>
      </div>
      <div class="v3-card sk-card" style="min-height: 300px">
        <div class="sk-line" style="width: 30%; height: 15px" />
        <div class="sk-line" style="width: 100%; height: 230px" />
      </div>
    </div>

    <!-- 接口失败态（含错误码与请求 ID） -->
    <div v-else-if="error" class="v3-card state-block is-err" data-test="ai-topology-error">
      <div class="state-block__icon"><span class="i-carbon-warning-alt text-[26px]" /></div>
      <h3>执行拓扑数据加载失败</h3>
      <p>{{ error.message }}</p>
      <span v-if="error.code || error.traceId" class="state-block__rid">
        <template v-if="error.code">错误码 {{ error.code }}</template>
        <template v-if="error.code && error.traceId"> · </template>
        <template v-if="error.traceId">请求 ID {{ error.traceId }}</template>
      </span>
      <div class="state-block__actions">
        <button type="button" class="v3-btn is-pri" @click="emit('retry')">重新加载</button>
      </div>
    </div>

    <!-- 空态引导 -->
    <div v-else-if="isEmptyTopology" class="v3-card state-block" data-test="ai-topology-empty">
      <div class="state-block__icon"><span class="i-carbon-network-4 text-[26px]" /></div>
      <h3>还没有执行拓扑数据</h3>
      <p>接入至少一台执行器并触发任务后，这里会实时展示任务 ⇄ 执行器连接与各阶段耗时。</p>
      <div class="state-block__actions">
        <button type="button" class="v3-btn is-pri" @click="emit('open-agents')">
          + 接入执行器
        </button>
      </div>
      <div class="empty-steps">
        <div>
          <b>STEP 1</b>
          在 Agent 池生成一次性接入码并注册执行器
        </div>
        <div>
          <b>STEP 2</b>
          在项目设置或全局配置中开启 AI 自动化与策略
        </div>
        <div>
          <b>STEP 3</b>
          对需求或 Bug 触发 AI 任务，实时观察链路与耗时
        </div>
      </div>
    </div>

    <!-- 正常渲染 -->
    <template v-else>
      <div class="topo-toolbar">
        <span class="topo-live-hint">
          <span class="pulse-dot" aria-hidden="true" />
          实时监控 · 当前 {{ runningJobs.length }} 个执行中，{{ queuedJobs.length }} 个排队中
        </span>
        <SegmentedControl
          :model-value="timeRange"
          :options="timeRangeOptions"
          size="sm"
          role="group"
          aria-label="统计时间范围"
          @update:model-value="onTimeRangeChange"
        />
      </div>

      <!-- 4 张运维 KPI -->
      <div class="kpi-grid" data-test="ai-topology-kpis">
        <div class="v3-card kpi-card" data-test="ai-topo-kpi-executors">
          <div class="kpi-card__lbl">
            <span>在线执行器</span>
            <span class="v3-delta" :class="onlineNodes.length > 0 ? 'is-ok' : 'is-warn'">
              {{ onlineNodes.length }}/{{ nodes.length }} 正常
            </span>
          </div>
          <div class="kpi-card__val">{{ onlineNodes.length }}<small>台</small></div>
          <div class="kpi-bar" aria-hidden="true">
            <i
              :style="{
                width: `${nodes.length > 0 ? Math.round((onlineNodes.length / nodes.length) * 100) : 0}%`,
                background: 'var(--v3-ok)',
              }"
            />
          </div>
          <div class="kpi-foot">{{ offlineCount }} 台离线 · 心跳探活中</div>
        </div>

        <div class="v3-card kpi-card" data-test="ai-topo-kpi-slots">
          <div class="kpi-card__lbl">
            <span>槽位占用率</span>
            <span class="v3-delta" :class="slotUtilization >= 75 ? 'is-warn' : 'is-ok'">
              {{ totalActiveSlots }}/{{ totalOnlineSlots }} 槽位
            </span>
          </div>
          <div class="kpi-card__val">{{ slotUtilization }}<small>%</small></div>
          <div class="kpi-bar" aria-hidden="true">
            <i
              :style="{
                width: `${slotUtilization}%`,
                background: slotUtilization >= 75 ? 'var(--v3-warn)' : 'var(--v3-brand)',
              }"
            />
          </div>
          <div class="kpi-foot">{{ runningJobs.length }} 个任务正在执行中</div>
        </div>

        <div class="v3-card kpi-card" data-test="ai-topo-kpi-duration">
          <div class="kpi-card__lbl">
            <span>平均耗时</span>
            <span class="v3-delta is-info">{{ avgDurationMetrics.sampleCount }} 样本</span>
          </div>
          <div class="kpi-card__val">{{ avgDurationMetrics.text }}</div>
          <SparklineChart
            :values="avgDurationMetrics.sparkValues"
            color="var(--v3-brand)"
            empty-text="有效耗时样本不足 2 条"
          />
        </div>

        <div class="v3-card kpi-card" data-test="ai-topo-kpi-queued">
          <div class="kpi-card__lbl">
            <span>当前排队</span>
            <span class="v3-delta" :class="queuedJobs.length > 0 ? 'is-warn' : 'is-ok'">
              {{ queuedJobs.length > 0 ? '等待槽位' : '无积压' }}
            </span>
          </div>
          <div class="kpi-card__val">{{ queuedJobs.length }}<small>个</small></div>
          <div class="kpi-foot kpi-foot--bottom">
            <button
              type="button"
              class="link-btn"
              data-test="ai-topo-view-queue"
              @click="emit('open-queued')"
            >
              查看队列 →
            </button>
          </div>
        </div>
      </div>

      <!-- 任务 ⇄ 执行器 实时链路拓扑卡（无独立深/浅色切换按钮，完全跟随全局 data-theme） -->
      <section class="v3-card topo-card" data-test="ai-topology-card">
        <header class="topo-head">
          <div>
            <h3>任务 ⇄ 执行器 实时链路</h3>
            <p>
              悬停高亮对应连接；点击或拖动排队任务右侧锚点指派节点；点击连线可取消指派、改派或转移执行器
            </p>
          </div>
          <div class="topo-legend" data-test="ai-topology-legend">
            <span><i class="lg-line is-run" />执行中</span>
            <span><i class="lg-line is-wait" />等待派发</span>
            <span><i class="lg-line is-off" />离线</span>
          </div>
        </header>

        <div
          v-if="actionError"
          class="topo-action-error"
          role="alert"
          data-test="ai-topo-action-error"
        >
          <span>{{ actionError }}</span>
          <button
            type="button"
            class="topo-action-error__close"
            aria-label="关闭错误提示"
            @click="actionError = ''"
          >
            ×
          </button>
        </div>

        <div ref="topoBodyRef" class="topo-body" :class="{ 'is-dragging': Boolean(dragPreviewPath) }">
          <svg
            v-if="svgSize.width > 0 && (hasTopoLinks || Boolean(dragPreviewPath))"
            class="topo-svg"
            :class="{ 'is-focus': isFocused }"
            :viewBox="`0 0 ${svgSize.width} ${svgSize.height}`"
            data-test="ai-topo-svg"
          >
            <!-- 分支连线（单任务直连执行器，或多任务平滑汇入公共汇流点） -->
            <g class="topo-layer-branches">
              <path
                v-for="branch in topoGraph.branches"
                :key="branch.key"
                class="topo-ln"
                :class="[
                  branch.mode === 'waiting' ? 'is-wait' : 'is-run',
                  { 'is-hl': isBranchHighlighted(branch), 'is-merged': branch.merged },
                ]"
                :d="branch.path"
                data-test="ai-topo-branch"
                :data-job-id="branch.jobId"
                :data-exec-key="branch.execKey"
                :data-mode="branch.mode"
                :data-merged="branch.merged ? 'true' : 'false'"
              />
            </g>

            <!-- 多任务同节点公共汇流点与合并主干线 -->
            <g class="topo-layer-trunks">
              <g
                v-for="trunk in topoGraph.trunks"
                :key="trunk.key"
                data-test="ai-topo-trunk-group"
                :data-exec-key="trunk.execKey"
                :data-mode="trunk.mode"
                :data-count="String(trunk.taskCount)"
              >
                <path
                  v-if="trunk.hasRunning"
                  class="topo-ln topo-trunk is-run"
                  :class="{ 'is-hl': isTrunkTrackHighlighted(trunk, 'running') }"
                  :d="trunk.path"
                  data-test="ai-topo-trunk"
                  :data-exec-key="trunk.execKey"
                  data-track="running"
                />
                <path
                  v-if="trunk.hasWaiting"
                  class="topo-ln topo-trunk is-wait"
                  :class="{
                    'is-mixed-overlay': trunk.mode === 'mixed',
                    'is-hl': isTrunkTrackHighlighted(trunk, 'waiting'),
                  }"
                  :d="trunk.path"
                  data-test="ai-topo-trunk"
                  :data-exec-key="trunk.execKey"
                  data-track="waiting"
                />
                <circle
                  class="topo-hub"
                  :class="[`is-${trunk.mode}`, { 'is-hl': isTrunkHighlighted(trunk) }]"
                  :cx="trunk.hubX.toFixed(1)"
                  :cy="trunk.hubY.toFixed(1)"
                  r="4.5"
                  data-test="ai-topo-hub"
                  :data-exec-key="trunk.execKey"
                  :data-count="String(trunk.taskCount)"
                />
              </g>
            </g>

            <!-- 可交互连线命中层（STEADTRACK-82：点击/悬停指派与转移） -->
            <g class="topo-layer-line-hits">
              <path
                v-for="line in topoLines"
                :key="line.path"
                :ref="(el) => setLineHitRef(line.jobId, el)"
                class="topo-ln-hit"
                :d="line.path"
                role="button"
                tabindex="0"
                :aria-label="lineAriaLabel(line)"
                data-test="ai-topo-line-hit"
                :data-job-id="line.jobId"
                :data-job-status="line.jobStatus"
                :data-exec-name="line.execName"
                @mouseenter="onLineMouseEnter(line)"
                @mouseleave="onLineMouseLeave"
                @click.stop="onLineActivate(line)"
                @keydown.enter.prevent="onLineActivate(line)"
                @keydown.space.prevent="onLineActivate(line)"
              >
                <title>
                  {{
                    line.waiting
                      ? '点击取消指派或改派其他执行器'
                      : '点击停止原执行器任务并转移到其他节点'
                  }}
                </title>
              </path>
            </g>

            <!-- 运行中任务流动圆点（沿分支 + 主干完整路径连续流动） -->
            <g class="topo-layer-packets">
              <circle
                v-for="branch in runningBranches"
                :key="`pkt-${branch.key}`"
                class="topo-pkt"
                :class="{ 'is-hl': isBranchHighlighted(branch) }"
                r="3"
                data-test="ai-topo-packet"
                :data-job-id="branch.jobId"
                :data-exec-key="branch.execKey"
              >
                <animateMotion
                  :key="branch.motionPath"
                  :dur="branch.durationSec"
                  repeatCount="indefinite"
                  :path="branch.motionPath"
                />
              </circle>
            </g>

            <!-- 拖拽连线实时虚线预览 -->
            <g
              v-if="dragPreviewPath && dragState"
              class="topo-drag-preview"
              data-test="ai-topo-drag-preview"
              aria-hidden="true"
            >
              <path
                class="topo-drag-ln"
                :class="{
                  'is-valid': dragTargetStatus === 'valid',
                  'is-invalid': dragTargetStatus === 'invalid',
                }"
                :d="dragPreviewPath"
              />
              <circle
                class="topo-drag-dot"
                :class="{
                  'is-valid': dragTargetStatus === 'valid',
                  'is-invalid': dragTargetStatus === 'invalid',
                }"
                :cx="dragState.curX"
                :cy="dragState.curY"
                r="4.5"
              />
            </g>
          </svg>

          <!-- 左列：任务 -->
          <div class="topo-col">
            <div class="topo-col__title">
              <span>执行中任务</span>
              <span>{{ runningJobs.length }}</span>
            </div>
            <div v-if="runningJobs.length === 0" class="topo-empty-col">
              当前暂无执行中的任务
            </div>
            <div
              v-for="job in displayedRunningJobs"
              :key="job.id"
              :ref="(el) => setTaskRef(job.id, el)"
              class="topo-task"
              :class="{
                'is-hl': isTaskHighlighted(job.id),
                'is-unassigned': !taskTargetDisplayFor(job).assigned,
              }"
              data-test="ai-topo-task-node"
              :data-job-id="job.id"
              :data-exec-key="taskTargetDisplayFor(job).execKey ?? ''"
              :data-unassigned="taskTargetDisplayFor(job).assigned ? 'false' : 'true'"
              @mouseenter="hoveredJobId = job.id"
              @mouseleave="hoveredJobId = null"
              @click="emit('select-job', job)"
            >
              <div class="topo-task__top">
                <span class="topo-task__key">{{ job.itemKey }}</span>
                <div class="topo-task__badges">
                  <span class="topo-pill">{{ job.stageLabel || aiStageLabel(job.stage) }}</span>
                  <span
                    v-if="taskTargetDisplayFor(job).badgeText"
                    class="topo-pill is-unassigned"
                    data-test="ai-topo-task-unassigned"
                  >
                    {{ taskTargetDisplayFor(job).badgeText }}
                  </span>
                </div>
              </div>
              <div class="topo-task__title">{{ job.itemTitle || '（未命名）' }}</div>
              <div class="topo-task__bar"><i :style="{ width: `${taskPercent(job)}%` }" /></div>
              <div class="topo-task__sub">
                <span>{{ taskPercent(job) }}% · {{ formatJobElapsed(job) }}</span>
                <span
                  class="topo-task__target"
                  :class="{ 'is-unassigned': !taskTargetDisplayFor(job).assigned }"
                  data-test="ai-topo-task-target"
                >
                  {{ taskTargetDisplayFor(job).label }}
                </span>
              </div>
            </div>

            <div class="topo-col__title topo-col__title--mt">
              <span>排队中任务</span>
              <span>{{ queuedJobs.length }}</span>
            </div>
            <div v-if="queuedJobs.length === 0" class="topo-empty-col">
              当前无排队任务
            </div>
            <div
              v-for="job in displayedQueuedJobs"
              :key="job.id"
              :ref="(el) => setTaskRef(job.id, el)"
              class="topo-task is-wait"
              :class="{
                'is-hl': isTaskHighlighted(job.id) || anchorMenuJobId === job.id,
                'is-unassigned': !taskTargetDisplayFor(job).assigned,
                'is-mutating': isJobMutating(job.id),
              }"
              data-test="ai-topo-task-node"
              :data-job-id="job.id"
              :data-exec-key="taskTargetDisplayFor(job).execKey ?? ''"
              :data-unassigned="taskTargetDisplayFor(job).assigned ? 'false' : 'true'"
              @mouseenter="hoveredJobId = job.id"
              @mouseleave="hoveredJobId = null"
              @click="onTaskCardClick(job)"
            >
              <div class="topo-task__top">
                <span class="topo-task__key">{{ job.itemKey }}</span>
                <div class="topo-task__badges">
                  <span class="topo-pill is-wait">
                    {{ isJobMutating(job.id) ? '更新中…' : '排队' }}
                  </span>
                  <span
                    v-if="taskTargetDisplayFor(job).badgeText"
                    class="topo-pill is-unassigned"
                    data-test="ai-topo-task-unassigned"
                  >
                    {{ taskTargetDisplayFor(job).badgeText }}
                  </span>
                </div>
              </div>
              <div class="topo-task__title">{{ job.itemTitle || '（未命名）' }}</div>
              <div class="topo-task__sub">
                <span>
                  <span data-test="ai-topo-task-assign-label">
                    {{
                      effectiveTargetNodeOf(job)
                        ? `已指派：${effectiveTargetNodeOf(job)}`
                        : '待指派 · 点击或拖动右侧锚点'
                    }}
                  </span>
                  · {{ formatJobElapsed(job) }}
                </span>
                <span
                  class="topo-task__target"
                  :class="{ 'is-unassigned': !taskTargetDisplayFor(job).assigned }"
                  data-test="ai-topo-task-target"
                >
                  {{ taskTargetDisplayFor(job).label }}
                </span>
              </div>
              <!-- 排队任务右侧可交互连接锚点（支持点击菜单 / 键盘操作 / 拖拽连线） -->
              <button
                :ref="(el) => setAnchorRef(job.id, el)"
                type="button"
                class="topo-anchor"
                :class="{
                  'is-assigned': Boolean(effectiveTargetNodeOf(job)),
                  'is-open': anchorMenuJobId === job.id,
                  'is-dragging': dragState?.active && dragState.job.id === job.id,
                }"
                data-test="ai-topo-task-anchor"
                :data-job-id="job.id"
                aria-haspopup="menu"
                :aria-expanded="anchorMenuJobId === job.id"
                :aria-label="anchorAriaLabel(job)"
                :disabled="isJobMutating(job.id)"
                title="点击选择目标执行器，或按住拖动连线指派"
                @mousedown.stop="onAnchorMouseDown(job, $event)"
                @click.stop="onAnchorClick(job)"
              >
                <span class="topo-anchor__dot" aria-hidden="true" />
              </button>
            </div>
          </div>

          <!-- 右列：执行器节点 -->
          <div class="topo-col topo-col--exec">
            <div class="topo-col__title">
              <span>执行器节点</span>
              <span>{{ onlineNodes.length }}/{{ nodes.length }} 在线</span>
            </div>
            <div v-if="nodes.length === 0" class="topo-empty-col">
              尚未注册执行器节点
            </div>
            <div
              v-for="node in nodes"
              :key="node.id"
              :ref="(el) => setExecRef(node.id, el)"
              class="topo-exec"
              :class="{
                'is-off': !isExecutorNodeAssignable(node),
                'is-hl': isExecHighlighted(node.id),
                'is-drop-candidate': isExecDropCandidate(node),
                'is-drop-valid': execDropState(node) === 'valid',
                'is-drop-invalid': execDropState(node) === 'invalid',
              }"
              data-test="ai-topo-exec-node"
              :data-node-id="node.id"
              :data-node-name="node.name"
              :data-exec-id="node.id"
              @mouseenter="hoveredExecKey = node.id"
              @mouseleave="hoveredExecKey = null"
            >
              <div class="topo-exec__top">
                <span class="topo-exec__name">
                  <i
                    class="exec-dot"
                    :class="isExecutorNodeAssignable(node) ? 'is-ok' : 'is-off'"
                    aria-hidden="true"
                  />
                  {{ node.name || node.id }}
                </span>
                <span class="topo-pill" :class="{ 'is-off': !isExecutorNodeAssignable(node) }">
                  {{ executorNodeStatusLabel(node) }}
                </span>
              </div>
              <div class="topo-slots" aria-hidden="true">
                <i
                  v-for="slotIdx in nodeSlotCapacity(node, config)"
                  :key="slotIdx"
                  :class="{ 'is-used': slotIdx <= (node.activeJobs || 0) }"
                />
              </div>
              <div class="topo-exec__sub">
                <span>
                  {{ node.activeJobs || 0 }}/{{ nodeSlotCapacity(node, config) }} 槽位
                  <template v-if="nodeCapabilitiesTags(node).length > 0">
                    · {{ nodeCapabilitiesTags(node).join(' / ') }}
                  </template>
                </span>
                <span>
                  <template v-if="execDropState(node) === 'valid'">
                    <strong class="drop-hint is-ok" data-test="ai-topo-drop-hint">松手即可指派</strong>
                  </template>
                  <template v-else-if="execDropState(node) === 'invalid'">
                    <strong class="drop-hint is-bad" data-test="ai-topo-drop-hint">
                      {{ executorNodeStatusLabel(node) }}，禁止放置
                    </strong>
                  </template>
                  <template v-else>
                    {{
                      node.lastHeartbeatAt
                        ? `心跳 ${formatRelativeTime(node.lastHeartbeatAt)}`
                        : '暂无心跳'
                    }}
                  </template>
                </span>
              </div>
            </div>
          </div>

          <!-- 锚点点击浮层：目标执行器节点选择菜单 -->
          <div
            v-if="anchorMenuJob"
            ref="anchorMenuRef"
            class="topo-float-menu"
            role="menu"
            :aria-label="`为 ${anchorMenuJob.itemKey} 选择执行器节点`"
            :style="{ left: `${anchorMenuPos.left}px`, top: `${anchorMenuPos.top}px` }"
            data-test="ai-topo-anchor-menu"
            @click.stop
            @keydown="onFloatingMenuKeyDown"
          >
            <div class="topo-float-menu__head">
              <div>
                <strong>指派执行器 · {{ anchorMenuJob.itemKey }}</strong>
                <p>选择在线执行器定向派发，离线或禁用节点不可选</p>
              </div>
              <button
                type="button"
                class="topo-float-menu__close"
                aria-label="关闭节点选择菜单"
                @click="closeFloatingMenus()"
              >
                ×
              </button>
            </div>
            <div v-if="nodes.length === 0" class="topo-float-menu__empty">
              当前暂无执行器节点
            </div>
            <ul v-else class="topo-float-menu__list">
              <li v-for="node in nodes" :key="node.id">
                <button
                  type="button"
                  role="menuitem"
                  class="topo-float-option"
                  :class="{
                    'is-current': effectiveTargetNodeOf(anchorMenuJob) === (node.name || node.id),
                    'is-disabled': !isExecutorNodeAssignable(node),
                  }"
                  :disabled="!isExecutorNodeAssignable(node) || isJobMutating(anchorMenuJob.id)"
                  data-test="ai-topo-anchor-option"
                  :data-node-name="node.name"
                  @click="executeAssignNode(anchorMenuJob, node, '拓扑锚点菜单指派')"
                >
                  <span class="topo-float-option__main">
                    <i
                      class="exec-dot"
                      :class="isExecutorNodeAssignable(node) ? 'is-ok' : 'is-off'"
                      aria-hidden="true"
                    />
                    <span class="topo-float-option__name">{{ node.name || node.id }}</span>
                    <span
                      v-if="effectiveTargetNodeOf(anchorMenuJob) === (node.name || node.id)"
                      class="topo-float-badge is-cur"
                    >
                      当前
                    </span>
                  </span>
                  <span class="topo-float-option__meta">
                    <span>{{ executorNodeStatusLabel(node) }}</span>
                    <span>{{ node.activeJobs || 0 }}/{{ nodeSlotCapacity(node, config) }}</span>
                  </span>
                </button>
              </li>
            </ul>
            <div
              v-if="effectiveTargetNodeOf(anchorMenuJob)"
              class="topo-float-menu__foot"
            >
              <button
                type="button"
                class="topo-float-danger"
                data-test="ai-topo-anchor-unassign"
                :disabled="isJobMutating(anchorMenuJob.id)"
                @click="executeUnassignNode(anchorMenuJob)"
              >
                取消指派（解除节点绑定）
              </button>
            </div>
          </div>

          <!-- 点击 QUEUED 连线浮层：取消指派或改派其他节点 -->
          <div
            v-if="lineMenuJob"
            ref="lineMenuRef"
            class="topo-float-menu"
            role="menu"
            :aria-label="`管理 ${lineMenuJob.itemKey} 的节点指派连线`"
            :style="{ left: `${lineMenuPos.left}px`, top: `${lineMenuPos.top}px` }"
            data-test="ai-topo-line-menu"
            @click.stop
            @keydown="onFloatingMenuKeyDown"
          >
            <div class="topo-float-menu__head">
              <div>
                <strong>
                  {{ lineMenuJob.itemKey }} → {{ effectiveTargetNodeOf(lineMenuJob) }}
                </strong>
                <p>排队中任务可解除绑定恢复自动调度，或直接改派节点</p>
              </div>
              <button
                type="button"
                class="topo-float-menu__close"
                aria-label="关闭连线操作菜单"
                @click="closeFloatingMenus()"
              >
                ×
              </button>
            </div>
            <div class="topo-float-menu__actions">
              <button
                type="button"
                class="topo-float-danger"
                data-test="ai-topo-line-unassign"
                :disabled="isJobMutating(lineMenuJob.id)"
                @click="executeUnassignNode(lineMenuJob)"
              >
                取消指派（清空 targetNode 绑定）
              </button>
            </div>
            <div class="topo-float-menu__section-title">改派至其他执行器</div>
            <div v-if="lineMenuOtherNodes.length === 0" class="topo-float-menu__empty">
              暂无其他执行器节点可供改派
            </div>
            <ul v-else class="topo-float-menu__list">
              <li v-for="node in lineMenuOtherNodes" :key="node.id">
                <button
                  type="button"
                  role="menuitem"
                  class="topo-float-option"
                  :class="{ 'is-disabled': !isExecutorNodeAssignable(node) }"
                  :disabled="!isExecutorNodeAssignable(node) || isJobMutating(lineMenuJob.id)"
                  data-test="ai-topo-line-reassign"
                  :data-node-name="node.name"
                  @click="executeAssignNode(lineMenuJob, node, '拓扑连线改派')"
                >
                  <span class="topo-float-option__main">
                    <i
                      class="exec-dot"
                      :class="isExecutorNodeAssignable(node) ? 'is-ok' : 'is-off'"
                      aria-hidden="true"
                    />
                    <span class="topo-float-option__name">{{ node.name || node.id }}</span>
                  </span>
                  <span class="topo-float-option__meta">
                    <span>{{ executorNodeStatusLabel(node) }}</span>
                    <span>{{ node.activeJobs || 0 }}/{{ nodeSlotCapacity(node, config) }}</span>
                  </span>
                </button>
              </li>
            </ul>
          </div>
        </div>
      </section>

      <!-- 底部双栏（1fr : 1.4fr）：各阶段平均耗时 + 实时事件流 -->
      <div class="topo-bottom-grid">
        <section class="v3-card cc" data-test="ai-topo-stage-durations">
          <div class="cc-head">
            <div>
              <h3>各阶段平均耗时</h3>
              <p>基于真实执行耗时定位流水线瓶颈</p>
            </div>
            <span v-if="bottleneckStage" class="v3-tag is-warn">
              瓶颈：{{ bottleneckStage.label }}
            </span>
          </div>
          <div v-if="!hasStageDurations" class="mini-empty">
            暂无可统计的阶段执行耗时数据。
          </div>
          <div v-else class="stage-bars">
            <div v-for="item in stageDurations" :key="item.stage" class="stage-bar-row">
              <span class="stage-bar-row__lbl">{{ item.label }}</span>
              <div class="stage-bar-track">
                <div
                  class="stage-bar-fill"
                  :class="{ 'is-hot': item.isBottleneck }"
                  :style="{
                    width: `${item.sampleCount > 0 ? Math.max(4, Math.round((item.avgMinutes / maxStageMinutes) * 100)) : 0}%`,
                  }"
                />
              </div>
              <span class="stage-bar-row__val">
                {{ item.sampleCount > 0 ? `${item.avgMinutes} min` : '—' }}
              </span>
            </div>
          </div>
        </section>

        <section class="v3-card cc" data-test="ai-topo-realtime-feed">
          <div class="cc-head">
            <div>
              <h3>实时事件流</h3>
              <p>执行器与任务状态的最新上报动态</p>
            </div>
            <span class="v3-live-badge" data-test="ai-topo-live-badge">
              <span class="v3-live-badge__dot" aria-hidden="true" />
              LIVE
            </span>
          </div>
          <div v-if="realtimeFeed.length === 0" class="mini-empty">
            暂无实时事件记录。
          </div>
          <div v-else class="rt-feed">
            <div v-for="entry in realtimeFeed" :key="entry.id" class="rt-feed__row">
              <span class="rt-feed__time">
                {{ entry.timeMs ? formatRelativeTime(new Date(entry.timeMs).toISOString()) : '—' }}
              </span>
              <span class="rt-feed__dot" :class="`is-${entry.tone}`" aria-hidden="true" />
              <span class="rt-feed__text">{{ entry.text }}</span>
              <span class="rt-feed__exec">{{ entry.executor }}</span>
            </div>
          </div>
        </section>
      </div>
    </template>

    <!-- RUNNING 任务停止并转移执行节点二次确认对话框 -->
    <el-dialog
      v-model="transferDialogVisible"
      title="停止原执行器并转移任务节点"
      width="520px"
      :close-on-click-modal="!transferSubmitting"
      :close-on-press-escape="!transferSubmitting"
      :show-close="!transferSubmitting"
      data-test="ai-topo-transfer-dialog"
      @close="closeTransferDialog"
    >
      <div v-if="transferJob" class="transfer-dialog-body">
        <el-alert
          type="warning"
          show-icon
          :closable="false"
          title="高风险操作确认：将请求停止原执行器任务并转移至新执行器"
          :description="`当前任务正在 ${transferCurrentExecutor} 执行中。确认后将向原执行器发送停止信号并取消当前实例，随后在新执行器重新排队执行（适用于原 Agent 订阅额度用完、节点异常等场景）。原节点尚未推送的中间进度将不会自动保留。`"
        />

        <div class="transfer-summary">
          <div>
            <span class="transfer-summary__lbl">目标任务</span>
            <strong>{{ transferJob.itemKey }} · {{ transferJob.itemTitle || '（未命名）' }}</strong>
          </div>
          <div>
            <span class="transfer-summary__lbl">当前执行节点</span>
            <strong class="mono">{{ transferCurrentExecutor }}</strong>
          </div>
        </div>

        <div class="transfer-field">
          <label class="transfer-field__label" for="ai-topo-transfer-target">
            选择目标执行器节点 <span class="req-mark">*</span>
          </label>
          <el-select
            id="ai-topo-transfer-target"
            v-model="transferTargetNode"
            class="transfer-select"
            filterable
            clearable
            value-on-clear=""
            :placeholder="
              transferCandidateNodes.length > 0
                ? '请选择在线执行器节点'
                : '当前暂无其他可用在线执行器节点'
            "
            no-match-text="无匹配项"
            :disabled="transferSubmitting || transferCandidateNodes.length === 0"
            data-test="ai-topo-transfer-target"
          >
            <el-option
              v-for="node in transferCandidateNodes"
              :key="node.id"
              :label="`${node.name || node.id}（在线 · 槽位 ${node.activeJobs || 0}/${nodeSlotCapacity(node, config)}）`"
              :value="node.name || node.id"
            />
          </el-select>
          <p v-if="transferCandidateNodes.length === 0" class="transfer-field__hint is-warn">
            没有其他在线且未禁用的执行器节点可供转移，请先检查 Agent 池节点状态。
          </p>
        </div>

        <div class="transfer-field">
          <label class="transfer-field__label" for="ai-topo-transfer-reason">
            转移原因（选填，最多 500 字）
          </label>
          <textarea
            id="ai-topo-transfer-reason"
            v-model="transferReason"
            class="transfer-textarea"
            rows="3"
            maxlength="500"
            :disabled="transferSubmitting"
            placeholder="例如：原 Agent 订阅额度已用完，切换至备用执行器继续处理"
            data-test="ai-topo-transfer-reason"
          />
        </div>

        <div
          v-if="transferError"
          class="transfer-error"
          role="alert"
          data-test="ai-topo-transfer-error"
        >
          {{ transferError }}
        </div>
      </div>

      <template #footer>
        <div class="transfer-dialog-foot">
          <el-button
            :disabled="transferSubmitting"
            data-test="ai-topo-transfer-cancel"
            @click="closeTransferDialog"
          >
            取消
          </el-button>
          <el-button
            type="warning"
            :loading="transferSubmitting"
            :disabled="!transferTargetNode || transferCandidateNodes.length === 0"
            data-test="ai-topo-transfer-confirm"
            @click="confirmTransferRunningJob"
          >
            确认停止并转移
          </el-button>
        </div>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.topo-panel {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.v3-card {
  background: var(--v3-surface);
  border-radius: var(--v3-r-card);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.cc {
  padding: 18px 20px;
}

.cc-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 12px;
}

.cc-head h3 {
  font-size: 14.5px;
  font-weight: 650;
  color: var(--v3-ink);
}

.cc-head p {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.move-tip {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 12px;
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
  font-size: 12.5px;
}

.move-tip__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
  flex-shrink: 0;
}

.move-tip__text {
  flex: 1;
  min-width: 0;
}

/* 共享 .v3-btn 定义已统一收口至 src/styles/main.css */

.v3-tag {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: 99px;
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}

.v3-tag.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

/* LIVE 胶囊徽标：独立类名，绝不被 8px .dot 覆盖裁切 */
.v3-live-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 24px;
  padding: 0 10px;
  border-radius: 99px;
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
  font-size: 11.5px;
  font-weight: 700;
  letter-spacing: 0.04em;
  white-space: nowrap;
  flex-shrink: 0;
}

.v3-live-badge__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
  animation: topo-pulse 1.8s infinite;
}

@keyframes topo-pulse {
  50% {
    opacity: 0.35;
  }
}

.topo-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.topo-live-hint {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--v3-ink-2);
}

.pulse-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--v3-ok);
  animation: topo-pulse 2s infinite;
}

/* ---------- 4 张运维 KPI ---------- */
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}

.kpi-card {
  padding: 16px 18px 12px;
  display: flex;
  flex-direction: column;
}

.kpi-card__lbl {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12.5px;
  color: var(--v3-ink-3);
}

.kpi-card__val {
  margin-top: 6px;
  font-size: 30px;
  font-weight: 700;
  letter-spacing: -0.03em;
  line-height: 1.15;
  color: var(--v3-ink);
}

.kpi-card__val small {
  margin-left: 3px;
  font-size: 13.5px;
  font-weight: 560;
  color: var(--v3-ink-3);
}

.kpi-bar {
  height: 6px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.08);
  margin-top: 16px;
  overflow: hidden;
}

.kpi-bar i {
  display: block;
  height: 100%;
  border-radius: 99px;
}

.kpi-foot {
  margin-top: 10px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.kpi-foot--bottom {
  margin-top: auto;
  padding-top: 14px;
}

.link-btn {
  border: 0;
  background: none;
  padding: 0;
  color: var(--v3-brand-ink);
  font-weight: 650;
  font-size: 12.5px;
  cursor: pointer;
}

.link-btn:hover {
  text-decoration: underline;
}

.v3-delta {
  font-size: 11.5px;
  font-weight: 650;
  padding: 2px 8px;
  border-radius: 99px;
  white-space: nowrap;
}

.v3-delta.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.v3-delta.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.v3-delta.is-info {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

/* ---------- 拓扑主舞台（通过全局主题令牌自动随 [data-theme="dark"] 切换深色夜空版） ---------- */
.topo-card {
  padding: 20px 24px 24px;
  background: var(--v3-topo-bg);
  color: var(--v3-topo-ink);
  box-shadow: var(--v3-topo-shadow);
}

.topo-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 16px;
}

.topo-head h3 {
  font-size: 15px;
  font-weight: 650;
  color: var(--v3-topo-head-title);
}

.topo-head p {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-topo-head-sub);
}

.topo-legend {
  display: flex;
  align-items: center;
  gap: 14px;
  font-size: 12px;
  color: var(--v3-topo-legend-ink);
  flex-shrink: 0;
}

.lg-line {
  display: inline-block;
  width: 16px;
  height: 0;
  border-top: 2px dashed;
  margin-right: 6px;
  vertical-align: middle;
}

.lg-line.is-run {
  border-top-style: solid;
  border-color: var(--v3-topo-lg-run);
}

.lg-line.is-wait {
  border-top-style: dashed;
  border-color: var(--v3-topo-lg-wait);
}

.lg-line.is-off {
  border-top-style: dashed;
  border-color: var(--v3-topo-lg-off);
}

.topo-body {
  position: relative;
  display: flex;
  justify-content: space-between;
  gap: 24px;
  min-height: 260px;
}

.topo-action-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  margin-bottom: 12px;
  border-radius: 10px;
  background: var(--v3-err-soft);
  color: var(--v3-err);
  font-size: 12.5px;
  font-weight: 560;
}

.topo-action-error__close {
  border: 0;
  background: transparent;
  color: inherit;
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
  padding: 2px 6px;
  border-radius: 6px;
}

.topo-body.is-dragging {
  user-select: none;
  cursor: crosshair;
}

.topo-svg {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  pointer-events: none;
  overflow: visible;
  z-index: 2;
}

.topo-ln {
  fill: none;
  stroke-width: 1.8;
  stroke-linecap: round;
  transition: opacity 0.2s ease, stroke-width 0.2s ease, stroke 0.2s ease;
  pointer-events: none;
}

.topo-ln.is-hl {
  stroke-width: 2.8;
}

.topo-ln-hit {
  fill: none;
  stroke: transparent;
  stroke-width: 16;
  pointer-events: stroke;
  cursor: pointer;
}

.topo-ln-hit:focus-visible {
  outline: none;
  stroke: rgba(91, 75, 214, 0.28);
}

.topo-drag-preview {
  pointer-events: none;
}

.topo-drag-ln {
  fill: none;
  stroke: var(--v3-topo-drag-ln);
  stroke-width: 2.2;
  stroke-dasharray: 5 5;
  animation: topo-flow 0.9s linear infinite;
}

.topo-drag-ln.is-valid {
  stroke: var(--v3-topo-drop-ok-bd);
}

.topo-drag-ln.is-invalid {
  stroke: var(--v3-topo-drop-bad-bd);
}

.topo-drag-dot {
  fill: var(--v3-topo-drag-ln);
}

.topo-drag-dot.is-valid {
  fill: var(--v3-topo-drop-ok-bd);
}

.topo-drag-dot.is-invalid {
  fill: var(--v3-topo-drop-bad-bd);
}

.topo-ln.is-run {
  stroke: var(--v3-topo-ln-run);
}

.topo-ln.is-run.is-hl {
  stroke: var(--v3-topo-ln-run-hl);
  stroke-width: 2.3;
}

.topo-ln.is-wait {
  stroke: var(--v3-topo-ln-wait);
  stroke-dasharray: 4 6;
  animation: topo-flow 1.6s linear infinite;
}

.topo-ln.is-wait.is-hl {
  stroke: var(--v3-topo-ln-wait-hl);
  stroke-width: 2.3;
}

.topo-trunk.is-run {
  stroke-width: 2.4;
}

.topo-trunk.is-run.is-hl {
  stroke-width: 2.8;
}

.topo-trunk.is-wait {
  stroke-width: 2.2;
}

.topo-trunk.is-wait.is-mixed-overlay {
  stroke-width: 1.8;
  stroke-dasharray: 4 6;
}

.topo-trunk.is-wait.is-hl {
  stroke-width: 2.6;
}

@keyframes topo-flow {
  to {
    stroke-dashoffset: -10;
  }
}

.topo-hub {
  fill: var(--v3-topo-hub-bg);
  stroke-width: 2.2;
  transition: opacity 0.2s ease, stroke-width 0.2s ease;
}

.topo-hub.is-running {
  stroke: var(--v3-topo-hub-run);
}

.topo-hub.is-waiting {
  stroke: var(--v3-topo-hub-wait);
}

.topo-hub.is-mixed {
  fill: var(--v3-topo-hub-run);
  stroke: var(--v3-topo-hub-wait);
}

.topo-hub.is-hl {
  stroke-width: 2.8;
}

.topo-pkt {
  fill: var(--v3-topo-pkt-fill);
  filter: var(--v3-topo-pkt-filter);
  pointer-events: none;
}

.topo-svg.is-focus .topo-ln:not(.is-hl),
.topo-svg.is-focus .topo-hub:not(.is-hl) {
  opacity: 0.14;
}

.topo-svg.is-focus .topo-pkt:not(.is-hl) {
  opacity: 0;
}

.topo-body.is-dragging .topo-svg {
  z-index: 4;
}

.topo-col {
  width: 41%;
  position: relative;
  z-index: 3;
  min-width: 0;
}

.topo-col--exec {
  width: 38%;
}

.topo-col__title {
  display: flex;
  justify-content: space-between;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--v3-topo-col-title);
  margin-bottom: 8px;
}

.topo-col__title--mt {
  margin-top: 14px;
}

.topo-empty-col {
  padding: 16px 14px;
  border-radius: 12px;
  font-size: 12px;
  color: var(--v3-topo-empty-ink);
  background: var(--v3-topo-empty-bg);
  border: 1px dashed var(--v3-topo-empty-bd);
}

.topo-task,
.topo-exec {
  position: relative;
  border-radius: 13px;
  background: var(--v3-topo-node-bg);
  box-shadow: inset 0 0 0 1px var(--v3-topo-node-bd);
  transition: background 0.18s ease, box-shadow 0.18s ease;
}

.topo-task {
  padding: 10px 14px;
  margin-bottom: 8px;
  cursor: pointer;
}

.topo-exec {
  padding: 12px 16px;
  margin-bottom: 10px;
}

.topo-task:hover,
.topo-exec:hover,
.topo-task.is-hl,
.topo-exec.is-hl {
  background: var(--v3-topo-node-hl-bg);
  box-shadow: inset 0 0 0 1px var(--v3-topo-node-hl-bd);
}

.topo-task::after,
.topo-exec::before {
  content: '';
  position: absolute;
  top: 50%;
  width: 9px;
  height: 9px;
  margin-top: -4px;
  border-radius: 50%;
  background: var(--v3-brand);
  box-shadow: 0 0 0 3px rgba(91, 75, 214, 0.18);
}

.topo-task::after {
  right: -5px;
}

.topo-exec::before {
  left: -5px;
}

.topo-task.is-wait::after {
  display: none;
}

.topo-task.is-mutating {
  opacity: 0.78;
}

.topo-anchor {
  position: absolute;
  top: 50%;
  right: -11px;
  width: 22px;
  height: 22px;
  margin-top: -11px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: transparent;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: grab;
  z-index: 3;
}

.topo-anchor:active,
.topo-anchor.is-dragging {
  cursor: grabbing;
}

.topo-anchor:disabled {
  cursor: wait;
  opacity: 0.6;
}

.topo-anchor__dot {
  width: 11px;
  height: 11px;
  border-radius: 50%;
  background: var(--v3-topo-anchor-bg);
  box-shadow: 0 0 0 3px var(--v3-topo-anchor-ring);
  transition: transform 0.16s ease, background 0.16s ease, box-shadow 0.16s ease;
}

.topo-anchor:hover .topo-anchor__dot,
.topo-anchor:focus-visible .topo-anchor__dot,
.topo-anchor.is-open .topo-anchor__dot,
.topo-anchor.is-dragging .topo-anchor__dot {
  transform: scale(1.26);
  background: var(--v3-topo-anchor-active-bg);
  box-shadow: 0 0 0 4px var(--v3-topo-anchor-ring);
}

.topo-anchor.is-assigned .topo-anchor__dot {
  background: var(--v3-topo-anchor-active-bg);
}

.topo-task.is-unassigned::after {
  background: var(--v3-topo-unassigned-dot-bg);
  border: 1.5px dashed var(--v3-topo-unassigned-dot-bd);
  box-shadow: none;
}

.topo-task__top,
.topo-exec__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.topo-task__badges {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.topo-task__target {
  font-family: var(--font-mono);
  white-space: nowrap;
}

.topo-task__target.is-unassigned {
  font-family: var(--font-sans);
  font-style: italic;
  opacity: 0.86;
}

.topo-task__key {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-topo-key-ink);
}

.topo-task__title {
  margin-top: 2px;
  font-size: 12.5px;
  font-weight: 560;
  color: var(--v3-topo-title-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.topo-task__sub,
.topo-exec__sub {
  margin-top: 5px;
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 11px;
  color: var(--v3-topo-sub-ink);
}

.topo-task__bar {
  height: 3px;
  border-radius: 3px;
  background: var(--v3-topo-bar-bg);
  margin-top: 7px;
  overflow: hidden;
}

.topo-task__bar i {
  display: block;
  height: 100%;
  border-radius: 3px;
  background: var(--v3-topo-bar-fill);
}

.topo-pill {
  font-size: 11px;
  font-weight: 650;
  padding: 1px 8px;
  border-radius: 99px;
  background: var(--v3-topo-pill-bg);
  color: var(--v3-topo-pill-ink);
  white-space: nowrap;
}

.topo-pill.is-wait {
  background: var(--v3-topo-pill-wait-bg);
  color: var(--v3-topo-pill-wait-ink);
}

.topo-pill.is-off {
  background: var(--v3-topo-pill-off-bg);
  color: var(--v3-topo-pill-off-ink);
}

.topo-pill.is-unassigned {
  background: var(--v3-topo-pill-unassigned-bg);
  color: var(--v3-topo-pill-unassigned-ink);
  box-shadow: inset 0 0 0 1px var(--v3-topo-pill-unassigned-bd);
}

.topo-exec.is-off {
  background: transparent;
  box-shadow: none;
  outline: 1px dashed var(--v3-topo-off-outline);
  outline-offset: -1px;
  opacity: var(--v3-topo-off-opacity);
}

.topo-exec.is-off:hover,
.topo-exec.is-off.is-hl {
  background: var(--v3-topo-node-hl-bg);
  box-shadow: inset 0 0 0 1px var(--v3-topo-node-hl-bd);
  outline: none;
  opacity: 1;
}

.topo-exec.is-drop-candidate {
  box-shadow: inset 0 0 0 1.5px var(--v3-topo-node-hl-bd);
}

.topo-exec.is-drop-valid,
.topo-exec.is-drop-valid:hover {
  background: var(--v3-topo-drop-ok-bg);
  box-shadow: inset 0 0 0 2px var(--v3-topo-drop-ok-bd);
  outline: none;
  opacity: 1;
}

.topo-exec.is-drop-invalid,
.topo-exec.is-off.is-drop-invalid {
  background: var(--v3-topo-drop-bad-bg);
  box-shadow: inset 0 0 0 2px var(--v3-topo-drop-bad-bd);
  outline: none;
  opacity: 1;
  cursor: not-allowed;
}

.drop-hint {
  font-size: 11px;
  font-weight: 650;
}

.drop-hint.is-ok {
  color: var(--v3-topo-drop-ok-bd);
}

.drop-hint.is-bad {
  color: var(--v3-topo-drop-bad-bd);
}

/* ---------- 浮层菜单（锚点指派 & QUEUED 连线管理） ---------- */
.topo-float-menu {
  position: absolute;
  z-index: 12;
  width: 268px;
  padding: 12px;
  border-radius: 12px;
  background: var(--v3-topo-menu-bg);
  color: var(--v3-topo-menu-ink);
  border: 1px solid var(--v3-topo-menu-bd);
  box-shadow: var(--v3-topo-menu-shadow);
}

.topo-float-menu__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
}

.topo-float-menu__head strong {
  display: block;
  font-size: 12.5px;
  font-weight: 650;
  color: var(--v3-topo-menu-ink);
}

.topo-float-menu__head p {
  margin-top: 2px;
  font-size: 11px;
  color: var(--v3-topo-menu-sub);
  line-height: 1.4;
}

.topo-float-menu__close {
  border: 0;
  background: transparent;
  color: var(--v3-topo-menu-sub);
  font-size: 16px;
  line-height: 1;
  padding: 2px 5px;
  border-radius: 6px;
  cursor: pointer;
}

.topo-float-menu__close:hover {
  background: var(--v3-topo-menu-hover);
  color: var(--v3-topo-menu-ink);
}

.topo-float-menu__section-title {
  margin: 10px 0 6px;
  font-size: 11px;
  font-weight: 600;
  color: var(--v3-topo-menu-sub);
}

.topo-float-menu__list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 220px;
  overflow-y: auto;
}

.topo-float-menu__empty {
  padding: 10px 4px;
  font-size: 12px;
  color: var(--v3-topo-menu-sub);
  text-align: center;
}

.topo-float-option {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 9px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--v3-topo-menu-ink);
  font-size: 12px;
  cursor: pointer;
  text-align: left;
  transition: background 0.14s ease;
}

.topo-float-option:hover:not(:disabled),
.topo-float-option:focus-visible:not(:disabled) {
  background: var(--v3-topo-menu-hover);
}

.topo-float-option.is-current {
  background: var(--v3-topo-menu-hover);
}

.topo-float-option:disabled,
.topo-float-option.is-disabled {
  opacity: 0.52;
  cursor: not-allowed;
}

.topo-float-option__main {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.topo-float-option__name {
  font-family: var(--font-mono);
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topo-float-badge {
  font-size: 10px;
  font-weight: 650;
  padding: 1px 6px;
  border-radius: 99px;
}

.topo-float-badge.is-cur {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.topo-float-option__meta {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--v3-topo-menu-sub);
  flex-shrink: 0;
}

.topo-float-menu__foot,
.topo-float-menu__actions {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--v3-topo-menu-bd);
}

.topo-float-menu__actions {
  margin-top: 0;
  padding-top: 0;
  border-top: 0;
}

.topo-float-danger {
  width: 100%;
  padding: 7px 10px;
  border: 1px solid var(--v3-err);
  border-radius: 8px;
  background: var(--v3-err-soft);
  color: var(--v3-err);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: opacity 0.14s ease;
}

.topo-float-danger:hover:not(:disabled) {
  opacity: 0.88;
}

.topo-float-danger:disabled {
  opacity: 0.55;
  cursor: wait;
}

/* ---------- RUNNING 转移确认对话框 ---------- */
.transfer-dialog-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.transfer-summary {
  display: grid;
  grid-template-columns: 1fr auto;
  gap: 10px 16px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--v3-surface-2);
  font-size: 12.5px;
}

.transfer-summary__lbl {
  display: block;
  font-size: 11px;
  color: var(--v3-ink-3);
  margin-bottom: 2px;
}

.transfer-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.transfer-field__label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--v3-ink);
}

.req-mark {
  color: var(--v3-err);
}

.transfer-select {
  width: 100%;
}

.transfer-textarea {
  width: 100%;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--v3-line-2);
  background: var(--v3-surface);
  color: var(--v3-ink);
  font-size: 13px;
  font-family: inherit;
  resize: vertical;
  min-height: 72px;
}

.transfer-field__hint {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.transfer-field__hint.is-warn {
  color: var(--v3-warn);
}

.transfer-error {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--v3-err-soft);
  color: var(--v3-err);
  font-size: 12.5px;
}

.transfer-dialog-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.topo-exec__name {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-family: var(--font-mono);
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-topo-title-ink);
}

.exec-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}

.exec-dot.is-ok {
  background: var(--v3-ok);
}

.exec-dot.is-off {
  background: var(--v3-ink-3);
}

.topo-slots {
  display: flex;
  gap: 4px;
  margin: 10px 0 7px;
}

.topo-slots i {
  flex: 1;
  height: 7px;
  border-radius: 4px;
  background: var(--v3-topo-bar-bg);
}

.topo-slots i.is-used {
  background: var(--v3-topo-bar-fill);
}

/* ---------- 底部双栏（1fr : 1.4fr） ---------- */
.topo-bottom-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.4fr);
  gap: 14px;
}

.stage-bars {
  display: flex;
  flex-direction: column;
  gap: 13px;
}

.stage-bar-row {
  display: grid;
  grid-template-columns: 70px 1fr 64px;
  gap: 12px;
  align-items: center;
  font-size: 12.5px;
  color: var(--v3-ink-2);
}

.stage-bar-track {
  height: 9px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.07);
  overflow: hidden;
}

.stage-bar-fill {
  height: 100%;
  border-radius: 99px;
  background: var(--v3-brand);
}

.stage-bar-fill.is-hot {
  background: var(--v3-warn);
}

.stage-bar-row__val {
  text-align: right;
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-ink);
}

.rt-feed {
  display: flex;
  flex-direction: column;
}

.rt-feed__row {
  display: grid;
  grid-template-columns: 62px 12px minmax(0, 1fr) auto;
  gap: 10px;
  align-items: center;
  padding: 8px 0;
  font-size: 12.5px;
  color: var(--v3-ink);
}

.rt-feed__row + .rt-feed__row {
  box-shadow: 0 -1px 0 var(--v3-line);
}

.rt-feed__time,
.rt-feed__exec {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--v3-ink-3);
  white-space: nowrap;
}

.rt-feed__dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--v3-brand);
}

.rt-feed__dot.is-ok {
  background: var(--v3-ok);
}

.rt-feed__dot.is-err {
  background: var(--v3-err);
}

.rt-feed__dot.is-warn {
  background: var(--v3-warn);
}

.rt-feed__text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* ---------- 骨架 / 空态 / 错误态 ---------- */
.mini-empty {
  padding: 28px 12px;
  text-align: center;
  font-size: 13px;
  color: var(--v3-ink-3);
}

.sk-wrap {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.sk-card {
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.sk-line {
  border-radius: 8px;
  background: linear-gradient(
    90deg,
    rgba(var(--v3-rgb), 0.06),
    rgba(var(--v3-rgb), 0.12),
    rgba(var(--v3-rgb), 0.06)
  );
  background-size: 220% 100%;
  animation: topo-shim 1.3s linear infinite;
}

@keyframes topo-shim {
  from {
    background-position: 120% 0;
  }
  to {
    background-position: -120% 0;
  }
}

.state-block {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  padding: 48px 24px;
  gap: 10px;
}

.state-block__icon {
  width: 60px;
  height: 60px;
  border-radius: 18px;
  display: grid;
  place-items: center;
  background: var(--v3-brand-soft);
  color: var(--v3-brand);
}

.state-block.is-err .state-block__icon {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.state-block.is-off .state-block__icon {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

.state-block h3 {
  font-size: 17px;
  font-weight: 650;
  color: var(--v3-ink);
}

.state-block p {
  font-size: 13px;
  color: var(--v3-ink-3);
  max-width: 470px;
}

.state-block__rid {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--v3-ink-3);
  background: rgba(var(--v3-rgb), 0.06);
  padding: 2px 10px;
  border-radius: 99px;
}

.state-block__actions {
  margin-top: 6px;
}

.empty-steps {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
  width: 100%;
  max-width: 760px;
  margin-top: 16px;
  text-align: left;
}

.empty-steps > div {
  padding: 14px 16px;
  border-radius: 14px;
  background: var(--v3-surface-2);
  font-size: 12.5px;
  color: var(--v3-ink-2);
}

.empty-steps b {
  display: block;
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-brand-ink);
  margin-bottom: 4px;
}

@media (max-width: 1180px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .topo-bottom-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 760px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
  }

  .kpi-card__val {
    font-size: 24px;
  }

  .topo-card {
    padding: 16px 14px 18px;
  }

  .topo-head {
    flex-direction: column;
  }

  .topo-legend,
  .topo-svg,
  .topo-task::after,
  .topo-exec::before {
    display: none;
  }

  .topo-body {
    flex-direction: column;
    min-height: 0;
  }

  .topo-col,
  .topo-col--exec {
    width: 100%;
  }

  .topo-anchor {
    right: 8px;
  }

  .rt-feed__row {
    grid-template-columns: 56px 10px minmax(0, 1fr);
  }

  .rt-feed__exec {
    display: none;
  }

  .empty-steps {
    grid-template-columns: 1fr;
  }
}
</style>
