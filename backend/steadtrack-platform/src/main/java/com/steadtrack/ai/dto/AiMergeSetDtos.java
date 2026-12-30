// SPDX-License-Identifier: MIT
package com.steadtrack.ai.dto;

import com.steadtrack.ai.domain.AiMergeModels;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 合并集（STEADTRACK-99）请求/响应 DTO。字段名严格遵循共享契约 §3/§4。
 *
 * <p>executor 的 {@code /complete}、{@code /fail} 请求与响应复用 {@link AiDtos} 中已有
 * {@code ExecutorCompleteRequest}/{@code ExecutorCompleteResponse}/{@code ExecutorFailRequest}/
 * {@code ExecutorFailResponse}（字段结构一致）。</p>
 */
public final class AiMergeSetDtos {

    private AiMergeSetDtos() {
    }

    // ------------------------------------------------------------------
    // 请求
    // ------------------------------------------------------------------

    /** POST /api/v1/ai-merge-sets 创建请求。 */
    public record CreateRequest(
            Long projectId,
            String baseBranch,
            String baseSha,
            List<CreateMember> members,
            Long sourceJobId,
            String reason,
            Boolean autoIntegrate,
            Boolean autoResolve,
            String idempotencyKey) {
    }

    /** 创建请求中的成员：TASK 用 jobId，SET 用 setId。 */
    public record CreateMember(String type, Long jobId, Long setId) {
    }

    /** POST /{id}/continue 请求（body 可空）。 */
    public record ContinueRequest(String mode, String note, String resolutionCommitSha) {
    }

    /** POST /{id}/resolve-ai 请求（body 可空）。 */
    public record ResolveAiRequest(Long memberId) {
    }

    /** POST /{id}/resolve-human 请求（body 可空）。 */
    public record ResolveHumanRequest(String note, String resolutionCommitSha) {
    }

    /** POST /{id}/approve-release 请求（body 可空）。 */
    public record ApproveReleaseRequest(String note) {
    }

    /** POST /api/v1/ai-merge-sets/detect 请求。 */
    public record DetectRequest(
            Long projectId,
            String baseBranch,
            String baseSha,
            List<DetectCandidate> candidates) {
    }

    /** 冲突探测候选：TASK 用 jobId，SET 用 setId。 */
    public record DetectCandidate(String type, Long jobId, Long setId) {
    }

    /** executor POST /{id}/events 请求。 */
    public record MergeRunEventRequest(
            String eventType,
            String message,
            Map<String, Object> data,
            Integer seq) {
    }

    // ------------------------------------------------------------------
    // 响应
    // ------------------------------------------------------------------

    /** 列表项（AiMergeSetResponse）：含 members，无 events。 */
    public record AiMergeSetResponse(
            long id,
            long projectId,
            String projectKey,
            String baseBranch,
            String baseSha,
            String branchName,
            String setKey,
            String headSha,
            String status,
            Long parentSetId,
            String parentSetKey,
            Long createdFromJobId,
            Long mrIid,
            String mrUrl,
            boolean approvalRequired,
            boolean approvalGranted,
            boolean autoMerge,
            String approvalSha,
            Long approvedBy,
            OffsetDateTime approvedAt,
            String approvalNote,
            String testStatus,
            String testHeadSha,
            int conflictAttempts,
            Long supersededBySetId,
            String supersededBySetKey,
            String failureReason,
            Long createdBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            OffsetDateTime mergedAt,
            List<MemberResponse> members,
            AiMergeSetCapabilities capabilities) {
    }

