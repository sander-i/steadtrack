// SPDX-License-Identifier: MIT
/**
 * 阶段工时的纯展示与校验辅助（STEADTRACK-32）。
 *
 * 汇总口径（开发含自测、自测不重复计入）由服务端计算并返回，前端只展示
 * `totals / effectiveTotals / humanTotals / aiTotals`，不重复推导总工时。
 * 本文件只做输入校验、分组展示与提示文案，便于 Vitest 直接覆盖。
 */
import type { ProjectRole } from '@/api/types'
import type {
  StageEffortRecord,
  StageEffortStage,
  StageEffortTotal,
  StageKey,
} from '@/api/stageEfforts'
import { roleAllows } from '@/features/project/projectPermissions'
import { formatEstimateHours } from '@/features/workitem/itemFormat'

export const MAX_STAGE_HOURS = 9999.99
export const MAX_STAGE_NOTE_LENGTH = 512
export const DEFAULT_BUFFER_RATE = 0.3
export const MIN_BUFFER_RATE = 0.2

export const REQUIREMENT_ESTIMATE_TOOLTIP =
  '阶段工时总预估自动汇总，包含开发（含自测），自测不重复计入。'
export const REQUIREMENT_ESTIMATE_HINT = '由阶段工时总预估自动回写'
export const AI_AUTO_TOOLTIP = '由 AI 任务自动回写，不可手工编辑'
export const STAGE_ROLLUP_HINT = '总工时已按开发（含自测）口径汇总，自测不重复计入'

/** 固定 7 阶段顺序。 */
export const STAGE_ORDER: readonly StageKey[] = [
  'REQUIREMENT_REVIEW',
  'REQUIREMENT_ANALYSIS',
  'DEVELOPMENT',
  'SELF_TEST',
  'INTEGRATION_TEST',
  'QUALITY_CHECK',
  'PRODUCT_ACCEPTANCE',
]

export const STAGE_LABELS: Record<StageKey, string> = {
  REQUIREMENT_REVIEW: '需求评审',
  REQUIREMENT_ANALYSIS: '需求系分',
  DEVELOPMENT: '开发',
  SELF_TEST: '自测',
  INTEGRATION_TEST: '联调',
  QUALITY_CHECK: '质量检验',
  PRODUCT_ACCEPTANCE: '产品验收',
}

export function stageLabel(stage: StageKey): string {
  return STAGE_LABELS[stage] ?? stage
}

// ---------------------------------------------------------------------------
// 展示分组：自测嵌入开发分组下
// ---------------------------------------------------------------------------

export interface StageDisplayGroup {
  stage: StageEffortStage
  /** 嵌套在开发分组下的子阶段（自测）。 */
  nested: StageEffortStage[]
}

/**
 * 将服务端固定 7 阶段整理为展示分组：开发 → 自测（嵌套），其余保持原顺序。
 * 只改变展示结构，不合并记录、不重算合计。
 */
export function buildStageDisplayGroups(stages: StageEffortStage[]): StageDisplayGroup[] {
  const byStage = new Map<StageKey, StageEffortStage>()
  for (const stage of stages) {
    byStage.set(stage.stage, stage)
  }
  const groups: StageDisplayGroup[] = []
  for (const key of STAGE_ORDER) {
    if (key === 'SELF_TEST') {
      continue
    }
    const stage = byStage.get(key)
    if (!stage) {
      continue
    }
    const nested =
      key === 'DEVELOPMENT' && byStage.has('SELF_TEST') ? [byStage.get('SELF_TEST')!] : []
    groups.push({ stage, nested })
  }
  // 异常响应兜底：只有自测没有开发时，仍展示自测，避免丢数据。
  if (!byStage.has('DEVELOPMENT') && byStage.has('SELF_TEST')) {
    groups.push({ stage: byStage.get('SELF_TEST')!, nested: [] })
  }
  return groups
}

// ---------------------------------------------------------------------------
// 工时校验（与后端 8003 规则一致）
// ---------------------------------------------------------------------------

function isFiniteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value)
}

