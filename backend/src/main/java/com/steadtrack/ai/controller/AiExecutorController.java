// SPDX-License-Identifier: MIT
package com.steadtrack.ai.controller;

import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollGuideResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEventRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEventResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorHeartbeatRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorHeartbeatResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.service.AiConfigService;
import com.steadtrack.ai.service.AiExecutorEnrollService;
import com.steadtrack.ai.service.AiExecutorRegistry;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.service.AiJobService;
import com.steadtrack.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 内部执行器接口（STEADTRACK-31 §8.3）：仅 Service Token 身份可访问，校验 lease 持有者。
 */
@RestController
public class AiExecutorController {

    private final AiConfigService configService;
    private final AiExecutorRegistry executorRegistry;
    private final AiJobService jobService;
    private final AiExecutorEnrollService enrollService;
    private final String publicBaseUrl;

    public AiExecutorController(AiConfigService configService, AiExecutorRegistry executorRegistry,
            AiJobService jobService, AiExecutorEnrollService enrollService,
            @Value("${steadtrack.public-base-url}") String publicBaseUrl) {
        this.configService = configService;
        this.executorRegistry = executorRegistry;
        this.jobService = jobService;
        this.enrollService = enrollService;
        this.publicBaseUrl = publicBaseUrl;
    }

    /** 公开自助接入指南（无需 Token），供 Agent 工具了解接入协议。 */
    @GetMapping("/api/v1/ai/executor/enroll/guide")
    public ApiResponse<ExecutorEnrollGuideResponse> enrollGuide(HttpServletRequest servletRequest) {
        return ApiResponse.ok(enrollService.buildGuide(
                AiConfigController.resolveBaseUrl(servletRequest, publicBaseUrl)));
    }

    /** 公开自助接入入口（免 JWT，凭随机接入码换取长期节点 Token）。 */
    @PostMapping("/api/v1/ai/executor/enroll")
    public ApiResponse<ExecutorEnrollResponse> enroll(
            @RequestBody(required = false) ExecutorEnrollRequest request,
            HttpServletRequest servletRequest) {
        return ApiResponse.ok(enrollService.enroll(
                request, AiConfigController.resolveBaseUrl(servletRequest, publicBaseUrl)));
    }

    /** 下载轻量后台心跳守护脚本（Linux / macOS）。 */
    @GetMapping("/api/v1/ai/executor/enroll/daemon.sh")
    public ResponseEntity<String> downloadDaemonSh() {
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(enrollService.loadDaemonScript("sh"));
    }

    /** 下载轻量后台心跳守护脚本（Windows PowerShell）。 */
    @GetMapping("/api/v1/ai/executor/enroll/daemon.ps1")
    public ResponseEntity<String> downloadDaemonPs1() {
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(enrollService.loadDaemonScript("ps1"));
    }

    @PostMapping("/api/v1/ai/executor/heartbeat")
    public ApiResponse<ExecutorHeartbeatResponse> heartbeat(
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) ExecutorHeartbeatRequest request) {
        configService.requireFeatureEnabled();
        return ApiResponse.ok(executorRegistry.heartbeat(principal, request));
    }

    @PostMapping("/api/v1/ai/executor/claim")
    public ApiResponse<ExecutorJobResponse> claim(
            @AuthenticationPrincipal ExecutorPrincipal principal) {
        return ApiResponse.ok(jobService.claim(principal).orElse(null));
    }

    @PostMapping("/api/v1/ai/executor/jobs/{id}/events")
    public ApiResponse<ExecutorEventResponse> events(
            @PathVariable("id") long id,
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) ExecutorEventRequest request) {
        return ApiResponse.ok(jobService.executorEvent(id, principal, request));
    }

    @PostMapping("/api/v1/ai/executor/jobs/{id}/complete")
    public ApiResponse<ExecutorCompleteResponse> complete(
            @PathVariable("id") long id,
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) ExecutorCompleteRequest request) {
        return ApiResponse.ok(jobService.executorComplete(id, principal, request));
    }

    @PostMapping("/api/v1/ai/executor/jobs/{id}/fail")
    public ApiResponse<ExecutorFailResponse> fail(
            @PathVariable("id") long id,
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) ExecutorFailRequest request) {
        return ApiResponse.ok(jobService.executorFail(id, principal, request));
    }
}
