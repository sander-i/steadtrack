// SPDX-License-Identifier: MIT
/**
 * 联合迭代发布域纯展示、状态流转计算与校验辅助函数。
 *
 * 所有函数无副作用、严禁使用 any，便于 Vitest 单元测试直接覆盖。
 */
import {
  CONFLICT_APPROVAL_STATUS_LABELS,
  DELIVERY_CANDIDATE_STATUS_LABELS,
  JOINT_ITERATION_STATUS_LABELS,
  MANIFEST_REVISION_STATUS_LABELS,
  MEMBER_STATUS_LABELS,
  MERGE_STRATEGY_LABELS,
  PREVIEW_STRATEGY_LABELS,
  PRODUCER_TYPE_LABELS,
  QUEUE_DRIFT_POLICY_LABELS,
  RELEASE_ERROR_CODE_MESSAGES,
  RELEASE_EVENT_TYPE_LABELS,
  RELEASE_RUN_STATUS_LABELS,
  RELEASE_RUN_TYPE_LABELS,
  RISK_LEVEL_LABELS,
  ROLLBACK_MODE_LABELS,
  allowsManifestMutation,
  isActiveJointIterationStatus,
  isTerminalJointIterationStatus,
  type ConflictResolutionResponse,
  type JointIterationDetailResponse,
  type JointIterationStatus,
  type ManifestRevisionStatus,
  type MergeStrategy,
  type PreviewStrategy,
  type ProjectReleasePolicyResponse,
  type QueueDriftPolicy,
  type ReleaseMemberResponse,
  type RiskLevel,
  type UpdateProjectReleasePolicyRequest,
} from '@/api/releases'
import { ApiError } from '@/api/types'
import { formatDateTime } from '@/features/project/projectFormat'
import { errorMessage } from '@/utils/error'

export type ReleaseTagTone = 'primary' | 'success' | 'info' | 'warning' | 'danger'

/** 发布队列自动刷新间隔（毫秒）。 */
export const RELEASE_POLL_INTERVAL_MS = 8000

/** 截取短 SHA，空值返回「—」。 */
export function shortSha(sha: string | null | undefined, length = 7): string {
  const value = sha?.trim()
  if (!value) {
    return '—'
  }
  return value.slice(0, Math.max(1, length))
}

/** 格式化发布时间文本，空值返回「—」。 */
export function formatReleaseDateTime(value: string | null | undefined): string {
  if (!value) {
    return '—'
  }
  return formatDateTime(value)
}

/** 仅接受 http(s) 外链；非法或空值返回空串，避免渲染死链或危险协议。 */
export function safeExternalUrl(raw: unknown): string {
  if (typeof raw !== 'string') {
    return ''
  }
  const value = raw.trim()
  return /^https?:\/\//i.test(value) ? value : ''
}

