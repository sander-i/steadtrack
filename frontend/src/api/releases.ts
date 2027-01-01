// SPDX-License-Identifier: MIT
/**
 * 联合迭代发布编排 API 契约（对齐后端 JointIterationDtos 与设计文档 §8.1）。
 *
 * 后端使用 RawLongSerializer，所有 Java long / Long 字段（如 id、projectId、
 * workItemId、iterationId、version、mrIid、revisionId 等）在 JSON 中均为字符串；
 * Java int / Integer 字段（如 revision、currentRevision、mergeOrder、seq 等）为 number。
 */
import { request } from '@/api/client'
import type { PageResult } from '@/api/types'

// ============================================================================
// 1. 业务错误码（ErrorCode 9xxx）
// ============================================================================

export const RELEASE_ERROR_CODES = [
  9001, 9002, 9003, 9004, 9005, 9006, 9007, 9008, 9009, 9010, 9011, 9012, 9013, 9014, 9015, 9016,
  9017, 9018, 9019, 9020, 9021,
] as const

export const RELEASE_ERROR_CODE_MESSAGES: Record<number, string> = {
  9001: '联合迭代集不存在',
  9002: '发布清单版本不存在',
  9003: '工作项已属于其他活跃联合迭代集',
  9004: '联合迭代集成员不存在',
  9005: '待集成交付候选不存在',
  9006: '当前联合迭代集或清单版本状态不允许该操作',
  9007: '目标基线分支已前进，请先拉齐基线或重新验证',
  9008: '发布提交树哈希与已验证树哈希不一致',
  9009: '存在未解决或依赖已失效的成员冲突',
  9010: '存在未批准的高风险冲突解决记录',
  9011: '禁止降低确定性风险等级',
  9012: '当前发布需要人工冻结审批',
  9013: '目标分支发布队列正在发布中',
  9014: '该发布含不可逆变更，仅支持向前修复',
  9015: '发布快照不存在',
  9016: '项目发布策略版本冲突',
  9017: '发布执行作业不存在',
  9018: '发布执行作业租约冲突或已失效',
  9019: '无权限执行该发布编排操作',
  9020: 'GitLab 发布网关调用失败',
  9021: '禁止向受保护分支写入',
}

export function releaseErrorMessage(code: number | undefined, fallback: string): string {
  if (code === undefined) {
    return fallback
  }
  return RELEASE_ERROR_CODE_MESSAGES[code] ?? fallback
}

// ============================================================================
// 2. 领域枚举与中文展示映射
// ============================================================================

export const JOINT_ITERATION_STATUSES = [
  'DRAFT',
  'ACTIVE',
  'FROZEN',
  'QUEUED',
  'PUBLISHING',
  'PUBLISHED',
  'ROLLED_BACK',
  'CANCELED',
] as const

export type JointIterationStatus = (typeof JOINT_ITERATION_STATUSES)[number]

export const JOINT_ITERATION_STATUS_LABELS: Record<JointIterationStatus, string> = {
  DRAFT: '草稿',
  ACTIVE: '进行中',
  FROZEN: '已冻结',
  QUEUED: '排队发布中',
  PUBLISHING: '发布中',
  PUBLISHED: '已发布',
  ROLLED_BACK: '已回滚',
  CANCELED: '已取消',
}

export const MANIFEST_REVISION_STATUSES = [
  'CREATED',
  'PRECHECKING',
  'CONFLICT',
  'RESOLVING',
  'BUILDING',
  'VALIDATING',
  'VALIDATION_FAILED',
  'READY',
  'FROZEN',
  'PUBLISHED',
  'SUPERSEDED',
] as const

export type ManifestRevisionStatus = (typeof MANIFEST_REVISION_STATUSES)[number]

export const MANIFEST_REVISION_STATUS_LABELS: Record<ManifestRevisionStatus, string> = {
  CREATED: '已创建',
  PRECHECKING: '预检中',
  CONFLICT: '存在冲突',
  RESOLVING: '解决冲突中',
  BUILDING: '构建集成中',
  VALIDATING: '验证中',
  VALIDATION_FAILED: '验证失败',
  READY: '已就绪',
  FROZEN: '已冻结',
  PUBLISHED: '已发布',
  SUPERSEDED: '已被取代',
}

export type ProducerType = 'AI' | 'HUMAN'

export const PRODUCER_TYPE_LABELS: Record<ProducerType, string> = {
  AI: 'AI 交付',
  HUMAN: '人工分支',
}

export type RiskLevel = 'LOW' | 'MEDIUM' | 'HIGH'

export const RISK_LEVEL_LABELS: Record<RiskLevel, string> = {
  LOW: '低风险',
  MEDIUM: '中风险',
  HIGH: '高风险',
}

