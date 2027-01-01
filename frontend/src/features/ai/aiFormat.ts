// SPDX-License-Identifier: MIT
/**
 * AI 自动化纯展示与判定函数（STEADTRACK-31）。
 *
 * 只放无副作用的映射 / 格式化 / 禁用原因推导，便于 Vitest 直接覆盖。
 */
import {
  AI_JOB_STATUS_LABELS,
  AI_PRECHECK_RESULT_LABELS,
  AI_SOURCE_LABELS,
  AI_STAGE_LABELS,
  AI_STAGE_ORDER,
  aiStageLabel,
  precheckBlockingChecks,
  type AiExecutorNode,
  type AiItemConfig,
  type AiJob,
  type AiJobEvent,
  type AiJobStatus,
  type AiPrecheckCheck,
  type AiPrecheckResultRecord,
  type AiStage,
} from '@/api/ai'
import { ApiError } from '@/api/types'
import { errorMessage } from '@/utils/error'
import { formatDateTime } from '@/features/project/projectFormat'

/** 活动任务详情轮询间隔（需求 §6.2：每 3 秒轮询）。 */
export const AI_POLL_INTERVAL_MS = 3000

/** 全局 AI 自动化页（任务池 / 执行拓扑）自动刷新周期（毫秒）。 */
export const AI_POOL_POLL_INTERVAL_MS = 8000

export type TagTone = 'primary' | 'success' | 'info' | 'warning' | 'danger'

/** Agent 池节点分组：旧协议直连 / REGENT 单 agent 节点 / REGENT 聚合节点。 */
export type AiNodeKind = 'LEGACY' | 'PER_AGENT' | 'AGGREGATE'

export const AI_NODE_KIND_ORDER: readonly AiNodeKind[] = ['LEGACY', 'PER_AGENT', 'AGGREGATE']

export const AI_NODE_KIND_META: Record<
  AiNodeKind,
  { key: string; label: string; description: string; tagClass: string }
> = {
  LEGACY: {
    key: 'legacy',
    label: 'LEGACY',
    description: '旧版执行器直连节点',
    tagClass: 'kind-chip--legacy',
  },
  PER_AGENT: {
    key: 'per-agent',
    label: 'per-agent',
    description: 'REGENT · 每个 agent 独立注册一个节点',
    tagClass: 'kind-chip--per-agent',
  },
  AGGREGATE: {
    key: 'aggregate',
    label: 'aggregate',
    description: 'REGENT · 单个节点聚合多个 agent',
    tagClass: 'kind-chip--aggregate',
  },
}

/** 判定节点形态：REGENT 且 capabilities.agents 非空数组视为 aggregate，否则为 per-agent。 */
export function aiNodeKind(
  node: Pick<AiExecutorNode, 'apiProtocol' | 'capabilities'>,
): AiNodeKind {
  const protocol = String(node.apiProtocol ?? '').trim().toUpperCase()
  if (protocol !== 'REGENT') {
    return 'LEGACY'
  }
  const caps = node.capabilities
  const agents =
    caps && typeof caps === 'object' && !Array.isArray(caps)
      ? (caps as Record<string, unknown>).agents
      : undefined
  return Array.isArray(agents) && agents.length > 0 ? 'AGGREGATE' : 'PER_AGENT'
}

export type StageProgressStatus = AiJobStatus | 'NOT_STARTED' | 'DISABLED'

export interface StageProgressItem {
  stage: AiStage
  label: string
  enabled: boolean
  job: AiJob | null
  status: StageProgressStatus
  statusLabel: string
  tone: TagTone
  startedAt: string | null
  finishedAt: string | null
  elapsedText: string
  executor: string
  retryCount: number
}

