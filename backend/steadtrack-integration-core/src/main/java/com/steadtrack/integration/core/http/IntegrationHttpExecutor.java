package com.steadtrack.integration.core.http;

import com.steadtrack.common.util.TlsHttpClients;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.integration.core.audit.AuditRecordSink;
import com.steadtrack.integration.core.audit.AuditRecordSink.AuditRecord;
import com.steadtrack.integration.core.audit.SecretRedactor;
import com.steadtrack.integration.core.config.IntegrationHttpProperties;
import com.steadtrack.integration.core.credential.CredentialResolutionPort;
import com.steadtrack.integration.core.credential.ResolvedCredential;
import com.steadtrack.integration.core.http.ConnectionResilienceRegistry.RetryDecision;
import com.steadtrack.integration.core.http.ConnectionResilienceRegistry.RetryableTransportException;
import com.steadtrack.integration.spi.exception.ProviderErrorKind;
import com.steadtrack.integration.spi.exception.ProviderException;
import com.steadtrack.integration.spi.http.GovernedHttpRequest;
import com.steadtrack.integration.spi.http.GovernedHttpResponse;
import com.steadtrack.integration.spi.http.HttpExecutorPort;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.retry.Retry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * 受宿主治理的出站 HTTP 执行器实现。
 *
 * <p>集中执行以下安全与弹性治理策略：</p>
 * <ul>
 *   <li>凭据仅在宿主边界内解析并注入认证请求头，禁止插件覆盖宿主托管认证头。</li>
 *   <li>强制 {@link SsrfGuard} 校验基准地址、相对路径与同源重定向，阻断跨源凭据泄露。</li>
 *   <li>按连接维度应用 Resilience4j 限流、熔断与 Full Jitter 指数退避重试，并消费上游限流反馈头。</li>
 *   <li>按上限流式读取响应体，防止大响应引发内存耗尽。</li>
 *   <li>所有审计记录均通过 {@link SecretRedactor} 脱敏，严禁明文凭据进入日志或审计存储。</li>
 * </ul>
 */
public class IntegrationHttpExecutor implements HttpExecutorPort {

    private static final Logger log = LoggerFactory.getLogger(IntegrationHttpExecutor.class);

    private static final int READ_BUFFER_SIZE = 8192;
    private static final String AUTH_TYPE_PAT = "PAT";
    private static final String AUTH_TYPE_BASIC = "BASIC_API_TOKEN";
    private static final String AUTH_TYPE_OAUTH2 = "OAUTH2_REFRESH";
    private static final String AUTH_TYPE_GITHUB_APP = "GITHUB_APP_INSTALLATION";
    private static final String AUTH_TYPE_NONE = "NONE";

    private static final Set<String> HOST_PROTECTED_HEADERS = Set.of(
            "authorization",
            "proxy-authorization",
            "private-token",
            "host",
            "content-length"
    );

