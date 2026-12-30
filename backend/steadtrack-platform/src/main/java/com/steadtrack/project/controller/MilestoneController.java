// SPDX-License-Identifier: MIT
package com.steadtrack.project.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.project.dto.MilestoneCreateRequest;
import com.steadtrack.project.dto.MilestoneResponse;
import com.steadtrack.project.dto.MilestoneUpdateRequest;
import com.steadtrack.project.service.MilestoneService;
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
 * 里程碑管理接口（M3-2 I-02，设计 §4.4）。
 *
 * <p>权限与迭代一致：读 {@code VIEW}，写 {@code MANAGE_ITERATION}。</p>
 */
@RestController
@RequestMapping("/api/v1/projects/{key}/milestones")
public class MilestoneController {

    private final MilestoneService milestoneService;

    public MilestoneController(MilestoneService milestoneService) {
        this.milestoneService = milestoneService;
    }

    @GetMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<List<MilestoneResponse>> list(@PathVariable String key) {
        return ApiResponse.ok(milestoneService.list(key));
    }

    @PostMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_ITERATION)")
    public ApiResponse<MilestoneResponse> create(@PathVariable String key,
            @Valid @RequestBody MilestoneCreateRequest request) {
        return ApiResponse.ok(milestoneService.create(key, request));
    }

    @PatchMapping("/{milestoneId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_ITERATION)")
    public ApiResponse<MilestoneResponse> update(@PathVariable String key,
            @PathVariable long milestoneId,
            @Valid @RequestBody MilestoneUpdateRequest request) {
        return ApiResponse.ok(milestoneService.update(key, milestoneId, request));
    }

    @DeleteMapping("/{milestoneId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_ITERATION)")
    public ResponseEntity<Void> delete(@PathVariable String key, @PathVariable long milestoneId) {
        milestoneService.delete(key, milestoneId);
        return ResponseEntity.noContent().build();
    }
}
