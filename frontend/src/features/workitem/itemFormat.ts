// SPDX-License-Identifier: MIT
/**
 * 工作项展示格式化（UI 说明 §3.3–§3.5、§7.1、§7.4）。
 *
 * 仅放纯函数与只读映射，便于 Vitest 直接覆盖；颜色一律引用 tokens.css 变量。
 */
import type { StateCategory } from '@/api/types'
import type {
  WorkItemEventField,
  WorkItemPriority,
  WorkItemResponse,
  WorkItemSeverity,
  WorkItemType,
} from '@/api/workitems'

export interface ItemTypeMeta {
  label: string
  /** 类型方块内的单字。 */
  short: string
  tone: 'req' | 'bug' | 'task'
}

export const WORK_ITEM_TYPE_META: Record<WorkItemType, ItemTypeMeta> = {
  REQUIREMENT: { label: '需求', short: '需', tone: 'req' },
  BUG: { label: 'Bug', short: 'B', tone: 'bug' },
  TASK: { label: '任务', short: '任', tone: 'task' },
}

export interface PriorityMeta {
  label: string
  /** 信号条亮起格数（1–3）。 */
  bars: number
  tone: 'p0' | 'p1' | 'p2' | 'p3'
}

export const WORK_ITEM_PRIORITY_META: Record<WorkItemPriority, PriorityMeta> = {
  P0: { label: '紧急', bars: 3, tone: 'p0' },
  P1: { label: '高', bars: 2, tone: 'p1' },
  P2: { label: '中', bars: 1, tone: 'p2' },
  P3: { label: '低', bars: 1, tone: 'p3' },
}

export interface SeverityMeta {
  label: string
  tone: WorkItemSeverity
}

export const WORK_ITEM_SEVERITY_META: Record<WorkItemSeverity, SeverityMeta> = {
  blocker: { label: '阻断', tone: 'blocker' },
  critical: { label: '严重', tone: 'critical' },
  major: { label: '一般', tone: 'major' },
  minor: { label: '轻微', tone: 'minor' },
}

export interface StateCategoryMeta {
  label: string
}

/** 类别固定 4 类；列表/详情统一用 pill 呈现。 */
export const STATE_CATEGORY_META: Record<StateCategory, StateCategoryMeta> = {
  todo: { label: '待办' },
  doing: { label: '进行中' },
  done: { label: '已完成' },
  canceled: { label: '已取消' },
}

export const WORK_ITEM_PRIORITY_OPTIONS: ReadonlyArray<{
  value: WorkItemPriority
  label: string
}> = (['P0', 'P1', 'P2', 'P3'] as const).map((value) => ({
  value,
  label: `${value} ${WORK_ITEM_PRIORITY_META[value].label}`,
}))

export const WORK_ITEM_SEVERITY_OPTIONS: ReadonlyArray<{
  value: WorkItemSeverity
  label: string
}> = (['blocker', 'critical', 'major', 'minor'] as const).map((value) => ({
  value,
  label: WORK_ITEM_SEVERITY_META[value].label,
}))

export const WORK_ITEM_TYPE_OPTIONS: ReadonlyArray<{
  value: WorkItemType
  label: string
  description: string
}> = [
  { value: 'REQUIREMENT', label: '需求', description: '要交付的能力' },
  { value: 'BUG', label: 'Bug', description: '需要修复的缺陷' },
  { value: 'TASK', label: '任务', description: '可执行的子工作' },
]

/** 事件 field → 中文名。 */
export const EVENT_FIELD_LABELS: Record<WorkItemEventField, string> = {
  created: '创建',
  state_id: '状态',
  title: '标题',
  description: '描述',
  priority: '优先级',
  severity: '严重程度',
  assignee_id: '负责人',
  module: '模块',
  labels: '标签',
  estimate_hours: '预估工时',
  start_date: '开始日期',
  due_date: '截止日期',
  affected_scope: '影响范围',
  fix_version: '修复版本',
  parent_id: '父项',
  iteration_id: '迭代',
  milestone_id: '里程碑',
  verification: '验收结论',
  external_link: '外部链接',
  deleted: '删除',
  restored: '恢复',
  stage_effort: '阶段工时',
  stage_effort_rollup: '阶段工时汇总',
}