/** 耗时：`45 秒` / `2 分 5 秒` / `1 小时 3 分`；无效显示「—」。 */
export function formatAiDuration(seconds: number | string | null | undefined): string {
  if (seconds === null || seconds === undefined || seconds === '') {
    return '—'
  }
  const value = typeof seconds === 'number' ? seconds : Number(seconds)
  if (!Number.isFinite(value)) {
    return '—'
  }
  const total = Math.max(0, Math.floor(value))
  if (total < 60) {
    return `${total} 秒`
  }
  if (total < 3600) {
    const minutes = Math.floor(total / 60)
    const rest = total % 60
    return rest === 0 ? `${minutes} 分钟` : `${minutes} 分 ${rest} 秒`
  }
  const hours = Math.floor(total / 3600)
  const minutes = Math.floor((total % 3600) / 60)
  return minutes === 0 ? `${hours} 小时` : `${hours} 小时 ${minutes} 分`
}

/** 任务耗时：优先后端 elapsedSeconds；运行中或缺失时按开始时间回退计算。 */
export function formatJobElapsed(
  job: Pick<AiJob, 'elapsedSeconds' | 'startedAt' | 'finishedAt'> | null | undefined,
  nowMs: number = Date.now(),
): string {
  if (!job) {
    return '—'
  }
  if (job.elapsedSeconds !== null && job.elapsedSeconds !== undefined && job.elapsedSeconds !== '') {
    return formatAiDuration(job.elapsedSeconds)
  }
  if (!job.startedAt) {
    return '—'
  }
  const start = new Date(job.startedAt).getTime()
  if (Number.isNaN(start)) {
    return '—'
  }
  const end = job.finishedAt ? new Date(job.finishedAt).getTime() : nowMs
  if (Number.isNaN(end)) {
    return '—'
  }
  return formatAiDuration(Math.max(0, Math.floor((end - start) / 1000)))
}

export function aiJobStatusTone(status: string | null | undefined): TagTone {
  switch (status) {
    case 'SUCCEEDED':
      return 'success'
    case 'FAILED':
      return 'danger'
    case 'CANCELED':
      return 'info'
    case 'WAITING_APPROVAL':
    case 'WAITING_HUMAN':
      return 'warning'
    case 'RUNNING':
      return 'primary'
    case 'QUEUED':
    case 'PRECHECKING':
      return 'info'
    default:
      return 'info'
  }
}

export function aiJobStatusText(status: string | null | undefined): string {
  if (status && status in AI_JOB_STATUS_LABELS) {
    return AI_JOB_STATUS_LABELS[status as AiJobStatus]
  }
  return status ?? '—'
}

function jobCreatedAtMs(job: AiJob): number {
  const time = new Date(job.createdAt).getTime()
  return Number.isNaN(time) ? 0 : time
}

/** 取较新的任务（createdAt 优先，其次数字 id）。 */
export function newerJob(left: AiJob | null | undefined, right: AiJob | null | undefined): AiJob | null {
  if (!left) {
    return right ?? null
  }
  if (!right) {
    return left
  }
  const diff = jobCreatedAtMs(left) - jobCreatedAtMs(right)
  if (diff !== 0) {
    return diff >= 0 ? left : right
  }
  return Number(left.id) >= Number(right.id) ? left : right
}

export function latestJobFromList(jobs: readonly AiJob[]): AiJob | null {
  return jobs.reduce<AiJob | null>((latest, job) => newerJob(latest, job), null)
}

/** 最近一次任务：活动任务优先，其次列表最新，最后取各阶段最新中最新。 */
export function latestJobOf(
  config: Pick<AiItemConfig, 'activeJob' | 'latestByStage'> | null | undefined,
  jobs: readonly AiJob[] = [],
): AiJob | null {
  if (!config) {
    return latestJobFromList(jobs)
  }
  if (config.activeJob) {
    return config.activeJob
  }
  const fromStages = Object.values(config.latestByStage ?? {}).reduce<AiJob | null>(
    (latest, job) => newerJob(latest, job ?? null),
    null,
  )
  return newerJob(latestJobFromList(jobs), fromStages)
}