/** 最多 2 位小数（按十进制文本判断，避免浮点误差）。 */
export function hasAtMostTwoDecimals(value: number): boolean {
  if (!isFiniteNumber(value)) {
    return false
  }
  return Math.abs(Math.round(value * 100) - value * 100) < 1e-6
}

function round2(value: number): number {
  return Math.round((value + Number.EPSILON) * 100) / 100
}

export function validateStageBaseHours(value: number | null | undefined): string | null {
  if (value === null || value === undefined) {
    return null
  }
  if (!isFiniteNumber(value)) {
    return '基础预估工时必须是数字'
  }
  if (value <= 0) {
    return '基础预估工时必须大于 0'
  }
  if (value > MAX_STAGE_HOURS) {
    return '基础预估工时不能超过 9999.99'
  }
  if (!hasAtMostTwoDecimals(value)) {
    return '基础预估工时最多保留 2 位小数'
  }
  return null
}

/**
 * 基础 / 缓冲成对校验：同时为空表示未预估；同时有值时缓冲不得低于基础 20%，
 * 且总预估（基础 + 缓冲）不得超过 9999.99。
 */
export function validateStageBufferHours(
  base: number | null | undefined,
  buffer: number | null | undefined,
): string | null {
  const hasBase = base !== null && base !== undefined
  const hasBuffer = buffer !== null && buffer !== undefined
  if (!hasBase && !hasBuffer) {
    return null
  }
  if (hasBase && !hasBuffer) {
    return '填写基础预估工时后，必须同时填写缓冲工时'
  }
  if (!hasBase && hasBuffer) {
    return '填写缓冲工时前，请先填写基础预估工时'
  }
  const baseError = validateStageBaseHours(base)
  if (baseError) {
    return baseError
  }
  if (!isFiniteNumber(buffer)) {
    return '缓冲工时必须是数字'
  }
  if (buffer <= 0) {
    return '缓冲工时必须大于 0'
  }
  if (buffer > MAX_STAGE_HOURS) {
    return '缓冲工时不能超过 9999.99'
  }
  if (!hasAtMostTwoDecimals(buffer)) {
    return '缓冲工时最多保留 2 位小数'
  }
  const baseCents = Math.round(base! * 100)
  const bufferCents = Math.round(buffer * 100)
  // buffer >= base * 20%，等价于 buffer * 5 >= base（以分为单位避免浮点误差）。
  if (bufferCents * 5 < baseCents) {
    return '缓冲工时不得低于基础预估工时的 20%'
  }
  const totalCents = baseCents + bufferCents
  if (totalCents > Math.round(MAX_STAGE_HOURS * 100)) {
    return '总预估工时不能超过 9999.99'
  }
  return null
}

export function validateStageActualHours(value: number | null | undefined): string | null {
  if (value === null || value === undefined) {
    return null
  }
  if (!isFiniteNumber(value)) {
    return '实际工时必须是数字'
  }
  if (value < 0) {
    return '实际工时不能为负数'
  }
  if (value > MAX_STAGE_HOURS) {
    return '实际工时不能超过 9999.99'
  }
  if (!hasAtMostTwoDecimals(value)) {
    return '实际工时最多保留 2 位小数'
  }
  return null
}

export function validateStageNote(note: string | null | undefined): string | null {
  if (note === null || note === undefined) {
    return null
  }
  if (note.length > MAX_STAGE_NOTE_LENGTH) {
    return `备注不能超过 ${MAX_STAGE_NOTE_LENGTH} 字`
  }
  return null
}

export interface StageEffortFormValues {
  baseEstimatedHours: number | null
  bufferHours: number | null
  actualHours: number | null
  note: string | null
}

/** 整表校验：返回第一条错误；全部合法返回 null。 */
export function validateStageEffortForm(values: StageEffortFormValues): string | null {
  const baseError = validateStageBaseHours(values.baseEstimatedHours)
  if (baseError) {
    return baseError
  }
  const bufferError = validateStageBufferHours(
    values.baseEstimatedHours,
    values.bufferHours,
  )
  if (bufferError) {
    return bufferError
  }
  const actualError = validateStageActualHours(values.actualHours)
  if (actualError) {
    return actualError
  }
  return validateStageNote(values.note)
}

