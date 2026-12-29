// SPDX-License-Identifier: MIT
/**
 * 工作台 Dashboard 与 AI 自动化执行拓扑的聚合计算纯函数（STEADTRACK-59）。
 *
 * 所有计算均严格基于后端现有接口返回的真实数据；无数据时返回明确空值/零值，
 * 不得编造历史趋势或虚假指标。
 */
import {
  AI_STAGE_LABELS,
  AI_STAGE_ORDER,
  type AiExecutorNode,
  type AiGlobalConfig,
  type AiJob,
  type AiJobStatus,
  type AiStage,
} from '@/api/ai'
import { ApiError } from '@/api/types'
import { aiJobStatusText, resolveAiErrorMessage } from '@/features/ai/aiFormat'

export type TimeRangeKey = 'today' | 'd7' | 'd30'

export const TIME_RANGE_OPTIONS: ReadonlyArray<{ value: TimeRangeKey; label: string; unit: string }> = [
  { value: 'today', label: '今日', unit: '今日 · 每 2 小时' },
  { value: 'd7', label: '近 7 天', unit: '近 7 天 · 每日' },
  { value: 'd30', label: '近 30 天', unit: '近 30 天 · 每日' },
]

/** 高对比度项目色板（搭配纯白文字均满足 WCAG AA >= 4.5:1）。 */
const PROJECT_PALETTE = [
  '#4E3EC4',
  '#0B6F5C',
  '#B64B12',
  '#2055A6',
  '#8C2D5B',
  '#5A4D3E',
] as const

export function projectColorFor(projectKey: string): string {
  const key = projectKey.trim().toUpperCase()
  if (!key) {
    return PROJECT_PALETTE[0]
  }
  let hash = 0
  for (let i = 0; i < key.length; i += 1) {
    hash = (hash * 31 + key.charCodeAt(i)) >>> 0
  }
  return PROJECT_PALETTE[hash % PROJECT_PALETTE.length] ?? PROJECT_PALETTE[0]
}

const SHANGHAI_DATE_FMT = new Intl.DateTimeFormat('en-CA', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
})

const SHANGHAI_HOUR_FMT = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Shanghai',
  hour: '2-digit',
  hour12: false,
})

function shanghaiDayKey(ms: number): string {
  return SHANGHAI_DATE_FMT.format(new Date(ms))
}

function shanghaiHour(ms: number): number {
  const parsed = Number(SHANGHAI_HOUR_FMT.format(new Date(ms)))
  return Number.isFinite(parsed) ? parsed % 24 : 0
}

function jobTimestampMs(job: AiJob): number | null {
  const raw = job.createdAt || job.startedAt || job.updatedAt
  if (!raw) {
    return null
  }
  const ms = new Date(raw).getTime()
  return Number.isNaN(ms) ? null : ms
}

/** 按时间范围过滤可见 AI 任务。 */
export function filterJobsByRange(
  jobs: readonly AiJob[],
  range: TimeRangeKey,
  nowMs: number = Date.now(),
): AiJob[] {
  const todayKey = shanghaiDayKey(nowMs)
  if (range === 'today') {
    return jobs.filter((job) => {
      const ts = jobTimestampMs(job)
      return ts !== null && shanghaiDayKey(ts) === todayKey
    })
  }
  const days = range === 'd7' ? 7 : 30
  const startKey = shanghaiDayKey(nowMs - (days - 1) * 86_400_000)
  return jobs.filter((job) => {
    const ts = jobTimestampMs(job)
    if (ts === null) {
      return false
    }
    const day = shanghaiDayKey(ts)
    return day >= startKey && day <= todayKey
  })
}

export interface ThroughputBucket {
  key: string
  label: string
  done: number
  failed: number
  other: number
  total: number
}

