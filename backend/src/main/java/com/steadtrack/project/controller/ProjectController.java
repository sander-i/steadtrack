// SPDX-License-Identifier: MIT
package com.steadtrack.project.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Paging;
import com.steadtrack.project.dto.MyRoleResponse;
import com.steadtrack.project.dto.ProjectCreateRequest;
import com.steadtrack.project.dto.ProjectResponse;
import com.steadtrack.project.dto.ProjectUpdateRequest;
import com.steadtrack.project.service.ProjectService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 项目接口（FR-PROJ-01 / FR-PROJ-04）。
 *
 * <p>列表/详情/my-role 只需登录（列表内部按成员过滤、详情在服务层校验 3010）；
 * PATCH/归档要求 MANAGE_PROJECT；创建要求系统管理员。</p>
 */
@RestController
@RequestMapping("/api/v1/projects")
public class ProjectController {

    private final ProjectService projectService;

    public ProjectController(ProjectService projectService) {
        this.projectService = projectService;
    }

    /**
     * 项目列表：status 支持 {@code ALL} / {@code ACTIVE} / {@code ARCHIVED}
     * （大小写不敏感，缺省 ACTIVE）；ALL 表示不按状态过滤。
     */
    @GetMapping
    public ApiResponse<PageResult<ProjectResponse>> list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size);
        return ApiResponse.ok(
                projectService.list(status, keyword, mine, sort, safePage, safeSize, principal));
    }

    @PostMapping
    @PreAuthorize("hasRole('SYS_ADMIN')")
    public ApiResponse<ProjectResponse> create(@Valid @RequestBody ProjectCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(projectService.create(request, principal));
    }

    @GetMapping("/{key}")
    public ApiResponse<ProjectResponse> get(@PathVariable String key) {
        return ApiResponse.ok(projectService.get(key));
    }

    @PatchMapping("/{key}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ApiResponse<ProjectResponse> update(@PathVariable String key,
            @Valid @RequestBody ProjectUpdateRequest request) {
        return ApiResponse.ok(projectService.update(key, request));
    }

    @PostMapping("/{key}/archive")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ResponseEntity<Void> archive(@PathVariable String key) {
        projectService.archive(key);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{key}/my-role")
    public ApiResponse<MyRoleResponse> myRole(@PathVariable String key,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(projectService.myRole(key, principal));
    }
}
