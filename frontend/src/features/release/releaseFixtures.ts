// SPDX-License-Identifier: MIT
/**
 * 联合迭代发布域测试用强类型 Fixture 工厂（严禁使用 any）。
 */
import type {
  ConflictResolutionResponse,
  DeliveryCandidateResponse,
  JointIterationCapabilities,
  JointIterationDetailResponse,
  JointIterationEventResponse,
  JointIterationSummaryResponse,
  ProjectReleasePolicyResponse,
  PublishQueueResponse,
  ReleaseMemberResponse,
  ReleaseSnapshotResponse,
  RevisionDetailResponse,
  RevisionSummaryResponse,
} from '@/api/releases'

export const SHA_BASE = '1111111111111111111111111111111111111111'
export const SHA_BASE_NEXT = '2222222222222222222222222222222222222222'
export const SHA_SRC_1 = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
export const SHA_SRC_2 = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'
export const SHA_RES_2 = 'cccccccccccccccccccccccccccccccccccccccc'
export const SHA_INT = 'dddddddddddddddddddddddddddddddddddddddd'
export const SHA_TREE = 'eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee'
export const SHA_RELEASE = 'ffffffffffffffffffffffffffffffffffffffff'

export function makeCandidate(
  overrides: Partial<DeliveryCandidateResponse> = {},
): DeliveryCandidateResponse {
  return {
    id: '101',
    projectId: '1',
    projectKey: 'STEADTRACK',
    workItemId: '401',
    itemKey: 'STEADTRACK-43',
    itemTitle: '订单超时自动取消',
    itemType: 'REQUIREMENT',
    producerType: 'AI',
    producerRef: 'job:881',
    sourceBranch: 'agent/STEADTRACK-43',
    sourceSha: SHA_SRC_1,
    changedFiles: ['backend/src/OrderService.java'],
    acceptanceTestCommands: ['mvn test -Dtest=OrderServiceTest'],
    acceptanceTestsRef: 'tests/order',
    requirementSpecRef: 'spec/STEADTRACK-43',
    sourceUpdated: false,
    status: 'AVAILABLE',
    activeJointIterationId: null,
    registeredBy: 'ai-bot',
    createdAt: '2026-12-28T01:00:00Z',
    updatedAt: '2026-12-28T02:00:00Z',
    ...overrides,
  }
}

export function makeSummary(
  overrides: Partial<JointIterationSummaryResponse> = {},
): JointIterationSummaryResponse {
  return {
    id: '12',
    jointIterationKey: 'JI-12',
    projectId: '1',
    projectKey: 'STEADTRACK',
    iterationId: '5',
    iterationName: 'Sprint 5',
    iterationStage: 'INTEGRATION_TEST',
    title: '订单与权限联合发布',
    baseRef: 'main',
    status: 'ACTIVE',
    currentRevision: 3,
    frozenRevision: null,
    queuePosition: null,
    enqueuedAt: null,
    currentRevisionStatus: 'READY',
    currentRevisionMrUrl: 'https://gitlab.example.com/team/steadtrack/-/merge_requests/215',
    currentRevisionIntegrationBranch: 'integration/ji-12/r3',
    riskLevel: 'MEDIUM',
    memberCount: 2,
    unresolvedConflictCount: 0,
    baseDrifted: false,
    latestRemoteBaseSha: SHA_BASE,
    releaseSnapshotId: null,
    releaseTag: null,
    releaseArtifactRef: null,
    createdBy: '张三',
    createdAt: '2026-12-28T01:00:00Z',
    updatedAt: '2026-12-28T03:00:00Z',
    publishedAt: null,
    rolledBackAt: null,
    ...overrides,
  }
}

export function makeQueue(
  overrides: Partial<PublishQueueResponse> = {},
): PublishQueueResponse {
  return {
    projectId: '1',
    projectKey: 'STEADTRACK',
    baseRef: 'main',
    latestBaseSha: SHA_BASE,
    publishing: null,
    queued: [],
    ...overrides,
  }
}

export function makeMember(
  overrides: Partial<ReleaseMemberResponse> = {},
): ReleaseMemberResponse {
  return {
    id: '501',
    jointIterationId: '12',
    revisionId: '303',
    workItemId: '401',
    itemKey: 'STEADTRACK-43',
    itemTitle: '订单超时自动取消',
    itemType: 'REQUIREMENT',
    producerType: 'AI',
    producerRef: 'job:881',
    mergeOrder: 1,
    sourceBranch: 'agent/STEADTRACK-43',
    sourceSha: SHA_SRC_1,
    effectiveSha: SHA_SRC_1,
    latestSourceSha: SHA_SRC_1,
    sourceUpdated: false,
    resolutionId: null,
    resolutionKey: null,
    resolutionBranch: null,
    resolvedAgainstHash: null,
    memberStatus: 'PRECHECK_OK',
    conflictFiles: [],
    changedFiles: ['backend/src/OrderService.java'],
    acceptanceTestCommands: ['mvn test -Dtest=OrderServiceTest'],
    active: true,
    createdAt: '2026-12-28T01:00:00Z',
    updatedAt: '2026-12-28T02:00:00Z',
    ...overrides,
  }
}

