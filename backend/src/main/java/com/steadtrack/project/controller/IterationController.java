// SPDX-License-Identifier: MIT
package com.steadtrack.project.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.project.dto.IterationCreateRequest;
import com.steadtrack.project.dto.IterationResponse;
import com.steadtrack.project.dto.IterationUpdateRequest;
import com.steadtrack.project.service.IterationService;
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
 * 迭代管理接口（M3-2 I-01，设计 §4.4）。
 *
 * <p>读用 {@code VIEW}，写用 {@code MANAGE_ITERATION}：迭代是交付节奏配置，
 * 与状态配置权限分开（设计 §2 D-9）。</p>
 */
@RestController
@RequestMapping("/api/v1/projects/{key}/iterations")
public class IterationController {

    private final IterationService iterationService;

    public IterationController(IterationService iterationService) {
        this.iterationService = iterationService;
    }

    @GetMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<List<IterationResponse>> list(@PathVariable String key) {
        return ApiResponse.ok(iterationService.list(key));
    }

    @PostMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_ITERATION)")
    public ApiResponse<IterationResponse> create(@PathVariable String key,
            @Valid @RequestBody IterationCreateRequest request) {
        return ApiResponse.ok(iterationService.create(key, request));
    }

    @PatchMapping("/{iterationId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_ITERATION)")
    public ApiResponse<IterationResponse> update(@PathVariable String key,
            @PathVariable long iterationId,
            @Valid @RequestBody IterationUpdateRequest request) {
        return ApiResponse.ok(iterationService.update(key, iterationId, request));
    }

    @DeleteMapping("/{iterationId}")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_ITERATION)")
    public ResponseEntity<Void> delete(@PathVariable String key, @PathVariable long iterationId) {
        iterationService.delete(key, iterationId);
        return ResponseEntity.noContent().build();
    }
}