/** 四阶段进度：按固定顺序输出，未开始 / 未启用 / 各任务状态均可直接渲染。 */
export function buildStageProgress(
  config: Pick<AiItemConfig, 'effective' | 'latestByStage'>,
  jobs: readonly AiJob[] = [],
  nowMs: number = Date.now(),
): StageProgressItem[] {
  const enabledStages = new Set(config.effective.stages)
  return AI_STAGE_ORDER.map((stage) => {
    const enabled = enabledStages.has(stage)
    const fromList = jobs.find((job) => job.stage === stage) ?? null
    const job = newerJob(config.latestByStage?.[stage] ?? null, fromList)
    if (!job) {
      return {
        stage,
        label: AI_STAGE_LABELS[stage],
        enabled,
        job: null,
        status: enabled ? 'NOT_STARTED' : 'DISABLED',
        statusLabel: enabled ? '未开始' : '未启用',
        tone: 'info',
        startedAt: null,
        finishedAt: null,
        elapsedText: '—',
        executor: '—',
        retryCount: 0,
      }
    }
    const status: StageProgressStatus = job.status
    return {
      stage,
      label: AI_STAGE_LABELS[stage],
      enabled,
      job,
      status,
      statusLabel: aiJobStatusText(job.status),
      tone: aiJobStatusTone(job.status),
      startedAt: job.startedAt,
      finishedAt: job.finishedAt,
      elapsedText: formatJobElapsed(job, nowMs),
      executor: job.leaseOwner || '—',
      retryCount: job.retryCount ?? 0,
    }
  })
}

export function precheckResultText(
  precheck: Pick<AiPrecheckResultRecord, 'result' | 'stale'> | null | undefined,
): string {
  if (!precheck) {
    return '未预检'
  }
  return precheck.stale
    ? `${AI_PRECHECK_RESULT_LABELS[precheck.result]}（已失效）`
    : AI_PRECHECK_RESULT_LABELS[precheck.result]
}

export function precheckResultTone(
  precheck: Pick<AiPrecheckResultRecord, 'result' | 'stale'> | null | undefined,
): TagTone {
  if (!precheck) {
    return 'info'
  }
  if (precheck.stale) {
    return 'info'
  }
  return precheck.result === 'PASS' ? 'success' : 'danger'
}

export function configSourceText(config: Pick<AiItemConfig, 'effective'>): string {
  return AI_SOURCE_LABELS[config.effective.source] ?? config.effective.source
}

/** 默认开始阶段：优先 AI 开发，否则取已启用顺序中的第一个。 */
export function defaultStartStage(effective: Pick<AiItemConfig['effective'], 'stages'>): AiStage | null {
  const enabled = AI_STAGE_ORDER.filter((stage) => effective.stages.includes(stage))
  return enabled[0] ?? null
}

function firstBlockMessage(precheck: Pick<AiPrecheckResultRecord, 'checks'> | null | undefined): string {
  const blocks = precheckBlockingChecks(precheck)
  return blocks[0]?.message ?? ''
}

export interface TriggerBlockContext {
  itemType: string
  projectArchived: boolean
  terminal: boolean
  config: Pick<
    AiItemConfig,
    'featureEnabled' | 'effective' | 'activeJob' | 'latestPrecheck'
  >
}

/**
 * 触发禁用原因；返回空串表示可以触发。
 * 传入 stage 时额外校验该阶段是否启用；不传时校验至少启用一个阶段。
 */
export function triggerDisabledReason(
  context: TriggerBlockContext,
  stage?: AiStage | null,
): string {
  const { itemType, projectArchived, terminal, config } = context
  if (projectArchived) {
    return '项目已归档，无法触发 AI 自动化'
  }
  if (!config.featureEnabled) {
    return 'AI 自动化功能未启用'
  }
  if (itemType !== 'REQUIREMENT' && itemType !== 'BUG') {
    return '当前类型不支持 AI 自动化'
  }
  if (!config.effective.enabled) {
    if (!config.effective.projectEnabled) {
      return '项目 AI 自动化总开关未开启'
    }
    if (config.effective.itemEnabledOverride === false) {
      return '当前需求已通过需求级覆盖关闭 AI 自动化'
    }
    return 'AI 自动化未启用'
  }
  if (terminal) {
    return '工作项已处于终态，无法触发 AI 自动化'
  }
  if (config.activeJob) {
    return '已有执行中的 AI 任务，请先等待完成或取消'
  }
  if (stage) {
    if (!config.effective.stages.includes(stage)) {
      return `${aiStageLabel(stage)}阶段未启用`
    }
  } else if (config.effective.stages.length === 0) {
    return '未启用任何 AI 阶段'
  }
  const precheck = config.latestPrecheck
  if (precheck && !precheck.stale && precheck.result === 'BLOCK') {
    const message = firstBlockMessage(precheck)
    return message ? `AI 预检未通过：${message}` : 'AI 预检未通过，请先处理阻断原因'
  }
  return ''
}

