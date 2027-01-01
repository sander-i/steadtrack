// SPDX-License-Identifier: MIT
package com.steadtrack.ai.controller;

import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreatedResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeTokenRotatedResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigResponse;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.ItemAiConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ItemConfigUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.NodeManualOverrideRequest;
import com.steadtrack.ai.dto.AiDtos.PrecheckRequest;
import com.steadtrack.ai.dto.AiDtos.PrecheckResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectConfigUpdateRequest;
import com.steadtrack.ai.service.AiConfigService;
import com.steadtrack.ai.service.AiExecutorEnrollService;
import com.steadtrack.ai.service.AiPrecheckService;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Etag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 自动化配置与预检接口（STEADTRACK-31 §8.4）。
 */
@RestController
public class AiConfigController {

    private final AiConfigService configService;
    private final AiPrecheckService precheckService;
    private final AiExecutorEnrollService enrollService;
    private final String publicBaseUrl;

    public AiConfigController(AiConfigService configService, AiPrecheckService precheckService,
            AiExecutorEnrollService enrollService,
            @Value("${steadtrack.public-base-url}") String publicBaseUrl) {
        this.configService = configService;
        this.precheckService = precheckService;
        this.enrollService = enrollService;
        this.publicBaseUrl = publicBaseUrl;
    }

    @GetMapping("/api/v1/ai-config/global")
    public ResponseEntity<ApiResponse<GlobalConfigResponse>> getGlobalConfig(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        GlobalConfigResponse response = configService.getGlobalConfig(principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @PutMapping("/api/v1/ai-config/global")
    public ResponseEntity<ApiResponse<GlobalConfigResponse>> updateGlobalConfig(
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) GlobalConfigUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long version = Etag.parse(ifMatch);
        GlobalConfigResponse response = configService.updateGlobalConfig(version, request,
                principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @PostMapping("/api/v1/ai-config/executor-nodes")
    public ApiResponse<ExecutorNodeResponse> createExecutorNode(
            @RequestBody(required = false) ExecutorNodeCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(configService.createExecutorNode(request, principal));
    }

    @PutMapping("/api/v1/ai-config/executor-nodes/{nodeId}")
    public ApiResponse<ExecutorNodeResponse> updateExecutorNode(
            @PathVariable("nodeId") long nodeId,
            @RequestBody(required = false) ExecutorNodeUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(configService.updateExecutorNode(nodeId, request, principal));
    }

    @DeleteMapping("/api/v1/ai-config/executor-nodes/{nodeId}")
    public ApiResponse<ExecutorNodeResponse> deleteExecutorNode(
            @PathVariable("nodeId") long nodeId,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(configService.deleteExecutorNode(nodeId, principal));
    }

    /** 轮换节点 token（T-08）：新 token 仅此一次返回，旧 token 保留宽限期。 */
    @PostMapping("/api/v1/ai-config/executor-nodes/{nodeId}/rotate-token")
    public ApiResponse<ExecutorNodeTokenRotatedResponse> rotateExecutorNodeToken(
            @PathVariable("nodeId") long nodeId,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(configService.rotateNodeToken(nodeId, principal));
    }

    @PutMapping("/api/v1/ai-config/executor-nodes/{nodeId}/manual-override")
    public ApiResponse<ExecutorNodeResponse> updateNodeManualOverride(
            @PathVariable("nodeId") long nodeId,
            @RequestBody(required = false) NodeManualOverrideRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(
                configService.updateNodeManualOverride(nodeId, request, principal));
    }

    @DeleteMapping("/api/v1/ai-config/executor-nodes/{nodeId}/manual-override")
    public ApiResponse<ExecutorNodeResponse> clearNodeManualOverride(
            @PathVariable("nodeId") long nodeId,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(configService.clearNodeManualOverride(nodeId, principal));
    }

    @PostMapping("/api/v1/ai-config/executor-enroll-codes")
    public ApiResponse<ExecutorEnrollCodeCreatedResponse> createExecutorEnrollCode(
            @RequestBody(required = false) ExecutorEnrollCodeCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal,
            HttpServletRequest servletRequest) {
        return ApiResponse.ok(enrollService.createEnrollCode(
                request, principal, resolveBaseUrl(servletRequest, publicBaseUrl)));
    }

    @GetMapping("/api/v1/ai-config/executor-enroll-codes")
    public ApiResponse<List<ExecutorEnrollCodeResponse>> listExecutorEnrollCodes(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(enrollService.listEnrollCodes(principal));
    }

    @DeleteMapping("/api/v1/ai-config/executor-enroll-codes/{id}")
    public ApiResponse<ExecutorEnrollCodeResponse> revokeExecutorEnrollCode(
            @PathVariable("id") long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(enrollService.revokeEnrollCode(id, principal));
    }

    @GetMapping("/api/v1/projects/{key}/ai-config")
    public ResponseEntity<ApiResponse<ProjectConfigResponse>> getProjectConfig(
            @PathVariable("key") String key) {
        ProjectConfigResponse response = configService.getProjectConfig(key);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @PutMapping("/api/v1/projects/{key}/ai-config")
    public ResponseEntity<ApiResponse<ProjectConfigResponse>> updateProjectConfig(
            @PathVariable("key") String key,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) ProjectConfigUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long version = Etag.parse(ifMatch);
        ProjectConfigResponse response = configService.updateProjectConfig(key, version, request,
                actorId(principal));
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @GetMapping("/api/v1/work-items/{itemKey}/ai-config")
    public ResponseEntity<ApiResponse<ItemAiConfigResponse>> getItemConfig(
            @PathVariable("itemKey") String itemKey) {
        ItemAiConfigResponse response = configService.getItemConfig(itemKey);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @PutMapping("/api/v1/work-items/{itemKey}/ai-config")
    public ResponseEntity<ApiResponse<ItemAiConfigResponse>> updateItemConfig(
            @PathVariable("itemKey") String itemKey,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) ItemConfigUpdateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long version = Etag.parse(ifMatch);
        ItemAiConfigResponse response = configService.updateItemConfig(itemKey, version, request,
                actorId(principal));
        return ResponseEntity.ok()
                .eTag(Etag.format(response.version()))
                .body(ApiResponse.ok(response));
    }

    @PostMapping("/api/v1/work-items/{itemKey}/ai-precheck")
    public ApiResponse<PrecheckResponse> precheck(
            @PathVariable("itemKey") String itemKey,
            @RequestBody(required = false) PrecheckRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(precheckService.runPrecheck(itemKey, request, actorId(principal)));
    }

    private static long actorId(SteadTrackPrincipal principal) {
        return principal == null ? 0L : principal.userId();
    }

    static String resolveBaseUrl(HttpServletRequest request, String fallbackBaseUrl) {
        if (request == null) {
            return fallbackBaseUrl;
        }
        String proto = firstHeaderValue(request.getHeader("X-Forwarded-Proto"));
        if (proto == null) {
            proto = request.getScheme();
        }
        String host = firstHeaderValue(request.getHeader("X-Forwarded-Host"));
        if (host == null) {
            host = firstHeaderValue(request.getHeader("Host"));
        }
        if (host != null) {
            return proto + "://" + host;
        }
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(proto) && port == 80)
                || ("https".equalsIgnoreCase(proto) && port == 443);
        return proto + "://" + request.getServerName() + (defaultPort ? "" : ":" + port);
    }

    private static String firstHeaderValue(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        int comma = header.indexOf(',');
        String value = comma >= 0 ? header.substring(0, comma) : header;
        value = value.trim();
        return value.isEmpty() ? null : value;
    }
}
