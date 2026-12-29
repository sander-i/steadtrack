// SPDX-License-Identifier: MIT
/**
 * 全局 AI 自动化任务池 URL query 与汇总整形（STEADTRACK-34 / STEADTRACK-59 v3.0）。
 *
 * URL query（tab / view / projectKey / itemType / stage / status / q / page / size）是筛选与分页的唯一事实来源；
 * 默认值不写入 URL，非法值回退默认。
 */
import {
  AI_JOB_POOL_VIEWS,
  AI_JOB_STATUS_LABELS,
  AI_STAGE_ORDER,
  type AiJobPoolQuery,
  type AiJobPoolView,
  type AiJobStatus,
  type AiJobSummary,
  type AiJobSummaryQuery,
  type AiStage,
} from '@/api/ai'

export const AI_POOL_PAGE_SIZES = [10, 20, 50, 100] as const
export const DEFAULT_AI_POOL_PAGE_SIZE = 20

export const AI_POOL_ITEM_TYPE_OPTIONS: ReadonlyArray<{ value: string; label: string }> = [
  { value: 'REQUIREMENT', label: '需求' },
  { value: 'BUG', label: 'Bug' },
  { value: 'TASK', label: '任务' },
]

export const AI_POOL_STATUS_OPTIONS: ReadonlyArray<{ value: AiJobStatus; label: string }> = [
  'PRECHECKING',
  'QUEUED',
  'RUNNING',
  'WAITING_APPROVAL',
  'WAITING_HUMAN',
  'SUCCEEDED',
  'FAILED',
  'CANCELED',
].map((status) => ({
  value: status as AiJobStatus,
  label: AI_JOB_STATUS_LABELS[status as AiJobStatus],
}))

export type AiAutomationTab = 'topology' | 'pool' | 'agents' | 'cron' | 'dispatch' | 'global'

export const AI_AUTOMATION_TAB_KEYS: ReadonlyArray<AiAutomationTab> = [
  'topology',
  'pool',
  'agents',
  'cron',
  'dispatch',
  'global',
]

export const DEFAULT_AI_AUTOMATION_TAB: AiAutomationTab = 'topology'

export function isAiAutomationTab(value: string | null | undefined): value is AiAutomationTab {
  return Boolean(value && (AI_AUTOMATION_TAB_KEYS as readonly string[]).includes(value))
}

function hasPoolQueryParams(query: QueryLike): boolean {
  return Boolean(
    firstString(query.view) ||
      firstString(query.projectKey) ||
      firstString(query.itemType) ||
      firstString(query.stage) ||
      firstString(query.status) ||
      firstString(query.q) ||
      firstString(query.page) ||
      firstString(query.size),
  )
}

/**
 * 从 route.query.tab 解析当前 AI 自动化页签；
 * 未显式传 tab 时：如带有任务池筛选/分页参数兼容落到 pool，否则默认落到 topology（执行拓扑）。
 */
export function parseAiAutomationTab(query: QueryLike): AiAutomationTab {
  const raw = firstString(query.tab)?.trim().toLowerCase()
  if (isAiAutomationTab(raw)) {
    return raw
  }
  if (hasPoolQueryParams(query)) {
    return 'pool'
  }
  return DEFAULT_AI_AUTOMATION_TAB
}

export interface AiPoolQueryState {
  view: AiJobPoolView
  /** 项目 key；空串表示全部可见项目。 */
  projectKey: string
  /** REQUIREMENT / BUG / TASK；空串表示全部。 */
  itemType: string
  stage: AiStage | ''
  status: AiJobStatus | ''
  q: string
  page: number
  size: number
}

export const DEFAULT_AI_POOL_QUERY: AiPoolQueryState = {
  view: 'ACTIVE',
  projectKey: '',
  itemType: '',
  stage: '',
  status: '',
  q: '',
  page: 1,
  size: DEFAULT_AI_POOL_PAGE_SIZE,
}

export const AI_POOL_VIEW_OPTIONS = AI_JOB_POOL_VIEWS