/** 7010 配置版本冲突：尽量带出当前版本与本次编辑基于的版本。 */
export function configConflictMessage(error: unknown): string {
  if (!(error instanceof ApiError) || error.code !== 7010) {
    return resolveAiErrorMessage(error, 'AI 配置已被他人修改，请刷新后重新编辑')
  }
  const details = error.details
  if (details && typeof details === 'object') {
    const record = details as Record<string, unknown>
    const current = record.currentVersion
    const expected = record.expectedVersion
    if (current !== undefined && expected !== undefined) {
      return `AI 配置已被他人修改（当前版本 ${String(current)}，你基于版本 ${String(expected)} 编辑），请刷新后重新编辑。`
    }
  }
  return 'AI 配置已被他人修改，请刷新后重新编辑。'
}

export function isAiErrorCode(error: unknown, code: number): boolean {
  return error instanceof ApiError && error.code === code
}

export function resolveAiErrorMessage(error: unknown, fallback = '操作失败，请稍后重试'): string {
  if (error instanceof ApiError) {
    return errorMessage(error.code, error.message || fallback)
  }
  if (error instanceof Error && error.message) {
    return error.message
  }
  return fallback
}

/**
 * 从 7002 触发拦截错误 details 中还原预检结果，便于在弹窗内逐条展示阻断原因。
 * details 由后端返回：{ precheckId, result, checks, ruleVersion, stage, changeCategory }。
 */
export function precheckFromTriggerError(error: unknown): AiPrecheckResultRecord | null {
  if (!(error instanceof ApiError) || error.code !== 7002) {
    return null
  }
  const details = error.details
  if (!details || typeof details !== 'object') {
    return null
  }
  const record = details as Record<string, unknown>
  const rawChecks = Array.isArray(record.checks) ? record.checks : []
  const checks: AiPrecheckCheck[] = rawChecks
    .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
    .map((item) => ({
      ruleKey: String(item.ruleKey ?? ''),
      status: item.status === 'BLOCK' ? 'BLOCK' : 'PASS',
      message: String(item.message ?? ''),
      evidence:
        item.evidence && typeof item.evidence === 'object'
          ? (item.evidence as Record<string, unknown>)
          : {},
    }))
  if (checks.length === 0) {
    return null
  }
  return {
    id: record.precheckId === undefined || record.precheckId === null ? null : String(record.precheckId),
    result: 'BLOCK',
    checks,
    ruleVersion: String(record.ruleVersion ?? ''),
    inputSnapshot: {},
    stage: String(record.stage ?? ''),
    changeCategory:
      record.changeCategory === undefined || record.changeCategory === null
        ? null
        : String(record.changeCategory),
    bugSafeConfirmed: null,
    createdAt: null,
    stale: false,
  }
}

/** 事件日志摘要：优先 logTail / log_tail / log / output 字符串字段。 */
export function eventLogTail(event: AiJobEvent | null | undefined): string {
  if (!event?.data) {
    return ''
  }
  for (const key of ['logTail', 'log_tail', 'log', 'output']) {
    const value = event.data[key]
    if (typeof value === 'string' && value.trim()) {
      return value.trim()
    }
  }
  return ''
}

/** 任务结果中的日志摘要（后端 result.logTail）。 */
export function jobLogTail(job: AiJob | null | undefined): string {
  if (!job?.result) {
    return ''
  }
  const value = job.result.logTail
  return typeof value === 'string' ? value.trim() : ''
}

