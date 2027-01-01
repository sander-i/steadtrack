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
import com.steadtrack.ai.dto.RegentDtos;
import com.steadtrack.ai.protocol.RegentErrorCode;
import com.steadtrack.ai.protocol.RegentException;
import com.steadtrack.ai.service.AiConfigService;
import com.steadtrack.ai.service.AiExecutorEnrollService;
import com.steadtrack.ai.service.AiExecutorRegistry;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.service.AiJobService;
import com.steadtrack.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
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
 *
 * <p>共享路径 {@code enroll/heartbeat/claim} 按节点方言输出：LEGACY 维持
 * {@code ApiResponse} 信封；REGENT 输出裸 JSON 线格式。顶层 {@code events/complete/fail}
 * 与对账 {@code GET /jobs/{jobId}} 只服务 REGENT 节点。</p>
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

    /** 公开自助接入指南（无需 Token），供 Agent/regent 维护者了解接入协议。 */
    @GetMapping("/api/v1/ai/executor/enroll/guide")
    public ApiResponse<ExecutorEnrollGuideResponse> enrollGuide(HttpServletRequest servletRequest) {
        return ApiResponse.ok(enrollService.buildGuide(
                AiConfigController.resolveBaseUrl(servletRequest, publicBaseUrl)));
    }

    /**
     * 公开自助接入入口（免 JWT，凭随机接入码换取长期节点 Token）。
     * 携带任一 LEGACY 扩展字段返回 ApiResponse 信封并建 LEGACY 节点；否则返回 REGENT 裸 JSON。
     */
    @PostMapping("/api/v1/ai/executor/enroll")
    public ResponseEntity<?> enroll(
            @RequestBody(required = false) ExecutorEnrollRequest request,
            HttpServletRequest servletRequest) {
        String baseUrl = AiConfigController.resolveBaseUrl(servletRequest, publicBaseUrl);
        if (enrollService.isLegacyEnrollRequest(request)) {
            ExecutorEnrollResponse legacy = enrollService.enroll(request, baseUrl);
            return ResponseEntity.ok(ApiResponse.ok(legacy));
        }
        RegentDtos.EnrollResponse regent = enrollService.enrollRegent(request, baseUrl);
        return ResponseEntity.ok(regent);
    }

    /** 下载轻量后台心跳守护脚本（Linux / macOS，仅 LEGACY 心跳）。 */
    @GetMapping("/api/v1/ai/executor/enroll/daemon.sh")
    public ResponseEntity<String> downloadDaemonSh() {
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(enrollService.loadDaemonScript("sh"));
    }

    /** 下载轻量后台心跳守护脚本（Windows PowerShell，仅 LEGACY 心跳）。 */
    @GetMapping("/api/v1/ai/executor/enroll/daemon.ps1")
    public ResponseEntity<String> downloadDaemonPs1() {
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(enrollService.loadDaemonScript("ps1"));
    }

    @PostMapping("/api/v1/ai/executor/heartbeat")
    public ResponseEntity<?> heartbeat(
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) ExecutorHeartbeatRequest request) {
        configService.requireFeatureEnabled();
        requirePrincipal(principal);
        if (principal.regent()) {
            requireRegentProtocolEnabled(principal);
            RegentDtos.HeartbeatRequest regentRequest = request == null ? null
                    : new RegentDtos.HeartbeatRequest(request.nodeId(), request.status(),
                            request.capabilities(), request.appliedConfigVersion(),
                            request.appliedConfig());
            return ResponseEntity.ok(executorRegistry.heartbeatRegent(principal, regentRequest,
                    Instant.now()));
        }
        return ResponseEntity.ok(ApiResponse.ok(executorRegistry.heartbeat(principal, request)));
    }

    /** REGENT 心跳（接受 nodeId 字段；与共享路径等价）。 */
    @PostMapping("/api/v1/ai/executor/regent/heartbeat")
    public ResponseEntity<Object> heartbeatRegent(
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) RegentDtos.HeartbeatRequest request) {
        configService.requireFeatureEnabled();
        requirePrincipal(principal);
        requireRegentNode(principal);
        requireRegentProtocolEnabled(principal);
        return ResponseEntity.ok(executorRegistry.heartbeatRegent(principal, request, Instant.now()));
    }

    @PostMapping("/api/v1/ai/executor/claim")
    public ResponseEntity<?> claim(
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) RegentDtos.ClaimRequest request) {
        requirePrincipal(principal);
        if (!principal.regent()) {
            return ResponseEntity.ok(ApiResponse.ok(jobService.claim(principal).orElse(null)));
        }
        requireRegentProtocolEnabled(principal);
        if (request != null && request.nodeId() != null && !request.nodeId().isBlank()
                && !String.valueOf(principal.nodeId()).equals(request.nodeId().trim())) {
            throw new RegentException(RegentErrorCode.NODE_MISMATCH,
                    "请求 nodeId 与令牌所属节点不一致");
        }
        Optional<RegentDtos.ClaimedJob> job = jobService.claimRegent(principal, Instant.now());
        if (job.isEmpty()) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(job.get());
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

    /** REGENT 顶层批量事件。 */
    @PostMapping("/api/v1/ai/executor/events")
    public ResponseEntity<RegentDtos.EventsResponse> regentEvents(
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) RegentDtos.EventsRequest request) {
        requirePrincipal(principal);
        requireRegentNode(principal);
        requireRegentProtocolEnabled(principal);
        return ResponseEntity.ok(jobService.regentEvents(principal, request));
    }

    /** REGENT 顶层完成回执。 */
    @PostMapping("/api/v1/ai/executor/complete")
    public ResponseEntity<RegentDtos.TerminalResponse> regentComplete(
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) RegentDtos.CompleteRequest request) {
        requirePrincipal(principal);
        requireRegentNode(principal);
        requireRegentProtocolEnabled(principal);
        return ResponseEntity.ok(jobService.regentComplete(principal, request));
    }

    /** REGENT 顶层失败回执。 */
    @PostMapping("/api/v1/ai/executor/fail")
    public ResponseEntity<RegentDtos.TerminalResponse> regentFail(
            @AuthenticationPrincipal ExecutorPrincipal principal,
            @RequestBody(required = false) RegentDtos.FailRequest request) {
        requirePrincipal(principal);
        requireRegentNode(principal);
        requireRegentProtocolEnabled(principal);
        return ResponseEntity.ok(jobService.regentFail(principal, request));
    }

    /** REGENT 只读对账接口。 */
    @GetMapping("/api/v1/ai/executor/jobs/{jobId}")
    public ResponseEntity<RegentDtos.JobReconciliation> regentJob(
            @PathVariable("jobId") String jobId,
            @AuthenticationPrincipal ExecutorPrincipal principal) {
        requirePrincipal(principal);
        requireRegentNode(principal);
        requireRegentProtocolEnabled(principal);
        return ResponseEntity.ok(jobService.regentReconcile(jobId, principal));
    }

    private static void requirePrincipal(ExecutorPrincipal principal) {
        if (principal == null) {
            throw new RegentException(RegentErrorCode.NODE_UNKNOWN,
                    AiExecutorRegistry.MSG_MISSING_TOKEN);
        }
    }

    private void requireRegentNode(ExecutorPrincipal principal) {
        if (!principal.regent()) {
            throw new RegentException(RegentErrorCode.JOB_NOT_FOUND,
                    "该端点仅支持 REGENT 协议节点");
        }
    }

    private void requireRegentProtocolEnabled(ExecutorPrincipal principal) {
        if (!executorRegistry.regentProtocolEnabled()) {
            throw new RegentException(RegentErrorCode.NODE_UNKNOWN,
                    "REGENT 协议方言已关闭（steadtrack.ai.executor.regent-protocol-enabled=false）");
        }
    }
}