export type RollbackMode = 'STANDARD_REVERT' | 'FORWARD_FIX_ONLY'

export const ROLLBACK_MODE_LABELS: Record<RollbackMode, string> = {
  STANDARD_REVERT: '标准回滚',
  FORWARD_FIX_ONLY: '仅向前修复',
}

export type QueueDriftPolicy = 'AUTO_REVERIFY_INHERIT' | 'STRICT_REAPPROVE'

export const QUEUE_DRIFT_POLICY_LABELS: Record<QueueDriftPolicy, string> = {
  AUTO_REVERIFY_INHERIT: '自动基于新基线重验并继承审批',
  STRICT_REAPPROVE: '基线前进即退出队列并重新审批',
}

export type ReleaseRunType =
  | 'RELEASE_PRECHECK'
  | 'RELEASE_RESOLVE'
  | 'RELEASE_BUILD_VERIFY'
  | 'RELEASE_PUBLISH'
  | 'RELEASE_ROLLBACK'

export const RELEASE_RUN_TYPE_LABELS: Record<ReleaseRunType, string> = {
  RELEASE_PRECHECK: '只读链式预检',
  RELEASE_RESOLVE: '独立分支冲突解决',
  RELEASE_BUILD_VERIFY: '派生集成分支与预发验证',
  RELEASE_PUBLISH: '原子合入与制品晋升',
  RELEASE_ROLLBACK: '整体回滚与制品回切',
}

export type ReleaseRunStatus = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELED'

export const RELEASE_RUN_STATUS_LABELS: Record<ReleaseRunStatus, string> = {
  QUEUED: '排队中',
  RUNNING: '执行中',
  SUCCEEDED: '已成功',
  FAILED: '已失败',
  CANCELED: '已取消',
}

export type MemberStatus =
  | 'PENDING'
  | 'PRECHECK_OK'
  | 'CONFLICT'
  | 'RESOLVING'
  | 'RESOLVED'
  | 'INVALIDATED'
  | 'SOURCE_UPDATED'

export const MEMBER_STATUS_LABELS: Record<MemberStatus, string> = {
  PENDING: '待预检',
  PRECHECK_OK: '预检通过',
  CONFLICT: '存在冲突',
  RESOLVING: '解决冲突中',
  RESOLVED: '冲突已解决',
  INVALIDATED: '依赖已失效',
  SOURCE_UPDATED: '源分支有更新',
}

export type MemberMutationAction = 'REPLACE' | 'ADD' | 'REMOVE' | 'REORDER' | 'SYNC_SOURCE'

export type ConflictApprovalStatus =
  | 'NOT_REQUIRED'
  | 'PENDING'
  | 'APPROVED'
  | 'REJECTED'
  | 'INVALIDATED'

export const CONFLICT_APPROVAL_STATUS_LABELS: Record<ConflictApprovalStatus, string> = {
  NOT_REQUIRED: '无需审批',
  PENDING: '待审批',
  APPROVED: '已批准',
  REJECTED: '已驳回',
  INVALIDATED: '已失效',
}

export type MergeStrategy = 'NO_FF' | 'SQUASH'

export const MERGE_STRATEGY_LABELS: Record<MergeStrategy, string> = {
  NO_FF: '保留合并提交（--no-ff）',
  SQUASH: '压缩单提交（squash）',
}

export type PreviewStrategy = 'DYNAMIC_PER_REVISION' | 'SHARED_SLOT_LOCK'

export const PREVIEW_STRATEGY_LABELS: Record<PreviewStrategy, string> = {
  DYNAMIC_PER_REVISION: '按版本动态拉起独立预览环境',
  SHARED_SLOT_LOCK: '共享预发环境串行槽位锁',
}

export type DeliveryCandidateStatus = 'AVAILABLE' | 'IN_RELEASE' | 'RELEASED' | 'ARCHIVED'

export const DELIVERY_CANDIDATE_STATUS_LABELS: Record<DeliveryCandidateStatus, string> = {
  AVAILABLE: '待集成',
  IN_RELEASE: '已入发布集',
  RELEASED: '已发布',
  ARCHIVED: '已归档',
}

