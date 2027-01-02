// SPDX-License-Identifier: MIT
package com.steadtrack.release.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.steadtrack.common.util.TlsHttpClients;
import com.steadtrack.release.spi.ReleaseArtifactPromotionPort;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * {@link ReleaseArtifactPromotionPort} 的真实 HTTP 适配器。
 *
 * <p>配置项（仅写名称与用途，值不得进入代码、文档或日志）：</p>
 * <ul>
 *   <li>{@code steadtrack.release.artifact-promote.base-url}（或环境变量
 *       {@code STEADTRACK_RELEASE_ARTIFACT_PROMOTE_BASE_URL}）：制品晋升服务基础地址；</li>
 *   <li>{@code steadtrack.release.artifact-promote.token}（或环境变量
 *       {@code STEADTRACK_RELEASE_ARTIFACT_PROMOTE_TOKEN}）：调用凭证（Bearer）；</li>
 *   <li>{@code steadtrack.release.artifact-promote.ca-cert}（或环境变量
 *       {@code STEADTRACK_RELEASE_ARTIFACT_PROMOTE_CA_CERT}）：企业自定义 CA 证书路径（可空）；</li>
 *   <li>{@code steadtrack.release.artifact-promote.timeout-seconds}：单次调用超时秒数；</li>
 *   <li>{@code steadtrack.release.artifact-promote.target-environment}（或环境变量
 *       {@code STEADTRACK_RELEASE_ARTIFACT_PROMOTE_TARGET_ENVIRONMENT}）：目标环境标识；</li>
 *   <li>{@code steadtrack.release.artifact-promote.path}：晋升接口路径，默认 {@code /promote}。</li>
 * </ul>
 *
 * <p>安全约束：配置缺失、认证失败、超时、非 2xx 或响应缺少生产制品引用/部署回执时均抛异常
 * fail closed；日志与异常只输出脱敏地址与状态码，不含令牌、证书内容或完整地址。</p>
 */
@Service
public class HttpReleaseArtifactPromotionAdapter implements ReleaseArtifactPromotionPort {