/** 默认缓冲 = 基础预估 × 30%，四舍五入到 2 位小数（最小 0.01，最大 9999.99）。 */
export function defaultBufferHours(base: number | null | undefined): number | null {
  if (!isFiniteNumber(base) || base <= 0) {
    return null
  }
  const calculated = round2(base * DEFAULT_BUFFER_RATE)
  const minimum = 0.01
  return Math.min(MAX_STAGE_HOURS, Math.max(minimum, calculated))
}

/** 总预估 = 基础 + 缓冲；任一为空返回 null（不伪造 0）。 */
export function totalEstimatedHours(
  base: number | null | undefined,
  buffer: number | null | undefined,
): number | null {
  if (!isFiniteNumber(base) || !isFiniteNumber(buffer)) {
    return null
  }
  return round2(base + buffer)
}

// ---------------------------------------------------------------------------
// 展示辅助
// ---------------------------------------------------------------------------

export function formatHours(value: number | null | undefined): string {
  return formatEstimateHours(value)
}

export function isAiRecord(record: StageEffortRecord): boolean {
  return record.assigneeType === 'AI'
}

export function isHumanRecord(record: StageEffortRecord): boolean {
  return record.assigneeType === 'HUMAN'
}

/** 人工已指派但未填写任何工时：保留指派行并提示「已指派，未填写」。 */
export function isUnfilledHuman(record: StageEffortRecord): boolean {
  return (
    isHumanRecord(record) &&
    record.estimatedHours === null &&
    record.actualHours === null
  )
}

/** AI 排队/执行中且尚无任何工时：只显示状态提示，不生成 0 小时假记录。 */
export function isPendingAi(record: StageEffortRecord): boolean {
  return (
    isAiRecord(record) &&
    record.estimatedHours === null &&
    record.actualHours === null
  )
}

/** 实际超过总预估的小时数；未超预估或任一为空返回 null。 */
export function overEstimateHours(
  estimated: number | null | undefined,
  actual: number | null | undefined,
): number | null {
  if (!isFiniteNumber(estimated) || !isFiniteNumber(actual)) {
    return null
  }
  if (actual <= estimated) {
    return null
  }
  return round2(actual - estimated)
}

export function overEstimateText(record: StageEffortRecord): string | null {
  const exceed = overEstimateHours(record.estimatedHours, record.actualHours)
  return exceed === null ? null : `超出预估 ${formatEstimateHours(exceed)}`
}

/** `N 条记录未填预估 / M 条记录未填实际`；两者都为 0 返回空串。 */
export function missingSummary(total: Pick<
  StageEffortTotal,
  'missingEstimateCount' | 'missingActualCount'
>): string {
  const missingEstimate = total.missingEstimateCount ?? 0
  const missingActual = total.missingActualCount ?? 0
  if (missingEstimate <= 0 && missingActual <= 0) {
    return ''
  }
  return `${missingEstimate} 条记录未填预估 / ${missingActual} 条记录未填实际`
}

/** 全部有效记录数（人工 + AI，不含已移除记录）。 */
export function totalRecordCount(stages: StageEffortStage[]): number {
  return stages.reduce((sum, stage) => sum + stage.records.length, 0)
}

/** 「已填预估 X 条 / 已填实际 Y 条」；仅用于展示，不重算工时合计。 */
export function filledSummary(
  stages: StageEffortStage[],
  totals: Pick<StageEffortTotal, 'missingEstimateCount' | 'missingActualCount'>,
): string {
  const count = totalRecordCount(stages)
  const filledEstimate = Math.max(0, count - (totals.missingEstimateCount ?? 0))
  const filledActual = Math.max(0, count - (totals.missingActualCount ?? 0))
  return `已填预估 ${filledEstimate} 条 / 已填实际 ${filledActual} 条`
}

export function baseBufferText(record: StageEffortRecord): string {
  if (record.baseEstimatedHours === null || record.bufferHours === null) {
    return ''
  }
  return `基础 ${formatEstimateHours(record.baseEstimatedHours)} + 缓冲 ${formatEstimateHours(record.bufferHours)}`
}

