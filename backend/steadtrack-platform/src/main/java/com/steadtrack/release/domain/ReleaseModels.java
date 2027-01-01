// SPDX-License-Identifier: MIT
package com.steadtrack.release.domain;

import com.steadtrack.release.domain.ReleaseEnums.ConflictApprovalStatus;
import com.steadtrack.release.domain.ReleaseEnums.DeliveryCandidateStatus;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.PreviewStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.QueueDriftPolicy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 联合迭代发布领域模型集合。
 *
 * <p>映射数据库表 {@code delivery_candidate}、{@code joint_iteration}、
 * {@code joint_iteration_revision}、{@code joint_iteration_member}、
 * {@code joint_iteration_conflict_resolution}、{@code joint_iteration_release_snapshot}、
 * {@code joint_iteration_run}、{@code project_release_policy} 与
 * {@code joint_iteration_event}。</p>
 */
public final class ReleaseModels {

    private ReleaseModels() {
    }

    /**
     * 待集成交付候选实体（映射 {@code delivery_candidate}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class DeliveryCandidate {
        private long id;
        private long projectId;
        private long workItemId;
        private ProducerType producerType;
        private String producerRef;
        private String sourceBranch;
        private String sourceSha;
        private List<String> changedFiles = new ArrayList<>();
        private List<String> acceptanceTestCommands = new ArrayList<>();
        private String acceptanceTestsRef;
        private String requirementSpecRef;
        private boolean sourceUpdated;
        private DeliveryCandidateStatus status = DeliveryCandidateStatus.AVAILABLE;
        private Long registeredBy;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;

        // 只读关联扩展字段
        private String projectKey;
        private String itemKey;
        private String itemTitle;
        private String itemType;
        private Long activeJointIterationId;
    }

    /**
     * 联合迭代集容器实体（映射 {@code joint_iteration}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class JointIteration {
        private long id;
        private long projectId;
        private Long iterationId;
        private String title;
        private String description;
        private String baseRef;
        private JointIterationStatus status = JointIterationStatus.DRAFT;
        private int currentRevision = 1;
        private Integer frozenRevision;
        private Integer queuePosition;
        private OffsetDateTime enqueuedAt;
        private Long releaseSnapshotId;
        private String idempotencyKey;
        private long version;
        private Long createdBy;
        private Long updatedBy;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;
        private OffsetDateTime publishedAt;
        private OffsetDateTime rolledBackAt;
        private OffsetDateTime canceledAt;

        // 只读关联扩展字段
        private String projectKey;
        private String iterationName;
        /** 关联迭代的阶段代码（iteration.status），未关联迭代时为空。 */
        private String iterationStage;
        private String latestRemoteBaseSha;
        private boolean baseDrifted;