    private static final Logger log = LoggerFactory.getLogger(
            HttpReleaseArtifactPromotionAdapter.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private final String baseUrl;
    private final String token;
    private final String caCert;
    private final String targetEnvironment;
    private final String path;
    private final Duration requestTimeout;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public HttpReleaseArtifactPromotionAdapter(
            @Value("${steadtrack.release.artifact-promote.base-url:${STEADTRACK_RELEASE_ARTIFACT_PROMOTE_BASE_URL:}}")
            String baseUrl,
            @Value("${steadtrack.release.artifact-promote.token:${STEADTRACK_RELEASE_ARTIFACT_PROMOTE_TOKEN:}}")
            String token,
            @Value("${steadtrack.release.artifact-promote.ca-cert:${STEADTRACK_RELEASE_ARTIFACT_PROMOTE_CA_CERT:}}")
            String caCert,
            @Value("${steadtrack.release.artifact-promote.timeout-seconds:30}")
            int timeoutSeconds,
            @Value("${steadtrack.release.artifact-promote.target-environment:${STEADTRACK_RELEASE_ARTIFACT_PROMOTE_TARGET_ENVIRONMENT:}}")
            String targetEnvironment,
            @Value("${steadtrack.release.artifact-promote.path:/promote}")
            String path,
            ObjectMapper objectMapper) {
        this(baseUrl, token, caCert, timeoutSeconds, targetEnvironment, path, objectMapper, null);
    }

    /** 允许注入自定义 {@link HttpClient} 的构造函数（便于本机 mock server 测试）。 */
    public HttpReleaseArtifactPromotionAdapter(
            String baseUrl,
            String token,
            String caCert,
            int timeoutSeconds,
            String targetEnvironment,
            String path,
            ObjectMapper objectMapper,
            HttpClient customHttpClient) {
        this.baseUrl = trimToNull(baseUrl);
        this.token = trimToNull(token);
        this.caCert = trimToNull(caCert);
        this.targetEnvironment = trimToNull(targetEnvironment);
        this.path = normalizePath(path);
        this.requestTimeout = Duration.ofSeconds(
                timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS);
        this.objectMapper = objectMapper;
        this.httpClient = customHttpClient != null ? customHttpClient : buildHttpClient();
    }

    private HttpClient buildHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT);
        if (caCert != null) {
            builder = TlsHttpClients.applyCaCert(builder, caCert);
        }
        return builder.build();
    }

    @Override
    public PromotionResult promote(PromotionRequest request) {
        if (baseUrl == null || token == null) {
            throw new IllegalStateException("制品晋升适配器未配置（缺少地址或凭证）");
        }
        if (request == null || blank(request.artifactRef()) || blank(request.releaseTag())
                || blank(request.releaseCommitSha())) {
            throw new IllegalStateException("制品晋升请求缺少产物引用、发布标签或发布提交");
        }
        String environment = trimToNull(request.targetEnvironment());
        if (environment == null) {
            environment = targetEnvironment;
        }
        if (environment == null) {
            throw new IllegalStateException("制品晋升目标环境未配置");
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("artifactRef", request.artifactRef());
        payload.put("releaseTag", request.releaseTag());
        payload.put("releaseCommitSha", request.releaseCommitSha());
        payload.put("targetEnvironment", environment);
        String endpoint = baseUrl + path;
        HttpResponse<String> response;
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", request.releaseTag() + ":"
                            + request.artifactRef() + ":" + environment)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException ex) {
            log.warn("artifact promotion timeout url={} env={}",
                    redactedBaseUrl(), environment);
            throw new IllegalStateException("制品晋升调用超时（env=" + environment + "）");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("制品晋升调用被中断（env=" + environment + "）");
        } catch (Exception ex) {
            log.warn("artifact promotion request failed url={} env={} err={}",
                    redactedBaseUrl(), environment, redact(ex.getMessage()));
            throw new IllegalStateException("制品晋升调用失败（env=" + environment
                    + "，原因=" + redact(ex.getClass().getSimpleName()) + "）");
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            // 409 冲突、401 鉴权失败、5xx 等一律 fail closed；只输出状态码与脱敏摘要。
            log.warn("artifact promotion rejected url={} env={} status={}",
                    redactedBaseUrl(), environment, status);
            throw new IllegalStateException("制品晋升被拒绝或失败（status=" + status
                    + "，env=" + environment + "）");
        }
        try {
            JsonNode body = response.body() == null || response.body().isBlank()
                    ? null : objectMapper.readTree(response.body());
            String promotedRef = body == null ? null : trimToNull(text(body, "promotedArtifactRef"));
            String receipt = body == null ? null : trimToNull(text(body, "deploymentReceipt"));
            if (promotedRef == null || receipt == null) {
                throw new IllegalStateException("制品晋升响应缺少生产制品引用或部署回执");
            }
            log.info("artifact promotion succeeded url={} env={} status={}",
                    redactedBaseUrl(), environment, status);
            return new PromotionResult(promotedRef, receipt);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("制品晋升响应无法解析（status=" + status
                    + "，env=" + environment + "）");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || !value.isTextual() ? null : value.asText();
    }

    private String redactedBaseUrl() {
        if (baseUrl == null) {
            return "<unconfigured>";
        }
        try {
            URI uri = URI.create(baseUrl);
            String scheme = uri.getScheme() == null ? "http" : uri.getScheme();
            return scheme + "://<redacted>" + (uri.getPort() > 0 ? ":" + uri.getPort() : "")
                    + (uri.getPath() == null ? "" : uri.getPath());
        } catch (RuntimeException ex) {
            return "<redacted>";
        }
    }

    private String redact(String text) {
        if (text == null) {
            return "<none>";
        }
        String out = text;
        if (token != null && !token.isEmpty()) {
            out = out.replace(token, "***");
        }
        if (baseUrl != null && !baseUrl.isEmpty()) {
            out = out.replace(baseUrl, redactedBaseUrl());
        }
        return out.length() > 200 ? out.substring(0, 200) : out;
    }

    private static String normalizePath(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return "/promote";
        }
        return value.startsWith("/") ? value : "/" + value;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
