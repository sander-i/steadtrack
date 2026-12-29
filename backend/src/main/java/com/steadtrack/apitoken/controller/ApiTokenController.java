// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.controller;

import com.steadtrack.apitoken.domain.ApiToken;
import com.steadtrack.apitoken.dto.ApiTokenCreateRequest;
import com.steadtrack.apitoken.dto.ApiTokenCreatedResponse;
import com.steadtrack.apitoken.dto.ApiTokenResponse;
import com.steadtrack.apitoken.dto.ApiTokenScopeView;
import com.steadtrack.apitoken.service.ApiTokenService;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.ApiTokenScope;
import com.steadtrack.common.security.SteadTrackPrincipal;
import jakarta.validation.Valid;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Agent API 令牌管理。
 *
 * <p>仅浏览器会话（JWT）可访问：API 令牌本身会被 {@code ApiTokenScopeGuard} 统一拒绝，
 * 防止令牌自我续期或提权。</p>
 */
@RestController
@RequestMapping("/api/v1/api-tokens")
public class ApiTokenController {

    private final ApiTokenService apiTokenService;

    public ApiTokenController(ApiTokenService apiTokenService) {
        this.apiTokenService = apiTokenService;
    }

    @GetMapping
    public ApiResponse<List<ApiTokenResponse>> list(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        List<ApiTokenResponse> body = apiTokenService.list(principal.userId()).stream()
                .map(ApiTokenController::toResponse)
                .toList();
        return ApiResponse.ok(body);
    }

    /**
     * 可勾选的权限项（供前端渲染复选框，避免前后端枚举漂移）。
     */
    @GetMapping("/scopes")
    public ApiResponse<List<ApiTokenScopeView>> scopes() {
        return ApiResponse.ok(Arrays.stream(ApiTokenScope.values())
                .map(scope -> new ApiTokenScopeView(scope.code(), scope.label()))
                .toList());
    }

    @PostMapping
    public ApiResponse<ApiTokenCreatedResponse> create(
            @Valid @RequestBody ApiTokenCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        ApiTokenService.IssuedApiToken issued = apiTokenService.create(principal.userId(),
                request.name(), request.scopes(), request.expiresInDays());
        return ApiResponse.ok(new ApiTokenCreatedResponse(issued.raw(),
                toResponse(issued.token())));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@PathVariable UUID id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        apiTokenService.revoke(principal.userId(), id);
        return ResponseEntity.noContent().build();
    }

    private static ApiTokenResponse toResponse(ApiToken token) {
        return new ApiTokenResponse(token.getId(), token.getName(), token.getTokenPrefix(),
                token.getScopes() == null ? List.of() : List.of(token.getScopes()),
                token.getExpiresAt(), token.getLastUsedAt(), token.getRevokedAt(),
                token.getCreatedAt());
    }
}