export function makeResolution(
  overrides: Partial<ConflictResolutionResponse> = {},
): ConflictResolutionResponse {
  return {
    id: '901',
    resolutionKey: 'RES-9',
    jointIterationId: '12',
    revisionId: '303',
    revision: 3,
    memberId: '502',
    memberWorkItemId: '402',
    memberItemKey: 'STEADTRACK-44',
    memberItemTitle: '权限校验重构',
    conflictWithItemIds: ['401'],
    resolutionBranch: 'resolve/ji-12/STEADTRACK-44/r2',
    baseSha: SHA_BASE,
    sourceSha: SHA_SRC_2,
    resolvedCommitSha: SHA_RES_2,
    resolvedAgainstHash: 'sha256:dep-hash',
    conflictFiles: ['backend/src/SecurityConfig.java'],
    resolverType: 'AI',
    resolverRunRef: 'run:77',
    decisionSummary: '保留双方注解并合并鉴权路由规则',
    impactAnalysis: { summary: '影响订单与认证模块', affectedModules: ['order', 'auth'] },
    testResults: {
      results: [
        {
          workItemId: '401',
          itemKey: 'STEADTRACK-43',
          passed: true,
          commands: ['mvn test -Dtest=OrderServiceTest'],
          durationMs: 1200,
        },
        {
          workItemId: '402',
          itemKey: 'STEADTRACK-44',
          passed: true,
          commands: ['mvn test -Dtest=SecurityConfigTest'],
          durationMs: 980,
        },
      ],
    },
    ruleRiskLevel: 'HIGH',
    aiSuggestedRiskLevel: 'MEDIUM',
    finalRiskLevel: 'HIGH',
    approvalStatus: 'PENDING',
    approvedBy: null,
    approvedAt: null,
    approvalNote: null,
    createdAt: '2026-12-28T02:10:00Z',
    updatedAt: '2026-12-28T02:20:00Z',
    ...overrides,
  }
}

export function makeRevisionDetail(
  overrides: Partial<RevisionDetailResponse> = {},
): RevisionDetailResponse {
  return {
    id: '303',
    jointIterationId: '12',
    revision: 3,
    status: 'READY',
    baseRef: 'main',
    baseSha: SHA_BASE,
    manifestJson: {},
    manifestHash: 'sha256:manifest-r3',
    integrationBranch: 'integration/ji-12/r3',
    integrationHeadSha: SHA_INT,
    verifiedTreeSha: SHA_TREE,
    mrIid: '215',
    mrUrl: 'https://gitlab.example.com/team/steadtrack/-/merge_requests/215',
    ruleRiskLevel: 'MEDIUM',
    suggestedRiskLevel: 'LOW',
    riskLevel: 'MEDIUM',
    requiresHumanApproval: true,
    precheckReport: {
      passed: true,
      summary: '链式合并无硬冲突',
      l1Conflicts: [],
      migrationCollisions: [],
      unmergeableBinaryOrLockFiles: [],
      l2Overlaps: [
        {
          pathOrModule: 'backend/src/order',
          workItemIds: ['STEADTRACK-43', 'STEADTRACK-44'],
          reason: '共同触碰订单服务模块',
        },
      ],
      hitHighRiskPaths: [],
      hitMediumRiskPaths: ['backend/src/order/**'],
      impactedTestTargets: ['OrderServiceTest', 'SecurityConfigTest'],
    },
    validationReport: {
      summary: '全量单元测试与预发冒烟通过',
      pipelineStatus: 'PASSED',
    },
    artifactRef: 'registry.example.com/steadtrack:rc-ji12-r3-eeeeeeeeee',
    previewUrl: 'https://preview-ji12-r3.steadtrack.example.com',
    approvedBy: null,
    approvedAt: null,
    approvalNote: null,
    failureReason: null,
    supersededByRevision: null,
    members: [
      makeMember(),
      makeMember({
        id: '502',
        workItemId: '402',
        itemKey: 'STEADTRACK-44',
        itemTitle: '权限校验重构',
        producerType: 'HUMAN',
        mergeOrder: 2,
        sourceBranch: 'feat/STEADTRACK-44',
        sourceSha: SHA_SRC_2,
        effectiveSha: SHA_RES_2,
        resolutionId: '901',
        resolutionKey: 'RES-9',
        resolutionBranch: 'resolve/ji-12/STEADTRACK-44/r2',
        memberStatus: 'RESOLVED',
      }),
    ],
    conflictResolutions: [],
    createdAt: '2026-12-28T02:00:00Z',
    updatedAt: '2026-12-28T03:00:00Z',
    ...overrides,
  }
}

