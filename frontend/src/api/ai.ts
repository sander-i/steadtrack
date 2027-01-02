// SPDX-License-Identifier: MIT
/**
 * AI 自动化 API（STEADTRACK-31）。
 *
 * 后端 Long 一律序列化为字符串：id / projectId / itemId / version / jobId 等均按 string 处理。
 * 所有 AI 接口在功能开关关闭时返回 7001，由界面静默降级；其余 7002–7010 也交由调用方精确展示，
 * 因此统一列入 silentBusinessCodes，避免拦截器重复弹全局 Toast。
 */
import { request } from '@/api/client'
import type { ApiResponse, PageResult } from '@/api/types'

export type AiStage = 'CODING' | 'TESTING' | 'ACCEPTANCE' | 'RELEASE'
export type AiJobStatus =
  | 'PRECHECKING'
  | 'QUEUED'
  | 'RUNNING'
  | 'WAITING_APPROVAL'
  | 'WAITING_HUMAN'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELED'
export type AiPrecheckResult = 'PASS' | 'BLOCK'
export type AiCheckStatus = 'PASS' | 'BLOCK'
export type AiConfigSource = 'PROJECT_DEFAULT' | 'ITEM_OVERRIDE'
export type AiStageOverride = 'INHERIT' | 'ENABLED' | 'DISABLED'
export type AiChangeCategory = 'ADD_FIELD' | 'PAGE_ADJUST' | 'NEW_FEATURE_LOW_RISK'
export type AiItemType = 'REQUIREMENT' | 'BUG' | 'TASK' | string
export type AiConfigMode = 'GLOBAL' | 'CUSTOM'
export type AiJobTriggerMode = 'MANUAL' | 'SCHEDULED'
export type AiJobPoolView = 'ALL' | 'ACTIVE' | 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'EXCEPTION'

export const AI_JOB_POOL_VIEWS: ReadonlyArray<{ value: AiJobPoolView; label: string }> = [
  { value: 'ALL', label: '全部' },
  { value: 'ACTIVE', label: '当前活跃' },
  { value: 'PENDING', label: '待处理' },
  { value: 'PROCESSING', label: '正在处理' },
  { value: 'COMPLETED', label: '处理完成' },
  { value: 'EXCEPTION', label: '异常/终止' },
]

export const AI_CONFIG_MODE_LABELS: Record<AiConfigMode, string> = {
  GLOBAL: '继承全局配置',
  CUSTOM: '项目自定义',
}

/** AI 错误码（7001–7010）；界面按需精确处理，拦截器不重复弹全局提示。 */
export const AI_ERROR_CODES: number[] = [7001, 7002, 7003, 7004, 7005, 7006, 7007, 7008, 7009, 7010]

export const AI_STAGE_ORDER: readonly AiStage[] = ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE']

/** 联合迭代发布改造后的常规 AI 开发阶段顺序（发布统一交由项目「发布」台编排）。 */
export const AI_DEV_STAGE_ORDER: readonly AiStage[] = ['CODING', 'TESTING', 'ACCEPTANCE']

export const AI_STAGE_LABELS: Record<AiStage, string> = {
  CODING: 'AI 开发',
  TESTING: 'AI 测试',
  ACCEPTANCE: 'AI 验收',
  RELEASE: 'AI 发布',
}

export const AI_STAGE_DESCRIPTIONS: Record<AiStage, string> = {
  CODING: '编写代码并创建变更分支 / 预览环境',
  TESTING: '执行自动化测试并汇总结果',
  ACCEPTANCE: '按验收标准执行 AI 验收',
  RELEASE: '创建合并请求，按配置等待人工确认发布',
}

export const AI_JOB_STATUS_LABELS: Record<AiJobStatus, string> = {
  PRECHECKING: '预检中',
  QUEUED: '排队中',
  RUNNING: '执行中',
  WAITING_APPROVAL: '等待发布确认',
  WAITING_HUMAN: '等待人工处理',
  SUCCEEDED: '成功',
  FAILED: '失败',
  CANCELED: '已取消',
}

export const AI_CHANGE_CATEGORIES: ReadonlyArray<{
  value: AiChangeCategory
  label: string
  description: string
}> = [
  { value: 'ADD_FIELD', label: '新增字段', description: '仅新增字段，不改既有数据结构与主流程' },
  { value: 'PAGE_ADJUST', label: '页面调整', description: '仅调整展示 / 交互样式，不改业务逻辑' },
  {
    value: 'NEW_FEATURE_LOW_RISK',
    label: '新增功能（低风险）',
    description: '新增低风险功能，不影响既有主流程',
  },
]

export const AI_STAGE_OVERRIDE_OPTIONS: ReadonlyArray<{
  value: AiStageOverride
  label: string
}> = [
  { value: 'INHERIT', label: '继承项目默认' },
  { value: 'ENABLED', label: '启用' },
  { value: 'DISABLED', label: '禁用' },
]

export const AI_SOURCE_LABELS: Record<AiConfigSource, string> = {
  PROJECT_DEFAULT: '继承项目默认',
  ITEM_OVERRIDE: '需求级覆盖',
}

export const AI_PRECHECK_RESULT_LABELS: Record<AiPrecheckResult, string> = {
  PASS: '通过',
  BLOCK: '阻断',
}

const KNOWN_STAGE_SET = new Set<string>(AI_STAGE_ORDER)
const KNOWN_CATEGORY_SET = new Set<string>(AI_CHANGE_CATEGORIES.map((item) => item.value))

export function isAiStage(value: string | null | undefined): value is AiStage {
  return Boolean(value && KNOWN_STAGE_SET.has(value))
}

export function aiStageLabel(stage: string | null | undefined): string {
  return isAiStage(stage) ? AI_STAGE_LABELS[stage] : (stage ?? '')
}

