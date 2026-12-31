// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.common.web.BusinessException;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Bearer access token 过滤器（架构设计 §5.1.6）。
 *
 * <p>要点：</p>
 * <ul>
 *   <li>只处理 {@code Authorization: Bearer}；无头时直接放行，由 EntryPoint 返回 401；</li>
 *   <li>校验 {@code typ=access}，防止 refresh 串被当 access 用；</li>
 *   <li>每请求做两次点查（D-06）：黑名单按 {@code jti}、{@code app_user.token_epoch} 按 {@code id}；</li>
 *   <li>任何失败都不在过滤器内抛异常，直接写统一信封并中断链路，避免绕过统一响应。</li>
 * </ul>
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtTokenProvider tokenProvider;
    private final TokenRevocationPort revocationPort;
    private final ApiTokenAuthenticationPort apiTokenPort;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtTokenProvider tokenProvider, TokenRevocationPort revocationPort,
            ApiTokenAuthenticationPort apiTokenPort, ObjectMapper objectMapper) {
        this.tokenProvider = tokenProvider;
        this.revocationPort = revocationPort;
        this.apiTokenPort = apiTokenPort;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 内部执行器接口由独立 Service Token 过滤器或控制器鉴权，不复用用户 JWT。
        // /api/v1/release/executor/** 由 ReleaseExecutorController 调用 ReleaseRunService 独立校验执行器 Bearer Token。
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI();
        }
        return path != null && (path.equals("/api/v1/ai/executor")
                || path.startsWith("/api/v1/ai/executor/")
                || path.equals("/api/v1/release/executor")
                || path.startsWith("/api/v1/release/executor/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }

        String raw = header.substring(BEARER_PREFIX.length()).trim();
        // Agent API 令牌（steadtrack_pat_…/旧 stride_pat_…）：身份沿用所属用户，权限范围由 scopes 收紧。
        if (raw.startsWith(ApiTokenAuthenticationPort.PREFIX)
                || raw.startsWith(ApiTokenAuthenticationPort.LEGACY_PREFIX)) {
            authenticateApiToken(request, response, filterChain, raw);
            return;
        }
        AccessTokenClaims claims;
        try {
            claims = tokenProvider.parse(raw);
        } catch (JwtException | IllegalArgumentException ex) {
            log.debug("access token 解析失败: {}", ex.getMessage());
            writeError(response, ErrorCode.ACCESS_TOKEN_INVALID);
            return;
        }

        if (revocationPort.isRevoked(claims.jti())) {
            writeError(response, ErrorCode.ACCESS_TOKEN_REVOKED);
            return;
        }

        int currentEpoch = revocationPort.epochOf(claims.userId());
        if (currentEpoch < 0 || currentEpoch != claims.epoch()) {
            // 用户不存在/已删除，或 epoch 已递增（改密、停用、强制下线）
            writeError(response, ErrorCode.ACCESS_TOKEN_REVOKED);
            return;
        }

        List<SimpleGrantedAuthority> authorities = claims.systemAdmin()
                ? List.of(new SimpleGrantedAuthority("ROLE_USER"),
                        new SimpleGrantedAuthority("ROLE_SYS_ADMIN"))
                : List.of(new SimpleGrantedAuthority("ROLE_USER"));

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(claims.toPrincipal(), null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);
        // 架构设计 §9.4：认证成功后把 userId 写入 MDC，供结构化日志关联；finally 清理避免串号。
        MDC.put(TraceIds.USER_ID_KEY, String.valueOf(claims.userId()));
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(TraceIds.USER_ID_KEY);
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * Agent API 令牌认证：先校验令牌与所属用户，再按 scopes 做接口级授权。
     *
     * <p>scope 判定失败与令牌无效都直接写统一信封并中断链路，不进入业务层。</p>
     */
    private void authenticateApiToken(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain, String raw) throws ServletException, IOException {
        ApiTokenIdentity identity;
        try {
            identity = apiTokenPort.authenticate(raw);
        } catch (BusinessException ex) {
            writeError(response, ex.getErrorCode());
            return;
        }
        if (!ApiTokenScopeGuard.allows(request.getMethod(), request.getRequestURI(),
                identity.scopes())) {
            writeError(response, ErrorCode.API_TOKEN_SCOPE_INSUFFICIENT);
            return;
        }

        List<SimpleGrantedAuthority> authorities = identity.systemAdmin()
                ? List.of(new SimpleGrantedAuthority("ROLE_USER"),
                        new SimpleGrantedAuthority("ROLE_SYS_ADMIN"))
                : List.of(new SimpleGrantedAuthority("ROLE_USER"));

        SteadTrackPrincipal principal =
                new SteadTrackPrincipal(identity.userId(), identity.username(), identity.systemAdmin());
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(principal, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);
        MDC.put(TraceIds.USER_ID_KEY, String.valueOf(identity.userId()));
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(TraceIds.USER_ID_KEY);
            SecurityContextHolder.clearContext();
        }
    }

    private void writeError(HttpServletResponse response, ErrorCode errorCode) throws IOException {
        response.setStatus(errorCode.httpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        ApiResponse<Void> body = new ApiResponse<>(errorCode.code(), errorCode.message(), null,
                TraceIds.current());
        objectMapper.writeValue(response.getWriter(), body);
    }
}