        /**
         * 生成规范化业务键（如 {@code JI-12}）。
         *
         * @return 联合迭代集业务键
         */
        public String getJointIterationKey() {
            return "JI-" + id;
        }
    }

    /**
     * 清单版本不可变快照实体（映射 {@code joint_iteration_revision}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ManifestRevision {
        private long id;
        private long jointIterationId;
        private int revision;
        private ManifestRevisionStatus status = ManifestRevisionStatus.CREATED;
        private String baseRef;
        private String baseSha;
        private Map<String, Object> manifestJson = new LinkedHashMap<>();
        private String manifestHash;
        private String integrationBranch;
        private String integrationHeadSha;
        private String verifiedTreeSha;
        private Long mrIid;
        private String mrUrl;
        private RiskLevel ruleRiskLevel = RiskLevel.LOW;
        private RiskLevel suggestedRiskLevel;
        private RiskLevel inheritedBaselineRiskLevel;
        private RiskLevel riskLevel = RiskLevel.LOW;
        private boolean requiresHumanApproval;
        private Map<String, Object> precheckReport = new LinkedHashMap<>();
        private Map<String, Object> validationReport = new LinkedHashMap<>();
        private String artifactRef;
        private String previewUrl;
        private Long approvedBy;
        private OffsetDateTime approvedAt;
        private String approvalNote;
        private String failureReason;
        private Integer supersededByRevision;
        private Long createdBy;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;

        // 只读关联扩展字段
        private List<JointIterationMember> members = new ArrayList<>();
        private List<ConflictResolution> conflictResolutions = new ArrayList<>();

        /**
         * 构建规范化只读实体集成分支名（{@code integration/<ji_id>/r<rev>}）。
         *
         * @return 实体集成分支名
         */
        public String canonicalIntegrationBranch() {
            return "integration/ji-" + jointIterationId + "/r" + revision;
        }
    }

    /**
     * 联合迭代集扁平成员实体（映射 {@code joint_iteration_member}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class JointIterationMember {
        private long id;
        private long jointIterationId;
        private long revisionId;
        private long workItemId;
        private String itemKey;
        private ProducerType producerType;
        private String producerRef;
        private int mergeOrder;
        private String sourceBranch;
        private String sourceSha;
        private String effectiveSha;
        private String latestSourceSha;
        private boolean sourceUpdated;
        private Long resolutionId;
        private String resolutionBranch;
        private String resolvedAgainstHash;
        private MemberStatus memberStatus = MemberStatus.PENDING;
        private List<String> conflictFiles = new ArrayList<>();
        private List<String> changedFiles = new ArrayList<>();
        private List<String> acceptanceTestCommands = new ArrayList<>();
        private boolean active = true;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;

        // 只读关联扩展字段
        private String itemTitle;
        private String itemType;
        private String resolutionKey;
    }

    /**
     * 冲突解决与高风险复核审计实体（映射 {@code joint_iteration_conflict_resolution}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ConflictResolution {
        private long id;
        private String resolutionKey;
        private long jointIterationId;
        private long revisionId;
        private int revision;
        private long memberId;
        private long memberWorkItemId;
        private List<Long> conflictWithItemIds = new ArrayList<>();
        private String resolutionBranch;
        private String baseSha;
        private String sourceSha;
        private String resolvedCommitSha;
        private String resolvedAgainstHash;
        private List<String> conflictFiles = new ArrayList<>();
        private ProducerType resolverType;
        private String resolverRunRef;
        private String decisionSummary;
        private Map<String, Object> impactAnalysis = new LinkedHashMap<>();
        private Map<String, Object> testResults = new LinkedHashMap<>();
        private RiskLevel ruleRiskLevel = RiskLevel.MEDIUM;
        private RiskLevel aiSuggestedRiskLevel;
        private RiskLevel finalRiskLevel = RiskLevel.MEDIUM;
        private ConflictApprovalStatus approvalStatus = ConflictApprovalStatus.PENDING;
        private Long approvedBy;
        private OffsetDateTime approvedAt;
        private String approvalNote;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;

        // 只读关联扩展字段
        private String memberItemKey;
        private String memberItemTitle;
    }

    /**
     * 不可变发布快照与整体回滚记录实体（映射 {@code joint_iteration_release_snapshot}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ReleaseSnapshot {
        private long id;
        private long jointIterationId;
        private long revisionId;
        private int frozenRevision;
        private long projectId;
        private String baseRef;
        private String baseShaBeforeRelease;
        private String manifestHash;
        private String releaseCommitSha;
        private String verifiedTreeSha;
        private String releaseTag;
        private String releaseArtifactRef;
        private Long previousReleaseSnapshotId;
        private RollbackMode rollbackMode = RollbackMode.STANDARD_REVERT;
        private boolean rolledBack;
        private String rollbackCommitSha;
        private String rollbackTag;
        private String rollbackArtifactRef;
        private String rollbackReason;
        private Long rolledBackBy;
        private OffsetDateTime rolledBackAt;
        private Long publishedBy;
        private OffsetDateTime publishedAt;
        private OffsetDateTime createdAt;

        // 只读关联扩展字段
        private String projectKey;
        private String jointIterationKey;
        private List<Long> workItemIds = new ArrayList<>();
    }

    /**
     * 原子执行器运行实体（映射 {@code joint_iteration_run}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ReleaseRun {
        private long id;
        private long jointIterationId;
        private long revisionId;
        private int revision;
        private long projectId;
        private ReleaseRunType runType;
        private ReleaseRunStatus status = ReleaseRunStatus.QUEUED;
        private int attempt = 1;
        private Map<String, Object> payload = new LinkedHashMap<>();
        private Map<String, Object> result = new LinkedHashMap<>();
        private String errorCode;
        private String errorMessage;
        private String leaseOwner;
        private OffsetDateTime leaseExpiresAt;
        private OffsetDateTime heartbeatAt;
        private boolean cancelRequested;
        private String idempotencyKey;
        private Long createdBy;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;
        private OffsetDateTime startedAt;
        private OffsetDateTime finishedAt;
    }

    /**
     * 项目级联合迭代发布策略实体（映射 {@code project_release_policy}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ProjectReleasePolicy {
        private long projectId;
        private String defaultBaseRef = "refs/heads/main";
        private QueueDriftPolicy queueDriftPolicy = QueueDriftPolicy.AUTO_REVERIFY_INHERIT;
        private MergeStrategy mergeStrategy = MergeStrategy.NO_FF;
        private boolean requireApprovalForLowRisk;
        private boolean aiAutoResolveEnabled = true;
        private int maxResolveAttempts = 3;
        private boolean autoCreateSingleItemRelease;
        private List<String> highRiskPathPatterns = new ArrayList<>(List.of(
                "backend/src/main/resources/db/migration/**",
                "**/security/**",
                "**/auth/**",
                "**/payment/**",
                ".gitlab-ci.yml",
                ".github/workflows/**"));
        private List<String> mediumRiskPathPatterns = new ArrayList<>();
        private PreviewStrategy previewStrategy = PreviewStrategy.DYNAMIC_PER_REVISION;
        private long version;
        private Long updatedBy;
        private OffsetDateTime createdAt;
        private OffsetDateTime updatedAt;
    }

    /**
     * 不可变审计事件流水实体（映射 {@code joint_iteration_event}）。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class JointIterationEvent {
        private long id;
        private long jointIterationId;
        private Long revisionId;
        private Integer revision;
        private long projectId;
        private int seq;
        private String eventType;
        private Long actorId;
        private String message;
        private Map<String, Object> data = new LinkedHashMap<>();
        private OffsetDateTime createdAt;

        // 只读关联扩展字段
        private String actorName;
    }

    /**
     * 不可变清单 JSON 快照结构（用于生成 {@code manifest_json} 与计算 {@code manifest_hash}）。
     */
    public record ManifestSnapshot(
            long jointIterationId,
            int revision,
            String baseRef,
            String baseSha,
            List<ManifestMemberSnapshot> members) {
    }

    /**
     * 不可变清单成员快照结构。
     */
    public record ManifestMemberSnapshot(
            long workItemId,
            String itemKey,
            ProducerType producerType,
            String producerRef,
            int mergeOrder,
            String sourceBranch,
            String sourceSha,
            String effectiveSha,
            String resolutionKey,
            String resolutionBranch,
            String resolvedAgainstHash) {
    }
}