export function bufferNoteText(record: StageEffortRecord): string {
  if (record.bufferHours === null) {
    return ''
  }
  return `含缓冲 ${formatEstimateHours(record.bufferHours)}`
}

/** AI 执行者展示：`AI · steadtrack-runner（任务 #123）`；无执行器信息显示 `AI`。 */
export function formatAiExecutor(record: StageEffortRecord): string {
  const raw = record.executorName?.trim() ?? ''
  let name = 'AI'
  if (raw) {
    name = /^AI(\s|·|$)/i.test(raw) ? raw : `AI · ${raw}`
  }
  if (record.aiJobId) {
    name = `${name}（任务 #${record.aiJobId}）`
  }
  return name
}

/**
 * AI 任务详情链接。当前分支尚无 ai_job 路由（由 STEADTRACK-31 接入），
 * 按 `/projects/:projectKey/ai-jobs/:jobId` 约定生成，待 STEADTRACK-31 合入后对齐路由。
 */
export function aiJobHref(projectKey: string, aiJobId: string): string {
  return `/projects/${encodeURIComponent(projectKey)}/ai-jobs/${encodeURIComponent(aiJobId)}`
}

// ---------------------------------------------------------------------------
// 指派选择：去空、去重、排除已在当前阶段的成员
// ---------------------------------------------------------------------------

/**
 * 规范化批量指派选择：去除空白项、重复项，以及当前阶段已有的人工成员。
 * 后端同样幂等去重；前端先去重，避免请求体携带重复 userId。
 */
export function normalizeAssignSelection(
  selectedUserIds: readonly string[],
  existingUserIds: readonly string[],
): string[] {
  const existing = new Set(existingUserIds)
  const seen = new Set<string>()
  const result: string[] = []
  for (const raw of selectedUserIds) {
    const userId = raw.trim()
    if (!userId || existing.has(userId) || seen.has(userId)) {
      continue
    }
    seen.add(userId)
    result.push(userId)
  }
  return result
}

// ---------------------------------------------------------------------------
// 权限（前端 UX 镜像，最终以后端判定为准）
// ---------------------------------------------------------------------------

export interface StageEffortAccessContext {
  role: ProjectRole | null | undefined
  systemAdmin?: boolean
  userId?: string | null
  itemAssigneeId?: string | null
  projectArchived?: boolean
  deleted?: boolean
}

/** 管理员 / 系统管理员 / MANAGE_PROJECT / 当前需求负责人可指派、移除、编辑任意人工记录。 */
export function canManageStageEffort(context: StageEffortAccessContext): boolean {
  const {
    role,
    systemAdmin = false,
    userId,
    itemAssigneeId,
    projectArchived = false,
    deleted = false,
  } = context
  if (projectArchived || deleted) {
    return false
  }
  if (systemAdmin) {
    return true
  }
  if (roleAllows(role, 'MANAGE_PROJECT')) {
    return true
  }
  return Boolean(userId && itemAssigneeId && userId === itemAssigneeId)
}

/** 人工记录可编辑：管理员/需求负责人/本人，且项目未归档、需求未删除。 */
export function canEditStageRecord(
  record: StageEffortRecord,
  context: StageEffortAccessContext & { canManage: boolean },
): boolean {
  if (context.projectArchived || context.deleted) {
    return false
  }
  if (!isHumanRecord(record)) {
    return false
  }
  if (record.editable || context.canManage) {
    return true
  }
  return Boolean(context.userId && record.userId && context.userId === record.userId)
}

/** 人工记录可移除：仅管理角色，AI 记录不可移除。 */
export function canRemoveStageRecord(
  record: StageEffortRecord,
  context: StageEffortAccessContext & { canManage: boolean },
): boolean {
  if (!context.canManage || context.projectArchived || context.deleted) {
    return false
  }
  return isHumanRecord(record)
}

/** 只读原因文案；可写时返回空串。 */
export function stageReadOnlyReason(projectArchived: boolean, deleted: boolean): string {
  if (projectArchived) {
    return '项目已归档，阶段工时与指派只读。'
  }
  if (deleted) {
    return '需求已删除，阶段工时只读保留，恢复后可继续编辑。'
  }
  return ''
}
