// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.workitem.dto.WorklogCreateRequest;
import com.steadtrack.workitem.dto.WorklogListResponse;
import com.steadtrack.workitem.dto.WorklogResponse;
import com.steadtrack.workitem.dto.WorklogUpdateRequest;
import com.steadtrack.workitem.service.WorklogService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工时接口（M3-2 W-01，设计 §4.4）。
 *
 * <p>路径与 {@code CommentController} 同构：{@code /work-items/{itemKey}/worklogs}
 * 不含 projectKey，成员与对象级权限在服务层判定；{@code /worklogs/{id}} 需要先
 * 由服务层按记录反查项目。</p>
 */
@RestController
public class WorklogController {

    private final WorklogService worklogService;

    public WorklogController(WorklogService worklogService) {
        this.worklogService = worklogService;
    }

    /**
     * 工时列表 + 合计；工作项已软删时仍可读。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/worklogs")
    public ApiResponse<WorklogListResponse> list(@PathVariable String itemKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(worklogService.list(itemKey, principal));
    }

    /**
     * 登记工时：项目成员且具备 EDIT_OWN / EDIT_ANY；归档项目 3003。
     */
    @PostMapping("/api/v1/work-items/{itemKey}/worklogs")
    public ResponseEntity<ApiResponse<WorklogResponse>> create(@PathVariable String itemKey,
            @RequestBody(required = false) WorklogCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ResponseEntity.ok(ApiResponse.ok(
                worklogService.create(itemKey, request, principal)));
    }

    /**
     * 编辑工时：本人或 EDIT_ANY。
     */
    @PatchMapping("/api/v1/worklogs/{id}")
    public ApiResponse<WorklogResponse> update(@PathVariable long id,
            @RequestBody(required = false) WorklogUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(worklogService.update(id, request, principal));
    }

    /**
     * 删除工时：本人或 EDIT_ANY；物理删除、幂等 204。
     */
    @DeleteMapping("/api/v1/worklogs/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        worklogService.delete(id, principal);
        return ResponseEntity.noContent().build();
    }
}
