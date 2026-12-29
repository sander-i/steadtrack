// SPDX-License-Identifier: MIT
package com.steadtrack.ai.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.service.AiExecutorRegistry;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.util.TraceIds;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 内部执行器 Service Token 认证过滤器（STEADTRACK-31 §8.3）。
 *
 * <p>仅作用于 {@code /api/v1/ai/executor/**}；令牌只以 SHA-256 哈希比对，失败统一返回 401
 * 信封。认证成功后设置 {@link ExecutorPrincipal} 与 ROLE_AI_EXECUTOR，与普通用户 JWT
 * 身份完全隔离。</p>
 */
public class AiExecutorAuthenticationFilter extends OncePerRequestFilter {

    public static final String EXECUTOR_PATH_PREFIX = "/api/v1/ai/executor";
    public static final String ENROLL_PATH = "/api/v1/ai/executor/enroll";
    private static final String BEARER_PREFIX = "Bearer ";

    private final AiExecutorRegistry executorRegistry;
    private final ObjectMapper objectMapper;

    public AiExecutorAuthenticationFilter(AiExecutorRegistry executorRegistry,
            ObjectMapper objectMapper) {
        this.executorRegistry = executorRegistry;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI();
        }
        if (path == null) {
            return true;
        }
        // 公开自助接入入口（含 /enroll/guide、/enroll/daemon.sh、/enroll/daemon.ps1）不走节点 Bearer 鉴权。
        if (path.equals(ENROLL_PATH) || path.startsWith(ENROLL_PATH + "/")) {
            return true;
        }
        return !(path.equals(EXECUTOR_PATH_PREFIX)
                || path.startsWith(EXECUTOR_PATH_PREFIX + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            writeError(response, ErrorCode.ACCESS_TOKEN_MISSING);
            return;
        }
        String raw = header.substring(BEARER_PREFIX.length()).trim();
        if (raw.isEmpty()) {
            writeError(response, ErrorCode.ACCESS_TOKEN_MISSING);
            return;
        }
        Optional<ExecutorPrincipal> principal = executorRegistry.authenticate(raw);
        if (principal.isEmpty()) {
            writeError(response, ErrorCode.ACCESS_TOKEN_INVALID);
            return;
        }
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(principal.get(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_AI_EXECUTOR")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        try {
            filterChain.doFilter(request, response);
        } finally {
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
