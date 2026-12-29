// SPDX-License-Identifier: MIT
package com.steadtrack.user.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.user.api.UserPreferencePort;
import com.steadtrack.user.dto.PreferenceResponse;
import com.steadtrack.user.dto.PreferenceUpdateRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户偏好接口（FR-LIST-01）：列表列显隐与看板设置。
 */
@RestController
@RequestMapping("/api/v1/me/preferences")
public class PreferenceController {

    private final UserPreferencePort userPreferencePort;

    public PreferenceController(UserPreferencePort userPreferencePort) {
        this.userPreferencePort = userPreferencePort;
    }

    @GetMapping
    public ApiResponse<PreferenceResponse> get(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(toResponse(userPreferencePort.get(principal.userId())));
    }

    @PutMapping
    public ApiResponse<PreferenceResponse> update(
            @RequestBody(required = false) PreferenceUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        UserPreferencePort.PreferencePatch patch = request == null
                ? new UserPreferencePort.PreferencePatch(null, false, null, false, null, false)
                : new UserPreferencePort.PreferencePatch(
                        request.getListColumns(), request.isListColumnsPresent(),
                        request.getBoardSettings(), request.isBoardSettingsPresent(),
                        request.getExtra(), request.isExtraPresent());
        return ApiResponse.ok(toResponse(userPreferencePort.update(principal.userId(), patch)));
    }

    private static PreferenceResponse toResponse(UserPreferencePort.UserPreferenceView view) {
        return new PreferenceResponse(view.listColumns(), view.boardSettings(), view.extra(),
                view.updatedAt());
    }
}