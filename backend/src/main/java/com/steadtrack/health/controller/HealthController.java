// SPDX-License-Identifier: MIT
package com.steadtrack.health.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.health.dto.HealthResponse;
import com.steadtrack.health.service.HealthRateLimiter;
import com.steadtrack.health.service.HealthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务健康查询接口（STEADTRACK-21）。
 *
 * <p>路径遵循统一规范 {@code /api/v1/<service>/health}，本服务为
 * {@code /api/v1/steadtrack/health}。匿名只读；按客户端 IP 限流，超限返回 429 与
 * {@code Retry-After}（秒）。</p>
 */
@RestController
@RequestMapping("/api/v1/steadtrack/health")
@Tag(name = "Health", description = "服务健康查询（匿名只读，按客户端 IP 限流）")
public class HealthController {

    private final HealthService healthService;
    private final HealthRateLimiter rateLimiter;

    public HealthController(HealthService healthService, HealthRateLimiter rateLimiter) {
        this.healthService = healthService;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping
    @Operation(summary = "查询服务健康状态",
            description = "返回服务状态、版本号、服务器时间与关键依赖状态。按客户端 IP 限流，"
                    + "超限返回 429，Retry-After 头给出需等待的秒数。")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                    description = "服务健康"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "超过调用频率限制，见 Retry-After 响应头"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503",
                    description = "关键依赖（数据库）不可用")
    })
    public ResponseEntity<ApiResponse<HealthResponse>> health(HttpServletRequest request) {
        HealthRateLimiter.Decision decision = rateLimiter.tryAcquire(clientIp(request));
        if (!decision.allowed()) {
            ApiResponse<HealthResponse> body = new ApiResponse<>(
                    ErrorCode.TOO_MANY_REQUESTS.code(), ErrorCode.TOO_MANY_REQUESTS.message(),
                    null, TraceIds.current());
            return ResponseEntity.status(ErrorCode.TOO_MANY_REQUESTS.httpStatus())
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()))
                    .body(body);
        }
        HealthResponse health = healthService.check();
        if (HealthService.STATUS_UP.equals(health.status())) {
            return ResponseEntity.ok(ApiResponse.ok(health));
        }
        ApiResponse<HealthResponse> body = new ApiResponse<>(
                ErrorCode.SERVICE_UNAVAILABLE.code(), ErrorCode.SERVICE_UNAVAILABLE.message(),
                health, TraceIds.current());
        return ResponseEntity.status(ErrorCode.SERVICE_UNAVAILABLE.httpStatus()).body(body);
    }

    /**
     * 取客户端 IP：经 nginx 反代时优先 {@code X-Real-IP}（与登录一致；nginx 以
     * {@code $remote_addr} 覆盖该头，外部无法伪造），直连时回落 remoteAddr。
     */
    private static String clientIp(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }
}
