package com.steadtrack.integration.core.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.integration.core.config.IntegrationWebhookProperties;
import com.steadtrack.integration.core.credential.CredentialVaultService;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.registry.ProviderRegistry;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import com.steadtrack.integration.core.webhook.CachedBodyHttpServletRequest.PayloadTooLargeException;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import com.steadtrack.integration.spi.event.WebhookVerifyRequest;
import com.steadtrack.integration.spi.http.CredentialSlot;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.port.WebhookAdapter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Webhook 入站验签过滤器（拦截 {@code /api/v1/integrations/webhooks/{vendor}/{connectionKey}}）。
 *
 * <p>优先委派对应 PF4J 插件实现的 {@link WebhookAdapter#verifySignature}；若插件未实现自定义验签，
 * 则回退至 {@link BuiltinWebhookSignatureVerifier} 标准厂商验签器。验签失败立即返回 HTTP 401（10008）。</p>
 */
@Component("webhookAuthenticationFilter")
public class WebhookAuthenticationFilter extends OncePerRequestFilter {

    public static final String ATTR_CONNECTION = "steadtrack.webhook.connection";
    public static final String ATTR_RAW_BODY = "steadtrack.webhook.rawBody";

    private static final Pattern WEBHOOK_PATH_PATTERN =
            Pattern.compile("^/api/v1/integrations/webhooks/([^/]+)/([^/]+)/?$");

    private final IntegrationCoreRepository repository;
    private final CredentialVaultService credentialVaultService;
    private final ProviderRegistry providerRegistry;
    private final IntegrationWebhookProperties properties;
    private final ObjectMapper objectMapper;
    private final SteadTrackMetrics metrics;
    private final Clock clock;

    public WebhookAuthenticationFilter(
            IntegrationCoreRepository repository,
            CredentialVaultService credentialVaultService,
            ProviderRegistry providerRegistry,
            IntegrationWebhookProperties properties,
            ObjectMapper objectMapper,
            @Autowired(required = false) SteadTrackMetrics metrics,
            @Autowired(required = false) Clock clock) {
        this.repository = repository;
        this.credentialVaultService = credentialVaultService;
        this.providerRegistry = providerRegistry;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !WEBHOOK_PATH_PATTERN.matcher(request.getRequestURI()).matches();
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        Matcher matcher = WEBHOOK_PATH_PATTERN.matcher(request.getRequestURI());
        if (!matcher.matches()) {
            filterChain.doFilter(request, response);
            return;
        }
        String vendor = matcher.group(1).trim().toLowerCase(Locale.ROOT);
        String connectionKey = matcher.group(2).trim().toLowerCase(Locale.ROOT);

        CachedBodyHttpServletRequest cached;
        try {
            cached = new CachedBodyHttpServletRequest(request, properties.getMaxBodyBytes());
        } catch (PayloadTooLargeException ex) {
            recordMetric(vendor, "rejected");
            writeError(response, 413, ErrorCode.VALIDATION_FAILED, ex.getMessage());
            return;
        }

        Optional<ConnectionRecord> connOpt = repository.findConnectionByKey(connectionKey);
        if (connOpt.isEmpty() || !connOpt.get().enabled()
                || !connOpt.get().vendor().equalsIgnoreCase(vendor)) {
            recordMetric(vendor, "rejected");
            writeError(response, 401, ErrorCode.WEBHOOK_SIGNATURE_INVALID, "Webhook 连接无效或已禁用");
            return;
        }
        ConnectionRecord conn = connOpt.get();
        byte[] rawBody = cached.getCachedBody();
        Map<String, List<String>> multiHeaders = extractHeaders(cached);
        Map<String, String> flatHeaders = flattenLower(multiHeaders);

        boolean verified = verifyViaPlugin(conn, vendor, connectionKey, multiHeaders, rawBody)
                .orElseGet(() -> verifyBuiltin(conn, vendor, flatHeaders, rawBody));
        if (!verified) {
            recordMetric(vendor, "rejected");
            writeError(response, ErrorCode.WEBHOOK_SIGNATURE_INVALID.httpStatus(),
                    ErrorCode.WEBHOOK_SIGNATURE_INVALID,
                    ErrorCode.WEBHOOK_SIGNATURE_INVALID.message());
            return;
        }

        cached.setAttribute(ATTR_CONNECTION, conn);
        cached.setAttribute(ATTR_RAW_BODY, rawBody);
        filterChain.doFilter(cached, response);
    }

    private Optional<Boolean> verifyViaPlugin(
            ConnectionRecord conn,
            String vendor,
            String connectionKey,
            Map<String, List<String>> multiHeaders,
            byte[] rawBody) {
        try {
            ProviderDomain domain = ProviderDomain.valueOf(conn.domain());
            return providerRegistry.executeIfSupported(domain, conn.vendor(), conn.apiVersion(),
                    WebhookAdapter.class, adapter -> {
                        IntegrationCallContext ctx = new IntegrationCallContext(
                                connectionKey, TraceIds.current(), conn.ownerProjectId(),
                                conn.config(), Map.of(), CredentialSlot.DEFAULT, null);
                        WebhookVerifyRequest verifyReq = new WebhookVerifyRequest(
                                vendor, connectionKey, multiHeaders, rawBody, clock.instant());
                        return adapter.verifySignature(ctx, verifyReq);
                    });
        } catch (RuntimeException ex) {
            return Optional.of(false);
        }
    }

    private boolean verifyBuiltin(
            ConnectionRecord conn, String vendor, Map<String, String> flatHeaders, byte[] rawBody) {
        Optional<String> secretOpt = credentialVaultService.resolveWebhookSecret(conn.id());
        if (secretOpt.isEmpty()) {
            return false;
        }
        return BuiltinWebhookSignatureVerifier.verify(
                vendor, secretOpt.get(), flatHeaders, rawBody,
                properties.getTimestampWindowSeconds(), clock.instant());
    }

    private void recordMetric(String vendor, String outcome) {
        if (metrics != null) {
            metrics.recordWebhook(vendor, outcome);
        }
    }

    private void writeError(
            HttpServletResponse response, int httpStatus, ErrorCode errorCode, String message)
            throws IOException {
        response.setStatus(httpStatus);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        ApiResponse<Void> body = new ApiResponse<>(errorCode.code(), message, null, TraceIds.current());
        objectMapper.writeValue(response.getWriter(), body);
    }

    private static Map<String, List<String>> extractHeaders(HttpServletRequest request) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String name = names.nextElement();
            map.put(name, Collections.list(request.getHeaders(name)));
        }
        return map;
    }

    private static Map<String, String> flattenLower(Map<String, List<String>> headers) {
        Map<String, String> flat = new LinkedHashMap<>();
        headers.forEach((k, v) -> {
            if (k != null && v != null && !v.isEmpty()) {
                flat.put(k.toLowerCase(Locale.ROOT), v.get(0));
            }
        });
        return flat;
    }
}
