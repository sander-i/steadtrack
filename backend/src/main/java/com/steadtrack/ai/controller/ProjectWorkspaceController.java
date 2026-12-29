// SPDX-License-Identifier: MIT
package com.steadtrack.ai.controller;

import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceUpdateRequest;
import com.steadtrack.ai.service.ProjectWorkspaceService;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Etag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 项目工作区接口（STEADTRACK-38）：读取无需 AI 功能开启，写入需项目负责人或系统管理员。
 */
@RestController
public class ProjectWorkspaceController {

    private final ProjectWorkspaceService workspaceService;

    public ProjectWorkspaceController(ProjectWorkspaceService workspaceService) {
        this.workspaceService = workspaceService;
    }

    @GetMapping("/api/v1/projects/{key}/workspace")
    public ResponseEntity<ApiResponse<ProjectWorkspaceResponse>> getWorkspace(
            @PathVariable("key") String key) {
        ProjectWorkspaceResponse response = workspaceService.getWorkspace(key);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @PutMapping("/api/v1/projects/{key}/workspace")
    public ResponseEntity<ApiResponse<ProjectWorkspaceResponse>> updateWorkspace(
            @PathVariable("key") String key,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) ProjectWorkspaceUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long version = Etag.parse(ifMatch);
        ProjectWorkspaceResponse response = workspaceService.updateWorkspace(key, version,
                request, principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }
}