    private static final Set<Integer> REDIRECT_STATUS_CODES = Set.of(301, 302, 303, 307, 308);
    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 502, 503, 504);

    private final CredentialResolutionPort credentialResolutionPort;
    private final ConnectionResilienceRegistry resilienceRegistry;
    private final SecretRedactor secretRedactor;
    private final AuditRecordSink auditRecordSink;
    private final IntegrationHttpProperties properties;
    private final Function<String, HttpClient> httpClientFactory;
    private final ConcurrentMap<ClientKey, HttpClient> clientCache = new ConcurrentHashMap<>();

    /**
     * 使用默认 JDK {@link HttpClient} 工厂构造执行器。
     *
     * @param credentialResolutionPort 凭据解析端口
     * @param resilienceRegistry 连接弹性注册表
     * @param secretRedactor 脱敏器
     * @param auditRecordSink 审计接收端口
     * @param properties 出站 HTTP 治理配置
     */
    public IntegrationHttpExecutor(
            CredentialResolutionPort credentialResolutionPort,
            ConnectionResilienceRegistry resilienceRegistry,
            SecretRedactor secretRedactor,
            AuditRecordSink auditRecordSink,
            IntegrationHttpProperties properties
    ) {
        this(credentialResolutionPort, resilienceRegistry, secretRedactor, auditRecordSink, properties, null);
    }

    /**
     * 支持注入自定义 {@link HttpClient} 工厂的构造器（主要用于单元测试）。
     *
     * @param credentialResolutionPort 凭据解析端口
     * @param resilienceRegistry 连接弹性注册表
     * @param secretRedactor 脱敏器
     * @param auditRecordSink 审计接收端口
     * @param properties 出站 HTTP 治理配置
     * @param customClientFactory 自定义客户端工厂（参数为 {@code tlsCaCertPath}），可为 {@code null}
     */
    public IntegrationHttpExecutor(
            CredentialResolutionPort credentialResolutionPort,
            ConnectionResilienceRegistry resilienceRegistry,
            SecretRedactor secretRedactor,
            AuditRecordSink auditRecordSink,
            IntegrationHttpProperties properties,
            Function<String, HttpClient> customClientFactory
    ) {
        this.credentialResolutionPort = Objects.requireNonNull(
                credentialResolutionPort, "credentialResolutionPort must not be null");
        this.resilienceRegistry = Objects.requireNonNull(
                resilienceRegistry, "resilienceRegistry must not be null");
        this.secretRedactor = Objects.requireNonNull(secretRedactor, "secretRedactor must not be null");
        this.auditRecordSink = auditRecordSink == null ? AuditRecordSink.NOOP : auditRecordSink;
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.httpClientFactory = customClientFactory != null ? customClientFactory : this::buildDefaultHttpClient;
    }

    /**
     * 在宿主治理边界内执行出站 HTTP 请求。
     *
     * @param context 集成调用上下文
     * @param request 受治理的 HTTP 请求
     * @return 上游响应结果
     */
    @Override
    public GovernedHttpResponse execute(IntegrationCallContext context, GovernedHttpRequest request) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(request, "request must not be null");

        if (!"default".equals(context.credentialSlot().slotName())
                || !context.credentialSlot().slotName().equals(request.credentialSlot().slotName())) {
            throw new ProviderException(ProviderErrorKind.INVALID_CONFIG, "未授权的集成凭据槽位",
                    ProviderException.NO_HTTP_STATUS, false, null, "UNSUPPORTED_CREDENTIAL_SLOT");
        }
        String traceId = resolveTraceId(context);
        Long actorId = resolveActorId();
        ResolvedCredential credential = credentialResolutionPort.resolve(context);
        if (credential == null) {
            throw new ProviderException(
                    ProviderErrorKind.INVALID_CONFIG,
                    "未解析到可用的集成连接凭据",
                    ProviderException.NO_HTTP_STATUS,
                    false,
                    null,
                    "CREDENTIAL_MISSING"
            );
        }

        long connectionId = credential.connectionId() != null ? credential.connectionId() : 0L;
        List<String> dynamicSecrets = new java.util.ArrayList<>();
        if (hasText(credential.primarySecret())) {
            dynamicSecrets.add(credential.primarySecret());
            if (AUTH_TYPE_BASIC.equalsIgnoreCase(credential.authType())) {
                dynamicSecrets.add(basicValue(credential));
            }
        }
        String initialRawPath = appendQueryParams(request.relativePath(), request.queryParams());
        String redactedPath = secretRedactor.redact(initialRawPath, dynamicSecrets);
        String operation = request.method();

        URI baseUri;
        URI initialTargetUri;
        try {
            baseUri = SsrfGuard.validateBaseUrl(credential.baseUrl());
            initialTargetUri = SsrfGuard.resolveRelative(baseUri, initialRawPath);
        } catch (ProviderException ex) {
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, null, "FAILED", 0L, ex.getKind().name(), actorId);
            throw ex;
        }

        Duration timeout = resolveTimeout(context, request);
        int maxResponseBytes = request.maxResponseBytesOverride() > 0
                ? request.maxResponseBytesOverride()
                : Math.max(1, properties.getMaxResponseBytes());
        HttpClient client = getOrCreateClient(connectionId, credential.tlsCaCertPath());

        CircuitBreaker circuitBreaker = resilienceRegistry.circuitBreaker(connectionId);
        Retry retry = resilienceRegistry.retry(connectionId);
        int maxAttempts = request.idempotent() ? retry.getRetryConfig().getMaxAttempts() : 1;
        AtomicInteger attemptCounter = new AtomicInteger(0);

        AttemptOutcome outcome;
        try {
            Supplier<AttemptOutcome> attempt = () -> executeSingleAttempt(
                    client,
                    baseUri,
                    initialTargetUri,
                    context,
                    request,
                    credential,
                    connectionId,
                    traceId,
                    actorId,
                    operation,
                    redactedPath,
                    dynamicSecrets,
                    timeout,
                    maxResponseBytes,
                    circuitBreaker,
                    attemptCounter.incrementAndGet(),
                    maxAttempts
            );
            outcome = request.idempotent() ? Retry.decorateSupplier(retry, attempt).get() : attempt.get();
        } catch (RetryableTransportException ex) {
            throw new ProviderException(
                    ProviderErrorKind.TRANSIENT,
                    secretRedactor.redact(ex.getMessage(), dynamicSecrets),
                    ProviderException.NO_HTTP_STATUS,
                    request.idempotent(),
                    credential.vendor(),
                    "TRANSPORT_ERROR"
            );
        }
        return outcome.response();
    }

    private AttemptOutcome executeSingleAttempt(
            HttpClient client,
            URI baseUri,
            URI initialTargetUri,
            IntegrationCallContext context,
            GovernedHttpRequest request,
            ResolvedCredential credential,
            long connectionId,
            String traceId,
            Long actorId,
            String operation,
            String redactedPath,
            Collection<String> dynamicSecrets,
            Duration timeout,
            int maxResponseBytes,
            CircuitBreaker circuitBreaker,
            int attemptNumber,
            int maxAttempts
    ) {
        if (resilienceRegistry.isExternallyRateLimited(connectionId)) {
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, 429, "RATE_LIMITED", 0L,
                    ProviderErrorKind.RATE_LIMITED.name(), actorId);
            throw new ProviderException(
                    ProviderErrorKind.RATE_LIMITED,
                    "上游限流窗口冷却中，请稍后重试",
                    429,
                    true,
                    credential.vendor(),
                    "EXTERNAL_RATE_LIMIT"
            );
        }

        RateLimiter rateLimiter = resilienceRegistry.rateLimiter(connectionId);
        if (!rateLimiter.acquirePermission()) {
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, 429, "RATE_LIMITED", 0L,
                    ProviderErrorKind.RATE_LIMITED.name(), actorId);
            throw new ProviderException(
                    ProviderErrorKind.RATE_LIMITED,
                    "集成连接请求频率超出上限",
                    429,
                    true,
                    credential.vendor(),
                    "RATE_LIMITED"
            );
        }

        if (!circuitBreaker.tryAcquirePermission()) {
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, 503, "CIRCUIT_OPEN", 0L,
                    ProviderErrorKind.CIRCUIT_OPEN.name(), actorId);
            throw new ProviderException(
                    ProviderErrorKind.CIRCUIT_OPEN,
                    "集成连接熔断器已开启",
                    503,
                    true,
                    credential.vendor(),
                    "CIRCUIT_OPEN"
            );
        }

        long startNanos = System.nanoTime();
        try {
            GovernedHttpResponse response = sendWithRedirects(
                    client,
                    baseUri,
                    initialTargetUri,
                    request,
                    credential,
                    connectionId,
                    traceId,
                    timeout,
                    maxResponseBytes,
                    dynamicSecrets,
                    startNanos
            );
            long elapsedNanos = System.nanoTime() - startNanos;
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
            int status = response.statusCode();

            if (status >= 500 && status <= 599) {
                circuitBreaker.onError(elapsedNanos, TimeUnit.NANOSECONDS, new UpstreamServerException(status));
            } else {
                circuitBreaker.onSuccess(elapsedNanos, TimeUnit.NANOSECONDS);
            }

            boolean shouldRetry = shouldRetryStatus(request, status);
            boolean willRetryNow = shouldRetry && attemptNumber < maxAttempts;
            String auditOutcome = resolveHttpAuditOutcome(status, willRetryNow);
            String errorKind = status >= 400
                    ? (status == 429 ? ProviderErrorKind.RATE_LIMITED.name()
                    : (status >= 500 ? ProviderErrorKind.UPSTREAM.name() : "CLIENT_ERROR"))
                    : null;

            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, status, auditOutcome, elapsedMs, errorKind, actorId);
            return new AttemptOutcome(response, shouldRetry);
        } catch (ProviderException ex) {
            long elapsedNanos = System.nanoTime() - startNanos;
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
            // SSRF 阻断与响应体超限属于策略拒绝，不计入上游可用性故障率。
            circuitBreaker.releasePermission();
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath,
                    ex.getHttpStatus() > 0 ? ex.getHttpStatus() : null,
                    "FAILED", elapsedMs, ex.getKind().name(), actorId);
            throw ex;
        } catch (HttpTimeoutException ex) {
            long elapsedNanos = System.nanoTime() - startNanos;
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
            circuitBreaker.onError(elapsedNanos, TimeUnit.NANOSECONDS, ex);
            String auditOutcome = attemptNumber < maxAttempts ? "RETRY" : "FAILED";
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, null, auditOutcome, elapsedMs,
                    ProviderErrorKind.TRANSIENT.name(), actorId);
            throw new RetryableTransportException("上游请求超时", ex);
        } catch (IOException ex) {
            long elapsedNanos = System.nanoTime() - startNanos;
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
            circuitBreaker.onError(elapsedNanos, TimeUnit.NANOSECONDS, ex);
            String auditOutcome = attemptNumber < maxAttempts ? "RETRY" : "FAILED";
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, null, auditOutcome, elapsedMs,
                    ProviderErrorKind.TRANSIENT.name(), actorId);
            throw new RetryableTransportException("上游网络通信失败", ex);
        } catch (InterruptedException ex) {
            long elapsedNanos = System.nanoTime() - startNanos;
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
            Thread.currentThread().interrupt();
            circuitBreaker.releasePermission();
            recordAudit(traceId, connectionId, context.projectId(), credential, operation,
                    request.method(), redactedPath, null, "FAILED", elapsedMs,
                    ProviderErrorKind.TRANSIENT.name(), actorId);
            throw new ProviderException(
                    ProviderErrorKind.TRANSIENT,
                    "集成请求被中断",
                    ProviderException.NO_HTTP_STATUS,
                    false,
                    credential.vendor(),
                    "INTERRUPTED"
            );
        }
    }

    private GovernedHttpResponse sendWithRedirects(
            HttpClient client,
            URI baseUri,
            URI initialTargetUri,
            GovernedHttpRequest request,
            ResolvedCredential credential,
            long connectionId,
            String traceId,
            Duration timeout,
            int maxResponseBytes,
            Collection<String> dynamicSecrets,
            long startNanos
    ) throws IOException, InterruptedException {
        URI currentUri = initialTargetUri;
        String currentMethod = request.method();
        String currentBody = request.body();
        String currentContentType = request.contentType();
        int maxRedirects = Math.max(0, properties.getMaxRedirects());
        int redirectCount = 0;

        while (true) {
            HttpRequest httpRequest = buildHttpRequest(
                    currentUri,
                    currentMethod,
                    currentBody,
                    currentContentType,
                    request.headers(),
                    credential,
                    traceId,
                    timeout
            );
            HttpResponse<InputStream> response = client.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            Map<String, List<String>> responseHeaders = response.headers().map();
            updateRateLimitFeedback(connectionId, responseHeaders);

            if (REDIRECT_STATUS_CODES.contains(status)) {
                Optional<String> locationOpt = firstHeaderIgnoreCase(responseHeaders, "Location");
                if (locationOpt.isPresent() && !locationOpt.get().isBlank()) {
                    closeQuietly(response.body());
                    redirectCount++;
                    if (redirectCount > maxRedirects) {
                        throw new ProviderException(
                                ProviderErrorKind.UPSTREAM,
                                "重定向次数超出上限",
                                status,
                                false,
                                credential.vendor(),
                                "TOO_MANY_REDIRECTS"
                        );
                    }
                    currentUri = SsrfGuard.validateRedirect(baseUri, currentUri, locationOpt.get());
                    if ((status == 301 || status == 302 || status == 303)
                            && ("POST".equals(currentMethod) || (status == 303 && !"GET".equals(currentMethod)
                            && !"HEAD".equals(currentMethod)))) {
                        currentMethod = "GET";
                        currentBody = null;
                        currentContentType = null;
                    }
                    continue;
                }
            }

            String bodyText = readBoundedBody(response.body(), maxResponseBytes, status, credential.vendor());
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            // 防止上游调试响应把宿主刚注入的凭据回显给插件。
            Map<String, List<String>> safeHeaders = new java.util.LinkedHashMap<>();
            responseHeaders.forEach((name, values) -> safeHeaders.put(name, values.stream()
                    .map(value -> maskEcho(value, dynamicSecrets)).toList()));
            return new GovernedHttpResponse(status, safeHeaders, maskEcho(bodyText, dynamicSecrets), elapsedMs);
        }
    }

    private HttpRequest buildHttpRequest(
            URI targetUri,
            String method,
            String body,
            String contentType,
            Map<String, String> pluginHeaders,
            ResolvedCredential credential,
            String traceId,
            Duration timeout
    ) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri).timeout(timeout);

        String protectedCustomHeader = hasText(credential.headerName())
                ? credential.headerName().trim().toLowerCase(Locale.ROOT)
                : null;
        if (pluginHeaders != null) {
            pluginHeaders.forEach((name, value) -> {
                if (name == null || value == null) {
                    return;
                }
                String lower = name.trim().toLowerCase(Locale.ROOT);
                if (HOST_PROTECTED_HEADERS.contains(lower) || lower.equals(protectedCustomHeader)) {
                    return;
                }
                builder.header(name.trim(), value);
            });
        }

        if (hasText(contentType) && body != null) {
            builder.header("Content-Type", contentType.trim());
        }
        if (hasText(traceId)) {
            builder.header(TraceIds.HEADER, traceId);
        }
        injectAuthHeader(builder, credential);

        HttpRequest.BodyPublisher bodyPublisher = (body != null && acceptsBody(method))
                ? HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)
                : HttpRequest.BodyPublishers.noBody();
        builder.method(method, bodyPublisher);
        return builder.build();
    }

    private void injectAuthHeader(HttpRequest.Builder builder, ResolvedCredential credential) {
        String authType = hasText(credential.authType())
                ? credential.authType().trim().toUpperCase(Locale.ROOT)
                : AUTH_TYPE_NONE;
        if (AUTH_TYPE_NONE.equals(authType) || !hasText(credential.primarySecret())) {
            return;
        }
        String secret = credential.primarySecret();
        switch (authType) {
            case AUTH_TYPE_PAT -> {
                if (hasText(credential.headerName())) {
                    String value = hasText(credential.headerPrefix())
                            ? credential.headerPrefix().trim() + " " + secret
                            : secret;
                    builder.header(credential.headerName().trim(), value);
                } else {
                    String prefix = hasText(credential.headerPrefix()) ? credential.headerPrefix().trim() : "Bearer";
                    builder.header("Authorization", prefix + " " + secret);
                }
            }
            case AUTH_TYPE_BASIC -> builder.header("Authorization", "Basic " + basicValue(credential));
            case AUTH_TYPE_OAUTH2, AUTH_TYPE_GITHUB_APP -> builder.header("Authorization", "Bearer " + secret);
            default -> {
                if (hasText(credential.headerName())) {
                    String value = hasText(credential.headerPrefix())
                            ? credential.headerPrefix().trim() + " " + secret
                            : secret;
                    builder.header(credential.headerName().trim(), value);
                } else {
                    builder.header("Authorization", "Bearer " + secret);
                }
            }
        }
    }

    private static String basicValue(ResolvedCredential credential) {
        String username = credential.username() == null ? "" : credential.username();
        return Base64.getEncoder().encodeToString(
                (username + ":" + credential.primarySecret()).getBytes(StandardCharsets.UTF_8));
    }

    private static String maskEcho(String text, Collection<String> dynamicSecrets) {
        for (String secret : dynamicSecrets) {
            text = text.replace(secret, SecretRedactor.REDACTED);
        }
        return text;
    }

    private String readBoundedBody(InputStream stream, int maxResponseBytes, int statusCode, String vendor)
            throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[READ_BUFFER_SIZE];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxResponseBytes) {
                    throw new ProviderException(
                            ProviderErrorKind.UPSTREAM,
                            "响应体超出上限",
                            statusCode,
                            false,
                            vendor,
                            "RESPONSE_TOO_LARGE"
                    );
                }
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private void updateRateLimitFeedback(long connectionId, Map<String, List<String>> headers) {
        Optional<String> remainingOpt = firstHeaderIgnoreCase(headers, "X-RateLimit-Remaining");
        Optional<String> resetOpt = firstHeaderIgnoreCase(headers, "X-RateLimit-Reset");
        if (remainingOpt.isEmpty() || resetOpt.isEmpty()) {
            return;
        }
        try {
            int remaining = Integer.parseInt(remainingOpt.get().trim());
            long resetEpochSeconds = Long.parseLong(resetOpt.get().trim());
            resilienceRegistry.recordRateLimitFeedback(connectionId, remaining, resetEpochSeconds);
        } catch (NumberFormatException ignored) {
            // 忽略非标准限流响应头值。
        }
    }

    private boolean shouldRetryStatus(GovernedHttpRequest request, int status) {
        if (!request.idempotent()) {
            return false;
        }
        if (RETRYABLE_STATUS_CODES.contains(status)) {
            return true;
        }
        return status >= 500 && status <= 599;
    }

    private String resolveHttpAuditOutcome(int status, boolean willRetryNow) {
        if (willRetryNow) {
            return "RETRY";
        }
        if (status >= 200 && status < 400) {
            return "SUCCESS";
        }
        if (status == 429) {
            return "RATE_LIMITED";
        }
        return "FAILED";
    }

    private HttpClient getOrCreateClient(long connectionId, String tlsCaCertPath) {
        String normalizedCaPath = hasText(tlsCaCertPath) ? tlsCaCertPath.trim() : "";
        ClientKey key = new ClientKey(connectionId, normalizedCaPath);
        return clientCache.computeIfAbsent(key, k -> httpClientFactory.apply(k.tlsCaCertPath()));
    }

    private HttpClient buildDefaultHttpClient(String tlsCaCertPath) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(100, properties.getConnectTimeoutMs())))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (hasText(tlsCaCertPath)) {
            TlsHttpClients.applyCaCert(builder, tlsCaCertPath);
        }
        return builder.build();
    }

    private Duration resolveTimeout(IntegrationCallContext context, GovernedHttpRequest request) {
        if (request.timeoutOverride() != null && !request.timeoutOverride().isZero()
                && !request.timeoutOverride().isNegative()) {
            return request.timeoutOverride();
        }
        if (context.timeoutOverride() != null && !context.timeoutOverride().isZero()
                && !context.timeoutOverride().isNegative()) {
            return context.timeoutOverride();
        }
        return Duration.ofMillis(Math.max(100, properties.getReadTimeoutMs()));
    }

    private String appendQueryParams(String relativePath, Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return relativePath;
        }
        StringBuilder sb = new StringBuilder(relativePath);
        boolean hasQuery = relativePath.indexOf('?') >= 0;
        for (Map.Entry<String, String> entry : queryParams.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            sb.append(hasQuery ? '&' : '?');
            hasQuery = true;
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private void recordAudit(
            String traceId,
            Long connectionId,
            Long projectId,
            ResolvedCredential credential,
            String operation,
            String httpMethod,
            String targetPathRedacted,
            Integer httpStatus,
            String outcome,
            long durationMs,
            String errorKind,
            Long actorId
    ) {
        try {
            auditRecordSink.record(new AuditRecord(
                    traceId,
                    connectionId,
                    projectId,
                    credential.domain(),
                    credential.vendor(),
                    operation,
                    httpMethod,
                    targetPathRedacted,
                    httpStatus,
                    outcome,
                    durationMs,
                    errorKind,
                    actorId
            ));
        } catch (RuntimeException ex) {
            log.warn("写入集成调用审计记录失败 connectionId={} err={}",
                    connectionId, ex.getClass().getSimpleName());
        }
    }

    private static Optional<String> firstHeaderIgnoreCase(Map<String, List<String>> headers, String targetName) {
        if (headers == null || headers.isEmpty()) {
            return Optional.empty();
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(targetName)) {
                List<String> values = entry.getValue();
                if (values != null && !values.isEmpty() && values.get(0) != null) {
                    return Optional.of(values.get(0));
                }
            }
        }
        return Optional.empty();
    }

    private static boolean acceptsBody(String method) {
        return "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method);
    }

    private static String resolveTraceId(IntegrationCallContext context) {
        if (hasText(context.traceId())) {
            return context.traceId().trim();
        }
        return TraceIds.current();
    }

    private static Long resolveActorId() {
        String raw = MDC.get(TraceIds.USER_ID_KEY);
        if (!hasText(raw)) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // 关闭被忽略的重定向响应流失败不影响主流程。
        }
    }

    private record ClientKey(Long connectionId, String tlsCaCertPath) {
    }

    private record AttemptOutcome(GovernedHttpResponse response, boolean shouldRetry) implements RetryDecision {
    }

    private static final class UpstreamServerException extends RuntimeException {

        private UpstreamServerException(int status) {
            super("HTTP " + status);
        }
    }
}