export function jobResultSummary(job: AiJob | null | undefined): string {
  if (!job?.result) {
    return ''
  }
  for (const key of ['summary', 'message', 'latestEvent']) {
    const value = job.result[key]
    if (typeof value === 'string' && value.trim()) {
      return value.trim()
    }
  }
  return ''
}

export function formatAiDateTime(value: string | null | undefined): string {
  return formatDateTime(value)
}

const clockTimeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hourCycle: 'h23',
})

/** 将毫秒时间戳格式化为 Asia/Shanghai 时区的 HH:mm:ss，用于展示最近刷新时刻。 */
export function formatAiClockTime(timestampMs: number | null | undefined): string {
  if (typeof timestampMs !== 'number' || !Number.isFinite(timestampMs) || timestampMs <= 0) {
    return ''
  }
  const formatted = clockTimeFormatter.format(new Date(timestampMs))
  return formatted.startsWith('24:') ? `00${formatted.slice(2)}` : formatted
}

// ---------------------------------------------------------------------------
// 事件时间线展示辅助
// ---------------------------------------------------------------------------

interface AiEventTypeMeta {
  label: string
  tone: TagTone
}

const AI_EVENT_TYPE_META: Record<string, AiEventTypeMeta> = {
  PHASE: { label: '阶段', tone: 'primary' },
  MODEL: { label: '模型', tone: 'primary' },
  TOOL: { label: '工具', tone: 'info' },
  RESULT: { label: '结果', tone: 'success' },
  PROGRESS: { label: '进度', tone: 'info' },
  LOG: { label: '日志', tone: 'info' },
  HEARTBEAT: { label: '心跳', tone: 'info' },
  JOB_CREATED: { label: '任务创建', tone: 'info' },
  STAGE_STARTED: { label: '阶段开始', tone: 'primary' },
  STAGE_SUCCEEDED: { label: '阶段完成', tone: 'success' },
  STAGE_FAILED: { label: '阶段失败', tone: 'danger' },
  STAGE_TIMEOUT: { label: '阶段超时', tone: 'danger' },
  STAGE_WAITING_HUMAN: { label: '等待人工', tone: 'warning' },
  NEXT_STAGE_QUEUED: { label: '下一阶段排队', tone: 'info' },
  RETRY_SCHEDULED: { label: '计划重试', tone: 'warning' },
  LEASE_EXPIRED: { label: '租约过期', tone: 'warning' },
  CANCEL_REQUESTED: { label: '请求取消', tone: 'warning' },
  EXECUTOR_EVENT: { label: '执行器事件', tone: 'info' },
  RELEASE_WAITING_APPROVAL: { label: '等待发布确认', tone: 'warning' },
  RELEASE_APPROVED: { label: '发布已确认', tone: 'success' },
  RELEASE_APPROVAL_RESUMED: { label: '确认后恢复', tone: 'primary' },
  RELEASE_MERGED: { label: '已合并', tone: 'success' },
}

/** 事件类型中文标签；未知类型回退原始类型名。 */
export function eventTypeLabel(eventType: string | null | undefined): string {
  const type = String(eventType ?? '').trim().toUpperCase()
  if (!type) {
    return '事件'
  }
  return AI_EVENT_TYPE_META[type]?.label ?? type
}

export function eventTypeTone(eventType: string | null | undefined): TagTone {
  const type = String(eventType ?? '').trim().toUpperCase()
  return AI_EVENT_TYPE_META[type]?.tone ?? 'info'
}

/** 心跳事件仅用于存活打点，时间线默认折叠，摘要不采用。 */
export function isHeartbeatEvent(
  event: Pick<AiJobEvent, 'eventType' | 'data'> | null | undefined,
): boolean {
  if (!event) {
    return false
  }
  if (String(event.eventType ?? '').trim().toUpperCase() === 'HEARTBEAT') {
    return true
  }
  return Boolean(event.data && event.data.heartbeat === true)
}

export interface AiTimelineGroup {
  key: string
  event: AiJobEvent
  count: number
  firstAt: string | null
  lastAt: string | null
  durationSeconds: number | null
}