const EVENT_ACTION_LABELS: Record<WorkItemEventField, string> = {
  created: '创建了工作项',
  state_id: '修改了状态',
  title: '修改了标题',
  description: '修改了描述',
  priority: '修改了优先级',
  severity: '修改了严重程度',
  assignee_id: '修改了负责人',
  module: '修改了模块',
  labels: '修改了标签',
  estimate_hours: '修改了预估工时',
  start_date: '修改了开始日期',
  due_date: '修改了截止日期',
  affected_scope: '修改了影响范围',
  fix_version: '修改了修复版本',
  parent_id: '修改了父项',
  iteration_id: '修改了迭代',
  milestone_id: '修改了里程碑',
  verification: '提交了验收结论',
  external_link: '更新了外部链接',
  deleted: '删除了工作项（软删）',
  restored: '恢复了工作项',
  stage_effort: '调整了阶段工时',
  stage_effort_rollup: '自动汇总了预估工时',
}

/** AI 自动化（STEADTRACK-31）写入的工作项事件；独立映射避免改动既有事件联合类型。 */
const AI_EVENT_FIELD_LABELS: Record<string, string> = {
  ai_precheck: 'AI 预检',
  ai_config_override: '需求级 AI 配置',
  ai_job_created: 'AI 任务',
  ai_subtask_created: 'AI 子任务',
  ai_stage_started: 'AI 阶段开始',
  ai_stage_succeeded: 'AI 阶段完成',
  ai_stage_retry: 'AI 阶段重试',
  ai_stage_failed: 'AI 阶段失败',
  ai_job_lease_expired: 'AI 执行器租约过期',
  ai_stage_timeout: 'AI 阶段超时',
  ai_job_cancel_requested: 'AI 取消请求',
  ai_job_canceled: 'AI 任务取消',
  ai_job_transferred: 'AI 任务节点转移',
  ai_human_takeover: 'AI 人工接管',
  ai_release_waiting_approval: 'AI 发布待确认',
  ai_release_approved: 'AI 发布已确认',
  ai_release_approval_resumed: 'AI 发布继续执行',
  ai_job_bug_linked: 'AI 异常关联 BUG',
  ai_bug_linked: '关联 AI 异常任务',
}

const AI_EVENT_ACTION_LABELS: Record<string, string> = {
  ai_precheck: '执行了 AI 预检',
  ai_config_override: '更新了需求级 AI 自动化覆盖',
  ai_job_created: '创建了 AI 任务',
  ai_subtask_created: '创建了 AI 自动化子任务',
  ai_stage_started: '开始执行 AI 阶段',
  ai_stage_succeeded: 'AI 阶段执行成功',
  ai_stage_retry: 'AI 阶段自动重试',
  ai_stage_failed: 'AI 阶段执行失败',
  ai_job_lease_expired: 'AI 执行器租约过期',
  ai_stage_timeout: 'AI 阶段执行超时',
  ai_job_cancel_requested: '请求取消 AI 任务',
  ai_job_canceled: '取消了 AI 任务',
  ai_job_transferred: '转移了 AI 任务执行节点',
  ai_human_takeover: '人工接管了 AI 任务',
  ai_release_waiting_approval: 'AI 发布等待人工确认',
  ai_release_approved: '确认了 AI 发布合并',
  ai_release_approval_resumed: 'AI 发布继续执行',
  ai_job_bug_linked: '将 AI 异常任务关联至 BUG 修复单',
  ai_bug_linked: '关联了 AI 异常任务',
}

export function isAiEventField(field: string): boolean {
  return field.startsWith('ai_') && field in AI_EVENT_FIELD_LABELS
}

/** 无 diff 的事件（创建/删除/恢复/多数 AI 事件）只显示动作；节点转移保留原节点→目标节点对照。 */
export function eventHasDiff(field: WorkItemEventField | string): boolean {
  if (field === 'created' || field === 'deleted' || field === 'restored') {
    return false
  }
  if (field === 'ai_job_transferred') {
    return true
  }
  return !isAiEventField(field)
}

export function workItemTypeLabel(type: WorkItemType): string {
  return WORK_ITEM_TYPE_META[type]?.label ?? type
}

export function eventFieldLabel(field: WorkItemEventField | string): string {
  return (
    EVENT_FIELD_LABELS[field as WorkItemEventField] ??
    AI_EVENT_FIELD_LABELS[field] ??
    field
  )
}

