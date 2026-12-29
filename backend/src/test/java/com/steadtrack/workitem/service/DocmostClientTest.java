package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * DocmostClient 单元测试（STEADTRACK-33）：本地 mock HTTP 校验请求、认证头、超时、
 * 有界响应、重定向同源白名单与短时缓存；不访问真实 docmost.example.com。
 */
class DocmostClientTest {

    private HttpServer server;
    private int port;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void fetchesTitleAndSendsBearerTokenAndPageId() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/api/pages/info", exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            method.set(exchange.getRequestMethod());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"data\":{\"page\":{\"title\":\" 需求详细设计 \"}}}");
        });
        server.start();
        DocmostClient client = client("secret-token-value", "/api/pages/info", Duration.ofSeconds(2), 65536);

        DocmostClient.FetchResult result = client.fetchTitle("page-abc");

        assertThat(result.success()).isTrue();
        assertThat(result.title()).isEqualTo("需求详细设计");
        assertThat(auth.get()).isEqualTo("Bearer secret-token-value");
        assertThat(method.get()).isEqualTo("POST");
        JsonNode sent = objectMapper.readTree(body.get());
        assertThat(sent.path("pageId").asText()).isEqualTo("page-abc");
        assertThat(result.toString()).doesNotContain("secret-token-value");
    }

    @Test
    void missingTokenSkipsRequestAndReportsTokenMissing() {
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/api/pages/info", exchange -> {
            hits.incrementAndGet();
            respond(exchange, 200, "{\"title\":\"x\"}");
        });
        server.start();
        DocmostClient client = client("", "/api/pages/info", Duration.ofSeconds(2), 65536);

        DocmostClient.FetchResult result = client.fetchTitle("page-abc");

        assertThat(result.success()).isFalse();
        assertThat(result.failure()).isEqualTo(DocmostClient.FailureKind.TOKEN_MISSING);
        assertThat(client.isConfigured()).isFalse();
        assertThat(hits.get()).isZero();
    }

    @Test
    void httpErrorReturnsFailureWithoutResponseBodyOrToken() throws Exception {
        server.createContext("/api/pages/info", exchange ->
                respond(exchange, 401, "{\"error\":\"token secret-token-value invalid\"}"));
        server.start();
        DocmostClient client = client("secret-token-value", "/api/pages/info", Duration.ofSeconds(2), 65536);

        DocmostClient.FetchResult result = client.fetchTitle("page-abc");

        assertThat(result.success()).isFalse();
        assertThat(result.failure()).isEqualTo(DocmostClient.FailureKind.HTTP_ERROR);
        assertThat(result.statusCode()).isEqualTo(401);
        assertThat(result.title()).isNull();
        assertThat(result.toString()).doesNotContain("secret-token-value");
    }

    @Test
    void timeoutReturnsTimeoutFailure() throws Exception {
        server.createContext("/api/pages/info", exchange -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{\"title\":\"late\"}");
        });
        server.start();
        DocmostClient client = client("token", "/api/pages/info", Duration.ofMillis(150), 65536);

        DocmostClient.FetchResult result = client.fetchTitle("page-abc");

        assertThat(result.success()).isFalse();
        assertThat(result.failure()).isEqualTo(DocmostClient.FailureKind.TIMEOUT);
    }

    @Test
    void oversizedContentLengthAndStreamingBodyAreRejected() throws Exception {
        server.createContext("/api/pages/info", exchange -> respond(exchange, 200,
                "{\"title\":\"" + "a".repeat(500) + "\"}"));
        server.createContext("/stream", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"title\":\"".getBytes(StandardCharsets.UTF_8));
                for (int i = 0; i < 20; i++) {
                    out.write("aaaaaaaaaa".getBytes(StandardCharsets.UTF_8));
                }
                out.write("\"}".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        DocmostClient withLength = client("token", "/api/pages/info", Duration.ofSeconds(2), 80);
        DocmostClient.FetchResult lengthResult = withLength.fetchTitle("page-abc");
        assertThat(lengthResult.failure()).isEqualTo(DocmostClient.FailureKind.RESPONSE_TOO_LARGE);

        DocmostClient streaming = client("token", "/stream", Duration.ofSeconds(2), 80);
        DocmostClient.FetchResult streamResult = streaming.fetchTitle("page-abc");
        assertThat(streamResult.failure()).isEqualTo(DocmostClient.FailureKind.RESPONSE_TOO_LARGE);
    }

    @Test
    void sameOriginRedirectIsFollowedAndCrossOriginRedirectIsRejected() throws Exception {
        AtomicInteger targetHits = new AtomicInteger();
        server.createContext("/same", exchange -> redirect(exchange, "/api/pages/info"));
        server.createContext("/api/pages/info", exchange -> {
            targetHits.incrementAndGet();
            respond(exchange, 200, "{\"title\":\"重定向后的标题\"}");
        });
        server.createContext("/evil", exchange -> redirect(exchange,
                "https://docmost.example.com.evil.example.com/steal"));
        server.start();

        DocmostClient client = client("token", "/same", Duration.ofSeconds(2), 65536);
        DocmostClient.FetchResult ok = client.fetchTitle("page-abc");
        assertThat(ok.success()).isTrue();
        assertThat(ok.title()).isEqualTo("重定向后的标题");
        assertThat(targetHits.get()).isEqualTo(1);

        DocmostClient evilClient = client("token", "/evil", Duration.ofSeconds(2), 65536);
        DocmostClient.FetchResult rejected = evilClient.fetchTitle("page-abc");
        assertThat(rejected.success()).isFalse();
        assertThat(rejected.failure()).isEqualTo(DocmostClient.FailureKind.REDIRECT_REJECTED);
        assertThat(targetHits.get()).isEqualTo(1);
    }

    @Test
    void successIsCachedUntilBypass() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/api/pages/info", exchange -> {
            hits.incrementAndGet();
            respond(exchange, 200, "{\"title\":\"缓存标题\"}");
        });
        server.start();
        DocmostClient client = client("token", "/api/pages/info", Duration.ofSeconds(2), 65536);

        assertThat(client.fetchTitle("page-abc").title()).isEqualTo("缓存标题");
        assertThat(client.fetchTitle("page-abc").title()).isEqualTo("缓存标题");
        assertThat(hits.get()).isEqualTo(1);

        assertThat(client.fetchTitle("page-abc", true).title()).isEqualTo("缓存标题");
        assertThat(hits.get()).isEqualTo(2);
    }

    @Test
    void invalidBaseUrlPageIdAndResponseAreHandled() throws Exception {
        server.createContext("/api/pages/info", exchange -> respond(exchange, 200, "{\"data\":{}}"));
        server.start();
        DocmostProperties invalidBase = new DocmostProperties();
        invalidBase.setBaseUrl("ftp://docmost.example.com");
        invalidBase.setToken("token");
        DocmostClient badBase = new DocmostClient(invalidBase, objectMapper);
        assertThat(badBase.fetchTitle("page-abc").failure())
                .isEqualTo(DocmostClient.FailureKind.INVALID_BASE_URL);

        DocmostClient client = client("token", "/api/pages/info", Duration.ofSeconds(2), 65536);
        assertThat(client.fetchTitle("  ").failure())
                .isEqualTo(DocmostClient.FailureKind.INVALID_PAGE_ID);
        assertThat(client.fetchTitle("page-abc").failure())
                .isEqualTo(DocmostClient.FailureKind.INVALID_RESPONSE);
    }

    private DocmostClient client(String token, String path, Duration timeout, int maxBytes) {
        DocmostProperties properties = new DocmostProperties();
        properties.setBaseUrl("http://127.0.0.1:" + port);
        properties.setToken(token);
        properties.setPageInfoPath(path);
        properties.setTimeout(timeout);
        properties.setMaxResponseBytes(maxBytes);
        properties.setShortCacheTtl(Duration.ofMinutes(1));
        return new DocmostClient(properties, objectMapper);
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().add("Location", location);
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }
}
