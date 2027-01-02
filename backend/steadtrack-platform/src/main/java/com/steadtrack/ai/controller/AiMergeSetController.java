// SPDX-License-Identifier: MIT
package com.steadtrack.ai.controller;

import com.steadtrack.ai.dto.AiMergeSetDtos.AiMergeSetDetailResponse;
import com.steadtrack.ai.dto.AiMergeSetDtos.AiMergeSetResponse;
import com.steadtrack.ai.dto.AiMergeSetDtos.ApproveReleaseRequest;
import com.steadtrack.ai.dto.AiMergeSetDtos.ContinueRequest;
import com.steadtrack.ai.dto.AiMergeSetDtos.CreateRequest;
import com.steadtrack.ai.dto.AiMergeSetDtos.DetectRequest;
import com.steadtrack.ai.dto.AiMergeSetDtos.MergeDetectResponse;
import com.steadtrack.ai.dto.AiMergeSetDtos.ResolveAiRequest;
import com.steadtrack.ai.dto.AiMergeSetDtos.ResolveHumanRequest;
import com.steadtrack.ai.service.AiMergeSetService;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 合并集接口（STEADTRACK-99 §3，写入口已全面下线并迁往项目「发布」台）。
 *
 * <p>保留只读 {@code GET} 查询接口兼容历史记录查看（待后续清理周期移除）；
 * 所有 {@code POST} 写操作统一返回 {@code 410 Gone} 引导迁移至
 * {@code /projects/{projectKey}/releases}。</p>
 */
@RestController
@RequestMapping("/api/v1/ai-merge-sets")
public class AiMergeSetController {

    private static final String MIGRATION_GUIDE_PATH = "/projects/{projectKey}/releases";
    private final AiMergeSetService service;

    public AiMergeSetController(AiMergeSetService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<PageResult<AiMergeSetResponse>> list(
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "baseBranch", required = false) String baseBranch,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(service.list(projectId, baseBranch, status, page, size,
                actorId(principal), admin(principal)));
    }

    @GetMapping("/{id}")
    public ApiResponse<AiMergeSetDetailResponse> get(
            @PathVariable("id") long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(service.get(id, actorId(principal), admin(principal)));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<AiMergeSetDetailResponse>> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @RequestBody(required = false) CreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("创建合并集");
    }

    @PostMapping("/{id}/continue")
    public ApiResponse<AiMergeSetDetailResponse> continueSet(
            @PathVariable("id") long id,
            @RequestBody(required = false) ContinueRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("继续推进合并集");
    }

    @PostMapping("/{id}/resolve-ai")
    public ApiResponse<AiMergeSetDetailResponse> resolveAi(
            @PathVariable("id") long id,
            @RequestBody(required = false) ResolveAiRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("AI 解决合并集冲突");
    }

    @PostMapping("/{id}/resolve-human")
    public ApiResponse<AiMergeSetDetailResponse> resolveHuman(
            @PathVariable("id") long id,
            @RequestBody(required = false) ResolveHumanRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("人工解决合并集冲突");
    }

    @PostMapping("/{id}/verify")
    public ApiResponse<AiMergeSetDetailResponse> verify(
            @PathVariable("id") long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("验证合并集");
    }

    @PostMapping("/{id}/approve-release")
    public ApiResponse<AiMergeSetDetailResponse> approveRelease(
            @PathVariable("id") long id,
            @RequestBody(required = false) ApproveReleaseRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("审批发布合并集");
    }

    @PostMapping("/{id}/merge")
    public ApiResponse<AiMergeSetDetailResponse> merge(
            @PathVariable("id") long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("合并发布合并集");
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<AiMergeSetDetailResponse> cancel(
            @PathVariable("id") long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("取消合并集");
    }

    @PostMapping("/{id}/retry")
    public ApiResponse<AiMergeSetDetailResponse> retry(
            @PathVariable("id") long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        throw deprecatedWriteException("重试合并集");
    }

    @PostMapping("/detect")
    public ApiResponse<MergeDetectResponse> detect(
            @RequestBody(required = false) DetectRequest request) {
        throw deprecatedWriteException("合并集冲突探测");
    }

    private static BusinessException deprecatedWriteException(String actionName) {
        return new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                "旧合并集写接口（" + actionName + "）已停用，请前往项目「发布」台（"
                        + MIGRATION_GUIDE_PATH + "）使用联合迭代发布",
                Map.of("deprecated", true, "redirectPath", MIGRATION_GUIDE_PATH),
                410);
    }

    private static Long actorId(SteadTrackPrincipal principal) {
        return principal == null ? 0L : principal.userId();
    }

    private static boolean admin(SteadTrackPrincipal principal) {
        return principal != null && principal.systemAdmin();
    }
}