export const RELEASE_EVENT_TYPES = {
  CANDIDATE_REGISTERED: 'CANDIDATE_REGISTERED',
  CANDIDATE_SOURCE_UPDATED: 'CANDIDATE_SOURCE_UPDATED',
  JI_CREATED: 'JI_CREATED',
  REVISION_CREATED: 'REVISION_CREATED',
  REVISION_SUPERSEDED: 'REVISION_SUPERSEDED',
  MEMBERS_UPDATED: 'MEMBERS_UPDATED',
  MEMBER_SYNCED: 'MEMBER_SYNCED',
  MEMBER_REMOVED: 'MEMBER_REMOVED',
  RESOLUTION_INVALIDATED: 'RESOLUTION_INVALIDATED',
  BASE_REBASED: 'BASE_REBASED',
  PRECHECK_STARTED: 'PRECHECK_STARTED',
  PRECHECK_PASSED: 'PRECHECK_PASSED',
  CONFLICT_DETECTED: 'CONFLICT_DETECTED',
  RESOLVE_DISPATCHED: 'RESOLVE_DISPATCHED',
  CONFLICT_RESOLVED: 'CONFLICT_RESOLVED',
  RESOLUTION_APPROVED: 'RESOLUTION_APPROVED',
  BUILD_VERIFY_STARTED: 'BUILD_VERIFY_STARTED',
  BUILD_VERIFY_PASSED: 'BUILD_VERIFY_PASSED',
  BUILD_VERIFY_FAILED: 'BUILD_VERIFY_FAILED',
  FROZEN_AND_ENQUEUED: 'FROZEN_AND_ENQUEUED',
  UNFROZEN_DEQUEUED: 'UNFROZEN_DEQUEUED',
  QUEUE_DRIFT_REVERIFY: 'QUEUE_DRIFT_REVERIFY',
  QUEUE_DRIFT_REJECTED: 'QUEUE_DRIFT_REJECTED',
  PUBLISH_STARTED: 'PUBLISH_STARTED',
  PUBLISHED: 'PUBLISHED',
  PUBLISH_FAILED: 'PUBLISH_FAILED',
  ROLLBACK_STARTED: 'ROLLBACK_STARTED',
  ROLLED_BACK: 'ROLLED_BACK',
  ROLLBACK_FAILED: 'ROLLBACK_FAILED',
  CANCELED: 'CANCELED',
} as const

export const RELEASE_EVENT_TYPE_LABELS: Record<string, string> = {
  CANDIDATE_REGISTERED: '登记交付候选',
  CANDIDATE_SOURCE_UPDATED: '源分支出现新提交',
  JI_CREATED: '创建联合迭代集',
  REVISION_CREATED: '生成清单版本',
  REVISION_SUPERSEDED: '旧清单版本被取代',
  MEMBERS_UPDATED: '调整集成成员',
  MEMBER_SYNCED: '同步成员源分支提交',
  MEMBER_REMOVED: '移除阻塞成员',
  RESOLUTION_INVALIDATED: '下游冲突解决依赖失效',
  BASE_REBASED: '拉齐目标基线',
  PRECHECK_STARTED: '开始 L1/L2 预检',
  PRECHECK_PASSED: '预检通过',
  CONFLICT_DETECTED: '检测到合并冲突',
  RESOLVE_DISPATCHED: '派发冲突解决',
  CONFLICT_RESOLVED: '冲突解决完成',
  RESOLUTION_APPROVED: '审批高风险冲突解决',
  BUILD_VERIFY_STARTED: '开始构建与预发验证',
  BUILD_VERIFY_PASSED: '集成验证通过',
  BUILD_VERIFY_FAILED: '集成验证失败',
  FROZEN_AND_ENQUEUED: '审批冻结并进入发布队列',
  UNFROZEN_DEQUEUED: '解冻退出发布队列',
  QUEUE_DRIFT_REVERIFY: '基线前进自动重验',
  QUEUE_DRIFT_REJECTED: '基线前进退出队列待重批',
  PUBLISH_STARTED: '开始原子发布',
  PUBLISHED: '发布成功',
  PUBLISH_FAILED: '发布失败',
  ROLLBACK_STARTED: '开始整体回滚',
  ROLLED_BACK: '已整体回滚',
  ROLLBACK_FAILED: '整体回滚失败',
  CANCELED: '已取消联合迭代集',
}

function lookupLabel<T extends string>(
  value: string | null | undefined,
  labels: Record<T, string>,
): string {
  if (value && value in labels) {
    return labels[value as T]
  }
  return value ?? ''
}

export function jointIterationStatusLabel(status: string | null | undefined): string {
  return lookupLabel(status, JOINT_ITERATION_STATUS_LABELS)
}

export function manifestRevisionStatusLabel(status: string | null | undefined): string {
  return lookupLabel(status, MANIFEST_REVISION_STATUS_LABELS)
}

export function producerTypeLabel(producerType: string | null | undefined): string {
  return lookupLabel(producerType, PRODUCER_TYPE_LABELS)
}

export function riskLevelLabel(riskLevel: string | null | undefined): string {
  return lookupLabel(riskLevel, RISK_LEVEL_LABELS)
}