export function aiJobStatusLabel(status: string | null | undefined): string {
  if (status && status in AI_JOB_STATUS_LABELS) {
    return AI_JOB_STATUS_LABELS[status as AiJobStatus]
  }
  return status ?? ''
}

export function aiChangeCategoryLabel(category: string | null | undefined): string {
  return AI_CHANGE_CATEGORIES.find((item) => item.value === category)?.label ?? (category ?? '')
}

export function isKnownChangeCategory(value: string | null | undefined): value is AiChangeCategory {
  return Boolean(value && KNOWN_CATEGORY_SET.has(value))
}

/** 活动任务状态（与后端唯一索引占用状态一致）。 */
export function isActiveJobStatus(status: string | null | undefined): boolean {
  return status === 'QUEUED' || status === 'RUNNING' || status === 'WAITING_APPROVAL'
}

/** 终态：成功 / 失败 / 取消 / 等待人工（不再自动推进）。 */
export function isTerminalJobStatus(status: string | null | undefined): boolean {
  return (
    status === 'SUCCEEDED' || status === 'FAILED' || status === 'CANCELED' || status === 'WAITING_HUMAN'
  )
}

/** 允许人工指派执行节点的状态：排除处理中（RUNNING / WAITING_APPROVAL）与已完成（SUCCEEDED）。 */
export function isAssignableJobStatus(status: string | null | undefined): boolean {
  if (!status) {
    return false
  }
  return status !== 'RUNNING' && status !== 'WAITING_APPROVAL' && status !== 'SUCCEEDED'
}

// ---------------------------------------------------------------------------
// 配置
// ---------------------------------------------------------------------------

export interface AiPrecheckRules {
  allowedTypes: string[]
  estimateThresholdHours: number
  childThreshold: number
  highRiskKeywords: string[]
  allowedChangeCategories: string[]
  repositoryUrl: string
  gitlabProjectId: string
  previewUrlTemplate: string
}

export interface AiProjectConfigUpdateRequest {
  enabled: boolean
  configMode: AiConfigMode
  stages: AiStage[]
  autoAdvance: boolean
  releaseRequireApproval: boolean
  maxConcurrency: number
  stageTimeoutSeconds: number
  maxRetries: number
  precheckRules: AiPrecheckRules
  cronEnabled: boolean
  cronExpression: string
  defaultStage: AiStage | null
  defaultChangeCategory: AiChangeCategory | null
}

export type AiNodeManualOverride = 'ONLINE' | 'OFFLINE'

/** 全局执行模式：远程 Agent 或本地模拟。 */
export type AiExecutorMode = 'REMOTE_AGENT' | 'LOCAL_MOCK'

export const AI_EXECUTOR_MODE_OPTIONS: ReadonlyArray<{
  value: AiExecutorMode
  label: string
}> = [
  { value: 'REMOTE_AGENT', label: '远程 Agent' },
  { value: 'LOCAL_MOCK', label: '本地模拟' },
]

export type AiNodeExecutionMode = 'auto-exec' | 'inbox-queue'
export type AiNodeCliEngine = 'agy' | 'claude' | 'codex'
export type AiNodeReasoningEffort = 'auto' | 'low' | 'medium' | 'high' | 'xhigh'
export type AiNodeDeliveryStrategy = 'PUSH_ONLY' | 'CREATE_MR' | 'AUTO_MERGE_PREVIEW'
export type AiNodeWorkRootPolicy = 'AUTO' | 'EXISTING_ONLY'

/** 节点通信方言：LEGACY 旧协议 / REGENT 新协议。 */
export type AiExecutorApiProtocol = 'LEGACY' | 'REGENT'
/** 节点 agent 分类覆盖（可空=不覆盖）。 */
export type AiExecutorAgentClass = 'main' | 'assistant' | 'subagent' | 'subtask'
/** 任务思考等级。 */
export type AiThinkingLevel = 'off' | 'low' | 'medium' | 'high'

export const AI_EXECUTOR_API_PROTOCOLS: readonly AiExecutorApiProtocol[] = ['LEGACY', 'REGENT']
export const AI_EXECUTOR_AGENT_CLASSES: readonly AiExecutorAgentClass[] = [
  'main',
  'assistant',
  'subagent',
  'subtask',
]
export const AI_THINKING_LEVEL_OPTIONS: ReadonlyArray<{
  value: AiThinkingLevel
  label: string
}> = [
  { value: 'off', label: 'off（关闭）' },
  { value: 'low', label: 'low（低）' },
  { value: 'medium', label: 'medium（中）' },
  { value: 'high', label: 'high（高）' },
]

/** 节点上报的 agent 能力视图（REGENT）。 */
export interface ExecutorNodeAgentView {
  agentId: string
  model: string | null
  contextWindow: number | null
  thinkingLevels: string[] | null
  defaultThinkingLevel: string | null
  agentClass: string | null
  adapter: string | null
  transport: string | null
  stages: string[] | null
  maxConcurrency: number | null
  version: string | null
  status: 'ACTIVE' | 'STALE' | 'OFFLINE' | string
}

/** 节点平台化运行策略（不含任何明文密钥）。 */
export interface AiNodeRuntimeConfig {
  executionMode?: AiNodeExecutionMode
  cliEngine?: AiNodeCliEngine
  defaultModel?: string
  reasoningEffort?: AiNodeReasoningEffort
  jobTimeoutMinutes?: number
  maxRetries?: number
  retryBackoffSeconds?: number
  allowedStages?: AiStage[]
  /** 是否允许领取联合迭代发布运行（release run）；缺省按 allowedStages 自动判定。 */
  releaseRunsEnabled?: boolean
  /** 历史兼容字段（旧合并集运行开关，只读兼容）。 */
  mergeRunsEnabled?: boolean
  projectTags?: string[]
  qualityGates?: string[]
  deliveryStrategy?: AiNodeDeliveryStrategy
  workRootPolicy?: AiNodeWorkRootPolicy
  credentialRef?: string
}