function gitLabRepoPrefix(mrUrl: string | null | undefined): string {
  const url = safeExternalUrl(mrUrl)
  if (!url) {
    return ''
  }
  const match = url.match(/^(https?:\/\/[^?#]+?)\/-\/merge_requests\//i)
  return match?.[1] ?? url.replace(/\/+$/, '')
}

/** 从 MR 链接与分支名派生 GitLab 分支浏览链接；无 http(s) 地址返回空串。 */
export function deriveGitLabBranchUrl(
  mrUrl: string | null | undefined,
  branchName: string | null | undefined,
): string {
  const prefix = gitLabRepoPrefix(mrUrl)
  const branch = branchName?.trim()
  if (!prefix || !branch) {
    return ''
  }
  return `${prefix}/-/tree/${encodeURI(branch)}`
}

/** 从 MR 链接与提交 SHA 派生 GitLab 提交链接；无 http(s) 地址返回空串。 */
export function deriveGitLabCommitUrl(
  mrUrl: string | null | undefined,
  sha: string | null | undefined,
): string {
  const prefix = gitLabRepoPrefix(mrUrl)
  const commit = sha?.trim()
  if (!prefix || !commit) {
    return ''
  }
  return `${prefix}/-/commit/${encodeURIComponent(commit)}`
}

export interface GitLabPipelineLink {
  status: string
  url: string
}

/**
 * 解析已持久化的验证报告中的 GitLab 流水线信息（validationReport.pipeline / ciJobUrl）。
 * 仅返回后端或执行器上报的真实 URL，不做域名拼接猜测。
 */
export function parseGitLabPipeline(
  report: Record<string, unknown> | null | undefined,
): GitLabPipelineLink | null {
  if (!report || typeof report !== 'object') {
    return null
  }
  const pipeline = report['pipeline']
  let status = ''
  let url = ''
  if (pipeline && typeof pipeline === 'object' && !Array.isArray(pipeline)) {
    const record = pipeline as Record<string, unknown>
    if (typeof record['status'] === 'string') {
      status = record['status'].trim()
    }
    url = safeExternalUrl(record['url'] ?? record['webUrl'] ?? record['web_url'])
  }
  if (!url) {
    url = safeExternalUrl(report['ciJobUrl'])
  }
  if (!status && typeof report['pipelineStatus'] === 'string') {
    status = report['pipelineStatus'].trim()
  }
  if (!url && !status) {
    return null
  }
  return { status, url }
}

export interface GitLabJumpLink {
  label: string
  url: string
}

/**
 * 失败现场直达链接：优先 MR，其次集成分支 / 提交 / pipeline。
 * 所有 URL 均来自已有数据字段或基于 MR 仓库前缀可靠派生；无可用地址返回 null。
 */
export function resolveGitLabFailureLink(input: {
  mrUrl?: string | null
  repoUrl?: string | null
  integrationBranch?: string | null
  integrationHeadSha?: string | null
  pipelineUrl?: string | null
}): GitLabJumpLink | null {
  const mrUrl = safeExternalUrl(input.mrUrl)
  if (mrUrl) {
    return { label: '前往 GitLab 查看 MR 错误现场', url: mrUrl }
  }
  const repoBase = safeExternalUrl(input.repoUrl) || mrUrl
  const branchUrl = deriveGitLabBranchUrl(repoBase, input.integrationBranch)
  if (branchUrl) {
    return { label: '前往 GitLab 查看集成分支', url: branchUrl }
  }
  const commitUrl = deriveGitLabCommitUrl(repoBase, input.integrationHeadSha)
  if (commitUrl) {
    return { label: '前往 GitLab 查看提交', url: commitUrl }
  }
  const pipelineUrl = safeExternalUrl(input.pipelineUrl)
  if (pipelineUrl) {
    return { label: '前往 GitLab 查看流水线', url: pipelineUrl }
  }
  return null
}

/** 表单、比较和查询参数共用短分支名，不将空值转换成展示占位符。 */
export function normalizeBranchName(branch: string | null | undefined): string {
  return branch?.trim().replace(/^refs\/heads\//, '').trim() ?? ''
}

export function formatBranchShortName(branch: string | null | undefined): string {
  return normalizeBranchName(branch) || '—'
}

/** 判断错误是否为指定的发布业务码（9xxx）。 */
export function isReleaseErrorCode(error: unknown, code: number): boolean {
  return error instanceof ApiError && error.code === code
}

/** 统一解析发布域接口错误文案，优先匹配 9xxx 业务错误码。 */
export function resolveReleaseErrorMessage(error: unknown, fallback: string): string {
  if (error instanceof ApiError) {
    if (error.code in RELEASE_ERROR_CODE_MESSAGES) {
      return RELEASE_ERROR_CODE_MESSAGES[error.code] ?? fallback
    }
    return errorMessage(error.code, error.message || fallback)
  }
  if (error instanceof Error && error.message.trim()) {
    return error.message
  }
  return fallback
}

export function jointIterationStatusText(status: string | null | undefined): string {
  if (!status) return '—'
  return (JOINT_ITERATION_STATUS_LABELS as Record<string, string>)[status] ?? status
}

export function jointIterationStatusTone(status: string | null | undefined): ReleaseTagTone {
  switch (status) {
    case 'PUBLISHED':
      return 'success'
    case 'PUBLISHING':
    case 'QUEUED':
      return 'primary'
    case 'FROZEN':
      return 'warning'
    case 'ROLLED_BACK':
    case 'CANCELED':
      return 'info'
    case 'ACTIVE':
      return 'primary'
    case 'DRAFT':
    default:
      return 'info'
  }
}

export function manifestRevisionStatusText(status: string | null | undefined): string {
  if (!status) return '—'
  return (MANIFEST_REVISION_STATUS_LABELS as Record<string, string>)[status] ?? status
}

export function manifestRevisionStatusTone(status: string | null | undefined): ReleaseTagTone {
  switch (status) {
    case 'READY':
    case 'PUBLISHED':
      return 'success'
    case 'CONFLICT':
    case 'VALIDATION_FAILED':
      return 'danger'
    case 'PRECHECKING':
    case 'RESOLVING':
    case 'BUILDING':
    case 'VALIDATING':
      return 'primary'
    case 'FROZEN':
      return 'warning'
    case 'SUPERSEDED':
    case 'CREATED':
    default:
      return 'info'
  }
}

export function riskLevelText(risk: string | null | undefined): string {
  if (!risk) return '待评估'
  return (RISK_LEVEL_LABELS as Record<string, string>)[risk] ?? risk
}

export function riskLevelTone(risk: string | null | undefined): ReleaseTagTone {
  switch (risk) {
    case 'HIGH':
      return 'danger'
    case 'MEDIUM':
      return 'warning'
    case 'LOW':
      return 'success'
    default:
      return 'info'
  }
}

export function producerTypeText(producerType: string | null | undefined): string {
  if (!producerType) return '—'
  return (PRODUCER_TYPE_LABELS as Record<string, string>)[producerType] ?? producerType
}

export function producerTypeTone(producerType: string | null | undefined): ReleaseTagTone {
  return producerType === 'AI' ? 'primary' : 'info'
}

export function memberStatusText(status: string | null | undefined): string {
  if (!status) return '—'
  return (MEMBER_STATUS_LABELS as Record<string, string>)[status] ?? status
}

export function memberStatusTone(status: string | null | undefined): ReleaseTagTone {
  switch (status) {
    case 'PRECHECK_OK':
    case 'RESOLVED':
      return 'success'
    case 'CONFLICT':
    case 'INVALIDATED':
      return 'danger'
    case 'SOURCE_UPDATED':
    case 'RESOLVING':
      return 'warning'
    case 'PENDING':
    default:
      return 'info'
  }
}

export function candidateStatusText(status: string | null | undefined): string {
  if (!status) return '—'
  return (DELIVERY_CANDIDATE_STATUS_LABELS as Record<string, string>)[status] ?? status
}

export function conflictApprovalStatusText(status: string | null | undefined): string {
  if (!status) return '—'
  return (CONFLICT_APPROVAL_STATUS_LABELS as Record<string, string>)[status] ?? status
}

export function conflictApprovalStatusTone(status: string | null | undefined): ReleaseTagTone {
  switch (status) {
    case 'APPROVED':
    case 'NOT_REQUIRED':
      return 'success'
    case 'PENDING':
      return 'warning'
    case 'REJECTED':
    case 'INVALIDATED':
      return 'danger'
    default:
      return 'info'
  }
}

export function rollbackModeText(mode: string | null | undefined): string {
  if (!mode) return '—'
  return (ROLLBACK_MODE_LABELS as Record<string, string>)[mode] ?? mode
}

export function releaseEventText(eventType: string | null | undefined): string {
  if (!eventType) return '未知事件'
  return RELEASE_EVENT_TYPE_LABELS[eventType] ?? eventType
}

export function releaseRunTypeText(runType: string | null | undefined): string {
  if (!runType) return '—'
  return (RELEASE_RUN_TYPE_LABELS as Record<string, string>)[runType] ?? runType
}

export function releaseRunStatusText(status: string | null | undefined): string {
  if (!status) return '—'
  return (RELEASE_RUN_STATUS_LABELS as Record<string, string>)[status] ?? status
}

export function queueDriftPolicyText(policy: string | null | undefined): string {
  if (!policy) return '—'
  return (QUEUE_DRIFT_POLICY_LABELS as Record<string, string>)[policy] ?? policy
}

export function mergeStrategyText(strategy: string | null | undefined): string {
  if (!strategy) return '—'
  return (MERGE_STRATEGY_LABELS as Record<string, string>)[strategy] ?? strategy
}

export function previewStrategyText(strategy: string | null | undefined): string {
  if (!strategy) return '—'
  return (PREVIEW_STRATEGY_LABELS as Record<string, string>)[strategy] ?? strategy
}

// ============================================================================
// 5 步发布流程进度条推导
// ============================================================================

export type ReleaseStepKey = 'precheck' | 'resolve' | 'verify' | 'freeze' | 'publish'
export type ReleaseStepState = 'done' | 'active' | 'error' | 'skipped' | 'pending'

export interface ReleasePipelineStep {
  key: ReleaseStepKey
  label: string
  state: ReleaseStepState
}

/**
 * 推导联合迭代集 5 步发布流水线（预检 → 解冲突 → 验证 → 冻结审批 → 发布）。
 *
 * 历史只读版本（`SUPERSEDED` 或 `options.isHistorical = true`）不展示任何 `active` 进行中态，
 * 以避免被误读为当前正在执行。
 */
export function buildReleasePipelineSteps(
  status: JointIterationStatus | string | null | undefined,
  revisionStatus: ManifestRevisionStatus | string | null | undefined,
  unresolvedConflictCount = 0,
  options: { isHistorical?: boolean } = {},
): ReleasePipelineStep[] {
  const labels: ReadonlyArray<{ key: ReleaseStepKey; label: string }> = [
    { key: 'precheck', label: '预检' },
    { key: 'resolve', label: '解冲突' },
    { key: 'verify', label: '验证' },
    { key: 'freeze', label: '冻结审批' },
    { key: 'publish', label: '发布' },
  ]

  const make = (states: [ReleaseStepState, ReleaseStepState, ReleaseStepState, ReleaseStepState, ReleaseStepState]): ReleasePipelineStep[] =>
    labels.map((item, idx) => ({
      key: item.key,
      label: item.label,
      state: states[idx] ?? 'pending',
    }))

  if (revisionStatus === 'SUPERSEDED' || options.isHistorical) {
    if (revisionStatus === 'PUBLISHED') {
      return make(['done', 'done', 'done', 'done', 'done'])
    }
    return make(['skipped', 'skipped', 'skipped', 'skipped', 'skipped'])
  }

  if (status === 'PUBLISHED' || status === 'ROLLED_BACK' || revisionStatus === 'PUBLISHED') {
    return make(['done', 'done', 'done', 'done', 'done'])
  }
  if (status === 'PUBLISHING') {
    return make(['done', 'done', 'done', 'done', 'active'])
  }
  if (status === 'QUEUED' || status === 'FROZEN' || revisionStatus === 'FROZEN') {
    return make(['done', 'done', 'done', 'done', 'pending'])
  }
  if (revisionStatus === 'READY') {
    return make(['done', 'done', 'done', 'active', 'pending'])
  }
  if (revisionStatus === 'VALIDATION_FAILED') {
    return make(['done', 'done', 'error', 'pending', 'pending'])
  }
  if (revisionStatus === 'BUILDING' || revisionStatus === 'VALIDATING') {
    return make(['done', 'done', 'active', 'pending', 'pending'])
  }
  if (revisionStatus === 'CONFLICT') {
    return make(['done', 'error', 'pending', 'pending', 'pending'])
  }
  if (revisionStatus === 'RESOLVING') {
    return make(['done', 'active', 'pending', 'pending', 'pending'])
  }
  if (revisionStatus === 'PRECHECKING') {
    return make(['active', 'pending', 'pending', 'pending', 'pending'])
  }
  if (unresolvedConflictCount > 0) {
    return make(['done', 'error', 'pending', 'pending', 'pending'])
  }
  if (status === 'ACTIVE') {
    return make(['active', 'pending', 'pending', 'pending', 'pending'])
  }
  return make(['pending', 'pending', 'pending', 'pending', 'pending'])
}

// ============================================================================
// 详情页主操作收敛与冲突门禁判定
// ============================================================================

export type DetailPrimaryActionKey =
  | 'precheck'
  | 'resolve_ai'
  | 'freeze'
  | 'unfreeze'
  | 'rollback'
  | 'none'

export interface DetailPrimaryAction {
  key: DetailPrimaryActionKey
  label: string
  tone: 'primary' | 'warning' | 'danger' | 'success'
  disabled: boolean
  disabledReason: string
}

/** 找出待人工复核审批的冲突解决记录（含 HIGH 风险或 PENDING 状态）。 */
export function pendingApprovalResolutions(
  resolutions: readonly ConflictResolutionResponse[] | null | undefined,
): ConflictResolutionResponse[] {
  if (!Array.isArray(resolutions)) {
    return []
  }
  return resolutions.filter((item) => item.approvalStatus === 'PENDING')
}

/** 判断是否存在未批准的高风险冲突解决记录。 */
export function hasUnapprovedHighRiskResolution(
  resolutions: readonly ConflictResolutionResponse[] | null | undefined,
): boolean {
  if (!Array.isArray(resolutions)) {
    return false
  }
  return resolutions.some(
    (item) => item.finalRiskLevel === 'HIGH' && item.approvalStatus !== 'APPROVED',
  )
}

/** 判断当前选中 Revision 是否为历史只读版本。 */
export function isViewingHistoricalRevision(
  detail: JointIterationDetailResponse | null | undefined,
): boolean {
  if (!detail || !detail.selectedRevision) {
    return false
  }
  return (
    detail.selectedRevision.revision !== detail.currentRevision ||
    detail.selectedRevision.status === 'SUPERSEDED'
  )
}

/** 判断成员是否存在需要同步源分支最新提交的条目。 */
export function hasSourceUpdatedMembers(
  members: readonly ReleaseMemberResponse[] | null | undefined,
): boolean {
  return Array.isArray(members) && members.some((item) => item.active && item.sourceUpdated)
}

/** 依据详情状态、Revision 状态与权限能力集收敛唯一主操作按钮。 */
export function resolveDetailPrimaryAction(
  detail: JointIterationDetailResponse | null | undefined,
  options: { isArchived?: boolean } = {},
): DetailPrimaryAction {
  if (!detail || !detail.selectedRevision) {
    return {
      key: 'none',
      label: '无可用操作',
      tone: 'primary',
      disabled: true,
      disabledReason: '当前未加载清单版本',
    }
  }

  if (options.isArchived) {
    return {
      key: 'none',
      label: '项目已归档',
      tone: 'primary',
      disabled: true,
      disabledReason: '归档项目仅支持只读审计',
    }
  }

  if (isViewingHistoricalRevision(detail)) {
    return {
      key: 'none',
      label: `历史版本 r${detail.selectedRevision.revision}（只读审计）`,
      tone: 'primary',
      disabled: true,
      disabledReason: '切换回当前最新版本后可执行操作',
    }
  }

  const status = detail.status
  const revStatus = detail.selectedRevision.status
  const caps = detail.capabilities
  const unapprovedHigh = hasUnapprovedHighRiskResolution(detail.selectedRevision.conflictResolutions)
  const pendingApprovals = pendingApprovalResolutions(detail.selectedRevision.conflictResolutions)

  if (status === 'PUBLISHED') {
    return {
      key: 'rollback',
      label: '整体回滚',
      tone: 'danger',
      disabled: !caps.canRollback,
      disabledReason: caps.canRollback ? '' : '当前角色无回滚权限（需要项目管理员权限）',
    }
  }

  if (status === 'ROLLED_BACK' || status === 'CANCELED') {
    return {
      key: 'none',
      label: jointIterationStatusText(status),
      tone: 'primary',
      disabled: true,
      disabledReason: '该联合迭代集已进入终态，仅供历史追溯',
    }
  }

  if (status === 'PUBLISHING') {
    return {
      key: 'none',
      label: '正在原子发布中…',
      tone: 'primary',
      disabled: true,
      disabledReason: '正在执行原子合并与制品晋升，请稍候',
    }
  }

  if (status === 'FROZEN' || status === 'QUEUED' || revStatus === 'FROZEN') {
    return {
      key: 'unfreeze',
      label: '解冻退出队列',
      tone: 'warning',
      disabled: !caps.canUnfreeze,
      disabledReason: caps.canUnfreeze ? '' : '当前角色无解冻权限',
    }
  }

  if (revStatus === 'READY') {
    if (unapprovedHigh || pendingApprovals.length > 0) {
      return {
        key: 'freeze',
        label: '审批并冻结入队',
        tone: 'primary',
        disabled: true,
        disabledReason: '存在待复核的高风险/待审批冲突解决记录，请先在下方完成审批',
      }
    }
    if (detail.baseDrifted) {
      return {
        key: 'freeze',
        label: '审批并冻结入队',
        tone: 'primary',
        disabled: true,
        disabledReason: '目标基线已前进，请先点击「基于最新基线生成新版本」重新验证',
      }
    }
    return {
      key: 'freeze',
      label: '审批并冻结入队',
      tone: 'primary',
      disabled: !caps.canFreeze,
      disabledReason: caps.canFreeze ? '' : '当前角色无审批冻结权限（需要 MANAGE_PROJECT）',
    }
  }

  if (revStatus === 'CONFLICT') {
    return {
      key: 'resolve_ai',
      label: '触发 AI 解决冲突',
      tone: 'warning',
      disabled: !caps.canResolveConflicts,
      disabledReason: caps.canResolveConflicts ? '' : '当前角色无权派发冲突解决',
    }
  }

  if (
    revStatus === 'PRECHECKING' ||
    revStatus === 'RESOLVING' ||
    revStatus === 'BUILDING' ||
    revStatus === 'VALIDATING'
  ) {
    return {
      key: 'none',
      label: `${manifestRevisionStatusText(revStatus)}…`,
      tone: 'primary',
      disabled: true,
      disabledReason: '流水线作业正在执行中，请等待结果回报',
    }
  }

  // CREATED / VALIDATION_FAILED / DRAFT
  return {
    key: 'precheck',
    label: revStatus === 'VALIDATION_FAILED' ? '重新预检与验证' : '开始 L1/L2 预检',
    tone: 'primary',
    disabled: !caps.canPrecheck,
    disabledReason: caps.canPrecheck ? '' : '当前角色无预检操作权限',
  }
}

// ============================================================================
// 预检报告与冲突测试结果强类型解析（无 any）
// ============================================================================

export interface ParsedL1Conflict {
  workItemId: string
  itemKey: string
  mergeOrder: number
  sourceSha: string
  effectiveSha: string
  conflictWithWorkItemIds: string[]
  conflictFiles: string[]
  reason: string | null
}

export interface ParsedMigrationCollision {
  migrationVersion: string
  files: string[]
  workItemIds: string[]
}

export interface ParsedL2Overlap {
  pathOrModule: string
  workItemIds: string[]
  reason: string | null
}

export interface ParsedPrecheckReport {
  passed: boolean | null
  simulatedTreeSha: string | null
  summary: string | null
  l1Conflicts: ParsedL1Conflict[]
  migrationCollisions: ParsedMigrationCollision[]
  unmergeableBinaryOrLockFiles: string[]
  l2Overlaps: ParsedL2Overlap[]
  hitHighRiskPaths: string[]
  hitMediumRiskPaths: string[]
  impactedTestTargets: string[]
}

export interface ParsedConflictTestResult {
  workItemId: string
  itemKey: string
  passed: boolean
  commands: string[]
  durationMs: number | null
  logTail: string | null
}

function asRecord(value: unknown): Record<string, unknown> | null {
  if (typeof value === 'object' && value !== null && !Array.isArray(value)) {
    return value as Record<string, unknown>
  }
  return null
}

function asString(value: unknown): string | null {
  if (typeof value === 'string') {
    const trimmed = value.trim()
    return trimmed ? trimmed : null
  }
  if (typeof value === 'number' && Number.isFinite(value)) {
    return String(value)
  }
  return null
}

function asNumber(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return value
  }
  if (typeof value === 'string' && value.trim()) {
    const parsed = Number(value)
    return Number.isFinite(parsed) ? parsed : null
  }
  return null
}

function asStringArray(value: unknown): string[] {
  if (!Array.isArray(value)) {
    return []
  }
  return value.map((item) => asString(item)).filter((item): item is string => item !== null)
}

export function parsePrecheckReport(raw: Record<string, unknown> | null | undefined): ParsedPrecheckReport {
  const report = asRecord(raw) ?? {}

  const l1Conflicts: ParsedL1Conflict[] = Array.isArray(report.l1Conflicts)
    ? report.l1Conflicts
        .map((entry) => asRecord(entry))
        .filter((entry): entry is Record<string, unknown> => entry !== null)
        .map((entry) => ({
          workItemId: asString(entry.workItemId) ?? '',
          itemKey: asString(entry.itemKey) ?? asString(entry.workItemId) ?? '未知工作项',
          mergeOrder: asNumber(entry.mergeOrder) ?? 0,
          sourceSha: asString(entry.sourceSha) ?? '',
          effectiveSha: asString(entry.effectiveSha) ?? '',
          conflictWithWorkItemIds: asStringArray(entry.conflictWithWorkItemIds),
          conflictFiles: asStringArray(entry.conflictFiles),
          reason: asString(entry.reason),
        }))
    : []

  const migrationCollisions: ParsedMigrationCollision[] = Array.isArray(report.migrationCollisions)
    ? report.migrationCollisions
        .map((entry) => asRecord(entry))
        .filter((entry): entry is Record<string, unknown> => entry !== null)
        .map((entry) => ({
          migrationVersion: asString(entry.migrationVersion) ?? '未知版本',
          files: asStringArray(entry.files),
          workItemIds: asStringArray(entry.workItemIds),
        }))
    : []

  const l2Overlaps: ParsedL2Overlap[] = Array.isArray(report.l2Overlaps)
    ? report.l2Overlaps
        .map((entry) => asRecord(entry))
        .filter((entry): entry is Record<string, unknown> => entry !== null)
        .map((entry) => ({
          pathOrModule: asString(entry.pathOrModule) ?? '未知模块',
          workItemIds: asStringArray(entry.workItemIds),
          reason: asString(entry.reason),
        }))
    : []

  return {
    passed: typeof report.passed === 'boolean' ? report.passed : null,
    simulatedTreeSha: asString(report.simulatedTreeSha),
    summary: asString(report.summary),
    l1Conflicts,
    migrationCollisions,
    unmergeableBinaryOrLockFiles: asStringArray(report.unmergeableBinaryOrLockFiles),
    l2Overlaps,
    hitHighRiskPaths: asStringArray(report.hitHighRiskPaths),
    hitMediumRiskPaths: asStringArray(report.hitMediumRiskPaths),
    impactedTestTargets: asStringArray(report.impactedTestTargets),
  }
}

export function parseConflictTestResults(
  raw: Record<string, unknown> | unknown[] | null | undefined,
): ParsedConflictTestResult[] {
  let list: unknown[] = []
  if (Array.isArray(raw)) {
    list = raw
  } else {
    const rec = asRecord(raw)
    if (rec && Array.isArray(rec.results)) {
      list = rec.results
    } else if (rec && Array.isArray(rec.items)) {
      list = rec.items
    } else if (rec && Array.isArray(rec.testResults)) {
      list = rec.testResults
    }
  }

  return list
    .map((entry) => asRecord(entry))
    .filter((entry): entry is Record<string, unknown> => entry !== null)
    .map((entry) => ({
      workItemId: asString(entry.workItemId) ?? '',
      itemKey: asString(entry.itemKey) ?? asString(entry.workItemId) ?? '工作项',
      passed: Boolean(entry.passed),
      commands: asStringArray(entry.commands),
      durationMs: asNumber(entry.durationMs),
      logTail: asString(entry.logTail),
    }))
}

export function formatImpactAnalysisEntries(
  raw: Record<string, unknown> | null | undefined,
): Array<{ label: string; value: string }> {
  const rec = asRecord(raw)
  if (!rec) {
    return []
  }
  const labelsMap: Record<string, string> = {
    summary: '影响摘要',
    affectedModules: '受影响模块',
    modifiedFiles: '修改文件',
    notes: '补充说明',
  }
  const entries: Array<{ label: string; value: string }> = []
  for (const [key, val] of Object.entries(rec)) {
    if (val === null || val === undefined) continue
    const label = labelsMap[key] ?? key
    if (Array.isArray(val)) {
      const items = asStringArray(val)
      if (items.length > 0) {
        entries.push({ label, value: items.join('、') })
      }
      continue
    }
    const text = asString(val)
    if (text) {
      entries.push({ label, value: text })
    }
  }
  return entries
}

// ============================================================================
// 项目发布策略表单建模与校验
// ============================================================================

export interface ProjectReleasePolicyForm {
  defaultBaseRef: string
  queueDriftPolicy: QueueDriftPolicy
  mergeStrategy: MergeStrategy
  previewStrategy: PreviewStrategy
  requireApprovalForLowRisk: boolean
  aiAutoResolveEnabled: boolean
  maxResolveAttempts: number
  autoCreateSingleItemRelease: boolean
  highRiskPathPatterns: string[]
  mediumRiskPathPatterns: string[]
}

export function emptyProjectReleasePolicyForm(): ProjectReleasePolicyForm {
  return {
    defaultBaseRef: 'main',
    queueDriftPolicy: 'AUTO_REVERIFY_INHERIT',
    mergeStrategy: 'NO_FF',
    previewStrategy: 'DYNAMIC_PER_REVISION',
    requireApprovalForLowRisk: false,
    aiAutoResolveEnabled: true,
    maxResolveAttempts: 3,
    autoCreateSingleItemRelease: false,
    highRiskPathPatterns: [],
    mediumRiskPathPatterns: [],
  }
}

export function formFromProjectReleasePolicy(
  policy: ProjectReleasePolicyResponse,
): ProjectReleasePolicyForm {
  return {
    defaultBaseRef: normalizeBranchName(policy.defaultBaseRef) || 'main',
    queueDriftPolicy: policy.queueDriftPolicy || 'AUTO_REVERIFY_INHERIT',
    mergeStrategy: policy.mergeStrategy || 'NO_FF',
    previewStrategy: policy.previewStrategy || 'DYNAMIC_PER_REVISION',
    requireApprovalForLowRisk: Boolean(policy.requireApprovalForLowRisk),
    aiAutoResolveEnabled: Boolean(policy.aiAutoResolveEnabled),
    maxResolveAttempts: Number.isFinite(policy.maxResolveAttempts)
      ? policy.maxResolveAttempts
      : 3,
    autoCreateSingleItemRelease: Boolean(policy.autoCreateSingleItemRelease),
    highRiskPathPatterns: [...(policy.highRiskPathPatterns ?? [])],
    mediumRiskPathPatterns: [...(policy.mediumRiskPathPatterns ?? [])],
  }
}

export function addPathPattern(list: string[], raw: string): string {
  const value = raw.trim()
  if (!value) {
    return '请输入路径匹配规则（支持通配符，如 db/migration/**）'
  }
  if (value.length > 200) {
    return '单条路径匹配规则长度不能超过 200 个字符'
  }
  if (list.includes(value)) {
    return `规则「${value}」已存在`
  }
  if (list.length >= 100) {
    return '路径匹配规则最多配置 100 条'
  }
  list.push(value)
  return ''
}

export function validateProjectReleasePolicyForm(form: ProjectReleasePolicyForm): string {
  if (!normalizeBranchName(form.defaultBaseRef)) {
    return '默认目标分支不能为空'
  }
  if (
    !Number.isInteger(form.maxResolveAttempts) ||
    form.maxResolveAttempts < 0 ||
    form.maxResolveAttempts > 10
  ) {
    return 'AI 冲突解决最大尝试次数须为 0 至 10 之间的整数'
  }
  return ''
}

export function buildUpdateProjectReleasePolicyPayload(
  form: ProjectReleasePolicyForm,
): UpdateProjectReleasePolicyRequest {
  return {
    defaultBaseRef: normalizeBranchName(form.defaultBaseRef),
    queueDriftPolicy: form.queueDriftPolicy,
    mergeStrategy: form.mergeStrategy,
    previewStrategy: form.previewStrategy,
    requireApprovalForLowRisk: form.requireApprovalForLowRisk,
    aiAutoResolveEnabled: form.aiAutoResolveEnabled,
    maxResolveAttempts: form.maxResolveAttempts,
    autoCreateSingleItemRelease: form.autoCreateSingleItemRelease,
    highRiskPathPatterns: [...form.highRiskPathPatterns],
    mediumRiskPathPatterns: [...form.mediumRiskPathPatterns],
  }
}

export function isActiveReleaseStatus(status: string | null | undefined): boolean {
  return isActiveJointIterationStatus(status)
}

export function isTerminalReleaseStatus(status: string | null | undefined): boolean {
  return isTerminalJointIterationStatus(status)
}

export function canMutateReleaseManifest(status: string | null | undefined): boolean {
  return allowsManifestMutation(status)
}

export type { RiskLevel }