export function memberStatusLabel(status: string | null | undefined): string {
  return lookupLabel(status, MEMBER_STATUS_LABELS)
}

export function deliveryCandidateStatusLabel(status: string | null | undefined): string {
  return lookupLabel(status, DELIVERY_CANDIDATE_STATUS_LABELS)
}

export function conflictApprovalStatusLabel(status: string | null | undefined): string {
  return lookupLabel(status, CONFLICT_APPROVAL_STATUS_LABELS)
}

export function releaseEventTypeLabel(eventType: string | null | undefined): string {
  if (!eventType) {
    return ''
  }
  return RELEASE_EVENT_TYPE_LABELS[eventType] ?? eventType
}

/** 是否为活跃（非终态）联合迭代集状态。 */
export function isActiveJointIterationStatus(status: string | null | undefined): boolean {
  return Boolean(
    status && status !== 'PUBLISHED' && status !== 'ROLLED_BACK' && status !== 'CANCELED',
  )
}

/** 是否为联合迭代集终态。 */
export function isTerminalJointIterationStatus(status: string | null | undefined): boolean {
  return status === 'PUBLISHED' || status === 'ROLLED_BACK' || status === 'CANCELED'
}

/** 是否允许变更成员列表或拉齐基线（生成新 Revision）。 */
export function allowsManifestMutation(status: string | null | undefined): boolean {
  return status === 'DRAFT' || status === 'ACTIVE' || status === 'FROZEN' || status === 'QUEUED'
}

/** 清单版本是否为不可再推进的终态。 */
export function isTerminalRevisionStatus(status: string | null | undefined): boolean {
  return status === 'PUBLISHED' || status === 'SUPERSEDED'
}

/** 清单版本是否可直接进入审批冻结。 */
export function isFreezableRevisionStatus(status: string | null | undefined): boolean {
  return status === 'READY'
}

// ============================================================================
// 3. 请求与响应 DTO 契约（对齐 JointIterationDtos.java）
// ============================================================================

/** 人工分支交付单元登记请求。 */
export interface RegisterManualCandidateRequest {
  workItemId?: string | null
  itemKey?: string | null
  sourceBranch: string
  sourceSha: string
  changedFiles?: string[]
  acceptanceTestCommands?: string[]
  acceptanceTestsRef?: string | null
  requirementSpecRef?: string | null
}

/** 待集成交付单元响应。 */
export interface DeliveryCandidateResponse {
  id: string
  projectId: string
  projectKey: string
  workItemId: string
  itemKey: string
  itemTitle: string | null
  itemType: string | null
  producerType: ProducerType
  producerRef: string | null
  sourceBranch: string
  sourceSha: string
  changedFiles: string[]
  acceptanceTestCommands: string[]
  acceptanceTestsRef: string | null
  requirementSpecRef: string | null
  sourceUpdated: boolean
  status: DeliveryCandidateStatus
  activeJointIterationId: string | null
  registeredBy: string | null
  createdAt: string
  updatedAt: string
}

/** 创建联合迭代集请求。 */
export interface CreateJointIterationRequest {
  title: string
  description?: string | null
  iterationId?: string | null
  baseRef?: string | null
  workItemIds: string[]
  autoPrecheck?: boolean | null
  idempotencyKey?: string | null
}

/** 更新联合迭代集成员请求。 */
export interface UpdateMembersRequest {
  action: MemberMutationAction
  workItemIds?: string[] | null
  targetWorkItemId?: string | null
  reason?: string | null
}

/** 显式拉齐目标基线请求。 */
export interface RebaseBaseRequest {
  targetBaseSha?: string | null
  reason?: string | null
}

/** 触发 L1/L2 预检请求。 */
export interface PrecheckRequest {
  revision?: number | null
  force?: boolean | null
}

/** 冲突解决派发或人工登记请求。 */
export interface ResolveConflictsRequest {
  mode: ProducerType
  memberWorkItemId?: string | null
  resolutionBranch?: string | null
  resolvedCommitSha?: string | null
  decisionSummary?: string | null
  suggestedRiskLevel?: RiskLevel | null
  impactAnalysis?: Record<string, unknown> | null
  testResults?: Record<string, unknown> | null
}

/** 高风险冲突解决审批请求。 */
export interface ApproveConflictResolutionRequest {
  approved: boolean
  note?: string | null
}

/** 审批并冻结清单版本请求。 */
export interface FreezeJointIterationRequest {
  revision?: number | null
  enqueueImmediately?: boolean | null
  note?: string | null
}

/** 解冻退出发布队列请求。 */
export interface UnfreezeJointIterationRequest {
  reason?: string | null
}

/** 触发整体回滚请求。 */
export interface RollbackJointIterationRequest {
  reason?: string | null
  artifactOnly?: boolean | null
  confirmForwardFix?: boolean | null
}