export interface AiExecutorNode {
  id: string
  name: string
  status: string
  online: boolean
  lastHeartbeatAt: string | null
  activeJobs: number
  capabilities: Record<string, unknown>
  /** 原始心跳自检状态（不含手动覆盖）。 */
  heartbeatStatus?: string | null
  manualOverride?: AiNodeManualOverride | null
  manualOverrideBy?: string | null
  manualOverrideAt?: string | null
  manualOverrideReason?: string | null
  /** 节点级最大并发数（默认 1，范围 1..10）。 */
  maxConcurrency?: number
  /** 允许自动领单的执行窗口（如 22:00-08:00；null 表示全天）。 */
  scheduleWindow?: string | null
  /** 执行窗口时区（默认 Asia/Shanghai）。 */
  scheduleTimezone?: string | null
  /** 当前时刻是否处于允许执行时段内。 */
  withinScheduleWindow?: boolean
  /** 是否开启夜间自动推进。 */
  nightAutoAdvance?: boolean
  /** 是否处于排空/暂停领单状态。 */
  drainMode?: boolean
  /** 节点平台化运行策略。 */
  runtimeConfig?: AiNodeRuntimeConfig
  /** 是否允许领取联合迭代发布运行。 */
  allowReleaseRuns?: boolean
  /** 服务端期望配置版本号。 */
  configVersion?: string | number
  /** 服务端期望配置 ETag。 */
  configEtag?: string | null
  /** 节点最近心跳上报的已生效配置版本号。 */
  appliedConfigVersion?: string | number | null
  /** 节点最近心跳上报的已生效配置摘要（已脱敏）。 */
  appliedConfig?: Record<string, unknown>
  /** 期望配置与节点已生效配置是否同步。 */
  configSynced?: boolean
  /** 节点通信方言（旧数据默认 LEGACY）。 */
  apiProtocol: AiExecutorApiProtocol
  /** 节点 agent 分类覆盖；null 表示不覆盖。 */
  agentClass: string | null
  /** 节点上报的 agent 能力视图（aggregate / per-agent）。 */
  agents: ExecutorNodeAgentView[]
  /** 有效并发上限（节点上限与 agent 上报 maxConcurrency 取较小值）。 */
  effectiveMaxConcurrency: number
  /** 最近一次 claim 领取时间。 */
  lastClaimAt: string | null
}

/** 创建执行器节点请求；token 仅提交、永不回显。 */
export interface AiExecutorNodeCreateRequest {
  name: string
  token: string
  capabilities?: Record<string, unknown>
  maxConcurrency?: number
  scheduleWindow?: string | null
  scheduleTimezone?: string | null
  nightAutoAdvance?: boolean
  drainMode?: boolean
  allowReleaseRuns?: boolean
  runtimeConfig?: AiNodeRuntimeConfig
  apiProtocol?: AiExecutorApiProtocol
  agentClass?: string | null
}

/** 更新执行器节点请求；token 留空表示不修改。 */
export interface AiExecutorNodeUpdateRequest {
  name?: string
  token?: string
  capabilities?: Record<string, unknown>
  enabled?: boolean
  maxConcurrency?: number
  scheduleWindow?: string | null
  scheduleTimezone?: string | null
  nightAutoAdvance?: boolean
  drainMode?: boolean
  allowReleaseRuns?: boolean
  runtimeConfig?: AiNodeRuntimeConfig
  apiProtocol?: AiExecutorApiProtocol
  /** null 表示清除覆盖（不覆盖）。 */
  agentClass?: string | null
}

/** 轮换节点 token 响应：新 token 仅此一次返回。 */
export interface AiExecutorNodeTokenRotated {
  nodeId: number
  nodeName: string
  token: string
  issuedAt: string
  previousTokenExpiresAt: string
}

export type AiExecutorEnrollCodeStatus = 'ACTIVE' | 'USED' | 'REVOKED' | 'EXPIRED'

/** 生成执行器自助接入码请求（STEADTRACK-40）。 */
export interface AiExecutorEnrollCodeCreateRequest {
  nodeName?: string | null
  ttlMinutes?: number
  maxUses?: number
}

/** 接入码列表条目（脱敏，不含明文与哈希）。 */
export interface AiExecutorEnrollCode {
  id: string
  codePrefix: string
  defaultNodeName: string | null
  status: AiExecutorEnrollCodeStatus | string
  maxUses: number
  usedCount: number
  usedByNodeId: string | null
  usedByNodeName: string | null
  usedAt: string | null
  expiresAt: string
  createdBy: string | null
  createdAt: string
}

/** 创建接入码响应：code 明文与 promptText 仅此一次返回。 */
export interface AiExecutorEnrollCodeCreated {
  id: string
  code: string
  codePrefix: string
  defaultNodeName: string | null
  status: AiExecutorEnrollCodeStatus | string
  maxUses: number
  usedCount: number
  expiresAt: string
  createdAt: string
  steadtrackBaseUrl: string
  enrollUrl: string
  guideUrl: string
  promptText: string
}

/** 项目工作空间展示与乐观锁版本。 */
export interface AiProjectWorkspace {
  projectId: string
  projectKey: string
  projectName: string
  name: string
  workspacePath: string
  repositoryUrl: string
  gitlabProjectId: string
  defaultBranch: string
  previewUrlTemplate: string
  hasRepositoryLink: boolean
  hasPreviewTemplate: boolean
  repositoryMappingComplete: boolean
  version: string
  updatedBy: string | null
  updatedByName: string | null
  updatedAt: string | null
}

