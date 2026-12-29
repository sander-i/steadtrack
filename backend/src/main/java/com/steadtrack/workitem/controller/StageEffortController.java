// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Etag;
import com.steadtrack.workitem.dto.StageAssignRequest;
import com.steadtrack.workitem.dto.StageEffortRecordResponse;
import com.steadtrack.workitem.dto.StageEffortResponse;
import com.steadtrack.workitem.dto.StageHumanUpdateRequest;
import com.steadtrack.workitem.service.StageEffortService;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 需求阶段工时接口（STEADTRACK-32 §5）。
 *
 * <p>路径 {@code /api/v1/work-items/{itemKey}/stage-efforts}；成员、角色、需求负责人、
 * 归档/软删等对象级权限与状态判定在 {@link StageEffortService} 内完成。</p>
 */
@RestController
public class StageEffortController {

    private final StageEffortService stageEffortService;

    public StageEffortController(StageEffortService stageEffortService) {
        this.stageEffortService = stageEffortService;
    }

    /**
     * 查询阶段工时：固定 7 阶段；仅 REQUIREMENT（否则 8001）；已删/归档只读可查。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/stage-efforts")
    public ApiResponse<StageEffortResponse> get(@PathVariable String itemKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(stageEffortService.get(itemKey, principal));
    }

    /**
     * 批量指派阶段成员：仅管理员/MANAGE_PROJECT/需求负责人；整批原子校验 8007。
     */
    @PostMapping("/api/v1/work-items/{itemKey}/stage-efforts/{stage}/assignments")
    public ApiResponse<List<StageEffortRecordResponse>> assign(
            @PathVariable String itemKey,
            @PathVariable String stage,
            @RequestBody(required = false) StageAssignRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(stageEffortService.assign(itemKey, stage, request, principal));
    }

    /**
     * 更新人工阶段工时：If-Match 必填（缺失 4004/428，非法 4005/400）；版本冲突 8006/409。
     */
    @PutMapping("/api/v1/work-items/{itemKey}/stage-efforts/{stage}/human/{userId}")
    public ResponseEntity<ApiResponse<StageEffortRecordResponse>> updateHuman(
            @PathVariable String itemKey,
            @PathVariable String stage,
            @PathVariable long userId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) StageHumanUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long expectedVersion = Etag.parse(ifMatch);
        StageEffortRecordResponse response = stageEffortService.updateHuman(
                itemKey, stage, userId, expectedVersion, request, principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    /**
     * 移除人工阶段指派：软删除、幂等 204；仅管理角色。
     */
    @DeleteMapping("/api/v1/work-items/{itemKey}/stage-efforts/{stage}/human/{userId}")
    public ResponseEntity<Void> removeHuman(@PathVariable String itemKey,
            @PathVariable String stage,
            @PathVariable long userId,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        stageEffortService.removeHuman(itemKey, stage, userId, principal);
        return ResponseEntity.noContent().build();
    }

    /**
     * AI 记录不可手工修改：固定返回 8005/403。
     */
    @PutMapping("/api/v1/work-items/{itemKey}/stage-efforts/{stage}/ai")
    public ResponseEntity<Void> updateAi(@PathVariable String itemKey,
            @PathVariable String stage,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        stageEffortService.rejectAiManualEdit(itemKey, stage, principal);
        return ResponseEntity.noContent().build();
    }

    /**
     * AI 记录不可手工移除：固定返回 8005/403。
     */
    @DeleteMapping("/api/v1/work-items/{itemKey}/stage-efforts/{stage}/ai")
    public ResponseEntity<Void> removeAi(@PathVariable String itemKey,
            @PathVariable String stage,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        stageEffortService.rejectAiManualEdit(itemKey, stage, principal);
        return ResponseEntity.noContent().build();
    }
}