/** 任务池 v3.0 语义胶囊：将「活跃处理中」与「历史归档」分离。 */
export type AiPoolPillKey = 'active' | 'approve' | 'failed' | 'running' | 'queued' | 'done'

export function derivePoolPill(state: Pick<AiPoolQueryState, 'view' | 'status'>): AiPoolPillKey {
  if (
    state.view === 'COMPLETED' ||
    state.status === 'SUCCEEDED' ||
    state.status === 'CANCELED'
  ) {
    return 'done'
  }
  if (state.status === 'WAITING_APPROVAL') {
    return 'approve'
  }
  if (state.view === 'EXCEPTION' || state.status === 'FAILED') {
    return 'failed'
  }
  if (
    state.view === 'PROCESSING' ||
    state.status === 'RUNNING' ||
    state.status === 'WAITING_HUMAN'
  ) {
    return 'running'
  }
  if (
    state.view === 'PENDING' ||
    state.status === 'QUEUED' ||
    state.status === 'PRECHECKING'
  ) {
    return 'queued'
  }
  return 'active'
}

export function poolFilterPatchForPill(pill: AiPoolPillKey): Partial<AiPoolQueryState> {
  switch (pill) {
    case 'approve':
      return { view: 'ALL', status: 'WAITING_APPROVAL' }
    case 'failed':
      return { view: 'EXCEPTION', status: '' }
    case 'running':
      return { view: 'PROCESSING', status: '' }
    case 'queued':
      return { view: 'PENDING', status: '' }
    case 'done':
      return { view: 'COMPLETED', status: '' }
    case 'active':
    default:
      return { view: 'ACTIVE', status: '' }
  }
}

type QueryLike = Record<string, unknown>

function firstString(value: unknown): string | undefined {
  if (Array.isArray(value)) {
    const first = value[0]
    return typeof first === 'string' ? first : undefined
  }
  return typeof value === 'string' ? value : undefined
}

function readPositiveInt(value: unknown): number | undefined {
  const text = firstString(value)
  if (!text) {
    return undefined
  }
  const parsed = Number(text)
  return Number.isInteger(parsed) && parsed > 0 ? parsed : undefined
}

export function isAiJobPoolView(value: string | null | undefined): value is AiJobPoolView {
  return AI_JOB_POOL_VIEWS.some((item) => item.value === value)
}

export function isAiItemTypeFilter(value: string): boolean {
  return AI_POOL_ITEM_TYPE_OPTIONS.some((item) => item.value === value)
}

export function isAiStageFilter(value: string | null | undefined): value is AiStage {
  return Boolean(value && (AI_STAGE_ORDER as readonly string[]).includes(value))
}

export function isAiJobStatusFilter(value: string | null | undefined): value is AiJobStatus {
  return Boolean(value && Object.hasOwn(AI_JOB_STATUS_LABELS, value))
}

/** 从 route.query 解析条件；非法值回退默认，不修改 URL。 */
export function parseAiPoolQuery(query: QueryLike): AiPoolQueryState {
  const projectKey = (firstString(query.projectKey)?.trim() ?? '').toUpperCase()

  const rawType = firstString(query.itemType)?.trim().toUpperCase() ?? ''
  const itemType = isAiItemTypeFilter(rawType) ? rawType : ''

  const rawStage = firstString(query.stage)?.trim().toUpperCase() ?? ''
  const stage: AiStage | '' = isAiStageFilter(rawStage) ? rawStage : ''

  const rawStatus = firstString(query.status)?.trim().toUpperCase() ?? ''
  const status: AiJobStatus | '' = isAiJobStatusFilter(rawStatus) ? rawStatus : ''

  const rawView = firstString(query.view)?.trim().toUpperCase()
  const fallbackView: AiJobPoolView = status ? 'ALL' : DEFAULT_AI_POOL_QUERY.view
  const view = isAiJobPoolView(rawView) ? rawView : fallbackView

  const q = (firstString(query.q) ?? '').trim()

  const page = readPositiveInt(query.page) ?? DEFAULT_AI_POOL_QUERY.page
  const rawSize = readPositiveInt(query.size)
  const size =
    rawSize !== undefined && (AI_POOL_PAGE_SIZES as readonly number[]).includes(rawSize)
      ? rawSize
      : DEFAULT_AI_POOL_QUERY.size

  return { view, projectKey, itemType, stage, status, q, page, size }
}