export interface AiProjectWorkspaceUpdateRequest {
  name: string
  workspacePath: string
  repositoryUrl: string
  gitlabProjectId: string
  defaultBranch: string
  previewUrlTemplate: string
}

/** 执行器与调度运行时配置（管理员可在「调度与执行配置」中保存，未持久化项回退服务端默认值）。 */
export interface AiExecutorRuntimeConfig {
  mode: string
  defaultNodeName: string
  serviceTokenConfigured: boolean
  configuredNodeCount: number
  leaseSeconds: number
  heartbeatIntervalSeconds: number
  executorHeartbeatTimeoutSeconds: number
  pollIntervalMs: number
  maxGlobalConcurrency: number
  scheduleEnabled: boolean
  scheduleTickMs: number
  scheduleMaxSlotsPerProject: number
  localMock: boolean
  editable?: boolean
}

/** Agent 池汇总统计。 */
export interface AiAgentPoolSummary {
  total: number
  online: number
  offline: number
  activeJobs: number
}

export interface AiJobEvent {
  id: string
  jobId: string | null
  projectId: string | null
  seq: number
  eventType: string
  message: string | null
  data: Record<string, unknown>
  createdAt: string
  /** 事件来源：PLATFORM（平台事件）/ EXECUTOR（REGENT 执行器上报）；旧数据缺省视为平台事件。 */
  source?: 'PLATFORM' | 'EXECUTOR' | string
  /** 执行器事件序号（source=EXECUTOR 时有值）。 */
  executorSeq?: number | null
}

/** REGENT 结果视图（ai_job.result 中 regent 相关字段的聚合展示）。 */
export interface AiRegentResult {
  status?: string
  handoffHint?: string
  remaining?: string[]
  artifacts?: Record<string, unknown>
  checks?: Record<string, unknown>
}

/** 项目自定义配置快照：切换 GLOBAL → CUSTOM 时用于恢复项目自己的值。 */
export interface AiCustomProjectConfig {
  stages: AiStage[]
  autoAdvance: boolean
  releaseRequireApproval: boolean
  maxConcurrency: number
  stageTimeoutSeconds: number
  maxRetries: number
  precheckRules: AiPrecheckRules
  cronEnabled: boolean
  cronExpression: string
  defaultStage: AiStage | null
  defaultChangeCategory: AiChangeCategory | null
}

export interface AiProjectConfig {
  projectId: string
  projectKey: string
  projectName: string
  featureEnabled: boolean
  enabled: boolean
  configMode: AiConfigMode
  effectiveSource: AiConfigMode
  stages: AiStage[]
  autoAdvance: boolean
  releaseRequireApproval: boolean
  maxConcurrency: number
  stageTimeoutSeconds: number
  maxRetries: number
  precheckRules: AiPrecheckRules
  cronEnabled: boolean
  cronExpression: string
  defaultStage: AiStage | null
  defaultChangeCategory: AiChangeCategory | null
  customConfig: AiCustomProjectConfig
  version: string
  updatedBy: string | null
  updatedByName: string | null
  updatedAt: string | null
  executorNodes: AiExecutorNode[]
  recentChanges: AiJobEvent[]
}

export interface AiItemConfigUpdateRequest {
  enabled?: boolean | null
  stages?: Partial<Record<AiStage, AiStageOverride>>
  reason?: string | null
  bugSafeConfirmed?: boolean
}

export interface AiItemOverride {
  itemId: string
  projectId: string
  enabled: boolean | null
  stages: Partial<Record<AiStage, AiStageOverride>>
  reason: string | null
  hasOverride: boolean
  version: string
  updatedBy: string | null
  updatedAt: string | null
}

export interface AiEffectiveConfig {
  projectId: string
  enabled: boolean
  projectEnabled: boolean
  itemEnabledOverride: boolean | null
  itemOverridden: boolean
  stages: AiStage[]
  source: AiConfigSource
  itemStageOverrides: Partial<Record<AiStage, AiStageOverride>>
  autoAdvance: boolean
  releaseRequireApproval: boolean
  maxConcurrency: number
  stageTimeoutSeconds: number
  maxRetries: number
  precheckRules: AiPrecheckRules
}

// ---------------------------------------------------------------------------
// 预检
// ---------------------------------------------------------------------------

export interface AiPrecheckRequest {
  stage?: AiStage
  changeCategory?: AiChangeCategory | null
  bugSafeConfirmed?: boolean
}

export interface AiPrecheckCheck {
  ruleKey: string
  status: AiCheckStatus
  message: string
  evidence: Record<string, unknown>
}

export interface AiPrecheckResultRecord {
  id: string | null
  result: AiPrecheckResult
  checks: AiPrecheckCheck[]
  ruleVersion: string
  inputSnapshot: Record<string, unknown>
  stage: string
  changeCategory: string | null
  bugSafeConfirmed: boolean | null
  createdAt: string | null
  stale: boolean
}

export function precheckBlockingChecks(
  precheck: Pick<AiPrecheckResultRecord, 'checks'> | null | undefined,
): AiPrecheckCheck[] {
  return (precheck?.checks ?? []).filter((check) => check.status === 'BLOCK')
}

// ---------------------------------------------------------------------------
// 任务
// ---------------------------------------------------------------------------

export interface AiJobPayload {
  stage: AiStage
  changeCategory?: AiChangeCategory | null
  bugSafeConfirmed?: boolean
  idempotencyKey?: string
  skipPrerequisites?: boolean
  targetNode?: string | null
  /** 目标 agent（REGENT 节点按 agentId 路由）；未选择时不发送。 */
  targetAgent?: string
  /** 思考等级；未选择时不发送。 */
  thinkingLevel?: AiThinkingLevel
}