/** 取消联合迭代集请求。 */
export interface CancelJointIterationRequest {
  reason?: string | null
}

/** 联合迭代集列表概要响应。 */
export interface JointIterationSummaryResponse {
  id: string
  jointIterationKey: string
  projectId: string
  projectKey: string
  iterationId: string | null
  iterationName: string | null
  iterationStage: string | null
  title: string
  baseRef: string
  status: JointIterationStatus
  currentRevision: number
  frozenRevision: number | null
  queuePosition: number | null
  enqueuedAt: string | null
  currentRevisionStatus: ManifestRevisionStatus | null
  currentRevisionMrUrl: string | null
  currentRevisionIntegrationBranch: string | null
  riskLevel: RiskLevel | null
  memberCount: number
  unresolvedConflictCount: number
  baseDrifted: boolean
  latestRemoteBaseSha: string | null
  releaseSnapshotId: string | null
  releaseTag: string | null
  releaseArtifactRef: string | null
  createdBy: string | null
  createdAt: string
  updatedAt: string
  publishedAt: string | null
  rolledBackAt: string | null
}

/** 版本切换器概要条目。 */
export interface RevisionSummaryResponse {
  id: string
  revision: number
  status: ManifestRevisionStatus
  baseSha: string
  manifestHash: string
  riskLevel: RiskLevel
  requiresHumanApproval: boolean
  integrationBranch: string | null
  mrIid: string | null
  mrUrl: string | null
  supersededByRevision: number | null
  createdAt: string
}

/** 扁平工作项成员响应（对应后端 JointIterationDtos.MemberResponse）。 */
export interface ReleaseMemberResponse {
  id: string
  jointIterationId: string
  revisionId: string
  workItemId: string
  itemKey: string
  itemTitle: string | null
  itemType: string | null
  producerType: ProducerType
  producerRef: string | null
  mergeOrder: number
  sourceBranch: string
  sourceSha: string
  effectiveSha: string
  latestSourceSha: string | null
  sourceUpdated: boolean
  resolutionId: string | null
  resolutionKey: string | null
  resolutionBranch: string | null
  resolvedAgainstHash: string | null
  memberStatus: MemberStatus
  conflictFiles: string[]
  changedFiles: string[]
  acceptanceTestCommands: string[]
  active: boolean
  createdAt: string
  updatedAt: string
}

/** 与后端 DTO 同名别名（建议模块外使用 ReleaseMemberResponse 以避免与项目成员混淆）。 */
export type MemberResponse = ReleaseMemberResponse

/** 冲突解决记录响应。 */
export interface ConflictResolutionResponse {
  id: string
  resolutionKey: string
  jointIterationId: string
  revisionId: string
  revision: number
  memberId: string
  memberWorkItemId: string
  memberItemKey: string | null
  memberItemTitle: string | null
  conflictWithItemIds: string[]
  resolutionBranch: string
  baseSha: string
  sourceSha: string
  resolvedCommitSha: string | null
  resolvedAgainstHash: string | null
  conflictFiles: string[]
  resolverType: ProducerType
  resolverRunRef: string | null
  decisionSummary: string | null
  impactAnalysis: Record<string, unknown>
  testResults: Record<string, unknown>
  ruleRiskLevel: RiskLevel
  aiSuggestedRiskLevel: RiskLevel | null
  finalRiskLevel: RiskLevel
  approvalStatus: ConflictApprovalStatus
  approvedBy: string | null
  approvedAt: string | null
  approvalNote: string | null
  createdAt: string
  updatedAt: string
}

/** 不可变清单版本详情响应。 */
export interface RevisionDetailResponse {
  id: string
  jointIterationId: string
  revision: number
  status: ManifestRevisionStatus
  baseRef: string
  baseSha: string
  manifestJson: Record<string, unknown>
  manifestHash: string
  integrationBranch: string | null
  integrationHeadSha: string | null
  verifiedTreeSha: string | null
  mrIid: string | null
  mrUrl: string | null
  ruleRiskLevel: RiskLevel
  suggestedRiskLevel: RiskLevel | null
  riskLevel: RiskLevel
  requiresHumanApproval: boolean
  precheckReport: Record<string, unknown>
  validationReport: Record<string, unknown>
  artifactRef: string | null
  previewUrl: string | null
  approvedBy: string | null
  approvedAt: string | null
  approvalNote: string | null
  failureReason: string | null
  supersededByRevision: number | null
  members: ReleaseMemberResponse[]
  conflictResolutions: ConflictResolutionResponse[]
  createdAt: string
  updatedAt: string
}