/** 序列化为 URL query：默认值不写入，保持链接简洁。 */
export function serializeAiPoolQuery(
  state: AiPoolQueryState,
  tab?: AiAutomationTab,
): Record<string, string> {
  const query: Record<string, string> = {}
  const implicitView: AiJobPoolView = state.status ? 'ALL' : DEFAULT_AI_POOL_QUERY.view
  if (state.view !== implicitView) {
    query.view = state.view
  }
  if (state.projectKey.trim()) {
    query.projectKey = state.projectKey.trim()
  }
  if (state.itemType) {
    query.itemType = state.itemType
  }
  if (state.stage) {
    query.stage = state.stage
  }
  if (state.status) {
    query.status = state.status
  }
  if (state.q.trim()) {
    query.q = state.q.trim()
  }
  if (state.page !== DEFAULT_AI_POOL_QUERY.page) {
    query.page = String(state.page)
  }
  if (state.size !== DEFAULT_AI_POOL_QUERY.size) {
    query.size = String(state.size)
  }
  const hasPoolParams = Object.keys(query).length > 0
  if (tab && (tab !== DEFAULT_AI_AUTOMATION_TAB || hasPoolParams)) {
    query.tab = tab
  }
  return query
}

export function aiPoolListParams(state: AiPoolQueryState): AiJobPoolQuery {
  return {
    view: state.view,
    projectKey: state.projectKey || undefined,
    itemType: state.itemType || undefined,
    stage: state.stage || undefined,
    status: state.status || undefined,
    q: state.q.trim() || undefined,
    page: state.page,
    size: state.size,
  }
}

export function aiPoolSummaryParams(state: AiPoolQueryState): AiJobSummaryQuery {
  return {
    projectKey: state.projectKey || undefined,
    itemType: state.itemType || undefined,
    stage: state.stage || undefined,
    q: state.q.trim() || undefined,
  }
}

/** 查询键的稳定序列化（忽略 undefined，按固定字段顺序）。 */
export function aiPoolKeyPart(params: object): string {
  const entries = Object.entries(params as Record<string, unknown>).filter(
    ([, value]) => value !== undefined && value !== null && value !== '',
  )
  return JSON.stringify(entries)
}

export interface NormalizedAiJobSummary {
  pending: number
  processing: number
  completed: number
  exception: number
  total: number
  active: number
  waitingApproval: number
}

function toCount(value: number | string | null | undefined): number {
  const num = typeof value === 'number' ? value : Number(value ?? 0)
  return Number.isFinite(num) && num > 0 ? Math.floor(num) : 0
}

/** 汇总计数归一化：后端 Long 可能以字符串返回；缺失 active 时按 pending + processing 回退。 */
export function normalizeAiJobSummary(
  summary: AiJobSummary | null | undefined,
): NormalizedAiJobSummary {
  const pending = toCount(summary?.pending)
  const processing = toCount(summary?.processing)
  const completed = toCount(summary?.completed)
  const exception = toCount(summary?.exception)
  const total = toCount(summary?.total)
  const hasExplicitActive =
    summary?.active !== undefined && summary?.active !== null && summary?.active !== ''
  const active = hasExplicitActive ? toCount(summary?.active) : pending + processing
  const waitingApproval = toCount(summary?.waitingApproval)
  return {
    pending,
    processing,
    completed,
    exception,
    total,
    active,
    waitingApproval,
  }
}

export function aiPoolViewCount(
  summary: NormalizedAiJobSummary,
  view: AiJobPoolView,
): number {
  switch (view) {
    case 'ACTIVE':
      return summary.active
    case 'PENDING':
      return summary.pending
    case 'PROCESSING':
      return summary.processing
    case 'COMPLETED':
      return summary.completed
    case 'EXCEPTION':
      return summary.exception
    default:
      return summary.total
  }
}
