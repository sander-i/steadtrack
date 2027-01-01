// SPDX-License-Identifier: MIT
package com.steadtrack.project.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Etag;
import com.steadtrack.project.dto.IterationStageSettingResponse;
import com.steadtrack.project.dto.UpdateIterationStageSettingsRequest;
import com.steadtrack.project.service.IterationStageSettingService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 项目级迭代阶段开关设置接口（V33）。
 */
@RestController
@RequestMapping("/api/v1/projects/{key}/settings/iteration-stages")
public class IterationStageSettingController {

    private final IterationStageSettingService settingService;

    public IterationStageSettingController(IterationStageSettingService settingService) {
        this.settingService = settingService;
    }

    @GetMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ResponseEntity<ApiResponse<IterationStageSettingResponse>> get(
            @PathVariable("key") String key) {
        IterationStageSettingResponse response = settingService.get(key);
        return ResponseEntity.status(HttpStatus.OK)
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @PutMapping
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).MANAGE_PROJECT)")
    public ResponseEntity<ApiResponse<IterationStageSettingResponse>> update(
            @PathVariable("key") String key,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody UpdateIterationStageSettingsRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        IterationStageSettingResponse response =
                settingService.update(key, ifMatch, request, principal);
        return ResponseEntity.status(HttpStatus.OK)
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }
}