export interface AiRetryPayload {
  feedback?: string | null
  idempotencyKey?: string
  /** 人工触发 prompt 补充模式：文档引用追加完整绝对路径。 */
  includeAbsoluteDocPaths?: boolean
}

export interface AiLinkedBug {
  itemId: string
  itemKey: string
  projectKey: string
  title: string
  stateName: string
  stateCategory: string
  closed: boolean
}

export type AiBugSeverity = 'blocker' | 'critical' | 'major' | 'minor'
export type AiBugPriority = 'P0' | 'P1' | 'P2' | 'P3'

export interface AiSimilarErrorJob {
  id: string
  projectId: string
  projectKey: string
  projectName: string
  itemId: string
  itemKey: string
  itemTitle: string
  itemType: AiItemType
  stage: AiStage
  stageLabel: string
  status: AiJobStatus
  errorCode: string | null
  errorSummary: string
  leaseOwner: string | null
  occurredAt: string | null
  createdAt: string
  current: boolean
  defaultSelected: boolean
  hasOpenLinkedBug: boolean
  linkedBugs: AiLinkedBug[]
}

export interface AiSimilarErrorsResponse {
  jobId: string
  projectId: string
  projectKey: string
  projectName: string
  stage: AiStage
  stageLabel: string
  errorCode: string
  errorFingerprint: string
  normalizedSummary: string
  suggestedTitle: string
  suggestedDescription: string
  suggestedSeverity: AiBugSeverity
  suggestedPriority: AiBugPriority
  canCreateBug: boolean
  canTakeover: boolean
  hasOpenLinkedBug: boolean
  openLinkedBugs: AiLinkedBug[]
  similarJobs: AiSimilarErrorJob[]
}

export interface AiCreateBugFromJobRequest {
  title: string
  description?: string | null
  severity?: AiBugSeverity
  priority?: AiBugPriority
  linkJobIds: string[]
  takeoverLinked?: boolean
  idempotencyKey?: string
}

export interface AiLinkBugToJobsRequest {
  bugItemKey: string
  linkJobIds: string[]
  takeoverLinked?: boolean
}

export interface AiCreateBugFromJobResponse {
  bug: AiLinkedBug
  linkedJobIds: string[]
  takenOverJobIds: string[]
  errorFingerprint: string
  idempotentReplay: boolean
}

export interface AiLinkedAiJobsResponse {
  bugItemKey: string
  bugStateName: string
  bugStateCategory: string
  bugCompleted: boolean
  canManageAi: boolean
  retryableCount: number
  jobs: AiJob[]
}

/** 人工指派 Agent 执行节点请求（对齐 STEADTRACK-44）。 */
export interface AiAssignNodePayload {
  targetNode: string
  reason?: string | null
  idempotencyKey?: string
}

/** 运行中任务取消并转移节点请求（STEADTRACK-82）。 */
export interface AiTransferNodePayload {
  targetNode: string
  reason?: string | null
  idempotencyKey?: string
}

export interface AiJob {
  id: string
  projectId: string
  projectKey: string
  projectName: string
  itemId: string
  itemKey: string
  itemType: AiItemType
  itemTitle: string
  stage: AiStage
  stageLabel: string
  status: AiJobStatus
  triggerMode: AiJobTriggerMode
  configSource: AiConfigMode | null
  attempt: number
  retryCount: number
  idempotencyKey: string
  payload: Record<string, unknown>
  result: Record<string, unknown>
  errorCode: string | null
  errorMessage: string | null
  leaseOwner: string | null
  /** 指定执行器节点名称；为空时表示未指定，由任意在线节点竞争领取。 */
  targetNode?: string | null
  /** 目标 agent（REGENT 路由）。 */
  targetAgent: string | null
  /** 任务思考等级。 */
  thinkingLevel: string | null
  /** REGENT 执行器结果视图；旧任务或未产生结果时为 null。 */
  regentResult: AiRegentResult | null
  leaseExpiresAt: string | null
  heartbeatAt: string | null
  nextAttemptAt: string | null
  cancelRequested: boolean
  cancellationReason: string | null
  startedAt: string | null
  finishedAt: string | null
  elapsedSeconds: string | null
  createdBy: string | null
  createdByName: string | null
  createdAt: string
  updatedAt: string
  active: boolean
  canCancel: boolean
  canRetry: boolean
  canTakeover: boolean
  canApproveRelease: boolean
  canAssign?: boolean
  /** 合并任务集（STEADTRACK-99）：仅属于合并任务集 TASK 成员时由后端收紧。 */
  canMerge?: boolean
  mergeSetId?: string | number | null
  mergeSet?: AiMergeSetSummary | null
  inMergeSet?: boolean
  waitingHuman: boolean
  eventSummary: string | null
  eventCount: number
  events: AiJobEvent[]
  linkedBugs?: AiLinkedBug[]
}

export interface AiItemConfig {
  featureEnabled: boolean
  projectId: string
  projectKey: string
  projectName: string
  itemId: string
  itemKey: string
  itemType: AiItemType
  canManage: boolean
  version: string
  projectVersion: string
  /** BUG 持久化安全确认；仅项目 MANAGE_PROJECT 可修改。 */
  bugSafeConfirmed: boolean
  effective: AiEffectiveConfig
  projectConfig: AiProjectConfig
  itemOverride: AiItemOverride
  latestPrecheck: AiPrecheckResultRecord | null
  latestByStage: Partial<Record<AiStage, AiJob>>
  activeJob: AiJob | null
  recentConfigChanges: AiJobEvent[]
}

export interface AiProjectCronSetting {
  projectId: string
  projectKey: string
  projectName: string
  configMode: AiConfigMode
  effectiveSource: AiConfigMode
  enabled: boolean
  cronEnabled: boolean
  cronExpression: string
  updatedBy: string | null
  updatedByName: string | null
  updatedAt: string | null
}

