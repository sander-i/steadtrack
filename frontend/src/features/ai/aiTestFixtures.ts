// SPDX-License-Identifier: MIT
/**
 * AI 自动化前端单测夹具（仅测试使用）。
 */
import {
  isAssignableJobStatus,
  type AiAgentPoolSummary,
  type AiCustomProjectConfig,
  type AiEffectiveConfig,
  type AiExecutorNode,
  type AiExecutorRuntimeConfig,
  type AiGlobalConfig,
  type AiItemConfig,
  type AiItemOverride,
  type AiJob,
  type AiJobEvent,
  type AiJobSummary,
  type AiPrecheckCheck,
  type AiPrecheckResultRecord,
  type AiProjectConfig,
  type AiProjectConfigUpdateRequest,
  type AiProjectCronSetting,
  type AiProjectWorkspace,
} from '@/api/ai'

export function makeJobEvent(overrides: Partial<AiJobEvent> = {}): AiJobEvent {
  return {
    id: 'e1',
    jobId: '101',
    projectId: '1',
    seq: 1,
    eventType: 'JOB_CREATED',
    message: '任务已创建',
    data: {},
    createdAt: '2026-12-18T02:00:00Z',
    ...overrides,
  }
}

export function makeJob(overrides: Partial<AiJob> = {}): AiJob {
  const status = overrides.status ?? 'QUEUED'
  return {
    id: '101',
    projectId: '1',
    projectKey: 'PAY',
    projectName: '支付网关',
    itemId: '12',
    itemKey: 'PAY-12',
    itemType: 'REQUIREMENT',
    itemTitle: '支付回调重试',
    stage: 'CODING',
    stageLabel: 'AI 开发',
    status,
    triggerMode: 'MANUAL',
    configSource: null,
    attempt: 1,
    retryCount: 0,
    idempotencyKey: 'key-1',
    payload: {},
    result: {},
    errorCode: null,
    errorMessage: null,
    leaseOwner: null,
    targetNode: null,
    targetAgent: null,
    thinkingLevel: null,
    regentResult: null,
    leaseExpiresAt: null,
    heartbeatAt: null,
    nextAttemptAt: null,
    cancelRequested: false,
    cancellationReason: null,
    startedAt: null,
    finishedAt: null,
    elapsedSeconds: null,
    createdBy: 'u1',
    createdByName: '张三',
    createdAt: '2026-12-18T02:00:00Z',
    updatedAt: '2026-12-18T02:00:00Z',
    active: false,
    canCancel: false,
    canRetry: false,
    canTakeover: false,
    canApproveRelease: false,
    canAssign: isAssignableJobStatus(status),
    waitingHuman: false,
    eventSummary: null,
    eventCount: 0,
    events: [],
    linkedBugs: [],
    ...overrides,
  }
}

export function makePrecheck(
  overrides: Partial<AiPrecheckResultRecord> = {},
): AiPrecheckResultRecord {
  return {
    id: '501',
    result: 'PASS',
    checks: [{ ruleKey: 'type_allowed', status: 'PASS', message: '类型允许', evidence: {} }],
    ruleVersion: 'v1',
    inputSnapshot: {},
    stage: 'CODING',
    changeCategory: 'ADD_FIELD',
    bugSafeConfirmed: null,
    createdAt: '2026-12-18T01:59:00Z',
    stale: false,
    ...overrides,
  }
}

export function makeChecks(): AiPrecheckCheck[] {
  return [
    { ruleKey: 'type_allowed', status: 'PASS', message: '工作项类型允许', evidence: {} },
    { ruleKey: 'high_risk_keyword', status: 'BLOCK', message: '命中高风险关键词：支付', evidence: {} },
  ]
}

export function makeEffective(overrides: Partial<AiEffectiveConfig> = {}): AiEffectiveConfig {
  return {
    projectId: '1',
    enabled: true,
    projectEnabled: true,
    itemEnabledOverride: null,
    itemOverridden: false,
    stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
    source: 'PROJECT_DEFAULT',
    itemStageOverrides: {},
    autoAdvance: true,
    releaseRequireApproval: true,
    maxConcurrency: 1,
    stageTimeoutSeconds: 7200,
    maxRetries: 2,
    precheckRules: {
      allowedTypes: ['REQUIREMENT', 'BUG'],
      estimateThresholdHours: 16,
      childThreshold: 5,
      highRiskKeywords: ['支付'],
      allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
      repositoryUrl: 'https://git.example.com/team/repo.git',
      gitlabProjectId: 'team/repo',
      previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    },
    ...overrides,
  }
}

export function makeCustomConfig(
  overrides: Partial<AiCustomProjectConfig> = {},
): AiCustomProjectConfig {
  return {
    stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
    autoAdvance: true,
    releaseRequireApproval: true,
    maxConcurrency: 1,
    stageTimeoutSeconds: 7200,
    maxRetries: 2,
    precheckRules: {
      allowedTypes: ['REQUIREMENT', 'BUG'],
      estimateThresholdHours: 16,
      childThreshold: 5,
      highRiskKeywords: ['支付', '认证'],
      allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
      repositoryUrl: 'https://git.example.com/team/repo.git',
      gitlabProjectId: 'team/repo',
      previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    },
    cronEnabled: false,
    cronExpression: '0 0 2 * * *',
    defaultStage: 'CODING',
    defaultChangeCategory: 'ADD_FIELD',
    ...overrides,
  }
}

