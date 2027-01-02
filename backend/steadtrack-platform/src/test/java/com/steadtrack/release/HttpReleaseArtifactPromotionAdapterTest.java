package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.release.gateway.HttpReleaseArtifactPromotionAdapter;
import com.steadtrack.release.spi.ReleaseArtifactPromotionPort.PromotionRequest;
import com.steadtrack.release.spi.ReleaseArtifactPromotionPort.PromotionResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpReleaseArtifactPromotionAdapter} 本机 mock server 测试。
 */
class HttpReleaseArtifactPromotionAdapterTest {

    private static final String TOKEN = "promote-secret-token-abc-123";

    private HttpServer server;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> methods = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private final List<String> authHeaders = new ArrayList<>();
    private final List<String> idempotencyKeys = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();

    @FunctionalInterface
    interface Handler {
        Response handle(HttpExchange exchange);
    }

    record Response(int status, String body, long delayMillis) {
        Response(int status, String body) {
            this(status, body, 0);
        }
    }

    private volatile Handler handler;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::dispatch);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void dispatch(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        methods.add(exchange.getRequestMethod());
        paths.add(exchange.getRequestURI().toString());
        authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
        idempotencyKeys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
        bodies.add(body);
        Response spec;
        try {
            spec = handler.handle(exchange);
        } catch (RuntimeException ex) {
            spec = new Response(500, "{\"error\":\"handler failed\"}");
        }
        if (spec.delayMillis() > 0) {
            try {
                Thread.sleep(spec.delayMillis());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] bytes = spec.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(spec.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private HttpReleaseArtifactPromotionAdapter adapter(int timeoutSeconds, String baseUrl,
            String token) {
        return new HttpReleaseArtifactPromotionAdapter(baseUrl, token, null, timeoutSeconds,
                "production", "/promote", mapper, null);
    }

    private static PromotionRequest request() {
        return new PromotionRequest("rc-ji1-r4-abc", "release/JI-1-r4",
                "7777777777777777777777777777777777777777", "production");
    }

    @Test
    void promoteSuccessReturnsProductionRefAndReceiptWithAuthHeader() throws Exception {
        handler = ex -> new Response(200, """
                {"promotedArtifactRef":"prod-artifact-001","deploymentReceipt":"receipt-001"}
                """);
        PromotionResult result = adapter(5, baseUrl(), TOKEN).promote(request());

        assertThat(result.promotedArtifactRef()).isEqualTo("prod-artifact-001");
        assertThat(result.deploymentReceipt()).isEqualTo("receipt-001");
        assertThat(methods).containsExactly("POST");
        assertThat(paths.get(0)).isEqualTo("/promote");
        assertThat(authHeaders.get(0)).isEqualTo("Bearer " + TOKEN);
        assertThat(idempotencyKeys.get(0)).contains("release/JI-1-r4");
        JsonNode sent = mapper.readTree(bodies.get(0));
        assertThat(sent.path("artifactRef").asText()).isEqualTo("rc-ji1-r4-abc");
        assertThat(sent.path("releaseTag").asText()).isEqualTo("release/JI-1-r4");
        assertThat(sent.path("releaseCommitSha").asText())
                .isEqualTo("7777777777777777777777777777777777777777");
        assertThat(sent.path("targetEnvironment").asText()).isEqualTo("production");
    }

    @Test
    void authFailureFailsClosedWithoutLeakingTokenOrFullAddress() {
        handler = ex -> new Response(401, "{\"error\":\"invalid token\"}");
        HttpReleaseArtifactPromotionAdapter adapter = adapter(5, baseUrl(), TOKEN);

        assertThatThrownBy(() -> adapter.promote(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("status=401")
                .hasMessageNotContaining(TOKEN)
                .hasMessageNotContaining(baseUrl());
    }

    @Test
    void serverErrorAndUnknownStatusFailClosed() {
        handler = ex -> new Response(503, "{\"error\":\"upstream unavailable\"}");
        assertThatThrownBy(() -> adapter(5, baseUrl(), TOKEN).promote(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("status=503");

        handler = ex -> new Response(202, "{\"promotedArtifactRef\":\"prod-artifact-001\"}");
        assertThatThrownBy(() -> adapter(5, baseUrl(), TOKEN).promote(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("部署回执");
    }

    @Test
    void timeoutFailsClosed() {
        handler = ex -> new Response(200, """
                {"promotedArtifactRef":"prod-artifact-001","deploymentReceipt":"receipt-001"}
                """, 2500);
        assertThatThrownBy(() -> adapter(1, baseUrl(), TOKEN).promote(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("超时");
    }

    @Test
    void repeatedPromotionIsIdempotentForSameRequest() {
        handler = ex -> new Response(200, """
                {"promotedArtifactRef":"prod-artifact-001","deploymentReceipt":"receipt-001"}
                """);
        HttpReleaseArtifactPromotionAdapter adapter = adapter(5, baseUrl(), TOKEN);

        PromotionResult first = adapter.promote(request());
        PromotionResult second = adapter.promote(request());

        assertThat(second).isEqualTo(first);
        assertThat(idempotencyKeys).hasSize(2);
        assertThat(idempotencyKeys.get(0)).isEqualTo(idempotencyKeys.get(1));
    }

    @Test
    void missingConfigurationFailsClosedWithoutCallingServer() {
        HttpReleaseArtifactPromotionAdapter noUrl = adapter(5, "", TOKEN);
        assertThatThrownBy(() -> noUrl.promote(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未配置");

        HttpReleaseArtifactPromotionAdapter noToken = adapter(5, baseUrl(), "");
        assertThatThrownBy(() -> noToken.promote(request()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未配置");
        assertThat(methods).isEmpty();
    }
}