export interface AiGlobalConfigUpdateRequest {
  stages: AiStage[]
  autoAdvance: boolean
  releaseRequireApproval: boolean
  maxConcurrency: number
  stageTimeoutSeconds: number
  maxRetries: number
  precheckRules: AiPrecheckRules
  cronEnabled: boolean
  cronExpression: string
  defaultStage: AiStage | null
  defaultChangeCategory: AiChangeCategory | null
  executorMode?: AiExecutorMode
  leaseSeconds?: number
  heartbeatIntervalSeconds?: number
  executorHeartbeatTimeoutSeconds?: number
  pollIntervalMs?: number
  maxGlobalConcurrency?: number
  scheduleEnabled?: boolean
  scheduleTickMs?: number
  scheduleMaxSlotsPerProject?: number
}

/** 运行时调度/执行配置局部更新（仅管理员，其余字段由后端保留当前值）。 */
export interface AiRuntimeConfigUpdateRequest {
  executorMode?: AiExecutorMode
  leaseSeconds?: number
  heartbeatIntervalSeconds?: number
  executorHeartbeatTimeoutSeconds?: number
  pollIntervalMs?: number
  maxGlobalConcurrency?: number
  scheduleEnabled?: boolean
  scheduleTickMs?: number
  scheduleMaxSlotsPerProject?: number
}

export interface AiGlobalConfig {
  featureEnabled: boolean
  editable: boolean
  stages: AiStage[]
  autoAdvance: boolean
  releaseRequireApproval: boolean
  maxConcurrency: number
  stageTimeoutSeconds: number
  maxRetries: number
  precheckRules: AiPrecheckRules
  cronEnabled: boolean
  cronExpression: string
  defaultStage: AiStage | null
  defaultChangeCategory: AiChangeCategory | null
  version: string
  updatedBy: string | null
  updatedByName: string | null
  updatedAt: string | null
  projectCronSettings: AiProjectCronSetting[]
  executorConfig: AiExecutorRuntimeConfig
  executorNodes: AiExecutorNode[]
  agentPoolSummary: AiAgentPoolSummary
  /** 管理员全局接口返回全部未删除项目工作空间；非管理员为空数组。 */
  projectWorkspaces?: AiProjectWorkspace[]
}

export interface AiJobSummary {
  pending: number | string
  processing: number | string
  completed: number | string
  exception: number | string
  total: number | string
  active?: number | string
  waitingApproval?: number | string
}

export interface AiJobPoolQuery {
  view?: AiJobPoolView
  projectKey?: string
  itemType?: string
  stage?: AiStage
  status?: AiJobStatus
  q?: string
  page?: number
  size?: number
}

export interface AiJobSummaryQuery {
  projectKey?: string
  itemType?: string
  stage?: AiStage
  q?: string
}

export interface AiVersionConflictDetails {
  currentVersion?: string | number
  expectedVersion?: string | number
}

// ---------------------------------------------------------------------------
// 请求辅助
// ---------------------------------------------------------------------------

function itemPath(itemKey: string): string {
  return `/work-items/${encodeURIComponent(itemKey)}`
}

function projectPath(projectKey: string): string {
  return `/projects/${encodeURIComponent(projectKey)}`
}

/** 与后端 ETag 格式一致（`Etag.format(version)` → `"<version>"`）。 */
export function aiIfMatch(version: string | number): string {
  return `"${String(version)}"`
}