export function makeProjectConfig(overrides: Partial<AiProjectConfig> = {}): AiProjectConfig {
  return {
    projectId: '1',
    projectKey: 'PAY',
    projectName: '支付网关',
    featureEnabled: true,
    enabled: true,
    configMode: 'CUSTOM',
    effectiveSource: 'CUSTOM',
    stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
    autoAdvance: true,
    releaseRequireApproval: true,
    maxConcurrency: 1,
    stageTimeoutSeconds: 7200,
    maxRetries: 2,
    precheckRules: {
      allowedTypes: ['REQUIREMENT', 'BUG'],
      estimateThresholdHours: 16,
      childThreshold: 5,
      highRiskKeywords: ['支付', '认证'],
      allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
      repositoryUrl: 'https://git.example.com/team/repo.git',
      gitlabProjectId: 'team/repo',
      previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    },
    cronEnabled: false,
    cronExpression: '0 0 2 * * *',
    defaultStage: 'CODING',
    defaultChangeCategory: 'ADD_FIELD',
    customConfig: makeCustomConfig(),
    version: '4',
    updatedBy: 'u1',
    updatedByName: '张三',
    updatedAt: '2026-12-17T02:00:00Z',
    executorNodes: [
      {
        id: 'node-1',
        name: 'runner-1',
        status: 'ONLINE',
        online: true,
        lastHeartbeatAt: '2026-12-18T01:59:00Z',
        activeJobs: 1,
        capabilities: { stages: ['CODING', 'TESTING'] },
        apiProtocol: 'LEGACY',
        agentClass: null,
        agents: [],
        effectiveMaxConcurrency: 1,
        lastClaimAt: null,
      },
    ],
    recentChanges: [
      makeJobEvent({
        id: 'ev-1',
        jobId: null,
        eventType: 'PROJECT_CONFIG_UPDATED',
        message: '更新项目 AI 配置',
      }),
    ],
    ...overrides,
  }
}

export function makeItemOverride(overrides: Partial<AiItemOverride> = {}): AiItemOverride {
  return {
    itemId: '12',
    projectId: '1',
    enabled: null,
    stages: {},
    reason: null,
    hasOverride: false,
    version: '2',
    updatedBy: null,
    updatedAt: null,
    ...overrides,
  }
}

export function makeItemConfig(overrides: Partial<AiItemConfig> = {}): AiItemConfig {
  const projectConfig = overrides.projectConfig ?? makeProjectConfig()
  return {
    featureEnabled: true,
    projectId: '1',
    projectKey: 'PAY',
    projectName: '支付网关',
    itemId: '12',
    itemKey: 'PAY-12',
    itemType: 'REQUIREMENT',
    canManage: true,
    version: '2',
    projectVersion: projectConfig.version,
    bugSafeConfirmed: false,
    effective: makeEffective({
      itemOverridden: projectConfig.enabled !== undefined ? false : false,
    }),
    projectConfig,
    itemOverride: makeItemOverride(),
    latestPrecheck: null,
    latestByStage: {},
    activeJob: null,
    recentConfigChanges: [],
    ...overrides,
  }
}

export function makeProjectUpdatePayload(): AiProjectConfigUpdateRequest {
  return {
    enabled: true,
    configMode: 'CUSTOM',
    stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
    autoAdvance: true,
    releaseRequireApproval: true,
    maxConcurrency: 2,
    stageTimeoutSeconds: 7200,
    maxRetries: 2,
    precheckRules: {
      allowedTypes: ['REQUIREMENT', 'BUG'],
      estimateThresholdHours: 16,
      childThreshold: 5,
      highRiskKeywords: ['支付'],
      allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
      repositoryUrl: 'https://git.example.com/team/repo.git',
      gitlabProjectId: 'team/repo',
      previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    },
    cronEnabled: false,
    cronExpression: '0 0 2 * * *',
    defaultStage: 'CODING',
    defaultChangeCategory: 'ADD_FIELD',
  }
}

export function makeProjectCronSetting(
  overrides: Partial<AiProjectCronSetting> = {},
): AiProjectCronSetting {
  return {
    projectId: '1',
    projectKey: 'PAY',
    projectName: '支付网关',
    configMode: 'CUSTOM',
    effectiveSource: 'CUSTOM',
    enabled: true,
    cronEnabled: true,
    cronExpression: '0 0 2 * * *',
    updatedBy: 'u1',
    updatedByName: '张三',
    updatedAt: '2026-12-17T02:00:00Z',
    ...overrides,
  }
}

