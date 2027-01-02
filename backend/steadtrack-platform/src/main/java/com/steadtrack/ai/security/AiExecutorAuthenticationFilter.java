// SPDX-License-Identifier: MIT
package com.steadtrack.ai.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.protocol.RegentErrorCode;
import com.steadtrack.ai.protocol.RegentErrorBody;
import com.steadtrack.ai.service.AiExecutorRegistry;
import com.steadtrack.ai.service.AiExecutorRegistry.AuthResult;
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
 * <p>仅作用于 {@code /api/v1/ai/executor/**}；令牌只以 SHA-256 哈希比对，认证失败时：
 * 请求携带 {@code Idempotency-Key} 头或命中 REGENT 独占路由 → 输出 REGENT 方言错误体
 * {@code {"error":{"code":"NODE_UNKNOWN","message":"..."}}}（五种原因逐类明确告知），
 * 否则保持旧 {@code ApiResponse} 401 信封。认证成功后设置 {@link ExecutorPrincipal} 与
 * ROLE_AI_EXECUTOR。</p>
 */
public class AiExecutorAuthenticationFilter extends OncePerRequestFilter {

    public static final String EXECUTOR_PATH_PREFIX = "/api/v1/ai/executor";
    public static final String ENROLL_PATH = "/api/v1/ai/executor/enroll";
    public static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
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
        boolean regentDialect = prefersRegentDialect(request);
        String path = request.getRequestURI();
        if (path != null && (path.equals(ENROLL_PATH) || path.equals(EXECUTOR_PATH_PREFIX + "/heartbeat")
                || path.equals(EXECUTOR_PATH_PREFIX + "/claim"))) {
            // 共享路径（enroll/heartbeat/claim）不带 Idempotency-Key 时按旧信封返回 401；
            // 带 Idempotency-Key（regent 所有请求都带）走 REGENT 方言错误体。
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            writeFailure(response, regentDialect, ErrorCode.ACCESS_TOKEN_MISSING,
                    AiExecutorRegistry.MSG_MISSING_TOKEN);
            return;
        }
        String raw = header.substring(BEARER_PREFIX.length()).trim();
        if (raw.isEmpty()) {
            writeFailure(response, regentDialect, ErrorCode.ACCESS_TOKEN_MISSING,
                    AiExecutorRegistry.MSG_MISSING_TOKEN);
            return;
        }
        AuthResult auth = executorRegistry.authenticateDetailed(raw);
        Optional<ExecutorPrincipal> principal = Optional.ofNullable(auth.principal());
        if (principal.isEmpty()) {
            String message = AiExecutorRegistry.authFailureMessage(auth.failureKind(),
                    auth.nodeName());
            boolean regentBody = regentDialect || "REGENT".equalsIgnoreCase(auth.apiProtocol());
            writeFailure(response, regentBody, ErrorCode.ACCESS_TOKEN_INVALID, message);
            return;
        }
        if (principal.get().regent() && !executorRegistry.regentProtocolEnabled()) {
            writeRegentError(response, RegentErrorCode.NODE_UNKNOWN,
                    "REGENT 协议方言已关闭（steadtrack.ai.executor.regent-protocol-enabled=false）");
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

    private boolean prefersRegentDialect(HttpServletRequest request) {
        String idemKey = request.getHeader(IDEMPOTENCY_HEADER);
        if (idemKey != null && !idemKey.isBlank()) {
            return true;
        }
        String path = request.getRequestURI();
        if (path == null) {
            return false;
        }
        return path.equals(EXECUTOR_PATH_PREFIX + "/events")
                || path.equals(EXECUTOR_PATH_PREFIX + "/complete")
                || path.equals(EXECUTOR_PATH_PREFIX + "/fail")
                || (path.startsWith(EXECUTOR_PATH_PREFIX + "/jobs/") && "GET".equalsIgnoreCase(request.getMethod()));
    }

    private void writeFailure(HttpServletResponse response, boolean regentDialect,
            ErrorCode errorCode, String regentMessage) throws IOException {
        if (regentDialect) {
            writeRegentError(response, RegentErrorCode.NODE_UNKNOWN, regentMessage);
            return;
        }
        response.setStatus(errorCode.httpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        ApiResponse<Void> body = new ApiResponse<>(errorCode.code(), errorCode.message(), null,
                TraceIds.current());
        objectMapper.writeValue(response.getWriter(), body);
    }

    private void writeRegentError(HttpServletResponse response, RegentErrorCode code,
            String message) throws IOException {
        response.setStatus(code.httpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(),
                RegentErrorBody.of(code, message));
    }
}