export function eventActionLabel(field: WorkItemEventField | string): string {
  return (
    EVENT_ACTION_LABELS[field as WorkItemEventField] ??
    AI_EVENT_ACTION_LABELS[field] ??
    `修改了${eventFieldLabel(field)}`
  )
}

export type TimelineTone = 'create' | 'state' | 'done' | 'danger' | 'restored' | 'default'

export function eventTone(
  field: WorkItemEventField | string,
  newValue: string | null | undefined,
  stateCategories: Readonly<Record<string, StateCategory>> = {},
): TimelineTone {
  if (field === 'created') {
    return 'create'
  }
  if (field === 'deleted') {
    return 'danger'
  }
  if (field === 'restored') {
    return 'restored'
  }
  if (field === 'state_id' && newValue) {
    const category = stateCategories[newValue]
    if (category === 'done') {
      return 'done'
    }
    if (category === 'doing') {
      return 'state'
    }
    return 'default'
  }
  if (isAiEventField(field)) {
    if (
      field === 'ai_stage_failed' ||
      field === 'ai_stage_timeout' ||
      field === 'ai_job_lease_expired' ||
      field === 'ai_job_canceled'
    ) {
      return 'danger'
    }
    if (
      field === 'ai_stage_started' ||
      field === 'ai_job_created' ||
      field === 'ai_job_transferred' ||
      field === 'ai_precheck'
    ) {
      return 'state'
    }
    if (field === 'ai_stage_succeeded' || field === 'ai_release_approved') {
      return 'done'
    }
  }
  return 'default'
}

// ---------------------------------------------------------------------------
// 日期 / 工时
// ---------------------------------------------------------------------------

interface DateOnlyParts {
  year: number
  month: number
  day: number
}

const DATE_ONLY_PATTERN = /^(\d{4})-(\d{2})-(\d{2})/

function parseDateOnly(value: string | null | undefined): DateOnlyParts | null {
  if (!value) {
    return null
  }
  const match = DATE_ONLY_PATTERN.exec(value)
  if (!match) {
    return null
  }
  const year = Number(match[1])
  const month = Number(match[2])
  const day = Number(match[3])
  if (month < 1 || month > 12 || day < 1 || day > 31) {
    return null
  }
  return { year, month, day }
}

function shanghaiDateParts(now: Date): DateOnlyParts {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(now)
  const record = Object.fromEntries(parts.map((part) => [part.type, part.value]))
  return {
    year: Number(record.year),
    month: Number(record.month),
    day: Number(record.day),
  }
}

function pad2(value: number): string {
  return String(value).padStart(2, '0')
}

function dateOnlyKey(parts: DateOnlyParts): string {
  return `${parts.year}-${pad2(parts.month)}-${pad2(parts.day)}`
}

/** 日期（YYYY-MM-DD）：当年显示 `M月D日`，跨年显示 `YYYY-MM-DD`。 */
export function formatDateOnly(value: string | null | undefined, now: Date = new Date()): string {
  const parts = parseDateOnly(value)
  if (!parts) {
    return '—'
  }
  if (parts.year === shanghaiDateParts(now).year) {
    return `${parts.month}月${parts.day}日`
  }
  return dateOnlyKey(parts)
}

export {
  formatCount,
  formatDate,
  formatDateTime,
  initialOf,
} from '@/features/project/projectFormat'

/** 预估工时：`8 小时` / `0.5 小时`；空值显示「—」。 */
export function formatEstimateHours(value: number | null | undefined): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return '—'
  }
  const text = Number.isInteger(value)
    ? String(value)
    : value.toFixed(2).replace(/0+$/, '').replace(/\.$/, '')
  return `${text} 小时`
}

function utcDayNumber(parts: DateOnlyParts): number {
  return Date.UTC(parts.year, parts.month - 1, parts.day) / 86_400_000
}

type DueInfo = Pick<WorkItemResponse, 'dueDate' | 'stateCategory'>

/** 逾期：未完成（todo/doing）且截止日早于今天（Asia/Shanghai）。 */
export function isItemOverdue(item: DueInfo | null | undefined, now: Date = new Date()): boolean {
  if (!item || !item.dueDate) {
    return false
  }
  if (item.stateCategory === 'done' || item.stateCategory === 'canceled') {
    return false
  }
  const due = parseDateOnly(item.dueDate)
  if (!due) {
    return false
  }
  return dateOnlyKey(due) < dateOnlyKey(shanghaiDateParts(now))
}