    /** 详情（AiMergeSetDetailResponse）：完整主字段 + members + events + leafTaskItemIds + baseMoved。 */
    public record AiMergeSetDetailResponse(
            long id,
            long projectId,
            String projectKey,
            String baseBranch,
            String baseSha,
            String branchName,
            String setKey,
            String headSha,
            String status,
            Long parentSetId,
            String parentSetKey,
            Long createdFromJobId,
            Long mrIid,
            String mrUrl,
            boolean approvalRequired,
            boolean approvalGranted,
            boolean autoMerge,
            String approvalSha,
            Long approvedBy,
            OffsetDateTime approvedAt,
            String approvalNote,
            String testStatus,
            String testHeadSha,
            int conflictAttempts,
            Long supersededBySetId,
            String supersededBySetKey,
            String failureReason,
            Long createdBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            OffsetDateTime mergedAt,
            List<MemberResponse> members,
            List<EventResponse> events,
            List<Long> leafTaskItemIds,
            boolean baseMoved,
            AiMergeSetCapabilities capabilities) {
    }

    /**
     * 合并集当前可执行动作（服务端判定，前端据此只渲染适用按钮）。
     * 字段与前端 AiMergeSetCapabilities 对齐；allowedActions 为启用动作的动作名列表。
     */
    public record AiMergeSetCapabilities(
            boolean canManage,
            boolean canContinue,
            boolean canResolveAi,
            boolean canResolveHuman,
            boolean canVerify,
            boolean canApproveRelease,
            boolean canMerge,
            boolean canCancel,
            boolean canRetry,
            boolean canDetect,
            List<String> allowedActions,
            int maxResolutionAttempts) {
    }

    /** 成员响应。 */
    public record MemberResponse(
            long id,
            long setId,
            String memberType,
            String memberRef,
            Long taskItemId,
            String itemKey,
            String itemTitle,
            Long releaseJobId,
            Long childSetId,
            String childSetStatus,
            String childSetHeadSha,
            String sourceBranch,
            String sourceSha,
            int mergeOrder,
            String mergeStatus,
            String mergeCommitSha,
            List<String> conflictFiles,
            int resolutionAttempts,
            String resolvedBy,
            OffsetDateTime resolvedAt,
            String resolutionCommitSha,
            boolean active) {

        public static MemberResponse from(AiMergeModels.Member m) {
            List<String> files = m.getConflictFiles() == null
                    ? new ArrayList<>() : new ArrayList<>(m.getConflictFiles());
            return new MemberResponse(
                    m.getId(), m.getSetId(), m.getMemberType(), m.getMemberRef(),
                    m.getTaskItemId(), m.getItemKey(), m.getItemTitle(), m.getReleaseJobId(),
                    m.getChildSetId(), m.getChildSetStatus(), m.getChildSetHeadSha(),
                    m.getSourceBranch(), m.getSourceSha(), m.getMergeOrder(), m.getMergeStatus(),
                    m.getMergeCommitSha(), files, m.getResolutionAttempts(), m.getResolvedBy(),
                    m.getResolvedAt(), m.getResolutionCommitSha(), m.isActive());
        }
    }

    /** 事件响应。 */
    public record EventResponse(
            long id,
            long setId,
            int seq,
            String eventType,
            Long memberId,
            String message,
            Map<String, Object> data,
            OffsetDateTime createdAt) {

        public static EventResponse from(AiMergeModels.Event e) {
            Map<String, Object> data = e.getData() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(e.getData());
            return new EventResponse(e.getId(), e.getSetId(), e.getSeq(), e.getEventType(),
                    e.getMemberId(), e.getMessage(), data, e.getCreatedAt());
        }
    }

    /** 冲突探测结果。 */
    public record MergeDetectResponse(
            String baseSha,
            boolean hasConflicts,
            List<List<Integer>> conflictGroups,
            List<Overlap> overlaps,
            String method) {
    }

    /** 文件重叠项。 */
    public record Overlap(String file, List<Integer> candidateIndexes) {
    }

    /** executor claim 返回的合并集运行任务。 */
    public record ExecutorMergeRunResponse(
            long id,
            String runType,
            long setId,
            long projectId,
            String projectKey,
            Map<String, Object> payload,
            int attempt,
            OffsetDateTime leaseExpiresAt) {
    }

    /** executor heartbeat/events 响应。 */
    public record MergeRunHeartbeatResponse(boolean cancelRequested) {
    }
}
