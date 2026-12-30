// SPDX-License-Identifier: MIT
package com.steadtrack.ai.controller;

import com.steadtrack.ai.dto.AiDtos.AiJobPoolSummaryResponse;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.ApproveReleaseRequest;
import com.steadtrack.ai.dto.AiDtos.ArchiveRequest;
import com.steadtrack.ai.dto.AiDtos.AssignNodeRequest;
import com.steadtrack.ai.dto.AiDtos.CancelRequest;
import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobRequest;
import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobResponse;
import com.steadtrack.ai.dto.AiDtos.LinkBugToJobsRequest;
import com.steadtrack.ai.dto.AiDtos.LinkedAiJobsResponse;
import com.steadtrack.ai.dto.AiDtos.RetryRequest;
import com.steadtrack.ai.dto.AiDtos.SimilarErrorsResponse;
import com.steadtrack.ai.dto.AiDtos.TakeoverRequest;
import com.steadtrack.ai.dto.AiDtos.TransferRequest;
import com.steadtrack.ai.dto.AiDtos.TriggerRequest;
import com.steadtrack.ai.service.AiJobBugLinkService;
import com.steadtrack.ai.service.AiJobService;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 任务接口（STEADTRACK-31 §8.4）：触发、查询、取消、重试、人工接管、发布确认。
 */
@RestController
public class AiJobController {

    private final AiJobService jobService;
    private final AiJobBugLinkService bugLinkService;

    public AiJobController(AiJobService jobService, AiJobBugLinkService bugLinkService) {
        this.jobService = jobService;
        this.bugLinkService = bugLinkService;
    }