export function makeRevisionSummary(
  overrides: Partial<RevisionSummaryResponse> = {},
): RevisionSummaryResponse {
  return {
    id: '303',
    revision: 3,
    status: 'READY',
    baseSha: SHA_BASE,
    manifestHash: 'sha256:manifest-r3',
    riskLevel: 'MEDIUM',
    requiresHumanApproval: true,
    integrationBranch: 'integration/ji-12/r3',
    mrIid: '215',
    mrUrl: 'https://gitlab.example.com/team/steadtrack/-/merge_requests/215',
    supersededByRevision: null,
    createdAt: '2026-12-28T02:00:00Z',
    ...overrides,
  }
}

export function makeCapabilities(
  overrides: Partial<JointIterationCapabilities> = {},
): JointIterationCapabilities {
  return {
    canManage: true,
    canEditMembers: true,
    canPrecheck: true,
    canResolveConflicts: true,
    canApproveConflict: true,
    canBuildVerify: true,
    canFreeze: true,
    canUnfreeze: true,
    canRebaseBase: true,
    canRollback: true,
    canCancel: true,
    allowedActions: [],
    ...overrides,
  }
}

export function makeEvent(
  overrides: Partial<JointIterationEventResponse> = {},
): JointIterationEventResponse {
  return {
    id: '701',
    jointIterationId: '12',
    revisionId: '303',
    revision: 3,
    projectId: '1',
    seq: 1,
    eventType: 'JI_CREATED',
    actorId: 'u1',
    actorName: '张三',
    message: '创建联合迭代集 JI-12',
    data: {},
    createdAt: '2026-12-28T01:00:00Z',
    ...overrides,
  }
}

export function makeSnapshot(
  overrides: Partial<ReleaseSnapshotResponse> = {},
): ReleaseSnapshotResponse {
  return {
    id: '801',
    jointIterationId: '12',
    jointIterationKey: 'JI-12',
    revisionId: '303',
    frozenRevision: 3,
    projectId: '1',
    projectKey: 'STEADTRACK',
    baseRef: 'main',
    baseShaBeforeRelease: SHA_BASE,
    manifestHash: 'sha256:manifest-r3',
    releaseCommitSha: SHA_RELEASE,
    verifiedTreeSha: SHA_TREE,
    releaseTag: 'release/JI-12-r3',
    releaseArtifactRef: 'registry.example.com/steadtrack:rc-ji12-r3-eeeeeeeeee',
    previousReleaseSnapshotId: '800',
    rollbackMode: 'STANDARD_REVERT',
    rolledBack: false,
    rollbackCommitSha: null,
    rollbackTag: null,
    rollbackArtifactRef: null,
    rollbackReason: null,
    rolledBackBy: null,
    rolledBackAt: null,
    publishedBy: '张三',
    publishedAt: '2026-12-28T04:00:00Z',
    workItemIds: ['401', '402'],
    ...overrides,
  }
}

export function makeDetail(
  overrides: Partial<JointIterationDetailResponse> = {},
): JointIterationDetailResponse {
  const selectedRevision = overrides.selectedRevision ?? makeRevisionDetail()
  return {
    id: '12',
    jointIterationKey: 'JI-12',
    projectId: '1',
    projectKey: 'STEADTRACK',
    iterationId: '5',
    iterationName: 'Sprint 5',
    iterationStage: 'INTEGRATION_TEST',
    title: '订单与权限联合发布',
    description: '合并订单与鉴权两条特性分支',
    baseRef: 'main',
    status: 'ACTIVE',
    currentRevision: 3,
    frozenRevision: null,
    queuePosition: null,
    enqueuedAt: null,
    baseDrifted: false,
    latestRemoteBaseSha: SHA_BASE,
    selectedRevision,
    revisions: [
      makeRevisionSummary({ revision: 3, status: selectedRevision.status }),
      makeRevisionSummary({
        id: '302',
        revision: 2,
        status: 'SUPERSEDED',
        supersededByRevision: 3,
      }),
      makeRevisionSummary({
        id: '301',
        revision: 1,
        status: 'SUPERSEDED',
        supersededByRevision: 2,
      }),
    ],
    releaseSnapshot: null,
    events: [makeEvent()],
    capabilities: makeCapabilities(),
    version: '3',
    createdBy: '张三',
    createdAt: '2026-12-28T01:00:00Z',
    updatedAt: '2026-12-28T03:00:00Z',
    publishedAt: null,
    rolledBackAt: null,
    canceledAt: null,
    ...overrides,
  }
}

export function makePolicy(
  overrides: Partial<ProjectReleasePolicyResponse> = {},
): ProjectReleasePolicyResponse {
  return {
    projectId: '1',
    projectKey: 'STEADTRACK',
    defaultBaseRef: 'main',
    queueDriftPolicy: 'AUTO_REVERIFY_INHERIT',
    mergeStrategy: 'NO_FF',
    requireApprovalForLowRisk: false,
    aiAutoResolveEnabled: true,
    maxResolveAttempts: 3,
    autoCreateSingleItemRelease: false,
    highRiskPathPatterns: ['db/migration/**', 'auth/**'],
    mediumRiskPathPatterns: ['config/**'],
    previewStrategy: 'DYNAMIC_PER_REVISION',
    version: '7',
    updatedBy: '张三',
    updatedAt: '2026-12-28T01:00:00Z',
    ...overrides,
  }
}
