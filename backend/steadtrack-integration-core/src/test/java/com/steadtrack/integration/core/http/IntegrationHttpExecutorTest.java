package com.steadtrack.integration.core.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.integration.core.audit.AuditRecordSink;
import com.steadtrack.integration.core.audit.AuditRecordSink.AuditRecord;
import com.steadtrack.integration.core.audit.SecretRedactor;
import com.steadtrack.integration.core.config.IntegrationHttpProperties;
import com.steadtrack.integration.core.credential.CredentialResolutionPort;
import com.steadtrack.integration.core.credential.ResolvedCredential;
import com.steadtrack.integration.spi.exception.ProviderErrorKind;
import com.steadtrack.integration.spi.exception.ProviderException;
import com.steadtrack.integration.spi.http.CredentialSlot;
import com.steadtrack.integration.spi.http.GovernedHttpRequest;
import com.steadtrack.integration.spi.http.GovernedHttpResponse;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link IntegrationHttpExecutor} 凭据注入、SSRF 防护、响应体限额、重试、熔断、限流与审计脱敏测试。
 */
class IntegrationHttpExecutorTest {

    private HttpServer server;
    private String baseUrl;
    private List<AuditRecord> audits;
    private SecretRedactor redactor;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        audits = new CopyOnWriteArrayList<>();
        redactor = new SecretRedactor();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void injectsPrivateTokenBearerAndBasicHeadersWithTraceIdAndRedactsAudit() {
        AtomicReference<String> seenPrivateToken = new AtomicReference<>();
        AtomicReference<String> seenAuth = new AtomicReference<>();
        AtomicReference<String> seenTraceId = new AtomicReference<>();

        server.createContext("/api/check", exchange -> {
            seenPrivateToken.set(exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN"));
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenTraceId.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        IntegrationHttpProperties props = baseProperties();
        String patSecret = "glpat-" + "TESTONLYVALUE01";
        ResolvedCredential patCred = new ResolvedCredential(
                "PAT", baseUrl, null, patSecret, null, "PRIVATE-TOKEN", null, 1L, "gitlab", "SCM");
        IntegrationHttpExecutor patExecutor = newExecutor(props, patCred);
        IntegrationCallContext ctx = new IntegrationCallContext(
                "conn-gitlab", "trace-abc-123", 42L, Map.of(), Map.of(), CredentialSlot.DEFAULT, null);

        GovernedHttpRequest reqWithSecretQuery = GovernedHttpRequest.get(
                "/api/check", Map.of("token", patSecret, "ref", "main"));
        GovernedHttpResponse patRes = patExecutor.execute(ctx, reqWithSecretQuery);
        assertThat(patRes.statusCode()).isEqualTo(200);
        assertThat(seenPrivateToken.get()).isEqualTo(patSecret);
        assertThat(seenTraceId.get()).isEqualTo("trace-abc-123");

        assertThat(audits).isNotEmpty();
        AuditRecord lastAudit = audits.get(audits.size() - 1);
        assertThat(lastAudit.outcome()).isEqualTo("SUCCESS");
        assertThat(lastAudit.targetPathRedacted()).doesNotContain(patSecret).contains("<REDACTED>");

        String bearerSecret = "opaque-bearer-test-val";
        ResolvedCredential bearerCred = new ResolvedCredential(
                "OAUTH2_REFRESH", baseUrl, null, bearerSecret, null, null, null, 2L, "github", "SCM");
        newExecutor(props, bearerCred).execute(ctx, GovernedHttpRequest.get("/api/check"));
        assertThat(seenAuth.get()).isEqualTo("Bearer " + bearerSecret);

        String basicSecret = "basic-pass-test-val";
        ResolvedCredential basicCred = new ResolvedCredential(
                "BASIC_API_TOKEN", baseUrl, null, basicSecret, "bot-user", null, null, 3L, "jenkins", "CICD");
        newExecutor(props, basicCred).execute(ctx, GovernedHttpRequest.get("/api/check"));
        String expectedBasic = "Basic " + Base64.getEncoder()
                .encodeToString(("bot-user:" + basicSecret).getBytes(StandardCharsets.UTF_8));
        assertThat(seenAuth.get()).isEqualTo(expectedBasic);
    }

    @Test
    void blocksCrossOriginRedirectViaSsrfGuard() {
        server.createContext("/api/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "https://external.example.invalid/collect");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        ResolvedCredential cred = new ResolvedCredential(
                "PAT", baseUrl, null, "secret-redirect-01", null, "PRIVATE-TOKEN", null, 10L, "gitlab", "SCM");
        IntegrationHttpExecutor executor = newExecutor(baseProperties(), cred);
        IntegrationCallContext ctx = new IntegrationCallContext(
                "conn-10", "trace-ssrf", 1L, Map.of(), Map.of(), CredentialSlot.DEFAULT, null);

        assertThatThrownBy(() -> executor.execute(ctx, GovernedHttpRequest.get("/api/redirect")))
                .isInstanceOf(ProviderException.class)
                .satisfies(ex -> assertThat(((ProviderException) ex).getKind()).isEqualTo(ProviderErrorKind.INVALID_CONFIG));
    }

    @Test
    void rejectsResponseBodyExceedingMaxResponseBytes() {
        server.createContext("/api/large", exchange -> {
            byte[] payload = "A".repeat(2048).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });

        IntegrationHttpProperties props = baseProperties();
        props.setMaxResponseBytes(128);
        ResolvedCredential cred = new ResolvedCredential(
                "NONE", baseUrl, null, null, null, null, null, 11L, "generic", "SCM");
        IntegrationHttpExecutor executor = newExecutor(props, cred);
        IntegrationCallContext ctx = new IntegrationCallContext(
                "conn-11", "trace-large", 1L, Map.of(), Map.of(), CredentialSlot.DEFAULT, null);

        assertThatThrownBy(() -> executor.execute(ctx, GovernedHttpRequest.get("/api/large")))
                .isInstanceOf(ProviderException.class)
                .satisfies(ex -> {
                    ProviderException pe = (ProviderException) ex;
                    assertThat(pe.getKind()).isEqualTo(ProviderErrorKind.UPSTREAM);
                    assertThat(pe.getRawErrorCode()).isEqualTo("RESPONSE_TOO_LARGE");
                });
    }

    @Test
    void retriesIdempotentGetOn503AndSucceeds() {
        AtomicInteger calls = new AtomicInteger(0);
        server.createContext("/api/flaky", exchange -> {
            int attempt = calls.incrementAndGet();
            int status = attempt <= 2 ? 503 : 200;
            byte[] body = (status == 200 ? "recovered" : "busy").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        IntegrationHttpProperties props = baseProperties();
        props.setRetryMaxAttempts(3);
        props.setRetryBaseBackoffMs(10L);
        props.setCircuitSlidingWindowSize(10);

        ResolvedCredential cred = new ResolvedCredential(
                "NONE", baseUrl, null, null, null, null, null, 12L, "gitlab", "SCM");
        IntegrationHttpExecutor executor = newExecutor(props, cred);
        IntegrationCallContext ctx = new IntegrationCallContext(
                "conn-12", "trace-retry", 1L, Map.of(), Map.of(), CredentialSlot.DEFAULT, null);

        GovernedHttpResponse res = executor.execute(ctx, GovernedHttpRequest.get("/api/flaky"));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("recovered");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(audits).extracting(AuditRecord::outcome).contains("RETRY", "SUCCESS");
    }

    @Test
    void rejectsUnknownSlotsAndNeverReplaysNonIdempotentRequestsOrReturnsCredentials() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/submit", exchange -> {
            calls.incrementAndGet();
            String echo = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] body = echo.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("X-Echo", echo);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        var props = baseProperties();
        props.setRetryMaxAttempts(3);
        var cred = new ResolvedCredential("PAT", baseUrl, null, "synthetic-echo-value", null,
                null, null, 13L, "test", "SCM");
        var executor = newExecutor(props, cred);
        var ctx = new IntegrationCallContext("test", "trace", 1L, Map.of(), Map.of(), null, null);
        var invalid = GovernedHttpRequest.builder("POST", "/submit")
                .credentialSlot(new CredentialSlot("other", null)).build();
        assertThatThrownBy(() -> executor.execute(ctx, invalid)).isInstanceOf(ProviderException.class);
        assertThat(calls.get()).isZero();

        var response = executor.execute(ctx, GovernedHttpRequest.post("/submit", "{}", "application/json"));
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).doesNotContain(cred.primarySecret());
        assertThat(response.headers().toString()).doesNotContain(cred.primarySecret());
        assertThat(calls.get()).isOne();
        assertThat(audits).extracting(AuditRecord::outcome).containsExactly("FAILED");
    }

    @Test
    void opensCircuitBreakerAfterRepeatedServerFailuresAndFailsFast() {
        AtomicInteger calls = new AtomicInteger(0);
        server.createContext("/api/down", exchange -> {
            calls.incrementAndGet();
            byte[] body = "bad gateway".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(502, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        IntegrationHttpProperties props = baseProperties();
        props.setRetryMaxAttempts(1);
        props.setCircuitSlidingWindowSize(2);
        props.setCircuitFailureRateThreshold(50.0f);
        props.setCircuitWaitDurationSeconds(30);

        ConnectionResilienceRegistry registry = new ConnectionResilienceRegistry(props);
        ResolvedCredential cred = new ResolvedCredential(
                "NONE", baseUrl, null, null, null, null, null, 13L, "gitlab", "SCM");
        IntegrationHttpExecutor executor = newExecutor(props, cred, registry);
        IntegrationCallContext ctx = new IntegrationCallContext(
                "conn-13", "trace-cb", 1L, Map.of(), Map.of(), CredentialSlot.DEFAULT, null);

        assertThat(executor.execute(ctx, GovernedHttpRequest.get("/api/down")).statusCode()).isEqualTo(502);
        assertThat(executor.execute(ctx, GovernedHttpRequest.get("/api/down")).statusCode()).isEqualTo(502);
        assertThat(registry.circuitState(13L)).isEqualTo("OPEN");

        assertThatThrownBy(() -> executor.execute(ctx, GovernedHttpRequest.get("/api/down")))
                .isInstanceOf(ProviderException.class)
                .satisfies(ex -> assertThat(((ProviderException) ex).getKind()).isEqualTo(ProviderErrorKind.CIRCUIT_OPEN));
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void rejectsRequestsWhenRateLimitExceeded() {
        server.createContext("/api/ping", exchange -> {
            byte[] body = "pong".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        IntegrationHttpProperties props = baseProperties();
        props.setRateLimitForPeriod(1);
        props.setRateLimitPeriodSeconds(60);

        ResolvedCredential cred = new ResolvedCredential(
                "NONE", baseUrl, null, null, null, null, null, 14L, "gitlab", "SCM");
        IntegrationHttpExecutor executor = newExecutor(props, cred);
        IntegrationCallContext ctx = new IntegrationCallContext(
                "conn-14", "trace-rl", 1L, Map.of(), Map.of(), CredentialSlot.DEFAULT, null);

        assertThat(executor.execute(ctx, GovernedHttpRequest.get("/api/ping")).statusCode()).isEqualTo(200);
        assertThatThrownBy(() -> executor.execute(ctx, GovernedHttpRequest.get("/api/ping")))
                .isInstanceOf(ProviderException.class)
                .satisfies(ex -> assertThat(((ProviderException) ex).getKind()).isEqualTo(ProviderErrorKind.RATE_LIMITED));
        assertThat(audits).extracting(AuditRecord::outcome).contains("RATE_LIMITED");
    }

    private IntegrationHttpProperties baseProperties() {
        IntegrationHttpProperties props = new IntegrationHttpProperties();
        props.setConnectTimeoutMs(2000);
        props.setReadTimeoutMs(2000);
        props.setMaxResponseBytes(65536);
        props.setMaxRedirects(3);
        props.setRateLimitForPeriod(100);
        props.setRateLimitPeriodSeconds(60);
        props.setCircuitSlidingWindowSize(10);
        props.setCircuitFailureRateThreshold(50.0f);
        props.setCircuitWaitDurationSeconds(30);
        props.setRetryMaxAttempts(3);
        props.setRetryBaseBackoffMs(5L);
        return props;
    }

    private IntegrationHttpExecutor newExecutor(IntegrationHttpProperties props, ResolvedCredential credential) {
        return newExecutor(props, credential, new ConnectionResilienceRegistry(props));
    }

    private IntegrationHttpExecutor newExecutor(
            IntegrationHttpProperties props,
            ResolvedCredential credential,
            ConnectionResilienceRegistry registry
    ) {
        CredentialResolutionPort resolver = new CredentialResolutionPort() {
            @Override
            public ResolvedCredential resolve(IntegrationCallContext context) {
                return credential;
            }

            @Override
            public Optional<String> resolveWebhookSecret(long connectionId) {
                return Optional.empty();
            }
        };
        AuditRecordSink sink = audits::add;
        return new IntegrationHttpExecutor(resolver, registry, redactor, sink, props);
    }
}
