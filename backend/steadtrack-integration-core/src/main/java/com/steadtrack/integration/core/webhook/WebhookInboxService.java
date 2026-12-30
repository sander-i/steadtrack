package com.steadtrack.integration.core.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.integration.core.audit.SecretRedactor;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.WebhookInboxRecord;
import com.steadtrack.integration.core.dto.IntegrationDtos.WebhookAcceptedResponse;
import com.steadtrack.integration.core.registry.ProviderRegistry;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import com.steadtrack.integration.spi.event.NormalizedEvent;
import com.steadtrack.integration.spi.event.WebhookVerifyRequest;
import com.steadtrack.integration.spi.http.CredentialSlot;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.port.WebhookAdapter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Webhook 收件箱幂等入库、事件归一化与领域分发服务。
 */
@Service
public class WebhookInboxService {

    private final IntegrationCoreRepository repository;
    private final ProviderRegistry providerRegistry;
    private final SecretRedactor secretRedactor;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final SteadTrackMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public WebhookInboxService(
            IntegrationCoreRepository repository,
            ProviderRegistry providerRegistry,
            SecretRedactor secretRedactor,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher,
            TransactionTemplate transactions,
            @Autowired(required = false) SteadTrackMetrics metrics,
            @Autowired(required = false) Clock clock) {
        this.repository = repository;
        this.providerRegistry = providerRegistry;
        this.secretRedactor = secretRedactor;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.transactions = transactions;
        this.metrics = metrics;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 幂等接收已验签 Webhook，尝试归一化并发布 Spring 事件。
     */
    public WebhookAcceptedResponse ingest(
            ConnectionRecord conn,
            String vendor,
            Map<String, List<String>> headers,
            byte[] rawBody) {
        String eventType = resolveEventType(headers);
        String deliveryId = resolveDeliveryId(headers, eventType, rawBody);
        Map<String, String> redactedHeaders = secretRedactor.redactHeaders(headers);
        String payloadJson = sanitizePayloadJson(rawBody);

        Optional<Long> inboxIdOpt = repository.insertWebhookInboxIfAbsent(new WebhookInboxRecord(
                null, conn.id(), vendor, deliveryId, eventType, true,
                redactedHeaders, payloadJson, null, "PENDING", null, TraceIds.current()));
        if (inboxIdOpt.isEmpty()) {
            recordMetric(vendor, "duplicate");
            return new WebhookAcceptedResponse(true, true, deliveryId);
        }

        long inboxId = inboxIdOpt.get();
        recordMetric(vendor, "accepted");
        // 入箱提交后再领取，若进程中断，保留 PENDING 供其他实例恢复。
        transactions.executeWithoutResult(status -> repository.claimPendingWebhook(inboxId).ifPresent(
                ignored -> normalizeAndDispatch(conn, inboxId, vendor, headers, rawBody)));
        return new WebhookAcceptedResponse(true, false, deliveryId);
    }

    /** 恢复已验签但在处理前中断的投递。仅使用库内已脱敏请求头，不再次接受外部输入。 */
    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    public void recoverPending() {
        for (int i = 0; i < 32; i++) {
            Boolean processed = transactions.execute(status -> repository.claimPendingWebhook(null).map(row -> {
                Optional<ConnectionRecord> conn = row.connectionId() == null ? Optional.empty()
                        : repository.findConnectionById(row.connectionId()).filter(ConnectionRecord::enabled);
                if (conn.isEmpty()) {
                    repository.updateWebhookInboxResult(row.id(), "IGNORED", null, "连接已删除或已禁用");
                } else {
                    Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
                    row.headersRedacted().forEach((k, v) -> headers.put(k, List.of(v)));
                    normalizeAndDispatch(conn.get(), row.id(), row.vendor(), headers,
                            row.payloadJson().getBytes(StandardCharsets.UTF_8));
                }
                return true;
            }).orElse(false));
            if (!Boolean.TRUE.equals(processed)) {
                break;
            }
        }
    }

    private void normalizeAndDispatch(
            ConnectionRecord conn,
            long inboxId,
            String vendor,
            Map<String, List<String>> headers,
            byte[] rawBody) {
        try {
            ProviderDomain domain = ProviderDomain.valueOf(conn.domain());
            IntegrationCallContext ctx = new IntegrationCallContext(
                    conn.connectionKey(), TraceIds.current(), conn.ownerProjectId(),
                    conn.config(), Map.of(), CredentialSlot.DEFAULT, null);
            WebhookVerifyRequest req = new WebhookVerifyRequest(
                    vendor, conn.connectionKey(), headers, rawBody, clock.instant());
            Optional<List<NormalizedEvent>> normalized = providerRegistry.executeIfSupported(
                    domain, conn.vendor(), conn.apiVersion(), WebhookAdapter.class,
                    adapter -> Optional.ofNullable(adapter.normalize(ctx, req)).orElse(List.of()));
            if (normalized.isEmpty()) {
                repository.updateWebhookInboxResult(inboxId, "IGNORED", null,
                        "未找到实现了 WebhookAdapter 的插件");
                return;
            }
            List<NormalizedEvent> events = normalized.get();
            String normalizedJson = objectMapper.writeValueAsString(events);
            repository.updateWebhookInboxResult(inboxId, "PROCESSED", normalizedJson, null);
            for (NormalizedEvent event : events) {
                eventPublisher.publishEvent(new IntegrationNormalizedEvent(conn.id(), inboxId, event));
            }
        } catch (Exception ex) {
            recordMetric(vendor, "failed");
            repository.updateWebhookInboxResult(
                    inboxId, "FAILED", null,
                    secretRedactor.redact(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
    }

    private String sanitizePayloadJson(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            return "{}";
        }
        String raw = new String(rawBody, StandardCharsets.UTF_8);
        try {
            objectMapper.readTree(raw);
            return raw;
        } catch (Exception ignored) {
            return "{\"_raw\":true}";
        }
    }

    private static String resolveEventType(Map<String, List<String>> headers) {
        return firstHeader(headers, "x-github-event")
                .or(() -> firstHeader(headers, "x-gitlab-event"))
                .or(() -> firstHeader(headers, "x-gitee-event"))
                .or(() -> firstHeader(headers, "x-steadtrack-event"))
                .orElse("unknown");
    }

    private static String resolveDeliveryId(
            Map<String, List<String>> headers, String eventType, byte[] rawBody) {
        return firstHeader(headers, "x-github-delivery")
                .or(() -> firstHeader(headers, "x-gitlab-event-uuid"))
                .or(() -> firstHeader(headers, "x-gitee-delivery"))
                .or(() -> firstHeader(headers, "x-steadtrack-delivery"))
                .orElseGet(() -> eventType + ":" + sha256Hex(rawBody));
    }

    private static Optional<String> firstHeader(Map<String, List<String>> headers, String lowerName) {
        if (headers == null) {
            return Optional.empty();
        }
        for (var entry : headers.entrySet()) {
            if (entry.getKey() != null
                    && entry.getKey().toLowerCase(Locale.ROOT).equals(lowerName)
                    && entry.getValue() != null
                    && !entry.getValue().isEmpty()) {
                String value = entry.getValue().get(0);
                if (value != null && !value.isBlank()) {
                    return Optional.of(value.trim());
                }
            }
        }
        return Optional.empty();
    }

    private static String sha256Hex(byte[] rawBody) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(rawBody == null ? new byte[0] : rawBody));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 计算失败", ex);
        }
    }

    private void recordMetric(String vendor, String outcome) {
        if (metrics != null) {
            metrics.recordWebhook(vendor, outcome);
        }
    }
}
