// SPDX-License-Identifier: MIT
/**
 * AI 自动化任务池心跳探活与自动同步判定（STEADTRACK-46）。
 *
 * 将「是否存在活动任务」「探活周期计算」「同步状态文案」「最近同步时间格式化」抽离为无副作用纯函数，
 * 便于与组件解耦并通过 Vitest 完整覆盖边界条件。
 */
import type { AiJob, AiJobPoolView, AiJobStatus } from '@/api/ai'
import type { NormalizedAiJobSummary } from '@/features/ai/aiPoolQuery'

/** 需要高频心跳探活的任务状态：预检中 / 排队中 / 执行中。 */
export const AI_POOL_LIVE_JOB_STATUSES: ReadonlySet<AiJobStatus> = new Set<AiJobStatus>([
  'PRECHECKING',
  'QUEUED',
  'RUNNING',
])

/** 存在活动任务时的最小探活间隔（5 秒）。 */
export const AI_POOL_ACTIVE_POLL_MIN_MS = 5_000

/** 存在活动任务时的最大探活间隔（10 秒）。 */
export const AI_POOL_ACTIVE_POLL_MAX_MS = 10_000

/** 未获取到后端心跳配置时的默认活动任务探活间隔（5 秒）。 */
export const AI_POOL_ACTIVE_POLL_DEFAULT_MS = 5_000

/** 无活动任务时的低频探活间隔（30 秒）。 */
export const AI_POOL_IDLE_POLL_INTERVAL_MS = 30_000

export interface AiPoolLiveContext {
  jobs: readonly Pick<AiJob, 'status'>[]
  detailJob?: Pick<AiJob, 'status'> | null
  summary?: NormalizedAiJobSummary | null
  total?: number
  view?: AiJobPoolView
  hasStatusFilter?: boolean
}

export interface AiPoolPollOptions {
  autoRefreshEnabled: boolean
  isPoolTabActive: boolean
  isPageVisible: boolean
  featureDisabled: boolean
  interactionPaused: boolean
  hasLiveJobs: boolean
  heartbeatIntervalSeconds?: number | null
}

/** 判断任务状态是否属于需要结合心跳高频同步的活动状态。 */
export function isLivePoolJobStatus(status: string | null | undefined): boolean {
  return Boolean(status && AI_POOL_LIVE_JOB_STATUSES.has(status as AiJobStatus))
}

/**
 * 判定任务池当前是否存在活动任务（QUEUED / PRECHECKING / RUNNING）。
 *
 * 1. 当前页列表或已展开的任务详情中存在活动状态 → true；
 * 2. 汇总中存在 pending（后端仅含 PRECHECKING / QUEUED）→ true；
 * 3. 汇总中存在 processing（后端含 RUNNING / WAITING_APPROVAL / WAITING_HUMAN）：
 *    若当前页已在 ALL 视图无状态筛选且覆盖全部任务但未见活动状态，则仅剩等待人工确认项 → false；
 *    否则保守视为存在后台执行中的活动任务 → true。
 */
export function hasLivePoolJobs(context: AiPoolLiveContext): boolean {
  if (context.jobs.some((job) => isLivePoolJobStatus(job.status))) {
    return true
  }
  if (context.detailJob && isLivePoolJobStatus(context.detailJob.status)) {
    return true
  }
  const summary = context.summary
  if (!summary) {
    return false
  }
  if (summary.pending > 0) {
    return true
  }
  if (summary.processing > 0) {
    const view = context.view ?? 'ALL'
    const total = Math.max(0, context.total ?? 0)
    const coversAllInScope =
      view === 'ALL' && !context.hasStatusFilter && context.jobs.length >= total && total > 0
    return !coversAllInScope
  }
  return false
}

/**
 * 结合后端执行器心跳周期计算活动任务探活间隔，并夹紧到 5–10 秒区间（整秒）。
 * 默认取半个心跳周期，既能及时感知心跳/状态变化，又避免过于频繁请求。
 */
export function resolveHeartbeatProbeIntervalMs(
  heartbeatIntervalSeconds: number | null | undefined,
): number {
  if (
    typeof heartbeatIntervalSeconds !== 'number' ||
    !Number.isFinite(heartbeatIntervalSeconds) ||
    heartbeatIntervalSeconds <= 0
  ) {
    return AI_POOL_ACTIVE_POLL_DEFAULT_MS
  }
  const halfSeconds = Math.floor(heartbeatIntervalSeconds / 2)
  const rawMs = halfSeconds * 1000
  return Math.min(AI_POOL_ACTIVE_POLL_MAX_MS, Math.max(AI_POOL_ACTIVE_POLL_MIN_MS, rawMs))
}

/**
 * 计算当前生效的自动刷新周期；返回 null 表示当前应暂停并清理定时器。
 */
export function resolveAiPoolPollIntervalMs(options: AiPoolPollOptions): number | null {
  if (
    !options.autoRefreshEnabled ||
    !options.isPoolTabActive ||
    !options.isPageVisible ||
    options.featureDisabled ||
    options.interactionPaused
  ) {
    return null
  }
  if (options.hasLiveJobs) {
    return resolveHeartbeatProbeIntervalMs(options.heartbeatIntervalSeconds)
  }
  return AI_POOL_IDLE_POLL_INTERVAL_MS
}

/** 格式化最近同步时间：`HH:mm:ss`（Asia/Shanghai）；无效值返回空串。 */
export function formatAiSyncTime(timestampMs: number | null | undefined): string {
  if (typeof timestampMs !== 'number' || !Number.isFinite(timestampMs) || timestampMs <= 0) {
    return ''
  }
  const date = new Date(timestampMs)
  if (Number.isNaN(date.getTime())) {
    return ''
  }
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
  }).formatToParts(date)
  const map = Object.fromEntries(parts.map((part) => [part.type, part.value]))
  const hour = map.hour === '24' ? '00' : (map.hour ?? '00')
  return `${hour}:${map.minute ?? '00'}:${map.second ?? '00'}`
}
