// SPDX-License-Identifier: MIT
package com.steadtrack.release.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.ConflictApprovalStatus;
import com.steadtrack.release.domain.ReleaseEnums.DeliveryCandidateStatus;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.PreviewStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.QueueDriftPolicy;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.domain.ReleaseModels.ConflictResolution;
import com.steadtrack.release.domain.ReleaseModels.DeliveryCandidate;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 联合迭代发布编排对外 REST API DTO 契约（对应设计文档 §8.1 及全生命周期扩展接口）。
 *
 * <p>所有请求 record 均声明 {@code @JsonIgnoreProperties(ignoreUnknown = true)} 以保持向前兼容。</p>
 */
public final class JointIterationDtos {

    private JointIterationDtos() {
    }

    /** 目标基线选择器仅需要分支短名。 */
    public record ReleaseBranchesResponse(String defaultBranch, List<String> branches) {
    }

    // ==================================================================
    // 1. 待集成候选池与人工登记
    // ==================================================================

    /**
     * 人工分支交付单元登记请求：{@code POST /api/v1/projects/{projectKey}/releases/candidates}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RegisterManualCandidateRequest(
            Long workItemId,
            String itemKey,
            String sourceBranch,
            String sourceSha,
            List<String> changedFiles,
            List<String> acceptanceTestCommands,
            String acceptanceTestsRef,
            String requirementSpecRef) {
    }

    /**
     * 待集成交付单元响应。
     */
    public record DeliveryCandidateResponse(
            long id,
            long projectId,
            String projectKey,
            long workItemId,
            String itemKey,
            String itemTitle,
            String itemType,
            ProducerType producerType,
            String producerRef,
            String sourceBranch,
            String sourceSha,
            List<String> changedFiles,
            List<String> acceptanceTestCommands,
            String acceptanceTestsRef,
            String requirementSpecRef,
            boolean sourceUpdated,
            DeliveryCandidateStatus status,
            Long activeJointIterationId,
            Long registeredBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {

        public static DeliveryCandidateResponse from(DeliveryCandidate c) {
            return new DeliveryCandidateResponse(
                    c.getId(),
                    c.getProjectId(),
                    c.getProjectKey(),
                    c.getWorkItemId(),
                    c.getItemKey(),
                    c.getItemTitle(),
                    c.getItemType(),
                    c.getProducerType(),
                    c.getProducerRef(),
                    c.getSourceBranch(),
                    c.getSourceSha(),
                    c.getChangedFiles() == null ? List.of() : List.copyOf(c.getChangedFiles()),
                    c.getAcceptanceTestCommands() == null
                            ? List.of() : List.copyOf(c.getAcceptanceTestCommands()),
                    c.getAcceptanceTestsRef(),
                    c.getRequirementSpecRef(),
                    c.isSourceUpdated(),
                    c.getStatus(),
                    c.getActiveJointIterationId(),
                    c.getRegisteredBy(),
                    c.getCreatedAt(),
                    c.getUpdatedAt());
        }
    }

    // ==================================================================
    // 2. 联合迭代集创建、编排与查询
    // ==================================================================

    /**
     * 创建联合迭代集请求：{@code POST /api/v1/projects/{projectKey}/releases}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateJointIterationRequest(
            String title,
            String description,
            Long iterationId,
            String baseRef,
            List<Long> workItemIds,
            Boolean autoPrecheck,
            String idempotencyKey) {
    }

    /**
     * 成员变更操作类型。
     */
    public enum MemberMutationAction {
        /** 按给定有序列表全量替换当前成员集合与合并顺序。 */
        REPLACE,
        /** 追加新成员到队列尾部。 */
        ADD,
        /** 剔除阻塞或失败成员。 */
        REMOVE,
        /** 仅调整现有成员合并顺序。 */
        REORDER,
        /** 显式将标记为 {@code SOURCE_UPDATED} 的成员同步到最新 {@code sourceSha}。 */
        SYNC_SOURCE
    }

    /**
     * 更新联合迭代集成员请求：{@code PUT /api/v1/projects/{projectKey}/releases/{id}/members}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateMembersRequest(
            MemberMutationAction action,
            List<Long> workItemIds,
            Long targetWorkItemId,
            String reason) {
    }

    /**
     * 显式拉齐目标基线请求：{@code POST /api/v1/projects/{projectKey}/releases/{id}/rebase-base}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RebaseBaseRequest(
            String targetBaseSha,
            String reason) {
    }

    /**
     * 触发 L1/L2 预检请求：{@code POST /api/v1/projects/{projectKey}/releases/{id}/precheck}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrecheckRequest(
            Integer revision,
            Boolean force) {
    }

    /**
     * 冲突解决派发或人工登记请求：{@code POST /api/v1/projects/{projectKey}/releases/{id}/resolve-conflicts}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ResolveConflictsRequest(
            ProducerType mode,
            Long memberWorkItemId,
            String resolutionBranch,
            String resolvedCommitSha,
            String decisionSummary,
            RiskLevel suggestedRiskLevel,
            Map<String, Object> impactAnalysis,
            Map<String, Object> testResults) {
    }

    /**
     * 高风险冲突解决审批请求：
     * {@code POST /api/v1/projects/{projectKey}/releases/{id}/resolutions/{resId}/approve}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ApproveConflictResolutionRequest(
            Boolean approved,
            String note) {
    }

    /**
     * 审批并冻结清单版本请求：{@code POST /api/v1/projects/{projectKey}/releases/{id}/freeze}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FreezeJointIterationRequest(
            Integer revision,
            Boolean enqueueImmediately,
            String note) {
    }

    /**
     * 解冻退出发布队列请求：{@code POST /api/v1/projects/{projectKey}/releases/{id}/unfreeze}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UnfreezeJointIterationRequest(String reason) {
    }

    /**
     * 触发整体回滚请求：{@code POST /api/v1/projects/{projectKey}/releases/{id}/rollback}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RollbackJointIterationRequest(
            String reason,
            Boolean artifactOnly,
            Boolean confirmForwardFix) {
    }

    /**
     * 取消联合迭代集请求：{@code POST /api/v1/projects/{projectKey}/releases/{id}/cancel}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CancelJointIterationRequest(String reason) {
    }

    // ==================================================================
    // 3. 联合迭代集响应视图
    // ==================================================================

    /**
     * 联合迭代集列表概要响应。
     */
    public record JointIterationSummaryResponse(
            long id,
            String jointIterationKey,
            long projectId,
            String projectKey,
            Long iterationId,
            String iterationName,
            String iterationStage,
            String title,
            String baseRef,
            JointIterationStatus status,
            int currentRevision,
            Integer frozenRevision,
            Integer queuePosition,
            OffsetDateTime enqueuedAt,
            ManifestRevisionStatus currentRevisionStatus,
            String currentRevisionMrUrl,
            String currentRevisionIntegrationBranch,
            RiskLevel riskLevel,
            int memberCount,
            int unresolvedConflictCount,
            boolean baseDrifted,
            String latestRemoteBaseSha,
            Long releaseSnapshotId,
            String releaseTag,
            String releaseArtifactRef,
            Long createdBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            OffsetDateTime publishedAt,
            OffsetDateTime rolledBackAt) {
    }

    /**
     * 联合迭代集完整详情响应。
     */
    public record JointIterationDetailResponse(
            long id,
            String jointIterationKey,
            long projectId,
            String projectKey,
            Long iterationId,
            String iterationName,
            String iterationStage,
            String title,
            String description,
            String baseRef,
            JointIterationStatus status,
            int currentRevision,
            Integer frozenRevision,
            Integer queuePosition,
            OffsetDateTime enqueuedAt,
            boolean baseDrifted,
            String latestRemoteBaseSha,
            RevisionDetailResponse selectedRevision,
            List<RevisionSummaryResponse> revisions,
            ReleaseSnapshotResponse releaseSnapshot,
            List<JointIterationEventResponse> events,
            JointIterationCapabilities capabilities,
            long version,
            Long createdBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            OffsetDateTime publishedAt,
            OffsetDateTime rolledBackAt,
            OffsetDateTime canceledAt) {
    }

    /**
     * 版本切换器概要条目。
     */
    public record RevisionSummaryResponse(
            long id,
            int revision,
            ManifestRevisionStatus status,
            String baseSha,
            String manifestHash,
            RiskLevel riskLevel,
            boolean requiresHumanApproval,
            String integrationBranch,
            Long mrIid,
            String mrUrl,
            Integer supersededByRevision,
            OffsetDateTime createdAt) {
    }

    /**
     * 不可变清单版本详情响应。
     */
    public record RevisionDetailResponse(
            long id,
            long jointIterationId,
            int revision,
            ManifestRevisionStatus status,
            String baseRef,
            String baseSha,
            Map<String, Object> manifestJson,
            String manifestHash,
            String integrationBranch,
            String integrationHeadSha,
            String verifiedTreeSha,
            Long mrIid,
            String mrUrl,
            RiskLevel ruleRiskLevel,
            RiskLevel suggestedRiskLevel,
            RiskLevel riskLevel,
            boolean requiresHumanApproval,
            Map<String, Object> precheckReport,
            Map<String, Object> validationReport,
            String artifactRef,
            String previewUrl,
            Long approvedBy,
            OffsetDateTime approvedAt,
            String approvalNote,
            String failureReason,
            Integer supersededByRevision,
            List<MemberResponse> members,
            List<ConflictResolutionResponse> conflictResolutions,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    /**
     * 扁平工作项成员响应。
     */
    public record MemberResponse(
            long id,
            long jointIterationId,
            long revisionId,
            long workItemId,
            String itemKey,
            String itemTitle,
            String itemType,
            ProducerType producerType,
            String producerRef,
            int mergeOrder,
            String sourceBranch,
            String sourceSha,
            String effectiveSha,
            String latestSourceSha,
            boolean sourceUpdated,
            Long resolutionId,
            String resolutionKey,
            String resolutionBranch,
            String resolvedAgainstHash,
            MemberStatus memberStatus,
            List<String> conflictFiles,
            List<String> changedFiles,
            List<String> acceptanceTestCommands,
            boolean active,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {

        public static MemberResponse from(JointIterationMember m) {
            return new MemberResponse(
                    m.getId(),
                    m.getJointIterationId(),
                    m.getRevisionId(),
                    m.getWorkItemId(),
                    m.getItemKey(),
                    m.getItemTitle(),
                    m.getItemType(),
                    m.getProducerType(),
                    m.getProducerRef(),
                    m.getMergeOrder(),
                    m.getSourceBranch(),
                    m.getSourceSha(),
                    m.getEffectiveSha(),
                    m.getLatestSourceSha(),
                    m.isSourceUpdated(),
                    m.getResolutionId(),
                    m.getResolutionKey(),
                    m.getResolutionBranch(),
                    m.getResolvedAgainstHash(),
                    m.getMemberStatus(),
                    m.getConflictFiles() == null
                            ? List.of() : List.copyOf(m.getConflictFiles()),
                    m.getChangedFiles() == null
                            ? List.of() : List.copyOf(m.getChangedFiles()),
                    m.getAcceptanceTestCommands() == null
                            ? List.of() : List.copyOf(m.getAcceptanceTestCommands()),
                    m.isActive(),
                    m.getCreatedAt(),
                    m.getUpdatedAt());
        }
    }

    /**
     * 冲突解决记录响应。
     */
    public record ConflictResolutionResponse(
            long id,
            String resolutionKey,
            long jointIterationId,
            long revisionId,
            int revision,
            long memberId,
            long memberWorkItemId,
            String memberItemKey,
            String memberItemTitle,
            List<Long> conflictWithItemIds,
            String resolutionBranch,
            String baseSha,
            String sourceSha,
            String resolvedCommitSha,
            String resolvedAgainstHash,
            List<String> conflictFiles,
            ProducerType resolverType,
            String resolverRunRef,
            String decisionSummary,
            Map<String, Object> impactAnalysis,
            Map<String, Object> testResults,
            RiskLevel ruleRiskLevel,
            RiskLevel aiSuggestedRiskLevel,
            RiskLevel finalRiskLevel,
            ConflictApprovalStatus approvalStatus,
            Long approvedBy,
            OffsetDateTime approvedAt,
            String approvalNote,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {

        public static ConflictResolutionResponse from(ConflictResolution r) {
            return new ConflictResolutionResponse(
                    r.getId(),
                    r.getResolutionKey(),
                    r.getJointIterationId(),
                    r.getRevisionId(),
                    r.getRevision(),
                    r.getMemberId(),
                    r.getMemberWorkItemId(),
                    r.getMemberItemKey(),
                    r.getMemberItemTitle(),
                    r.getConflictWithItemIds() == null
                            ? List.of() : List.copyOf(r.getConflictWithItemIds()),
                    r.getResolutionBranch(),
                    r.getBaseSha(),
                    r.getSourceSha(),
                    r.getResolvedCommitSha(),
                    r.getResolvedAgainstHash(),
                    r.getConflictFiles() == null
                            ? List.of() : List.copyOf(r.getConflictFiles()),
                    r.getResolverType(),
                    r.getResolverRunRef(),
                    r.getDecisionSummary(),
                    r.getImpactAnalysis() == null ? Map.of() : Map.copyOf(r.getImpactAnalysis()),
                    r.getTestResults() == null ? Map.of() : Map.copyOf(r.getTestResults()),
                    r.getRuleRiskLevel(),
                    r.getAiSuggestedRiskLevel(),
                    r.getFinalRiskLevel(),
                    r.getApprovalStatus(),
                    r.getApprovedBy(),
                    r.getApprovedAt(),
                    r.getApprovalNote(),
                    r.getCreatedAt(),
                    r.getUpdatedAt());
        }
    }

    /**
     * 发布快照与整体回滚响应。
     */
    public record ReleaseSnapshotResponse(
            long id,
            long jointIterationId,
            String jointIterationKey,
            long revisionId,
            int frozenRevision,
            long projectId,
            String projectKey,
            String baseRef,
            String baseShaBeforeRelease,
            String manifestHash,
            String releaseCommitSha,
            String verifiedTreeSha,
            String releaseTag,
            String releaseArtifactRef,
            Long previousReleaseSnapshotId,
            RollbackMode rollbackMode,
            boolean rolledBack,
            String rollbackCommitSha,
            String rollbackTag,
            String rollbackArtifactRef,
            String rollbackReason,
            Long rolledBackBy,
            OffsetDateTime rolledBackAt,
            Long publishedBy,
            OffsetDateTime publishedAt,
            List<Long> workItemIds) {

        public static ReleaseSnapshotResponse from(ReleaseSnapshot s) {
            if (s == null) {
                return null;
            }
            return new ReleaseSnapshotResponse(
                    s.getId(),
                    s.getJointIterationId(),
                    s.getJointIterationKey(),
                    s.getRevisionId(),
                    s.getFrozenRevision(),
                    s.getProjectId(),
                    s.getProjectKey(),
                    s.getBaseRef(),
                    s.getBaseShaBeforeRelease(),
                    s.getManifestHash(),
                    s.getReleaseCommitSha(),
                    s.getVerifiedTreeSha(),
                    s.getReleaseTag(),
                    s.getReleaseArtifactRef(),
                    s.getPreviousReleaseSnapshotId(),
                    s.getRollbackMode(),
                    s.isRolledBack(),
                    s.getRollbackCommitSha(),
                    s.getRollbackTag(),
                    s.getRollbackArtifactRef(),
                    s.getRollbackReason(),
                    s.getRolledBackBy(),
                    s.getRolledBackAt(),
                    s.getPublishedBy(),
                    s.getPublishedAt(),
                    s.getWorkItemIds() == null ? List.of() : List.copyOf(s.getWorkItemIds()));
        }
    }

    /**
     * 审计时间线事件响应。
     */
    public record JointIterationEventResponse(
            long id,
            long jointIterationId,
            Long revisionId,
            Integer revision,
            long projectId,
            int seq,
            String eventType,
            Long actorId,
            String actorName,
            String message,
            Map<String, Object> data,
            OffsetDateTime createdAt) {

        public static JointIterationEventResponse from(JointIterationEvent e) {
            return new JointIterationEventResponse(
                    e.getId(),
                    e.getJointIterationId(),
                    e.getRevisionId(),
                    e.getRevision(),
                    e.getProjectId(),
                    e.getSeq(),
                    e.getEventType(),
                    e.getActorId(),
                    e.getActorName(),
                    e.getMessage(),
                    e.getData() == null ? Map.of() : Map.copyOf(e.getData()),
                    e.getCreatedAt());
        }
    }

    /**
     * 服务端判定的当前可执行操作权限能力集。
     */
    public record JointIterationCapabilities(
            boolean canManage,
            boolean canEditMembers,
            boolean canPrecheck,
            boolean canResolveConflicts,
            boolean canApproveConflict,
            boolean canBuildVerify,
            boolean canFreeze,
            boolean canUnfreeze,
            boolean canRebaseBase,
            boolean canRollback,
            boolean canCancel,
            List<String> allowedActions) {
    }

    // ==================================================================
    // 4. 串行发布队列与项目发布策略
    // ==================================================================

    /**
     * 串行发布队列条目。
     */
    public record PublishQueueEntry(
            long jointIterationId,
            String jointIterationKey,
            String title,
            JointIterationStatus status,
            int currentRevision,
            Integer frozenRevision,
            Integer queuePosition,
            RiskLevel riskLevel,
            boolean baseDrifted,
            ManifestRevisionStatus currentRevisionStatus,
            OffsetDateTime enqueuedAt) {
    }

    /**
     * 项目目标分支串行发布队列状态视图。
     */
    public record PublishQueueResponse(
            long projectId,
            String projectKey,
            String baseRef,
            String latestBaseSha,
            PublishQueueEntry publishing,
            List<PublishQueueEntry> queued) {
    }

    /**
     * 项目级发布策略响应。
     */
    public record ProjectReleasePolicyResponse(
            long projectId,
            String projectKey,
            String defaultBaseRef,
            QueueDriftPolicy queueDriftPolicy,
            MergeStrategy mergeStrategy,
            boolean requireApprovalForLowRisk,
            boolean aiAutoResolveEnabled,
            int maxResolveAttempts,
            boolean autoCreateSingleItemRelease,
            List<String> highRiskPathPatterns,
            List<String> mediumRiskPathPatterns,
            PreviewStrategy previewStrategy,
            long version,
            Long updatedBy,
            OffsetDateTime updatedAt) {
    }

    /**
     * 更新项目级发布策略请求：{@code PUT /api/v1/projects/{projectKey}/releases/policy}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateProjectReleasePolicyRequest(
            String defaultBaseRef,
            QueueDriftPolicy queueDriftPolicy,
            MergeStrategy mergeStrategy,
            Boolean requireApprovalForLowRisk,
            Boolean aiAutoResolveEnabled,
            Integer maxResolveAttempts,
            Boolean autoCreateSingleItemRelease,
            List<String> highRiskPathPatterns,
            List<String> mediumRiskPathPatterns,
            PreviewStrategy previewStrategy) {
    }

    /**
     * 工作项详情页展示的「交付与发布」摘要响应。
     */
    public record WorkItemReleaseSummaryResponse(
            long workItemId,
            String itemKey,
            DeliveryCandidateResponse candidate,
            Long activeJointIterationId,
            String activeJointIterationKey,
            String activeJointIterationTitle,
            JointIterationStatus activeStatus,
            Integer currentRevision,
            ManifestRevisionStatus currentRevisionStatus,
            MemberStatus memberStatus,
            String latestReleaseTag,
            String latestReleaseCommitSha,
            OffsetDateTime latestPublishedAt) {
    }
}
