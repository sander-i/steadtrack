// SPDX-License-Identifier: MIT
package com.steadtrack.release.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.Etag;
import com.steadtrack.common.web.Paging;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.dto.JointIterationDtos.ApproveConflictResolutionRequest;
import com.steadtrack.release.dto.JointIterationDtos.CancelJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.CreateJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.DeliveryCandidateResponse;
import com.steadtrack.release.dto.JointIterationDtos.FreezeJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationDetailResponse;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationSummaryResponse;
import com.steadtrack.release.dto.JointIterationDtos.PrecheckRequest;
import com.steadtrack.release.dto.JointIterationDtos.ProjectReleasePolicyResponse;
import com.steadtrack.release.dto.JointIterationDtos.PublishQueueResponse;
import com.steadtrack.release.dto.JointIterationDtos.RebaseBaseRequest;
import com.steadtrack.release.dto.JointIterationDtos.RegisterManualCandidateRequest;
import com.steadtrack.release.dto.JointIterationDtos.ReleaseBranchesResponse;
import com.steadtrack.release.dto.JointIterationDtos.ResolveConflictsRequest;
import com.steadtrack.release.dto.JointIterationDtos.RollbackJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.UnfreezeJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.UpdateMembersRequest;
import com.steadtrack.release.dto.JointIterationDtos.UpdateProjectReleasePolicyRequest;
import com.steadtrack.release.dto.JointIterationDtos.WorkItemReleaseSummaryResponse;
import com.steadtrack.release.service.ConflictResolutionService;
import com.steadtrack.release.service.JointIterationService;
import com.steadtrack.release.service.JointIterationService.CreateOutcome;
import com.steadtrack.release.service.ProjectReleasePolicyService;
import com.steadtrack.release.service.PublishQueueService;
import com.steadtrack.release.service.ReleasePrecheckService;
import com.steadtrack.release.service.ReleaseRollbackService;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 联合迭代发布编排对外 REST 控制器。
 *
 * <p>完整覆盖候选池管理、联合迭代集创建与成员编排、L1/L2 预检、独立冲突解决与高风险审批、
 * 串行发布队列冻结/解冻、整体回滚、远程分支查询、项目发布策略与工作项交付发布摘要。</p>
 */
@RestController
@RequestMapping("/api/v1")
public class JointIterationController {

    private final JointIterationService jointIterationService;
    private final ReleasePrecheckService releasePrecheckService;
    private final ConflictResolutionService conflictResolutionService;
    private final ProjectReleasePolicyService policyService;
    private final PublishQueueService publishQueueService;
    private final ReleaseRollbackService rollbackService;
    private final PermissionService permissionService;

    /**
     * 构造函数：注入全部发布编排领域服务。
     *
     * @param jointIterationService 联合迭代集与清单版本核心服务
     * @param releasePrecheckService L1/L2 分层预检与风险分级服务
     * @param conflictResolutionService 独立冲突解决与高风险审批服务
     * @param policyService 项目级发布策略服务
     * @param publishQueueService 串行发布队列与原子发布服务
     * @param rollbackService 整体回滚编排服务
     * @param permissionService 项目权限判定服务
     */
    public JointIterationController(
            JointIterationService jointIterationService,
            ReleasePrecheckService releasePrecheckService,
            ConflictResolutionService conflictResolutionService,
            ProjectReleasePolicyService policyService,
            PublishQueueService publishQueueService,
            ReleaseRollbackService rollbackService,
            PermissionService permissionService) {
        this.jointIterationService = jointIterationService;
        this.releasePrecheckService = releasePrecheckService;
        this.conflictResolutionService = conflictResolutionService;
        this.policyService = policyService;
        this.publishQueueService = publishQueueService;
        this.rollbackService = rollbackService;
        this.permissionService = permissionService;
    }

    // ==================================================================
    // 1. 待集成交付候选池
    // ==================================================================

