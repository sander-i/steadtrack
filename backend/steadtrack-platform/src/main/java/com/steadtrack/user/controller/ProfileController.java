// SPDX-License-Identifier: MIT
package com.steadtrack.user.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.RefreshCookies;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.user.dto.PasswordChangeRequest;
import com.steadtrack.user.dto.PasswordChangeResponse;
import com.steadtrack.user.dto.ProfileUpdateRequest;
import com.steadtrack.user.dto.UserResponse;
import com.steadtrack.user.service.ProfileService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 个人资料（FR-USER-02）。
 */
@RestController
@RequestMapping("/api/v1/me")
public class ProfileController {

    private final ProfileService profileService;
    private final boolean cookieSecure;

    public ProfileController(ProfileService profileService,
            @Value("${steadtrack.auth.cookie-secure:true}") boolean cookieSecure) {
        this.profileService = profileService;
        this.cookieSecure = cookieSecure;
    }

    @GetMapping
    public ApiResponse<UserResponse> me(@AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(profileService.current(principal.userId()));
    }

    @PatchMapping
    public ApiResponse<UserResponse> update(@Valid @RequestBody ProfileUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(profileService.update(principal.userId(), request));
    }

    /**
     * 修改密码：校验当前密码 → BCrypt 重编码 → 递增 {@code token_epoch}。
     *
     * <p>其它设备立即下线；当前设备返回新 access token，并通过 {@code Set-Cookie}
     * 重新签发 refresh，避免改完密码就被登出。</p>
     */
    @PatchMapping("/password")
    public ResponseEntity<ApiResponse<PasswordChangeResponse>> changePassword(
            @Valid @RequestBody PasswordChangeRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal,
            HttpServletRequest servletRequest, HttpServletResponse servletResponse) {
        ProfileService.PasswordChangeResult result = profileService.changePassword(
                principal.userId(), request, servletRequest.getHeader("User-Agent"),
                clientIp(servletRequest));
        servletResponse.addHeader(HttpHeaders.SET_COOKIE,
                RefreshCookies.issue(result.refreshToken(), result.refreshMaxAge(), cookieSecure)
                        .toString());
        return ResponseEntity.ok(ApiResponse.ok(result.body()));
    }

    /**
     * 取客户端 IP；经 nginx 反代时优先 {@code X-Real-IP}（与登录一致）。
     */
    private static String clientIp(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }
}