/**
 * 合并连续且完全相同的 (eventType, message) 事件。
 * 旧任务反复写入的同一条 PROGRESS 会显示为一行并标注次数与时间跨度。
 */
export function buildTimelineGroups(events: readonly AiJobEvent[]): AiTimelineGroup[] {
  const groups: AiTimelineGroup[] = []
  let previous: { type: string; message: string; source: string; group: AiTimelineGroup } | null =
    null
  events.forEach((event, index) => {
    const type = String(event.eventType ?? '').trim().toUpperCase()
    const message = String(event.message ?? '')
    const source = String(event.source ?? '').trim().toUpperCase()
    if (
      previous &&
      previous.type === type &&
      previous.message === message &&
      previous.source === source
    ) {
      const group = previous.group
      group.count += 1
      group.lastAt = event.createdAt ?? group.lastAt
      const firstMs = group.firstAt ? Date.parse(group.firstAt) : Number.NaN
      const lastMs = event.createdAt ? Date.parse(event.createdAt) : Number.NaN
      if (Number.isFinite(firstMs) && Number.isFinite(lastMs) && lastMs >= firstMs) {
        group.durationSeconds = Math.floor((lastMs - firstMs) / 1000)
      }
      return
    }
    const group: AiTimelineGroup = {
      key: event.id || `${type}-${event.seq ?? index}`,
      event,
      count: 1,
      firstAt: event.createdAt ?? null,
      lastAt: event.createdAt ?? null,
      durationSeconds: null,
    }
    groups.push(group)
    previous = { type, message, source, group }
  })
  return groups
}

/** 事件是否来自 REGENT 执行器上报（source=EXECUTOR）；旧事件无 source 字段返回 false。 */
export function isExecutorEvent(
  event: Pick<AiJobEvent, 'source'> | null | undefined,
): boolean {
  return String(event?.source ?? '').trim().toUpperCase() === 'EXECUTOR'
}

const EXECUTOR_EVENT_META: Record<string, { label: string; icon: string; tone: TagTone }> = {
  STAGE_STARTED: { label: '执行器阶段开始', icon: '▶', tone: 'primary' },
  TOOL_USE: { label: '执行器工具调用', icon: '⚙', tone: 'info' },
  TOOL_RESULT: { label: '执行器工具结果', icon: '✓', tone: 'success' },
  PROGRESS: { label: '执行器进度', icon: '…', tone: 'info' },
  STAGE_FAILED: { label: '执行器阶段失败', icon: '✕', tone: 'danger' },
  LOG: { label: '执行器日志', icon: '≡', tone: 'info' },
}

/** 执行器事件（source=EXECUTOR）的图标与标签，与平台事件区分展示。 */
export function executorEventMeta(eventType: string | null | undefined): {
  label: string
  icon: string
  tone: TagTone
} {
  const type = String(eventType ?? '').trim().toUpperCase()
  return EXECUTOR_EVENT_META[type] ?? { label: '执行器事件', icon: '◆', tone: 'info' }
}

/** 事件相对任务开始时间的秒数；无开始时间或时间无效返回 null。 */
export function eventOffsetSeconds(
  createdAt: string | null | undefined,
  startedAt: string | null | undefined,
): number | null {
  if (!createdAt || !startedAt) {
    return null
  }
  const eventMs = Date.parse(createdAt)
  const startMs = Date.parse(startedAt)
  if (!Number.isFinite(eventMs) || !Number.isFinite(startMs) || eventMs < startMs) {
    return null
  }
  return Math.floor((eventMs - startMs) / 1000)
}

export function formatEventOffset(
  createdAt: string | null | undefined,
  startedAt: string | null | undefined,
): string {
  const seconds = eventOffsetSeconds(createdAt, startedAt)
  return seconds === null ? '' : `+${formatAiDuration(seconds)}`
}