/** 发布快照与整体回滚响应。 */
export interface ReleaseSnapshotResponse {
  id: string
  jointIterationId: string
  jointIterationKey: string
  revisionId: string
  frozenRevision: number
  projectId: string
  projectKey: string
  baseRef: string
  baseShaBeforeRelease: string
  manifestHash: string
  releaseCommitSha: string
  verifiedTreeSha: string
  releaseTag: string
  releaseArtifactRef: string | null
  previousReleaseSnapshotId: string | null
  rollbackMode: RollbackMode
  rolledBack: boolean
  rollbackCommitSha: string | null
  rollbackTag: string | null
  rollbackArtifactRef: string | null
  rollbackReason: string | null
  rolledBackBy: string | null
  rolledBackAt: string | null
  publishedBy: string | null
  publishedAt: string
  workItemIds: string[]
}

/** 审计时间线事件响应。 */
export interface JointIterationEventResponse {
  id: string
  jointIterationId: string
  revisionId: string | null
  revision: number | null
  projectId: string
  seq: number
  eventType: string
  actorId: string | null
  actorName: string | null
  message: string | null
  data: Record<string, unknown>
  createdAt: string
}

/** 服务端判定的当前可执行操作权限能力集。 */
export interface JointIterationCapabilities {
  canManage: boolean
  canEditMembers: boolean
  canPrecheck: boolean
  canResolveConflicts: boolean
  canApproveConflict: boolean
  canBuildVerify: boolean
  canFreeze: boolean
  canUnfreeze: boolean
  canRebaseBase: boolean
  canRollback: boolean
  canCancel: boolean
  allowedActions: string[]
}

/** 联合迭代集完整详情响应。 */
export interface JointIterationDetailResponse {
  id: string
  jointIterationKey: string
  projectId: string
  projectKey: string
  iterationId: string | null
  iterationName: string | null
  iterationStage: string | null
  title: string
  description: string | null
  baseRef: string
  status: JointIterationStatus
  currentRevision: number
  frozenRevision: number | null
  queuePosition: number | null
  enqueuedAt: string | null
  baseDrifted: boolean
  latestRemoteBaseSha: string | null
  selectedRevision: RevisionDetailResponse | null
  revisions: RevisionSummaryResponse[]
  releaseSnapshot: ReleaseSnapshotResponse | null
  events: JointIterationEventResponse[]
  capabilities: JointIterationCapabilities
  version: string
  createdBy: string | null
  createdAt: string
  updatedAt: string
  publishedAt: string | null
  rolledBackAt: string | null
  canceledAt: string | null
}

/** 串行发布队列条目。 */
export interface PublishQueueEntry {
  jointIterationId: string
  jointIterationKey: string
  title: string
  status: JointIterationStatus
  currentRevision: number
  frozenRevision: number | null
  queuePosition: number | null
  riskLevel: RiskLevel
  baseDrifted: boolean
  currentRevisionStatus: ManifestRevisionStatus
  enqueuedAt: string | null
}

/** 项目目标分支串行发布队列状态视图。 */
export interface PublishQueueResponse {
  projectId: string
  projectKey: string
  baseRef: string
  latestBaseSha: string | null
  publishing: PublishQueueEntry | null
  queued: PublishQueueEntry[]
}

/** 项目级发布策略响应。 */
export interface ProjectReleasePolicyResponse {
  projectId: string
  projectKey: string
  defaultBaseRef: string
  queueDriftPolicy: QueueDriftPolicy
  mergeStrategy: MergeStrategy
  requireApprovalForLowRisk: boolean
  aiAutoResolveEnabled: boolean
  maxResolveAttempts: number
  autoCreateSingleItemRelease: boolean
  highRiskPathPatterns: string[]
  mediumRiskPathPatterns: string[]
  previewStrategy: PreviewStrategy
  version: string
  updatedBy: string | null
  updatedAt: string | null
}

/** 更新项目级发布策略请求。 */
export interface UpdateProjectReleasePolicyRequest {
  defaultBaseRef?: string | null
  queueDriftPolicy?: QueueDriftPolicy | null
  mergeStrategy?: MergeStrategy | null
  requireApprovalForLowRisk?: boolean | null
  aiAutoResolveEnabled?: boolean | null
  maxResolveAttempts?: number | null
  autoCreateSingleItemRelease?: boolean | null
  highRiskPathPatterns?: string[] | null
  mediumRiskPathPatterns?: string[] | null
  previewStrategy?: PreviewStrategy | null
}

