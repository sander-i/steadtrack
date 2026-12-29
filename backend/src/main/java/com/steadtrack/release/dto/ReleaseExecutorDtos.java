// SPDX-License-Identifier: MIT
package com.steadtrack.release.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 联合迭代发布无状态执行器通信协议 DTO（对应 {@code /api/v1/release/executor/runs/*}
 * 与 {@code docs/joint-iteration-executor-contract.md}）。
 */
public final class ReleaseExecutorDtos {

    private ReleaseExecutorDtos() {
    }

    // ==================================================================
    // 1. 执行器调度协议（claim / heartbeat / events / complete / fail）
    // ==================================================================

    /**
     * 执行器领取作业请求（可空）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ClaimReleaseRunRequest(
            List<ReleaseRunType> supportedRunTypes,
            List<Long> projectIds) {
    }

    /**
     * 执行器领取到的原子发布作业响应。
     */
    public record ClaimReleaseRunResponse(
            long id,
            ReleaseRunType runType,
            long jointIterationId,
            String jointIterationKey,
            long revisionId,
            int revision,
            long projectId,
            String projectKey,
            int attempt,
            OffsetDateTime leaseExpiresAt,
            Map<String, Object> payload) {
    }

    /**
     * 心跳续租请求（可空）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ReleaseRunHeartbeatRequest(
            String phase,
            Integer progressPercent,
            String message) {
    }

    /**
     * 心跳/事件追加通用响应。
     */
    public record ReleaseRunHeartbeatResponse(
            long runId,
            boolean cancelRequested,
            OffsetDateTime leaseExpiresAt) {
    }

    /**
     * 执行过程事件上报请求。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ReleaseRunEventRequest(
            String eventType,
            String message,
            Map<String, Object> data,
            Integer seq) {
    }

    /**
     * 作业成功完成回调请求。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ReleaseRunCompleteRequest(
            String attemptKey,
            String summary,
            String logTail,
            Map<String, Object> result) {
    }

    /**
     * 作业成功完成回调响应。
     */
    public record ReleaseRunCompleteResponse(
            long runId,
            ReleaseRunStatus status,
            ReleaseRunType runType,
            long jointIterationId,
            int revision,
            String nextState,
            boolean idempotentReplay) {
    }

    /**
     * 作业失败回调请求。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ReleaseRunFailRequest(
            String attemptKey,
            String errorCode,
            String errorMessage,
            String logTail,
            Boolean retryable,
            Map<String, Object> result) {
    }

    /**
     * 作业失败回调响应。
     */
    public record ReleaseRunFailResponse(
            long runId,
            ReleaseRunStatus status,
            ReleaseRunType runType,
            int attempt,
            OffsetDateTime nextAttemptAt,
            boolean idempotentReplay) {
    }

    // ==================================================================
    // 2. 5 类原子作业强类型 Payload 与 Result 契约
    // ==================================================================

    /**
     * 仓库与 GitLab 上下文（所有发布作业共享）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RepoContext(
            String repositoryUrl,
            String gitlabProjectId,
            String workspacePath,
            String previewUrlTemplate) {
    }

    /**
     * 清单成员执行上下文（供 PRECHECK / RESOLVE / BUILD_VERIFY 使用）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MemberExecutionSpec(
            long memberId,
            long workItemId,
            String itemKey,
            ProducerType producerType,
            String producerRef,
            int mergeOrder,
            String sourceBranch,
            String sourceSha,
            String effectiveSha,
            String resolvedAgainstHash,
            List<String> changedFiles,
            List<String> acceptanceTestCommands,
            String requirementSpecRef) {
    }

    // ------------------------------------------------------------------
    // 2.1 RELEASE_PRECHECK
    // ------------------------------------------------------------------

    /**
     * 作业 1 输入载荷：{@code RELEASE_PRECHECK}（只读链式 {@code git merge-tree} 与 L1/L2 预检）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrecheckPayload(
            RepoContext repo,
            String baseRef,
            String baseSha,
            String manifestHash,
            List<MemberExecutionSpec> members,
            List<String> highRiskPathPatterns,
            List<String> mediumRiskPathPatterns) {
    }

    /**
     * L1 单成员冲突明细。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrecheckConflictDetail(
            long workItemId,
            String itemKey,
            int mergeOrder,
            String sourceSha,
            String effectiveSha,
            List<Long> conflictWithWorkItemIds,
            List<String> conflictFiles,
            String reason) {
    }

    /**
     * L1 Flyway/SQL 迁移版本号碰撞明细。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MigrationCollisionDetail(
            String migrationVersion,
            List<String> files,
            List<Long> workItemIds) {
    }

    /**
     * L2 模块/文件重叠影响分析条目。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModuleOverlapDetail(
            String pathOrModule,
            List<Long> workItemIds,
            String reason) {
    }

    /**
     * 作业 1 输出结果：{@code RELEASE_PRECHECK}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrecheckResult(
            boolean passed,
            String baseSha,
            String simulatedTreeSha,
            List<PrecheckConflictDetail> l1Conflicts,
            List<MigrationCollisionDetail> migrationCollisions,
            List<String> unmergeableBinaryOrLockFiles,
            List<ModuleOverlapDetail> l2Overlaps,
            List<String> hitHighRiskPaths,
            List<String> hitMediumRiskPaths,
            RiskLevel suggestedRiskLevel,
            List<String> impactedTestTargets,
            String summary) {
    }

    // ------------------------------------------------------------------
    // 2.2 RELEASE_RESOLVE
    // ------------------------------------------------------------------

    /**
     * 前序成员累加输入引用（用于构建 {@code T_{k-1}} 临时基线）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrecedingMemberRef(
            long workItemId,
            String itemKey,
            int mergeOrder,
            String effectiveSha,
            List<String> changedFiles,
            List<String> acceptanceTestCommands,
            String requirementSpecRef) {
    }

    /**
     * 作业 2 输入载荷：{@code RELEASE_RESOLVE}（在独立解决分支解冲突并运行双方验收测试）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ResolvePayload(
            RepoContext repo,
            String resolutionKey,
            String resolutionBranch,
            String baseRef,
            String baseSha,
            String resolvedAgainstHash,
            MemberExecutionSpec targetMember,
            List<PrecedingMemberRef> precedingMembers,
            List<String> conflictFiles,
            List<String> highRiskPathPatterns) {
    }

    /**
     * 单任务验收测试执行结果。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TestExecutionResult(
            long workItemId,
            String itemKey,
            boolean passed,
            List<String> commands,
            long durationMs,
            String logTail) {
    }

    /**
     * 作业 2 输出结果：{@code RELEASE_RESOLVE}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ResolveResult(
            boolean resolved,
            String resolutionKey,
            String resolutionBranch,
            String resolvedCommitSha,
            String resolvedAgainstHash,
            String decisionSummary,
            Map<String, Object> impactAnalysis,
            List<TestExecutionResult> testResults,
            boolean allTestsPassed,
            RiskLevel suggestedRiskLevel,
            List<String> modifiedFiles) {
    }

    // ------------------------------------------------------------------
    // 2.3 RELEASE_BUILD_VERIFY
    // ------------------------------------------------------------------

    /**
     * 作业 3 输入载荷：{@code RELEASE_BUILD_VERIFY}（派生只读集成分支、建 MR、一次构建与预发验证）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BuildVerifyPayload(
            RepoContext repo,
            String baseRef,
            String baseSha,
            String manifestHash,
            String integrationBranch,
            boolean createMergeRequest,
            String mrTitle,
            String mrDescription,
            List<MemberExecutionSpec> members,
            List<String> impactedTestTargets,
            String artifactTagPrefix) {
    }

    /**
     * 作业 3 输出结果：{@code RELEASE_BUILD_VERIFY}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BuildVerifyResult(
            boolean passed,
            String baseSha,
            String integrationBranch,
            String integrationHeadSha,
            String verifiedTreeSha,
            Long mrIid,
            String mrUrl,
            String artifactRef,
            String previewUrl,
            RollbackMode detectedRollbackMode,
            boolean containsDbMigration,
            Map<String, Object> validationReport,
            String summary) {
    }

    // ------------------------------------------------------------------
    // 2.4 RELEASE_PUBLISH
    // ------------------------------------------------------------------

    /**
     * 作业 4 输入载荷：{@code RELEASE_PUBLISH}（树哈希强断言原子合并、打 Tag、晋升制品、清理临时分支）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PublishPayload(
            RepoContext repo,
            String baseRef,
            String expectedBaseSha,
            String integrationBranch,
            String expectedIntegrationHeadSha,
            String expectedVerifiedTreeSha,
            Long mrIid,
            MergeStrategy mergeStrategy,
            String releaseTag,
            String artifactRef,
            String commitMessage,
            List<String> cleanupBranches,
            List<Long> closeSingleItemMrIids) {
    }

    /**
     * 作业 4 输出结果：{@code RELEASE_PUBLISH}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PublishResult(
            boolean published,
            String releaseCommitSha,
            String verifiedTreeSha,
            String releaseTag,
            String promotedArtifactRef,
            List<String> cleanedBranches,
            String summary) {
    }

    // ------------------------------------------------------------------
    // 2.5 RELEASE_ROLLBACK
    // ------------------------------------------------------------------

    /**
     * 作业 5 输入载荷：{@code RELEASE_ROLLBACK}（制品回切与代码 {@code git revert} 整体回滚）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RollbackPayload(
            RepoContext repo,
            String baseRef,
            String releaseCommitSha,
            MergeStrategy originalMergeStrategy,
            RollbackMode rollbackMode,
            boolean artifactOnly,
            String rollbackBranch,
            String rollbackTag,
            String targetArtifactRef,
            String reason) {
    }

    /**
     * 作业 5 输出结果：{@code RELEASE_ROLLBACK}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RollbackResult(
            boolean rolledBack,
            String rollbackCommitSha,
            String rollbackTag,
            String restoredArtifactRef,
            String summary) {
    }
}