/** 生成幂等键：优先 Web Crypto randomUUID，旧环境回退到时间戳 + 随机数。 */
export function createAiIdempotencyKey(prefix = 'ai'): string {
  const random =
    typeof globalThis.crypto !== 'undefined' && typeof globalThis.crypto.randomUUID === 'function'
      ? globalThis.crypto.randomUUID()
      : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`
  return `${prefix}-${random}`
}

function idempotencyHeaders(key: string | undefined): Record<string, string> {
  return key ? { 'Idempotency-Key': key } : {}
}

const SILENT = { silentBusinessCodes: AI_ERROR_CODES }

// ---------------------------------------------------------------------------
// 配置与预检接口
// ---------------------------------------------------------------------------

export function fetchGlobalAiConfig(): Promise<AiGlobalConfig> {
  return request<AiGlobalConfig>({
    url: '/ai-config/global',
    method: 'GET',
    ...SILENT,
  }).then((res) => res.data)
}

/** 乐观锁：If-Match 使用读取时返回的 version（等价于响应头 ETag）。 */
export function updateGlobalAiConfig(
  version: string | number,
  payload: AiGlobalConfigUpdateRequest | AiRuntimeConfigUpdateRequest,
): Promise<AiGlobalConfig> {
  return request<AiGlobalConfig>({
    url: '/ai-config/global',
    method: 'PUT',
    headers: { 'If-Match': aiIfMatch(version) },
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员手动覆盖节点状态（强制覆盖心跳自检）；ONLINE 仅用于兼容历史数据展示，平台已移除强制上线。 */
export function setAiExecutorNodeManualOverride(
  nodeId: string,
  status: AiNodeManualOverride,
  reason: string | null = null,
): Promise<AiExecutorNode> {
  const trimmed = reason?.trim() ?? ''
  return request<AiExecutorNode>({
    url: `/ai-config/executor-nodes/${encodeURIComponent(nodeId)}/manual-override`,
    method: 'PUT',
    data: { status, reason: trimmed || null },
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员取消节点手动覆盖，恢复按心跳自检判定在线状态。 */
export function clearAiExecutorNodeManualOverride(nodeId: string): Promise<AiExecutorNode> {
  return request<AiExecutorNode>({
    url: `/ai-config/executor-nodes/${encodeURIComponent(nodeId)}/manual-override`,
    method: 'DELETE',
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员创建远程 Agent 节点；响应不含 token。 */
export function createAiExecutorNode(
  payload: AiExecutorNodeCreateRequest,
): Promise<AiExecutorNode> {
  return request<AiExecutorNode>({
    url: '/ai-config/executor-nodes',
    method: 'POST',
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员更新远程 Agent 节点；token 留空时调用方不得传入该字段。 */
export function updateAiExecutorNode(
  nodeId: string,
  payload: AiExecutorNodeUpdateRequest,
): Promise<AiExecutorNode> {
  return request<AiExecutorNode>({
    url: `/ai-config/executor-nodes/${encodeURIComponent(nodeId)}`,
    method: 'PUT',
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员轮换节点 Token（新 Token 仅此一次返回，旧 Token 保留 5 分钟宽限期）。 */
export function rotateAiExecutorNodeToken(
  nodeId: string,
): Promise<AiExecutorNodeTokenRotated> {
  return request<AiExecutorNodeTokenRotated>({
    url: `/ai-config/executor-nodes/${encodeURIComponent(nodeId)}/rotate-token`,
    method: 'POST',
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员删除远程 Agent 节点。 */
export function deleteAiExecutorNode(nodeId: string): Promise<ApiResponse> {
  return request<ApiResponse>({
    url: `/ai-config/executor-nodes/${encodeURIComponent(nodeId)}`,
    method: 'DELETE',
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员生成远程 Agent 随机接入码（明文与接入指令仅此一次返回）。 */
export function createAiExecutorEnrollCode(
  payload: AiExecutorEnrollCodeCreateRequest = {},
): Promise<AiExecutorEnrollCodeCreated> {
  return request<AiExecutorEnrollCodeCreated>({
    url: '/ai-config/executor-enroll-codes',
    method: 'POST',
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员查看近期接入码记录（脱敏）。 */
export function listAiExecutorEnrollCodes(): Promise<AiExecutorEnrollCode[]> {
  return request<AiExecutorEnrollCode[]>({
    url: '/ai-config/executor-enroll-codes',
    method: 'GET',
    ...SILENT,
  }).then((res) => res.data)
}

/** 管理员撤销未使用的随机接入码。 */
export function revokeAiExecutorEnrollCode(id: string): Promise<AiExecutorEnrollCode> {
  return request<AiExecutorEnrollCode>({
    url: `/ai-config/executor-enroll-codes/${encodeURIComponent(id)}`,
    method: 'DELETE',
    ...SILENT,
  }).then((res) => res.data)
}

function compactParams(query: Record<string, string | number | null | undefined>): Record<string, string | number> {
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

export function listAllAiJobs(query: AiJobPoolQuery = {}): Promise<PageResult<AiJob>> {
  return request<PageResult<AiJob>>({
    url: '/ai-jobs',
    method: 'GET',
    params: compactParams({
      view: query.view,
      projectKey: query.projectKey,
      itemType: query.itemType,
      stage: query.stage,
      status: query.status,
      q: query.q,
      page: query.page,
      size: query.size,
    }),
    ...SILENT,
  }).then((res) => res.data)
}

export function fetchAiJobSummary(query: AiJobSummaryQuery = {}): Promise<AiJobSummary> {
  return request<AiJobSummary>({
    url: '/ai-jobs/summary',
    method: 'GET',
    params: compactParams({
      projectKey: query.projectKey,
      itemType: query.itemType,
      stage: query.stage,
      q: query.q,
    }),
    ...SILENT,
  }).then((res) => res.data)
}

export function fetchProjectAiConfig(projectKey: string): Promise<AiProjectConfig> {
  return request<AiProjectConfig>({
    url: `${projectPath(projectKey)}/ai-config`,
    method: 'GET',
    ...SILENT,
  }).then((res) => res.data)
}

/** 乐观锁：If-Match 使用读取时返回的 version（等价于响应头 ETag）。 */
export function updateProjectAiConfig(
  projectKey: string,
  version: string | number,
  payload: AiProjectConfigUpdateRequest,
): Promise<AiProjectConfig> {
  return request<AiProjectConfig>({
    url: `${projectPath(projectKey)}/ai-config`,
    method: 'PUT',
    headers: { 'If-Match': aiIfMatch(version) },
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

export function fetchProjectWorkspace(projectKey: string): Promise<AiProjectWorkspace> {
  return request<AiProjectWorkspace>({
    url: `${projectPath(projectKey)}/workspace`,
    method: 'GET',
    ...SILENT,
  }).then((res) => res.data)
}

/** 乐观锁：If-Match 使用读取时返回的 version（等价于响应头 ETag）。 */
export function updateProjectWorkspace(
  projectKey: string,
  version: string | number,
  payload: AiProjectWorkspaceUpdateRequest,
): Promise<AiProjectWorkspace> {
  return request<AiProjectWorkspace>({
    url: `${projectPath(projectKey)}/workspace`,
    method: 'PUT',
    headers: { 'If-Match': aiIfMatch(version) },
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

export function fetchItemAiConfig(itemKey: string): Promise<AiItemConfig> {
  return request<AiItemConfig>({
    url: `${itemPath(itemKey)}/ai-config`,
    method: 'GET',
    ...SILENT,
  }).then((res) => res.data)
}

/** If-Match 使用 ItemAiConfigResponse.version（需求覆盖版本，不是项目版本）。 */
export function updateItemAiConfig(
  itemKey: string,
  version: string | number,
  payload: AiItemConfigUpdateRequest,
): Promise<AiItemConfig> {
  return request<AiItemConfig>({
    url: `${itemPath(itemKey)}/ai-config`,
    method: 'PUT',
    headers: { 'If-Match': aiIfMatch(version) },
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

export function runAiPrecheck(
  itemKey: string,
  payload: AiPrecheckRequest,
): Promise<AiPrecheckResultRecord> {
  return request<AiPrecheckResultRecord>({
    url: `${itemPath(itemKey)}/ai-precheck`,
    method: 'POST',
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

// ---------------------------------------------------------------------------
// 任务接口
// ---------------------------------------------------------------------------

export function listAiJobs(
  itemKey: string,
  query: { page?: number; size?: number } = {},
): Promise<PageResult<AiJob>> {
  const params: Record<string, number> = {}
  if (query.page !== undefined) {
    params.page = query.page
  }
  if (query.size !== undefined) {
    params.size = query.size
  }
  return request<PageResult<AiJob>>({
    url: `${itemPath(itemKey)}/ai-jobs`,
    method: 'GET',
    params,
    ...SILENT,
  }).then((res) => res.data)
}

export function triggerAiJob(itemKey: string, payload: AiJobPayload): Promise<AiJob> {
  return request<AiJob>({
    url: `${itemPath(itemKey)}/ai-jobs`,
    method: 'POST',
    headers: idempotencyHeaders(payload.idempotencyKey),
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

export function fetchAiJob(jobId: string): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}`,
    method: 'GET',
    ...SILENT,
  }).then((res) => res.data)
}