/** 工作项详情页展示的「交付与发布」摘要响应。 */
export interface WorkItemReleaseSummaryResponse {
  workItemId: string
  itemKey: string
  candidate: DeliveryCandidateResponse | null
  activeJointIterationId: string | null
  activeJointIterationKey: string | null
  activeJointIterationTitle: string | null
  activeStatus: JointIterationStatus | null
  currentRevision: number | null
  currentRevisionStatus: ManifestRevisionStatus | null
  memberStatus: MemberStatus | null
  latestReleaseTag: string | null
  latestReleaseCommitSha: string | null
  latestPublishedAt: string | null
}

// ============================================================================
// 4. 查询参数定义
// ============================================================================

export interface ReleaseCandidateQuery {
  status?: DeliveryCandidateStatus | 'ALL'
  producerType?: ProducerType
  iterationId?: string
  q?: string
}

export interface JointIterationListQuery {
  status?: JointIterationStatus | readonly JointIterationStatus[] | string
  baseRef?: string
  iterationId?: string
  q?: string
  page?: number
  size?: number
}

export interface JointIterationDetailQuery {
  revision?: number
}

export interface PublishQueueQuery {
  baseRef?: string
}

export interface ReleaseBranchesResponse {
  defaultBranch: string | null
  branches: string[]
}

export interface ReleaseRequestOptions {
  silentError?: boolean
}

// ============================================================================
// 5. 请求辅助与 REST API 函数
// ============================================================================

function releasesBasePath(projectKey: string): string {
  return `/projects/${encodeURIComponent(projectKey)}/releases`
}

function releaseItemPath(projectKey: string, releaseId: string, suffix = ''): string {
  return `${releasesBasePath(projectKey)}/${encodeURIComponent(releaseId)}${suffix}`
}

/** 构造与后端 ETag 格式一致的 If-Match 头（`"version"`）。 */
export function releaseIfMatch(version: string | number): string {
  return `"${String(version)}"`
}