/** 构造吞吐趋势时间桶（仅汇总真实可见任务）。 */
export function buildThroughputBuckets(
  jobs: readonly AiJob[],
  range: TimeRangeKey,
  nowMs: number = Date.now(),
): ThroughputBucket[] {
  const scoped = filterJobsByRange(jobs, range, nowMs)
  if (range === 'today') {
    const buckets: ThroughputBucket[] = Array.from({ length: 12 }, (_, idx) => {
      const hour = String(idx * 2).padStart(2, '0')
      return { key: hour, label: hour, done: 0, failed: 0, other: 0, total: 0 }
    })
    for (const job of scoped) {
      const ts = jobTimestampMs(job)
      if (ts === null) {
        continue
      }
      const bucketIdx = Math.min(11, Math.floor(shanghaiHour(ts) / 2))
      const bucket = buckets[bucketIdx]
      if (!bucket) {
        continue
      }
      bucket.total += 1
      if (job.status === 'SUCCEEDED') {
        bucket.done += 1
      } else if (job.status === 'FAILED') {
        bucket.failed += 1
      } else {
        bucket.other += 1
      }
    }
    return buckets
  }

  const days = range === 'd7' ? 7 : 30
  const buckets: ThroughputBucket[] = []
  const byDay = new Map<string, ThroughputBucket>()
  for (let i = days - 1; i >= 0; i -= 1) {
    const ms = nowMs - i * 86_400_000
    const dayKey = shanghaiDayKey(ms)
    const shortLabel =
      range === 'd7'
        ? dayKey.slice(5)
        : (days - 1 - i) % 5 === 0 || i === 0
          ? dayKey.slice(5)
          : ''
    const bucket: ThroughputBucket = {
      key: dayKey,
      label: shortLabel,
      done: 0,
      failed: 0,
      other: 0,
      total: 0,
    }
    buckets.push(bucket)
    byDay.set(dayKey, bucket)
  }

  for (const job of scoped) {
    const ts = jobTimestampMs(job)
    if (ts === null) {
      continue
    }
    const bucket = byDay.get(shanghaiDayKey(ts))
    if (!bucket) {
      continue
    }
    bucket.total += 1
    if (job.status === 'SUCCEEDED') {
      bucket.done += 1
    } else if (job.status === 'FAILED') {
      bucket.failed += 1
    } else {
      bucket.other += 1
    }
  }
  return buckets
}

export interface SuccessRateMetrics {
  done: number
  failed: number
  sampleCount: number
  rate: number | null
  /** 过滤空时段（done + failed === 0）后的成功率点集，供迷你折线使用。 */
  sparkValues: number[]
}

/** 计算成功率与过滤空时段后的迷你折线序列。 */
export function buildSuccessRateMetrics(buckets: readonly ThroughputBucket[]): SuccessRateMetrics {
  let done = 0
  let failed = 0
  const sparkValues: number[] = []
  for (const bucket of buckets) {
    done += bucket.done
    failed += bucket.failed
    const finished = bucket.done + bucket.failed
    if (finished > 0) {
      sparkValues.push(Math.round((bucket.done / finished) * 1000) / 10)
    }
  }
  const sampleCount = done + failed
  const rate = sampleCount > 0 ? Math.round((done / sampleCount) * 1000) / 10 : null
  return { done, failed, sampleCount, rate, sparkValues }
}

export interface ProjectShareSlice {
  key: string
  label: string
  count: number
  percent: number
  color: string
}

/** 按项目汇总 AI 任务占比（Top 3 + 其他）。 */
export function buildProjectShare(jobs: readonly AiJob[]): ProjectShareSlice[] {
  if (jobs.length === 0) {
    return []
  }
  const counts = new Map<string, { label: string; count: number }>()
  for (const job of jobs) {
    const key = job.projectKey || 'UNKNOWN'
    const current = counts.get(key)
    if (current) {
      current.count += 1
    } else {
      counts.set(key, { label: job.projectName || key, count: 1 })
    }
  }
  const sorted = [...counts.entries()].sort((a, b) => b[1].count - a[1].count)
  const total = jobs.length
  const top = sorted.slice(0, 3).map(([key, item]) => ({
    key,
    label: key,
    count: item.count,
    percent: Math.round((item.count / total) * 100),
    color: projectColorFor(key),
  }))
  const restCount = sorted.slice(3).reduce((sum, [, item]) => sum + item.count, 0)
  if (restCount > 0) {
    const usedPercent = top.reduce((sum, item) => sum + item.percent, 0)
    top.push({
      key: 'OTHER',
      label: '其他',
      count: restCount,
      percent: Math.max(1, 100 - usedPercent),
      color: '#7D766B',
    })
  }
  return top
}

/** 获取任务耗时（秒），无效则返回 null。 */
export function jobElapsedSeconds(job: AiJob, nowMs: number = Date.now()): number | null {
  if (job.elapsedSeconds !== null && job.elapsedSeconds !== undefined && job.elapsedSeconds !== '') {
    const parsed = Number(job.elapsedSeconds)
    if (Number.isFinite(parsed) && parsed >= 0) {
      return parsed
    }
  }
  if (!job.startedAt) {
    return null
  }
  const start = new Date(job.startedAt).getTime()
  if (Number.isNaN(start)) {
    return null
  }
  const end = job.finishedAt ? new Date(job.finishedAt).getTime() : nowMs
  if (Number.isNaN(end) || end < start) {
    return null
  }
  return Math.floor((end - start) / 1000)
}

