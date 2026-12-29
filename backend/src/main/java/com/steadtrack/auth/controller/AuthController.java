// SPDX-License-Identifier: MIT
package com.steadtrack.auth.controller;

import com.steadtrack.auth.dto.LoginRequest;
import com.steadtrack.auth.dto.TokenResponse;
import com.steadtrack.auth.service.AuthService;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.AccessTokenClaims;
import com.steadtrack.common.security.JwtTokenProvider;
import com.steadtrack.common.security.RefreshCookies;
import com.steadtrack.common.security.SteadTrackPrincipal;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口（架构设计 §5.1）。
 *
 * <p>refresh 令牌只走 httpOnly + Secure + SameSite=Strict Cookie，
 * {@code Path=/api/v1/auth}，不出现在响应体。</p>
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthService authService;
    private final JwtTokenProvider tokenProvider;
    private final boolean cookieSecure;

    public AuthController(AuthService authService, JwtTokenProvider tokenProvider,
            @Value("${steadtrack.auth.cookie-secure:true}") boolean cookieSecure) {
        this.authService = authService;
        this.tokenProvider = tokenProvider;
        this.cookieSecure = cookieSecure;
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<TokenResponse>> login(@Valid @RequestBody LoginRequest request,
            HttpServletRequest servletRequest, HttpServletResponse servletResponse) {
        AuthService.LoginResult result = authService.login(request.username(), request.password(),
                servletRequest.getHeader("User-Agent"), clientIp(servletRequest));
        servletResponse.addHeader("Set-Cookie",
                RefreshCookies.issue(result.refreshToken(), result.refreshMaxAge(), cookieSecure)
                        .toString());
        servletResponse.addHeader("Set-Cookie",
                RefreshCookies.issueHint(result.refreshMaxAge(), cookieSecure).toString());
        return ResponseEntity.ok(ApiResponse.ok(result.body()));
    }

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<TokenResponse>> refresh(HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        String raw = RefreshCookies.read(servletRequest);
        AuthService.LoginResult result;
        try {
            result = authService.refresh(raw, servletRequest.getHeader("User-Agent"),
                    clientIp(servletRequest));
        } catch (RuntimeException ex) {
            // 刷新失败一律清 Cookie，避免前端反复携带失效令牌
            servletResponse.addHeader("Set-Cookie",
                    RefreshCookies.clear(cookieSecure).toString());
            servletResponse.addHeader("Set-Cookie",
                    RefreshCookies.clearHint(cookieSecure).toString());
            throw ex;
        }
        // 宽限期内的并发刷新（STEADTRACK-19）：不写 refresh Cookie，
        // 保留浏览器中由另一次刷新写入的新令牌，避免把 Cookie 回退到已轮换的旧值。
        if (result.refreshToken() != null) {
            servletResponse.addHeader("Set-Cookie",
                    RefreshCookies.issue(result.refreshToken(), result.refreshMaxAge(), cookieSecure)
                            .toString());
            servletResponse.addHeader("Set-Cookie",
                    RefreshCookies.issueHint(result.refreshMaxAge(), cookieSecure).toString());
        }
        return ResponseEntity.ok(ApiResponse.ok(result.body()));
    }

    /**
     * 登出：幂等。无 Authorization 头时仅吊销 refresh。
     */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        AccessTokenClaims claims = null;
        String header = servletRequest.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            try {
                claims = tokenProvider.parse(header.substring("Bearer ".length()).trim());
            } catch (JwtException | IllegalArgumentException ex) {
                // 令牌已失效：仍继续吊销 refresh，保证登出幂等
                log.debug("登出时 access token 不可解析: {}", ex.getMessage());
            }
        }
        authService.logout(RefreshCookies.read(servletRequest), claims);
        servletResponse.addHeader("Set-Cookie", RefreshCookies.clear(cookieSecure).toString());
        servletResponse.addHeader("Set-Cookie",
                RefreshCookies.clearHint(cookieSecure).toString());
        return ResponseEntity.noContent().build();
    }

    /**
     * 取客户端 IP；经 nginx 反代时优先 {@code X-Real-IP}。
     */
    private static String clientIp(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }

    /**
     * 当前登录用户（供需要 principal 的场景复用）。
     */
    static SteadTrackPrincipal principalOf(org.springframework.security.core.Authentication auth) {
        return auth != null && auth.getPrincipal() instanceof SteadTrackPrincipal p ? p : null;
    }
}