/** 逾期天数：未逾期返回 0。 */
export function overdueDays(item: DueInfo | null | undefined, now: Date = new Date()): number {
  if (!item || !isItemOverdue(item, now) || !item.dueDate) {
    return 0
  }
  const due = parseDateOnly(item.dueDate)
  if (!due) {
    return 0
  }
  return Math.max(0, utcDayNumber(shanghaiDateParts(now)) - utcDayNumber(due))
}

// ---------------------------------------------------------------------------
// 事件值格式化
// ---------------------------------------------------------------------------

export interface EventValueLookups {
  /** stateId → 状态名。 */
  stateNames?: Readonly<Record<string, string>>
  /** userId → 成员昵称。 */
  memberNames?: Readonly<Record<string, string>>
  /** parentId → 父项 itemKey（P4）。 */
  itemKeys?: Readonly<Record<string, string>>
  /** iterationId → 迭代名（M3-2）。 */
  iterationNames?: Readonly<Record<string, string>>
  /** milestoneId → 里程碑名（M3-2）。 */
  milestoneNames?: Readonly<Record<string, string>>
}

function truncate(value: string, max: number): string {
  return value.length > max ? `${value.slice(0, max)}…` : value
}

function externalLinkEntryLabel(entry: unknown): string {
  if (!entry || typeof entry !== 'object') {
    return ''
  }
  const record = entry as Record<string, unknown>
  if (typeof record.url === 'string' && record.url) {
    return record.url
  }
  return typeof record.externalId === 'string' ? record.externalId : ''
}

/** 外部链接事件载荷：`{added:[...], removed:[...]}` → 可读纯文本，解析失败时安全截断。 */
function formatExternalLinkEventValue(value: string): string {
  let parsed: unknown
  try {
    parsed = JSON.parse(value)
  } catch {
    return truncate(value, 120)
  }
  if (!parsed || typeof parsed !== 'object') {
    return truncate(value, 120)
  }
  const record = parsed as Record<string, unknown>
  const describe = (key: 'added' | 'removed', verb: string): string => {
    const entries = Array.isArray(record[key]) ? record[key] : []
    const labels = entries.map(externalLinkEntryLabel).filter(Boolean)
    return labels.length > 0 ? `${verb} ${labels.join('、')}` : ''
  }
  const parts = [describe('added', '新增'), describe('removed', '移除')].filter(Boolean)
  return parts.length > 0 ? truncate(parts.join('；'), 160) : truncate(value, 120)
}

/** 事件旧值 / 新值 → 可读文本；空值统一「—」。 */
export function formatEventValue(
  field: WorkItemEventField,
  value: string | null | undefined,
  lookups: EventValueLookups = {},
): string {
  if (value === null || value === undefined || value === '') {
    return '—'
  }
  switch (field) {
    case 'state_id':
      return lookups.stateNames?.[value] ?? value
    case 'assignee_id':
      return lookups.memberNames?.[value] ?? value
    case 'parent_id':
      return lookups.itemKeys?.[value] ?? value
    case 'iteration_id':
      return lookups.iterationNames?.[value] ?? value
    case 'milestone_id':
      return lookups.milestoneNames?.[value] ?? value
    case 'priority': {
      const priority = value as WorkItemPriority
      return WORK_ITEM_PRIORITY_META[priority]?.label ?? value
    }
    case 'severity': {
      const severity = value as WorkItemSeverity
      return WORK_ITEM_SEVERITY_META[severity]?.label ?? value
    }
    case 'labels':
      return value
        .split(/[,，]/)
        .map((label) => label.trim())
        .filter(Boolean)
        .join(', ')
    case 'verification':
      return value === 'PASS' ? '通过' : value === 'FAIL' ? '不通过' : value
    case 'external_link':
      return formatExternalLinkEventValue(value)
    case 'estimate_hours':
    case 'stage_effort_rollup': {
      const hours = Number(value)
      return Number.isNaN(hours) ? value : formatEstimateHours(hours)
    }
    case 'start_date':
    case 'due_date':
      return formatDateOnly(value)
    case 'description':
      return truncate(value, 80)
    default:
      return value
  }
}