    @GetMapping("/projects/{projectKey}/releases/branches")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<ReleaseBranchesResponse> listReleaseBranches(
            @PathVariable("projectKey") String projectKey,
            @RequestParam(value = "keyword", required = false) String keyword,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jointIterationService.listBranches(projectKey, keyword, principal));
    }

    /**
     * 查询项目待集成交付单元候选池（含 AI 与人工）。
     */
    @GetMapping("/projects/{projectKey}/releases/candidates")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<List<DeliveryCandidateResponse>> listCandidates(
            @PathVariable("projectKey") String projectKey,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "producerType", required = false) String producerType,
            @RequestParam(value = "iterationId", required = false) Long iterationId,
            @RequestParam(value = "q", required = false) String q,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        ProducerType parsedProducer = null;
        if (producerType != null && !producerType.isBlank()) {
            parsedProducer = ProducerType.parse(producerType);
            if (parsedProducer == null) {
                throw new BadRequestException("非法的生产者类型：" + producerType);
            }
        }
        return ApiResponse.ok(jointIterationService.listCandidates(
                projectKey, status, parsedProducer, iterationId, q, principal));
    }

    /**
     * 登记人工开发分支交付单元到候选池。
     */
    @PostMapping("/projects/{projectKey}/releases/candidates")
    @PreAuthorize("@perm.isMember(#projectKey)")
    public ApiResponse<DeliveryCandidateResponse> registerManualCandidate(
            @PathVariable("projectKey") String projectKey,
            @RequestBody RegisterManualCandidateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        boolean hasCustomTestCommands = request != null
                && request.acceptanceTestCommands() != null
                && request.acceptanceTestCommands().stream()
                        .anyMatch(cmd -> cmd != null && !cmd.isBlank());
        if (hasCustomTestCommands
                && !permissionService.has(projectKey, ProjectPermission.MANAGE_PROJECT)) {
            throw new BusinessException(ErrorCode.RELEASE_FORBIDDEN,
                    "普通成员无权指定自定义验收测试命令，仅项目管理员可配置");
        }
        return ApiResponse.ok(jointIterationService.registerManualCandidate(
                projectKey, request, principal));
    }

    // ==================================================================
    // 2. 联合迭代集列表、详情与生命周期操作
    // ==================================================================

    /**
     * 分页查询项目下的联合迭代集列表。
     */
    @GetMapping("/projects/{projectKey}/releases")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<PageResult<JointIterationSummaryResponse>> listJointIterations(
            @PathVariable("projectKey") String projectKey,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "baseRef", required = false) String baseRef,
            @RequestParam(value = "iterationId", required = false) Long iterationId,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size);
        return ApiResponse.ok(jointIterationService.list(
                projectKey, status, baseRef, iterationId, q, safePage, safeSize, principal));
    }

    /**
     * 创建联合迭代集（生成初始版本 r1，支持幂等键）。
     */
    @PostMapping("/projects/{projectKey}/releases")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ResponseEntity<ApiResponse<JointIterationDetailResponse>> createJointIteration(
            @PathVariable("projectKey") String projectKey,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateJointIterationRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        CreateOutcome outcome = jointIterationService.create(
                projectKey, request, idempotencyKey, principal);
        HttpStatus status = outcome.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(ApiResponse.ok(outcome.detail()));
    }

    /**
     * 查询联合迭代集完整详情及指定或当前清单版本快照。
     */
    @GetMapping("/projects/{projectKey}/releases/{id}")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<JointIterationDetailResponse> getJointIteration(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestParam(value = "revision", required = false) Integer revision,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jointIterationService.getDetail(
                projectKey, parseJointIterationId(releaseId), revision, principal));
    }

    /**
     * 增删、重排成员或显式同步源分支最新提交（生成 r+1）。
     */
    @PutMapping("/projects/{projectKey}/releases/{id}/members")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> updateMembers(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody UpdateMembersRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jointIterationService.updateMembers(
                projectKey, parseJointIterationId(releaseId), request, principal));
    }

    /**
     * 显式拉齐目标基线最新提交（生成 r+1）。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/rebase-base")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> rebaseBase(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody(required = false) RebaseBaseRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jointIterationService.rebaseBase(
                projectKey, parseJointIterationId(releaseId), request, principal));
    }

    /**
     * 触发 L1/L2 冲突与影响预检。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/precheck")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> triggerPrecheck(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody(required = false) PrecheckRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(releasePrecheckService.triggerPrecheck(
                projectKey, parseJointIterationId(releaseId), request, principal));
    }

    /**
     * 派发 AI 或登记人工冲突解决分支提交。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/resolve-conflicts")
    @PreAuthorize("@perm.isMember(#projectKey)")
    public ApiResponse<JointIterationDetailResponse> resolveConflicts(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody ResolveConflictsRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(conflictResolutionService.resolveConflicts(
                projectKey, parseJointIterationId(releaseId), request, principal));
    }

    /**
     * 审批（批准或驳回）高风险冲突解决记录。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/resolutions/{resId}/approve")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> approveResolution(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @PathVariable("resId") long resolutionId,
            @RequestBody ApproveConflictResolutionRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(conflictResolutionService.approveResolution(
                projectKey, parseJointIterationId(releaseId), resolutionId, request, principal));
    }

    /**
     * 审批并冻结指定 READY 清单版本（可立即进入串行发布队列）。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/freeze")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> freeze(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody(required = false) FreezeJointIterationRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long jiId = parseJointIterationId(releaseId);
        // 校验联合迭代集归属项目，防止越权操作其他项目集合
        jointIterationService.getDetail(projectKey, jiId, null, principal);
        JointIteration updated = publishQueueService.freezeAndEnqueue(
                jiId,
                request == null ? null : request.revision(),
                request == null ? Boolean.TRUE : request.enqueueImmediately(),
                request == null ? null : request.note(),
                actorId(principal));
        return ApiResponse.ok(jointIterationService.buildDetail(
                updated.getId(), updated.getCurrentRevision(), principal));
    }

    /**
     * 解冻并退出串行发布队列。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/unfreeze")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> unfreeze(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody(required = false) UnfreezeJointIterationRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long jiId = parseJointIterationId(releaseId);
        jointIterationService.getDetail(projectKey, jiId, null, principal);
        JointIteration updated = publishQueueService.unfreeze(
                jiId,
                request == null ? null : request.reason(),
                actorId(principal));
        return ApiResponse.ok(jointIterationService.buildDetail(
                updated.getId(), updated.getCurrentRevision(), principal));
    }

    /**
     * 触发以联合迭代集为单位的整体回滚。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/rollback")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> rollback(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody(required = false) RollbackJointIterationRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long jiId = parseJointIterationId(releaseId);
        jointIterationService.getDetail(projectKey, jiId, null, principal);
        rollbackService.triggerRollback(jiId, request, actorId(principal));
        return ApiResponse.ok(jointIterationService.buildDetail(jiId, null, principal));
    }

    /**
     * 取消联合迭代集并释放全部成员排他所有权。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/cancel")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> cancel(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @RequestBody(required = false) CancelJointIterationRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jointIterationService.cancel(
                projectKey, parseJointIterationId(releaseId), request, principal));
    }

    /**
     * 重试补打发布 Tag 并完成发布快照收尾（不重复 merge）。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/retry-publish-finalize")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> retryPublishFinalize(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long jiId = parseJointIterationId(releaseId);
        jointIterationService.getDetail(projectKey, jiId, null, principal);
        publishQueueService.retryPublishTagAndFinalize(jiId,
                principal == null ? null : principal.userId());
        return ApiResponse.ok(jointIterationService.buildDetail(jiId, null, principal));
    }

    /**
     * 重试清理旧版本临时分支。
     */
    @PostMapping("/projects/{projectKey}/releases/{id}/retry-branch-cleanup")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<JointIterationDetailResponse> retryBranchCleanup(
            @PathVariable("projectKey") String projectKey,
            @PathVariable("id") String releaseId,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jointIterationService.retryBranchCleanup(
                projectKey, parseJointIterationId(releaseId), principal));
    }

    // ==================================================================
    // 3. 串行发布队列与项目发布策略
    // ==================================================================

    /**
     * 查询项目目标分支的串行发布队列状态视图。
     */
    @GetMapping("/projects/{projectKey}/releases/queue")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<PublishQueueResponse> getPublishQueue(
            @PathVariable("projectKey") String projectKey,
            @RequestParam(value = "baseRef", required = false) String baseRef) {
        return ApiResponse.ok(publishQueueService.getPublishQueue(projectKey, baseRef));
    }

    /**
     * 查询项目级联合迭代发布策略。
     */
    @GetMapping("/projects/{projectKey}/releases/policy")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ResponseEntity<ApiResponse<ProjectReleasePolicyResponse>> getPolicy(
            @PathVariable("projectKey") String projectKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        ProjectReleasePolicyResponse resp = policyService.getPolicy(projectKey, principal);
        return ResponseEntity.status(HttpStatus.OK)
                .eTag(Etag.format(resp.version()))
                .body(ApiResponse.ok(resp));
    }

    /**
     * 更新项目级联合迭代发布策略（乐观锁 If-Match）。
     */
    @PutMapping("/projects/{projectKey}/releases/policy")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ResponseEntity<ApiResponse<ProjectReleasePolicyResponse>> updatePolicy(
            @PathVariable("projectKey") String projectKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody UpdateProjectReleasePolicyRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        ProjectReleasePolicyResponse updated = policyService.updatePolicy(
                projectKey, ifMatch, request, principal);
        return ResponseEntity.status(HttpStatus.OK)
                .eTag(Etag.format(updated.version()))
                .body(ApiResponse.ok(updated));
    }

    // ==================================================================
    // 4. 工作项详情联动摘要
    // ==================================================================

    /**
     * 工作项详情页展示「交付与发布」摘要。
     */
    @GetMapping("/work-items/{itemKey}/release-summary")
    public ApiResponse<WorkItemReleaseSummaryResponse> getWorkItemReleaseSummary(
            @PathVariable("itemKey") String itemKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(jointIterationService.getWorkItemReleaseSummary(itemKey, principal));
    }

    // ==================================================================
    // 内部解析辅助
    // ==================================================================

    private static long parseJointIterationId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException("联合迭代集 ID 不能为空");
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (trimmed.startsWith("JI-")) {
            trimmed = trimmed.substring(3);
        }
        try {
            long id = Long.parseLong(trimmed);
            if (id <= 0L) {
                throw new NumberFormatException("non-positive");
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new BadRequestException("非法的联合迭代集 ID：" + raw);
        }
    }

    private static long actorId(SteadTrackPrincipal principal) {
        return principal == null ? 0L : principal.userId();
    }
}