export interface StageDurationItem {
  stage: AiStage
  label: string
  avgMinutes: number
  sampleCount: number
  isBottleneck: boolean
}

/** 计算各阶段平均耗时（分钟）并标记瓶颈阶段。 */
export function buildStageAvgDurations(
  jobs: readonly AiJob[],
  nowMs: number = Date.now(),
): StageDurationItem[] {
  const grouped = new Map<AiStage, number[]>()
  for (const stage of AI_STAGE_ORDER) {
    grouped.set(stage, [])
  }
  for (const job of jobs) {
    const list = grouped.get(job.stage)
    if (!list) {
      continue
    }
    const seconds = jobElapsedSeconds(job, nowMs)
    if (seconds !== null) {
      list.push(seconds)
    }
  }
  const items = AI_STAGE_ORDER.map((stage) => {
    const samples = grouped.get(stage) ?? []
    const avgSec =
      samples.length > 0 ? samples.reduce((sum, s) => sum + s, 0) / samples.length : 0
    return {
      stage,
      label: AI_STAGE_LABELS[stage],
      avgMinutes: Math.round((avgSec / 60) * 10) / 10,
      sampleCount: samples.length,
      isBottleneck: false,
    }
  })
  const maxMinutes = Math.max(...items.map((item) => item.avgMinutes), 0)
  if (maxMinutes > 0) {
    for (const item of items) {
      if (item.avgMinutes === maxMinutes && item.sampleCount > 0) {
        item.isBottleneck = true
        break
      }
    }
  }
  return items
}

/** 任务紧急度排序权重：失败/人工阻塞 > 待确认合并 > 执行中 > 排队中 > 预检 > 已取消 > 成功。 */
const STATUS_URGENCY_RANK: Record<AiJobStatus, number> = {
  FAILED: 0,
  WAITING_HUMAN: 1,
  WAITING_APPROVAL: 2,
  RUNNING: 3,
  QUEUED: 4,
  PRECHECKING: 5,
  CANCELED: 6,
  SUCCEEDED: 7,
}

export function jobUrgencyRank(status: AiJobStatus): number {
  return STATUS_URGENCY_RANK[status] ?? 9
}

export function sortJobsByUrgency(jobs: readonly AiJob[]): AiJob[] {
  return [...jobs].sort((a, b) => {
    const diff = jobUrgencyRank(a.status) - jobUrgencyRank(b.status)
    if (diff !== 0) {
      return diff
    }
    const ta = jobTimestampMs(a) ?? 0
    const tb = jobTimestampMs(b) ?? 0
    return tb - ta
  })
}

/** 需要人工介入的任务：失败优先、待确认合并次之。 */
export function buildAttentionJobs(jobs: readonly AiJob[]): AiJob[] {
  return sortJobsByUrgency(
    jobs.filter(
      (job) =>
        job.status === 'FAILED' ||
        job.status === 'WAITING_HUMAN' ||
        job.status === 'WAITING_APPROVAL',
    ),
  )
}

export interface TodayProgressMetrics {
  merged: number
  retried: number
  takenOver: number
  pending: number
  handled: number
  total: number
  percent: number | null
}

/** 基于今日可见 AI 任务汇总「今日处理进度」。 */
export function buildTodayProgress(
  jobs: readonly AiJob[],
  nowMs: number = Date.now(),
): TodayProgressMetrics {
  const todayJobs = filterJobsByRange(jobs, 'today', nowMs)
  let merged = 0
  let retried = 0
  let takenOver = 0
  let pending = 0
  for (const job of todayJobs) {
    if (job.status === 'FAILED' || job.status === 'WAITING_APPROVAL') {
      pending += 1
    } else if (job.status === 'WAITING_HUMAN') {
      takenOver += 1
    } else if (job.status === 'SUCCEEDED') {
      merged += 1
    } else if (job.retryCount > 0) {
      retried += 1
    }
  }
  const handled = merged + retried + takenOver
  const total = handled + pending
  const percent = total > 0 ? Math.round((handled / total) * 100) : null
  return { merged, retried, takenOver, pending, handled, total, percent }
}