/** 生成幂等键（支持创建联合迭代集等幂等接口）。 */
export function createReleaseIdempotencyKey(prefix = 'ji'): string {
  const random =
    typeof globalThis.crypto !== 'undefined' && typeof globalThis.crypto.randomUUID === 'function'
      ? globalThis.crypto.randomUUID()
      : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`
  return `${prefix}-${random}`
}

function compactReleaseParams(
  query: Record<string, string | number | null | undefined>,
): Record<string, string | number> {
  const params: Record<string, string | number> = {}
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null) {
      continue
    }
    if (typeof value === 'string') {
      const trimmed = value.trim()
      if (!trimmed) {
        continue
      }
      params[key] = trimmed
      continue
    }
    params[key] = value
  }
  return params
}

/** 查询待集成候选交付单元列表（含 AI 与人工）。 */
export function listReleaseCandidates(
  projectKey: string,
  query: ReleaseCandidateQuery = {},
  options: ReleaseRequestOptions = {},
): Promise<DeliveryCandidateResponse[]> {
  return request<DeliveryCandidateResponse[]>({
    url: `${releasesBasePath(projectKey)}/candidates`,
    method: 'GET',
    params: compactReleaseParams({
      status: query.status,
      producerType: query.producerType,
      iterationId: query.iterationId,
      q: query.q,
    }),
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 登记人工分支交付单元到待集成候选池。 */
export function registerManualReleaseCandidate(
  projectKey: string,
  payload: RegisterManualCandidateRequest,
  options: ReleaseRequestOptions = {},
): Promise<DeliveryCandidateResponse> {
  return request<DeliveryCandidateResponse>({
    url: `${releasesBasePath(projectKey)}/candidates`,
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 查询联合迭代集分页列表。 */
export function listJointIterations(
  projectKey: string,
  query: JointIterationListQuery = {},
  options: ReleaseRequestOptions = {},
): Promise<PageResult<JointIterationSummaryResponse>> {
  const statusParam =
    typeof query.status === 'string'
      ? query.status
      : query.status
        ? query.status.join(',')
        : undefined
  return request<PageResult<JointIterationSummaryResponse>>({
    url: releasesBasePath(projectKey),
    method: 'GET',
    params: compactReleaseParams({
      status: statusParam,
      baseRef: query.baseRef,
      iterationId: query.iterationId,
      q: query.q,
      page: query.page,
      size: query.size,
    }),
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 创建联合迭代集（生成初始清单版本 r1）。 */
export function createJointIteration(
  projectKey: string,
  payload: CreateJointIterationRequest,
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  const headers: Record<string, string> = {}
  if (payload.idempotencyKey) {
    headers['Idempotency-Key'] = payload.idempotencyKey
  }
  return request<JointIterationDetailResponse>({
    url: releasesBasePath(projectKey),
    method: 'POST',
    headers,
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 查询联合迭代集详情及指定或当前清单版本快照。 */
export function fetchJointIteration(
  projectKey: string,
  releaseId: string,
  query: JointIterationDetailQuery = {},
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId),
    method: 'GET',
    params: compactReleaseParams({ revision: query.revision }),
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 增删、重排成员或显式同步成员源分支最新提交（生成 r+1）。 */
export function updateJointIterationMembers(
  projectKey: string,
  releaseId: string,
  payload: UpdateMembersRequest,
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/members'),
    method: 'PUT',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 显式拉齐目标基线分支最新提交（生成 r+1）。 */
export function rebaseJointIterationBase(
  projectKey: string,
  releaseId: string,
  payload: RebaseBaseRequest = {},
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/rebase-base'),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 触发 L1/L2 冲突与影响预检。 */
export function precheckJointIteration(
  projectKey: string,
  releaseId: string,
  payload: PrecheckRequest = {},
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/precheck'),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 派发 AI 或登记人工冲突解决分支提交。 */
export function resolveJointIterationConflicts(
  projectKey: string,
  releaseId: string,
  payload: ResolveConflictsRequest,
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/resolve-conflicts'),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 审批（批准或驳回）高风险冲突解决记录。 */
export function approveConflictResolution(
  projectKey: string,
  releaseId: string,
  resolutionId: string,
  payload: ApproveConflictResolutionRequest,
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(
      projectKey,
      releaseId,
      `/resolutions/${encodeURIComponent(resolutionId)}/approve`,
    ),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 审批并冻结指定 READY 清单版本（可立即进入串行发布队列）。 */
export function freezeJointIteration(
  projectKey: string,
  releaseId: string,
  payload: FreezeJointIterationRequest = {},
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/freeze'),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 解冻并退出串行发布队列。 */
export function unfreezeJointIteration(
  projectKey: string,
  releaseId: string,
  payload: UnfreezeJointIterationRequest = {},
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/unfreeze'),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 触发以联合迭代集为单位的整体回滚。 */
export function rollbackJointIteration(
  projectKey: string,
  releaseId: string,
  payload: RollbackJointIterationRequest = {},
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/rollback'),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 取消联合迭代集并释放全部成员排他所有权。 */
export function cancelJointIteration(
  projectKey: string,
  releaseId: string,
  payload: CancelJointIterationRequest = {},
  options: ReleaseRequestOptions = {},
): Promise<JointIterationDetailResponse> {
  return request<JointIterationDetailResponse>({
    url: releaseItemPath(projectKey, releaseId, '/cancel'),
    method: 'POST',
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 查询项目远程仓库的分支短名。 */
export function listReleaseBranches(
  projectKey: string,
  keyword?: string,
  options: ReleaseRequestOptions = {},
): Promise<ReleaseBranchesResponse> {
  return request<ReleaseBranchesResponse>({
    url: `${releasesBasePath(projectKey)}/branches`,
    method: 'GET',
    params: compactReleaseParams({ keyword }),
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 查询项目目标基线分支的串行发布队列视图。 */
export function fetchPublishQueue(
  projectKey: string,
  query: PublishQueueQuery = {},
  options: ReleaseRequestOptions = {},
): Promise<PublishQueueResponse> {
  return request<PublishQueueResponse>({
    url: `${releasesBasePath(projectKey)}/queue`,
    method: 'GET',
    params: compactReleaseParams({ baseRef: query.baseRef }),
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 查询项目级联合迭代发布策略。 */
export function fetchProjectReleasePolicy(
  projectKey: string,
  options: ReleaseRequestOptions = {},
): Promise<ProjectReleasePolicyResponse> {
  return request<ProjectReleasePolicyResponse>({
    url: `${releasesBasePath(projectKey)}/policy`,
    method: 'GET',
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 更新项目级联合迭代发布策略（乐观锁 If-Match 携带 version）。 */
export function updateProjectReleasePolicy(
  projectKey: string,
  version: string | number,
  payload: UpdateProjectReleasePolicyRequest,
  options: ReleaseRequestOptions = {},
): Promise<ProjectReleasePolicyResponse> {
  return request<ProjectReleasePolicyResponse>({
    url: `${releasesBasePath(projectKey)}/policy`,
    method: 'PUT',
    headers: { 'If-Match': releaseIfMatch(version) },
    data: payload,
    silentError: options.silentError,
  }).then((res) => res.data)
}

/** 工作项详情联动查询：获取「交付与发布」摘要。 */
export function fetchWorkItemReleaseSummary(
  itemKey: string,
  options: ReleaseRequestOptions = {},
): Promise<WorkItemReleaseSummaryResponse> {
  return request<WorkItemReleaseSummaryResponse>({
    url: `/work-items/${encodeURIComponent(itemKey)}/release-summary`,
    method: 'GET',
    silentError: options.silentError,
  }).then((res) => res.data)
}