export function makeExecutorRuntimeConfig(
  overrides: Partial<AiExecutorRuntimeConfig> = {},
): AiExecutorRuntimeConfig {
  return {
    mode: 'REMOTE_AGENT',
    defaultNodeName: 'runner-1',
    serviceTokenConfigured: true,
    configuredNodeCount: 2,
    leaseSeconds: 60,
    heartbeatIntervalSeconds: 15,
    executorHeartbeatTimeoutSeconds: 45,
    pollIntervalMs: 3000,
    maxGlobalConcurrency: 4,
    scheduleEnabled: true,
    scheduleTickMs: 30000,
    scheduleMaxSlotsPerProject: 10,
    localMock: false,
    editable: true,
    ...overrides,
  }
}

export function makeExecutorNode(overrides: Partial<AiExecutorNode> = {}): AiExecutorNode {
  return {
    id: 'node-1',
    name: 'runner-1',
    status: 'ONLINE',
    online: true,
    lastHeartbeatAt: '2026-12-18T01:59:00Z',
    activeJobs: 1,
    capabilities: { stages: ['CODING', 'TESTING'] },
    heartbeatStatus: 'ONLINE',
    manualOverride: null,
    manualOverrideBy: null,
    manualOverrideAt: null,
    manualOverrideReason: null,
    maxConcurrency: 1,
    scheduleWindow: null,
    scheduleTimezone: 'Asia/Shanghai',
    withinScheduleWindow: true,
    nightAutoAdvance: false,
    drainMode: false,
    runtimeConfig: {},
    configVersion: '1',
    configEtag: '"node-1-v1"',
    appliedConfigVersion: null,
    appliedConfig: {},
    configSynced: false,
    apiProtocol: 'LEGACY',
    agentClass: null,
    agents: [],
    effectiveMaxConcurrency: 1,
    lastClaimAt: null,
    ...overrides,
  }
}

export function makeAgentPoolSummary(
  overrides: Partial<AiAgentPoolSummary> = {},
): AiAgentPoolSummary {
  return {
    total: 2,
    online: 1,
    offline: 1,
    activeJobs: 1,
    ...overrides,
  }
}

export function makeExecutorNodes(): AiExecutorNode[] {
  return [
    makeExecutorNode(),
    makeExecutorNode({
      id: 'node-2',
      name: 'runner-2',
      status: 'OFFLINE',
      online: false,
      lastHeartbeatAt: null,
      activeJobs: 0,
      capabilities: { stages: ['ACCEPTANCE', 'RELEASE'] },
    }),
  ]
}

export function makeProjectWorkspace(
  overrides: Partial<AiProjectWorkspace> = {},
): AiProjectWorkspace {
  return {
    projectId: '1',
    projectKey: 'PAY',
    projectName: '支付网关',
    name: '支付网关主工作空间',
    workspacePath: '/opt/steadtrack/workspace/pay',
    repositoryUrl: 'https://git.example.com/team/repo.git',
    gitlabProjectId: '12345',
    defaultBranch: 'main',
    previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    hasRepositoryLink: true,
    hasPreviewTemplate: true,
    repositoryMappingComplete: true,
    version: '2',
    updatedBy: 'u1',
    updatedByName: '张三',
    updatedAt: '2026-12-18T02:00:00Z',
    ...overrides,
  }
}

export function makeGlobalConfig(overrides: Partial<AiGlobalConfig> = {}): AiGlobalConfig {
  return {
    featureEnabled: true,
    editable: true,
    stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
    autoAdvance: true,
    releaseRequireApproval: true,
    maxConcurrency: 2,
    stageTimeoutSeconds: 7200,
    maxRetries: 2,
    precheckRules: {
      allowedTypes: ['REQUIREMENT', 'BUG'],
      estimateThresholdHours: 16,
      childThreshold: 5,
      highRiskKeywords: ['支付', '认证'],
      allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
      repositoryUrl: '',
      gitlabProjectId: '',
      previewUrlTemplate: '',
    },
    cronEnabled: false,
    cronExpression: '0 0 2 * * *',
    defaultStage: 'CODING',
    defaultChangeCategory: 'ADD_FIELD',
    version: '3',
    updatedBy: 'u1',
    updatedByName: '系统管理员',
    updatedAt: '2026-12-17T02:00:00Z',
    projectCronSettings: [makeProjectCronSetting()],
    executorConfig: makeExecutorRuntimeConfig(),
    executorNodes: makeExecutorNodes(),
    agentPoolSummary: makeAgentPoolSummary(),
    projectWorkspaces: [makeProjectWorkspace()],
    ...overrides,
  }
}

export function makeJobSummary(overrides: Partial<AiJobSummary> = {}): AiJobSummary {
  const base: AiJobSummary = {
    pending: 2,
    processing: 3,
    completed: 10,
    exception: 1,
    total: 16,
    waitingApproval: 0,
    ...overrides,
  }
  if (overrides.active === undefined) {
    const pending = Number(base.pending ?? 0)
    const processing = Number(base.processing ?? 0)
    base.active =
      Number.isFinite(pending) && Number.isFinite(processing) ? pending + processing : 0
  }
  return base
}