/** 紧凑 token 数：`987` / `12.3k` / `1.25M`。 */
export function formatAiTokens(value: number | null | undefined): string {
  if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) {
    return ''
  }
  const rounded = Math.round(value)
  if (rounded < 1000) {
    return String(rounded)
  }
  if (rounded < 1_000_000) {
    return `${(rounded / 1000).toFixed(1).replace(/\.0$/, '')}k`
  }
  return `${(rounded / 1_000_000).toFixed(2).replace(/\.?0+$/, '')}M`
}

function numericValue(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return value
  }
  if (typeof value === 'string' && value.trim() !== '') {
    const parsed = Number(value)
    if (Number.isFinite(parsed)) {
      return parsed
    }
  }
  return null
}

export interface AiJobLiveStatus {
  model: string
  phaseText: string
  elapsedSeconds: number | null
  elapsedText: string
  tokenText: string
  costUsd: number | null
  costText: string
  toolCount: number
  heartbeatCount: number
  lastEventAt: string | null
  isLive: boolean
}

/** 从事件流提取当前可视化状态：模型 / 最近阶段 / 已用时间 / token / 费用 / 工具调用数。 */
export function aiJobLiveStatus(
  job:
    | (Pick<AiJob, 'events' | 'status' | 'elapsedSeconds' | 'startedAt' | 'finishedAt'> & {
        events: readonly AiJobEvent[]
      })
    | null
    | undefined,
): AiJobLiveStatus {
  const events = job?.events ?? []
  let model = ''
  let phaseText = ''
  let elapsedSeconds: number | null = null
  let inputTokens: number | null = null
  let outputTokens: number | null = null
  let totalTokens: number | null = null
  let costUsd: number | null = null
  let toolCount = 0
  let heartbeatCount = 0
  const toolIds = new Set<string>()
  let lastEventAt: string | null = null

  for (const event of events) {
    const type = String(event.eventType ?? '').trim().toUpperCase()
    const data = event.data ?? {}
    if (isHeartbeatEvent(event)) {
      heartbeatCount += 1
    } else if (event.message) {
      phaseText = event.message
    }
    if (event.createdAt) {
      lastEventAt = event.createdAt
    }
    const eventModel = data.model
    if (typeof eventModel === 'string' && eventModel.trim()) {
      model = eventModel.trim()
    }
    const eventElapsed = numericValue(data.elapsedSeconds)
    if (eventElapsed !== null) {
      elapsedSeconds = Math.max(0, eventElapsed)
    }
    const eventInput = numericValue(data.inputTokens)
    const eventOutput = numericValue(data.outputTokens)
    const eventTotal = numericValue(data.totalTokens)
    if (eventInput !== null || eventOutput !== null || eventTotal !== null) {
      inputTokens = eventInput ?? inputTokens
      outputTokens = eventOutput ?? outputTokens
      totalTokens = eventTotal ?? totalTokens
    }
    const eventCost = numericValue(data.costUsd)
    if (eventCost !== null && eventCost >= 0) {
      costUsd = eventCost
    }
    if (type === 'TOOL') {
      const toolId = typeof data.toolId === 'string' ? data.toolId : ''
      if (toolId) {
        if (!toolIds.has(toolId)) {
          toolIds.add(toolId)
          toolCount += 1
        }
      } else {
        toolCount += 1
      }
    }
  }

  let tokenText = ''
  if (inputTokens !== null || outputTokens !== null) {
    tokenText = `入 ${formatAiTokens(inputTokens ?? 0)} / 出 ${formatAiTokens(outputTokens ?? 0)}`
  } else if (totalTokens !== null && totalTokens > 0) {
    tokenText = formatAiTokens(totalTokens)
  }
  const costText = costUsd !== null && costUsd > 0 ? `$${costUsd.toFixed(4)}` : ''
  const elapsedText =
    elapsedSeconds !== null
      ? formatAiDuration(elapsedSeconds)
      : job
        ? formatJobElapsed(job)
        : '—'
  return {
    model,
    phaseText,
    elapsedSeconds,
    elapsedText,
    tokenText,
    costUsd,
    costText,
    toolCount,
    heartbeatCount,
    lastEventAt,
    isLive: Boolean(job && (job.status === 'RUNNING' || job.status === 'PRECHECKING')),
  }
}