export type PipelineSegmentState = 'done' | 'current' | 'error' | 'idle'

export interface PipelineProgress {
  step: number
  totalSteps: number
  segments: PipelineSegmentState[]
}

/**
 * 将后端阶段与状态映射为 5 段流水线进度：
 * 1=预检 / 2=AI 开发 / 3=AI 测试 / 4=AI 验收 / 5=AI 发布。
 */
export function jobPipelineProgress(job: Pick<AiJob, 'stage' | 'status'>): PipelineProgress {
  const stageIdx = AI_STAGE_ORDER.indexOf(job.stage)
  const step = job.status === 'PRECHECKING' ? 1 : stageIdx >= 0 ? stageIdx + 2 : 1
  const segments: PipelineSegmentState[] = [1, 2, 3, 4, 5].map((index) => {
    if (job.status === 'SUCCEEDED') {
      return 'done'
    }
    if (index < step) {
      return 'done'
    }
    if (index === step) {
      if (job.status === 'FAILED' || job.status === 'CANCELED') {
        return 'error'
      }
      return 'current'
    }
    return 'idle'
  })
  return { step, totalSteps: 5, segments }
}

/** 推导单个执行器节点的槽位容量上限。 */
export function nodeSlotCapacity(
  node: AiExecutorNode,
  config: AiGlobalConfig | null | undefined,
): number {
  const caps = node.capabilities ?? {}
  for (const key of ['maxConcurrency', 'slots', 'capacity', 'concurrency']) {
    const raw = caps[key]
    const parsed = typeof raw === 'number' ? raw : Number(raw)
    if (Number.isFinite(parsed) && parsed >= 1) {
      return Math.max(Math.floor(parsed), Math.max(0, Number(node.activeJobs) || 0))
    }
  }
  const fallback =
    config?.maxConcurrency ?? config?.executorConfig?.maxGlobalConcurrency ?? 2
  return Math.max(1, Math.floor(fallback), Math.max(0, Number(node.activeJobs) || 0))
}

export interface RealtimeFeedItem {
  id: string
  timeMs: number
  tone: 'ok' | 'err' | 'warn' | 'run'
  text: string
  executor: string
  jobId: string
  itemKey: string
}

/** 从可见任务及其最新事件生成实时事件流（按时间倒序）。 */
export function buildRealtimeFeed(jobs: readonly AiJob[], limit = 8): RealtimeFeedItem[] {
  const items: RealtimeFeedItem[] = []
  for (const job of jobs) {
    const tone: RealtimeFeedItem['tone'] =
      job.status === 'SUCCEEDED'
        ? 'ok'
        : job.status === 'FAILED'
          ? 'err'
          : job.status === 'WAITING_APPROVAL' || job.status === 'WAITING_HUMAN' || job.status === 'QUEUED'
            ? 'warn'
            : 'run'
    const events = job.events ?? []
    const lastEvent = events.length > 0 ? events[events.length - 1] : null
    const timeStr = lastEvent?.createdAt || job.updatedAt || job.startedAt || job.createdAt
    const timeMs = timeStr ? new Date(timeStr).getTime() : 0
    const summary =
      job.eventSummary?.trim() ||
      lastEvent?.message?.trim() ||
      `${job.stageLabel || AI_STAGE_LABELS[job.stage]} · ${aiJobStatusText(job.status)}`
    items.push({
      id: `${job.id}-${lastEvent?.id ?? job.updatedAt}`,
      timeMs: Number.isNaN(timeMs) ? 0 : timeMs,
      tone,
      text: `${job.itemKey} ${summary}`,
      executor: job.leaseOwner || '—',
      jobId: job.id,
      itemKey: job.itemKey,
    })
  }
  return items.sort((a, b) => b.timeMs - a.timeMs).slice(0, limit)
}

export interface ErrorDisplayMeta {
  message: string
  code: number | null
  traceId: string | null
}

/** 从异常对象提取结构化错误信息（用于展示错误码与请求 ID）。 */
export function extractErrorMeta(
  error: unknown,
  fallback = '加载失败，请稍后重试',
): ErrorDisplayMeta {
  if (error instanceof ApiError) {
    return {
      message: resolveAiErrorMessage(error, fallback),
      code: Number.isFinite(error.code) ? error.code : null,
      traceId: error.traceId ?? null,
    }
  }
  return {
    message: resolveAiErrorMessage(error, fallback),
    code: null,
    traceId: null,
  }
}