    @PostMapping("/api/v1/work-items/{itemKey}/ai-jobs")
    public ResponseEntity<ApiResponse<AiJobResponse>> trigger(
            @PathVariable("itemKey") String itemKey,
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @RequestBody(required = false) TriggerRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        TriggerRequest req = request == null
                ? new TriggerRequest(null, null, null, null, null, null) : request;
        String key = req.idempotencyKey();
        if ((key == null || key.isBlank()) && headerKey != null && !headerKey.isBlank()) {
            key = headerKey;
        }
        TriggerRequest effective = new TriggerRequest(req.stage(), req.changeCategory(),
                req.bugSafeConfirmed(), key, req.skipPrerequisites(), req.targetNode());
        AiJobResponse response = jobService.trigger(itemKey, effective, actorId(principal));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(response));
    }

    @GetMapping("/api/v1/work-items/{itemKey}/ai-jobs")
    public ApiResponse<PageResult<AiJobResponse>> list(
            @PathVariable("itemKey") String itemKey,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ApiResponse.ok(jobService.listJobs(itemKey, page, size));
    }

    @GetMapping("/api/v1/ai-jobs")
    public ApiResponse<PageResult<AiJobResponse>> pool(
            @RequestParam(value = "view", required = false) String view,
            @RequestParam(value = "projectKey", required = false) String projectKey,
            @RequestParam(value = "itemType", required = false) String itemType,
            @RequestParam(value = "stage", required = false) String stage,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.listPoolJobs(view, projectKey, itemType, stage, status,
                q, page, size, principal));
    }

    @GetMapping("/api/v1/ai-jobs/summary")
    public ApiResponse<AiJobPoolSummaryResponse> poolSummary(
            @RequestParam(value = "projectKey", required = false) String projectKey,
            @RequestParam(value = "itemType", required = false) String itemType,
            @RequestParam(value = "stage", required = false) String stage,
            @RequestParam(value = "q", required = false) String q,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.summarizePoolJobs(projectKey, itemType, stage, q,
                principal));
    }

    @GetMapping("/api/v1/ai-jobs/{id}")
    public ApiResponse<AiJobResponse> get(@PathVariable("id") long id) {
        return ApiResponse.ok(jobService.getJob(id));
    }

    @PostMapping("/api/v1/ai-jobs/{id}/cancel")
    public ApiResponse<AiJobResponse> cancel(
            @PathVariable("id") long id,
            @RequestBody(required = false) CancelRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.cancel(id, request, actorId(principal)));
    }

    @PostMapping("/api/v1/ai-jobs/{id}/retry")
    public ApiResponse<AiJobResponse> retry(
            @PathVariable("id") long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @RequestBody(required = false) RetryRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.retry(id, effectiveRetry(request, headerKey),
                actorId(principal)));
    }

    /** 人工重试并更换分支（重试改分支）；处于活动合并集或 RELEASE 阶段返回 409。 */
    @PostMapping("/api/v1/ai-jobs/{id}/retry-branch")
    public ApiResponse<AiJobResponse> retryBranch(
            @PathVariable("id") long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @RequestBody(required = false) RetryRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.retryBranch(id, effectiveRetry(request, headerKey),
                actorId(principal)));
    }

    @PostMapping("/api/v1/ai-jobs/{id}/takeover")
    public ApiResponse<AiJobResponse> takeover(
            @PathVariable("id") long id,
            @RequestBody(required = false) TakeoverRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.takeover(id, request, actorId(principal)));
    }

    /** 归档历史异常任务（不改变 status，仅从任务池隐藏，可取消归档）。 */
    @PostMapping("/api/v1/ai-jobs/{id}/archive")
    public ApiResponse<AiJobResponse> archive(
            @PathVariable("id") long id,
            @RequestBody(required = false) ArchiveRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.archive(id, request, actorId(principal)));
    }

    /** 取消归档历史异常任务。 */
    @DeleteMapping("/api/v1/ai-jobs/{id}/archive")
    public ApiResponse<AiJobResponse> unarchive(
            @PathVariable("id") long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.unarchive(id, actorId(principal)));
    }

    @PostMapping("/api/v1/ai-jobs/{id}/approve-release")
    public ApiResponse<AiJobResponse> approveRelease(
            @PathVariable("id") long id,
            @RequestBody(required = false) ApproveReleaseRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.approveRelease(id, request, actorId(principal)));
    }

    /** 查询同项目内与当前异常单指纹一致的相似错误单及脱敏预填信息（STEADTRACK-73）。 */
    @GetMapping("/api/v1/ai-jobs/{id}/similar-errors")
    public ApiResponse<SimilarErrorsResponse> similarErrors(
            @PathVariable("id") long id,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(bugLinkService.findSimilarErrors(id, limit, principal));
    }

    /** 从异常单创建 BUG 修复单并归并关联同项目异常任务（STEADTRACK-73，支持 Idempotency-Key）。 */
    @PostMapping("/api/v1/ai-jobs/{id}/create-bug")
    public ResponseEntity<ApiResponse<CreateBugFromJobResponse>> createBug(
            @PathVariable("id") long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @RequestBody CreateBugFromJobRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        CreateBugFromJobResponse response = bugLinkService.createBugFromJob(
                id, request, headerKey, principal);
        HttpStatus status = response.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(ApiResponse.ok(response));
    }

    /** 将选中的同项目异常任务追加关联至既有 BUG 修复单（STEADTRACK-73）。 */
    @PostMapping("/api/v1/ai-jobs/{id}/link-bug")
    public ApiResponse<CreateBugFromJobResponse> linkBug(
            @PathVariable("id") long id,
            @RequestBody LinkBugToJobsRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(bugLinkService.linkExistingBug(id, request, principal));
    }

    /** 查询 BUG 工作项关联的 AI 异常任务清单，供修复完成后回溯与批量重试（STEADTRACK-73）。 */
    @GetMapping("/api/v1/work-items/{itemKey}/linked-ai-jobs")
    public ApiResponse<LinkedAiJobsResponse> linkedAiJobs(
            @PathVariable("itemKey") String itemKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(bugLinkService.listLinkedAiJobs(itemKey, principal));
    }

    /** 人工指派 Agent 执行节点（对齐 STEADTRACK-44）。 */
    @PostMapping("/api/v1/ai-jobs/{id}/assign")
    public ApiResponse<AiJobResponse> assignNode(
            @PathVariable("id") long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @RequestBody(required = false) AssignNodeRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        AssignNodeRequest req = request == null
                ? new AssignNodeRequest(null, null, null) : request;
        String key = req.idempotencyKey();
        if ((key == null || key.isBlank()) && headerKey != null && !headerKey.isBlank()) {
            key = headerKey;
        }
        AssignNodeRequest effective = new AssignNodeRequest(req.targetNode(), req.reason(), key);
        return ApiResponse.ok(jobService.assignNode(id, effective, actorId(principal)));
    }

    /** 取消待派发任务的执行节点指派，解除 targetNode 绑定（STEADTRACK-82）。 */
    @DeleteMapping("/api/v1/ai-jobs/{id}/assign")
    public ApiResponse<AiJobResponse> unassignNode(
            @PathVariable("id") long id,
            @RequestParam(value = "reason", required = false) String reason,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jobService.unassignNode(id, reason, actorId(principal)));
    }

    /**
     * 将运行中或排队中的 AI 任务安全取消并转移至其他执行器节点（STEADTRACK-83）。
     */
    @PostMapping("/api/v1/ai-jobs/{id}/transfer")
    public ApiResponse<AiJobResponse> transfer(
            @PathVariable("id") long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @RequestBody(required = false) TransferRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        TransferRequest req = request == null ? new TransferRequest(null, null, null) : request;
        String key = req.idempotencyKey();
        if ((key == null || key.isBlank()) && headerKey != null && !headerKey.isBlank()) {
            key = headerKey;
        }
        TransferRequest effective = new TransferRequest(req.targetNode(), req.reason(), key);
        return ApiResponse.ok(jobService.transfer(id, effective, actorId(principal)));
    }

    private static long actorId(SteadTrackPrincipal principal) {
        return principal == null ? 0L : principal.userId();
    }

    private static RetryRequest effectiveRetry(RetryRequest request, String headerKey) {
        RetryRequest req = request == null ? new RetryRequest(null, null) : request;
        String key = req.idempotencyKey();
        if ((key == null || key.isBlank()) && headerKey != null && !headerKey.isBlank()) {
            key = headerKey;
        }
        return new RetryRequest(req.feedback(), key);
    }
}
