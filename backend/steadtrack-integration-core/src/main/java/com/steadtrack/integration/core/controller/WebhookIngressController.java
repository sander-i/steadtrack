package com.steadtrack.integration.core.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.dto.IntegrationDtos.WebhookAcceptedResponse;
import com.steadtrack.integration.core.webhook.WebhookAuthenticationFilter;
import com.steadtrack.integration.core.webhook.WebhookInboxService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 统一 Webhook 入站接收端点（验签由 {@link WebhookAuthenticationFilter} 前置完成）。
 */
@RestController
@RequestMapping("/api/v1/integrations/webhooks")
public class WebhookIngressController {

    private final WebhookInboxService webhookInboxService;

    public WebhookIngressController(WebhookInboxService webhookInboxService) {
        this.webhookInboxService = webhookInboxService;
    }

    @PostMapping("/{vendor}/{connectionKey}")
    public ResponseEntity<ApiResponse<WebhookAcceptedResponse>> receive(
            @PathVariable String vendor,
            @PathVariable String connectionKey,
            HttpServletRequest request) {
        ConnectionRecord conn = (ConnectionRecord) request.getAttribute(WebhookAuthenticationFilter.ATTR_CONNECTION);
        byte[] rawBody = (byte[]) request.getAttribute(WebhookAuthenticationFilter.ATTR_RAW_BODY);
        if (conn == null || rawBody == null || !conn.connectionKey().equalsIgnoreCase(connectionKey)
                || !conn.vendor().equalsIgnoreCase(vendor)) {
            throw new BusinessException(ErrorCode.WEBHOOK_SIGNATURE_INVALID, ErrorCode.WEBHOOK_SIGNATURE_INVALID.message());
        }
        WebhookAcceptedResponse result = webhookInboxService.ingest(
                conn,
                vendor.trim().toLowerCase(Locale.ROOT),
                extractHeaders(request),
                rawBody);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(result));
    }

    private static Map<String, List<String>> extractHeaders(HttpServletRequest request) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String name = names.nextElement();
            headers.put(name, Collections.list(request.getHeaders(name)));
        }
        return headers;
    }
}
