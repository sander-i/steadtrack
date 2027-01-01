// SPDX-License-Identifier: MIT
package com.steadtrack.ai.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.protocol.RegentErrorBody;
import com.steadtrack.ai.protocol.RegentErrorCode;
import com.steadtrack.ai.repository.AiRepository.IdempotencyRecord;
import com.steadtrack.ai.service.AiExecutorIdempotencyService;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * REGENT 节点 Idempotency-Key 幂等过滤器（T-05）。
 *
 * <p>只拦截执行器协议路径（enroll/heartbeat/claim/events/complete/fail），仅对携带
 * {@code Idempotency-Key} 的 REGENT 请求生效；LEGACY 请求完全不受影响。</p>
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class AiExecutorIdempotencyFilter extends OncePerRequestFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(AiExecutorIdempotencyFilter.class);

    private static final String PREFIX = "/api/v1/ai/executor";
    private static final String ENROLL_PATH = PREFIX + "/enroll";

    private final AiExecutorIdempotencyService idempotencyService;
    private final AiProperties properties;
    private final ObjectMapper objectMapper;

    public AiExecutorIdempotencyFilter(AiExecutorIdempotencyService idempotencyService,
            AiProperties properties, ObjectMapper objectMapper) {
        this.idempotencyService = idempotencyService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return true;
        }
        boolean matched = path.equals(ENROLL_PATH)
                || path.equals(PREFIX + "/heartbeat")
                || path.equals(PREFIX + "/claim")
                || path.equals(PREFIX + "/events")
                || path.equals(PREFIX + "/complete")
                || path.equals(PREFIX + "/fail");
        if (!matched) {
            return true;
        }
        String key = request.getHeader(AiExecutorIdempotencyService.HEADER);
        return key == null || key.isBlank();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String key = request.getHeader(AiExecutorIdempotencyService.HEADER).trim();
        String path = request.getRequestURI();
        boolean enroll = path.equals(ENROLL_PATH);
        long nodeId = 0L;
        if (!enroll) {
            ExecutorPrincipal principal = currentPrincipal();
            if (principal == null || !principal.regent()) {
                // LEGACY 节点不走幂等中间件（旧行为保持不变）
                filterChain.doFilter(request, response);
                return;
            }
            nodeId = principal.nodeId();
        }
        if (key.length() > 128) {
            writeError(response, RegentErrorCode.INVALID_REQUEST, "Idempotency-Key 不能超过 128 字符");
            return;
        }
        byte[] bodyBytes = request.getInputStream().readAllBytes();
        String requestHash = AiExecutorIdempotencyService.sha256Hex(bodyBytes);
        String endpoint = request.getMethod().toUpperCase() + " " + (enroll
                ? "/enroll"
                : path.substring(PREFIX.length()));
        Optional<IdempotencyRecord> existing = idempotencyService.find(nodeId, endpoint, key);
        if (existing.isPresent()) {
            IdempotencyRecord record = existing.get();
            if (record.requestHash() != null && record.requestHash().equals(requestHash)) {
                replay(response, record);
                return;
            }
            writeError(response, RegentErrorCode.IDEMPOTENCY_CONFLICT,
                    "相同 Idempotency-Key 对应不同请求体");
            return;
        }
        CachedBodyRequest wrapped = new CachedBodyRequest(request, bodyBytes);
        ContentCachingResponseWrapper cachingResponse = new ContentCachingResponseWrapper(response);
        boolean completed = false;
        try {
            filterChain.doFilter(wrapped, cachingResponse);
            completed = true;
        } finally {
            if (completed) {
                int status = cachingResponse.getStatus();
                if (status < 500) {
                    byte[] responseBytes = cachingResponse.getContentAsByteArray();
                    String responseBody = responseBytes.length == 0
                            ? null : new String(responseBytes, StandardCharsets.UTF_8);
                    try {
                        idempotencyService.save(nodeId, endpoint, key, requestHash, status,
                                responseBody);
                    } catch (RuntimeException ex) {
                        LOGGER.warn("idempotency save failed: {}", ex.getMessage());
                    }
                }
            }
            cachingResponse.copyBodyToResponse();
        }
    }

    private ExecutorPrincipal currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        return principal instanceof ExecutorPrincipal ep ? ep : null;
    }

    private void replay(HttpServletResponse response, IdempotencyRecord record) throws IOException {
        response.setStatus(record.httpStatus());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        if (record.responseBody() != null && !record.responseBody().isBlank()) {
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(record.responseBody());
        }
    }

    private void writeError(HttpServletResponse response, RegentErrorCode code, String message)
            throws IOException {
        response.setStatus(code.httpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), RegentErrorBody.of(code, message));
    }

    /** 缓存请求体以支持哈希与下游重复读取。 */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // 同步请求体，无需异步监听
                }

                @Override
                public int read() {
                    return input.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(),
                    StandardCharsets.UTF_8));
        }
    }
}