export function cancelAiJob(jobId: string, reason: string | null = null): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/cancel`,
    method: 'POST',
    data: { reason },
    ...SILENT,
  }).then((res) => res.data)
}

export function retryAiJob(jobId: string, payload: AiRetryPayload = {}): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/retry`,
    method: 'POST',
    headers: idempotencyHeaders(payload.idempotencyKey),
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

export function takeoverAiJob(jobId: string, reason: string | null = null): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/takeover`,
    method: 'POST',
    data: { reason },
    ...SILENT,
  }).then((res) => res.data)
}

export function approveAiRelease(jobId: string, note: string | null = null): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/approve-release`,
    method: 'POST',
    data: { note },
    ...SILENT,
  }).then((res) => res.data)
}

/** 归档历史异常任务（不改变任务状态，仅从任务池隐藏）。 */
export function archiveAiJob(jobId: string, reason: string | null = null): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/archive`,
    method: 'POST',
    data: { reason },
    ...SILENT,
  }).then((res) => res.data)
}

/** 取消归档历史异常任务。 */
export function unarchiveAiJob(jobId: string): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/archive`,
    method: 'DELETE',
    ...SILENT,
  }).then((res) => res.data)
}

/** 查询当前异常单的归一化指纹、预填建议与同项目相似异常单列表（STEADTRACK-73）。 */
export function fetchSimilarAiErrors(
  jobId: string,
  limit = 50,
): Promise<AiSimilarErrorsResponse> {
  return request<AiSimilarErrorsResponse>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/similar-errors`,
    method: 'GET',
    params: { limit },
    ...SILENT,
  }).then((res) => res.data)
}

/** 从异常单创建 BUG 修复单并归并关联同项目异常任务（STEADTRACK-73，支持 Idempotency-Key）。 */
export function createBugFromAiJob(
  jobId: string,
  payload: AiCreateBugFromJobRequest,
): Promise<AiCreateBugFromJobResponse> {
  return request<AiCreateBugFromJobResponse>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/create-bug`,
    method: 'POST',
    headers: idempotencyHeaders(payload.idempotencyKey),
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 人工指派任务给指定 Agent 执行节点（对齐 STEADTRACK-44）。 */
export function assignAiJobNode(jobId: string, payload: AiAssignNodePayload): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/assign`,
    method: 'POST',
    headers: idempotencyHeaders(payload.idempotencyKey),
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 取消待派发任务的执行节点指派，解除 targetNode 绑定（STEADTRACK-82）。 */
export function unassignAiJobNode(jobId: string, reason: string | null = null): Promise<AiJob> {
  const trimmed = reason?.trim() ?? ''
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/assign`,
    method: 'DELETE',
    params: trimmed ? { reason: trimmed } : undefined,
    ...SILENT,
  }).then((res) => res.data)
}

/** 将异常任务追加关联至同项目既有 BUG 修复单（STEADTRACK-73）。 */
export function linkBugToAiJobs(
  jobId: string,
  payload: AiLinkBugToJobsRequest,
): Promise<AiCreateBugFromJobResponse> {
  return request<AiCreateBugFromJobResponse>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/link-bug`,
    method: 'POST',
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 查询 BUG 工作项关联的 AI 异常任务清单（STEADTRACK-73）。 */
export function fetchWorkItemLinkedAiJobs(itemKey: string): Promise<AiLinkedAiJobsResponse> {
  return request<AiLinkedAiJobsResponse>({
    url: `${itemPath(itemKey)}/linked-ai-jobs`,
    method: 'GET',
    ...SILENT,
  }).then((res) => res.data)
}

/** 运行中任务取消原执行器任务并转移到新执行节点（STEADTRACK-82）。 */
export function transferAiJobNode(jobId: string, payload: AiTransferNodePayload): Promise<AiJob> {
  return request<AiJob>({
    url: `/ai-jobs/${encodeURIComponent(jobId)}/transfer`,
    method: 'POST',
    headers: idempotencyHeaders(payload.idempotencyKey),
    data: payload,
    ...SILENT,
  }).then((res) => res.data)
}

/** 历史只读兼容：`AiJob.mergeSet` 摘要形态（后端 `AiJobResponse.mergeSet`）。 */
export interface AiMergeSetSummary {
  id: string | number
  setKey: string
  status: string
  branchName?: string | null
  baseBranch?: string | null
  mrUrl?: string | null
  supersededBySetId?: string | number | null
  supersededBySetKey?: string | null
}
