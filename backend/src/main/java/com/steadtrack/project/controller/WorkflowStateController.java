// SPDX-License-Identifier: MIT
package com.steadtrack.project.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.project.dto.StateCreateRequest;
import com.steadtrack.project.dto.StateResponse;
import com.steadtrack.project.dto.StateUpdateRequest;
import com.steadtrack.project.service.WorkflowStateService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 状态配置接口（FR-PROJ-03）。
 */
@RestController
@RequestMapping("/api/v1/projects/{key}/states")
public class WorkflowStateController {

    private final WorkflowStateService workflowStateService;

    public WorkflowStateController(WorkflowStateService workflowStateService) {
        this.workflowStateService = workflowStateService;
    }

    @GetMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<List<StateResponse>> list(@PathVariable String key) {
        return ApiResponse.ok(workflowStateService.list(key));
    }

    @PostMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).CONFIG_STATE)")
    public ApiResponse<StateResponse> create(@PathVariable String key,
            @Valid @RequestBody StateCreateRequest request) {
        return ApiResponse.ok(workflowStateService.create(key, request));
    }

    @PatchMapping("/{stateId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).CONFIG_STATE)")
    public ApiResponse<StateResponse> update(@PathVariable String key,
            @PathVariable long stateId,
            @Valid @RequestBody StateUpdateRequest request) {
        return ApiResponse.ok(workflowStateService.update(key, stateId, request));
    }

    @DeleteMapping("/{stateId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).CONFIG_STATE)")
    public ResponseEntity<Void> delete(@PathVariable String key, @PathVariable long stateId) {
        workflowStateService.delete(key, stateId);
        return ResponseEntity.noContent().build();
    }
}
