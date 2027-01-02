// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Docmost 只读 HTTP 适配器（STEADTRACK-33）。
 *
 * <p><b>未验证点</b>：对 {@code docmost.example.com} 的页面读取接口路径、认证请求头/方案与
 * 响应结构尚未经真实服务验证。当前按 Docmost 常见实现默认调用
 * {@code POST /api/pages/info}，请求体 {@code {"pageId":"..."}}，使用 Bearer Token；
 * 三部分均可通过 {@code steadtrack.docmost.*} 配置覆盖，变化被隔离在本类内部。</p>
 *
 * <p>安全约束：只向配置基址（由 {@code steadtrack.docmost.base-url} 注入）发请求，不请求用户提供的
 * URL；禁止重定向到非同源地址；仅 http/https；限制 2 秒超时与响应体上限；Token 不写入
 * 日志、异常或响应。</p>
 */
@Component
public class DocmostClient {

    private static final Logger log = LoggerFactory.getLogger(DocmostClient.class);

    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_CACHE_ENTRIES = 2048;
    private static final int MAX_TITLE_CODE_POINTS =
            DocmostLinkExtractor.MAX_TITLE_LENGTH;

    /** 解析失败分类（仅内部重试与状态判断使用，不返回给前端）。 */
    public enum FailureKind {
        TOKEN_MISSING,
        INVALID_TOKEN,
        INVALID_BASE_URL,
        INVALID_PAGE_ID,
        TIMEOUT,
        NETWORK,
        HTTP_ERROR,
        REDIRECT_REJECTED,
        RESPONSE_TOO_LARGE,
        INVALID_RESPONSE,
        UNAVAILABLE
    }

    /**
     * 单次读取结果。失败时不携带响应体或异常消息，只带分类与 HTTP 状态码（无则 -1）。
     */
    public record FetchResult(boolean success, String title, FailureKind failure,
            int statusCode) {

        public static FetchResult success(String title) {
            return new FetchResult(true, title, null, 200);
        }

        public static FetchResult failure(FailureKind failure, int statusCode) {
            return new FetchResult(false, null, failure, statusCode);
        }

        public boolean isSuccess() {
            return success;
        }
    }

    private final DocmostProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    public DocmostClient() {
        this(new DocmostProperties(), new ObjectMapper());
    }

    @Autowired
    public DocmostClient(DocmostProperties properties, ObjectMapper objectMapper) {
        this.properties = properties == null ? new DocmostProperties() : properties;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        Duration timeout = requestTimeout();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 是否已配置非空 Token 与合法基址（未配置时不会发起请求）。
     */
    public boolean isConfigured() {
        return hasToken() && DocmostEndpoints.parse(properties.getBaseUrl()).isValid();
    }

    /**
     * 使用短时缓存读取文档标题。
     */
    public FetchResult fetchTitle(String pageId) {
        return fetchTitle(pageId, false);
    }

    /**
     * 读取文档标题。
     *
     * @param pageId       Docmost 页面 ID / slugId
     * @param bypassCache  true 时跳过短时缓存（用于 TTL 刷新与重试）
     */
    public FetchResult fetchTitle(String pageId, boolean bypassCache) {
        DocmostEndpoints endpoints = DocmostEndpoints.parse(properties.getBaseUrl());
        if (!endpoints.isValid()) {
            return FetchResult.failure(FailureKind.INVALID_BASE_URL, -1);
        }
        String token = properties.getToken();
        if (token == null || token.isBlank()) {
            return FetchResult.failure(FailureKind.TOKEN_MISSING, -1);
        }
        if (token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0) {
            return FetchResult.failure(FailureKind.INVALID_TOKEN, -1);
        }
        if (pageId == null || pageId.isBlank()) {
            return FetchResult.failure(FailureKind.INVALID_PAGE_ID, -1);
        }
        String normalizedPageId = pageId.trim();
        String cacheKey = endpoints.origin() + "|" + normalizedPageId;
        long now = System.nanoTime();
        if (!bypassCache) {
            CacheEntry cached = cache.get(cacheKey);
            if (cached != null) {
                if (now < cached.expiresAtNanos()) {
                    return FetchResult.success(cached.title());
                }
                cache.remove(cacheKey, cached);
            }
        }
        FetchResult result = doFetch(endpoints, normalizedPageId, token);
        if (result.success()) {
            putCache(cacheKey, result.title(), now);
        } else {
            // 只记录失败分类与状态码，不记录 Token、响应体或异常堆栈。
            log.debug("docmost title fetch failed kind={} status={}",
                    result.failure(), result.statusCode());
        }
        return result;
    }

    /**
     * 清空短时标题缓存（测试或配置热更新时使用）。
     */
    public void clearCache() {
        cache.clear();
    }

    private FetchResult doFetch(DocmostEndpoints endpoints, String pageId, String token) {
        String bodyJson;
        try {
            bodyJson = objectMapper.writeValueAsString(Map.of("pageId", pageId));
        } catch (IOException ex) {
            return FetchResult.failure(FailureKind.UNAVAILABLE, -1);
        }
        URI current = endpoints.endpoint(properties.getPageInfoPath());
        String method = "POST";
        String body = bodyJson;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest request;
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(current)
                        .timeout(requestTimeout())
                        .header("Accept", "application/json")
                        .header("Content-Type", "application/json")
                        .header(properties.getAuthHeader() == null
                                || properties.getAuthHeader().isBlank()
                                        ? "Authorization" : properties.getAuthHeader().trim(),
                                authHeaderValue(token));
                if ("POST".equals(method)) {
                    builder.POST(HttpRequest.BodyPublishers.ofString(body,
                            StandardCharsets.UTF_8));
                } else {
                    builder.GET();
                }
                request = builder.build();
            } catch (IllegalArgumentException ex) {
                return FetchResult.failure(FailureKind.INVALID_TOKEN, -1);
            }
            HttpResponse<InputStream> response;
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (HttpTimeoutException ex) {
                return FetchResult.failure(FailureKind.TIMEOUT, -1);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return FetchResult.failure(FailureKind.NETWORK, -1);
            } catch (IOException ex) {
                return FetchResult.failure(FailureKind.NETWORK, -1);
            } catch (RuntimeException ex) {
                return FetchResult.failure(FailureKind.UNAVAILABLE, -1);
            }

            int status = response.statusCode();
            if (isRedirect(status)) {
                closeQuietly(response.body());
                String location = response.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    return FetchResult.failure(FailureKind.REDIRECT_REJECTED, status);
                }
                URI next;
                try {
                    next = current.resolve(location.trim());
                } catch (IllegalArgumentException ex) {
                    return FetchResult.failure(FailureKind.REDIRECT_REJECTED, status);
                }
                if (!endpoints.isSameOrigin(next)) {
                    log.debug("docmost redirect rejected due to non-whitelisted origin");
                    return FetchResult.failure(FailureKind.REDIRECT_REJECTED, status);
                }
                if (hop == MAX_REDIRECTS) {
                    return FetchResult.failure(FailureKind.REDIRECT_REJECTED, status);
                }
                if (status == 303 || ((status == 301 || status == 302)
                        && "POST".equals(method))) {
                    method = "GET";
                    body = null;
                }
                current = next;
                continue;
            }

            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                return FetchResult.failure(FailureKind.HTTP_ERROR, status);
            }
            String contentLength = response.headers().firstValue("Content-Length").orElse(null);
            if (contentLength != null) {
                try {
                    if (Long.parseLong(contentLength.trim()) > maxResponseBytes()) {
                        closeQuietly(response.body());
                        return FetchResult.failure(FailureKind.RESPONSE_TOO_LARGE, status);
                    }
                } catch (NumberFormatException ignored) {
                    // 非法 Content-Length 由有界读取兜底。
                }
            }
            return readTitle(response, status);
        }
        return FetchResult.failure(FailureKind.REDIRECT_REJECTED, -1);
    }

    private FetchResult readTitle(HttpResponse<InputStream> response, int status) {
        long deadlineNanos = System.nanoTime() + requestTimeout().toNanos();
        int max = maxResponseBytes();
        try (InputStream in = response.body()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > max) {
                    return FetchResult.failure(FailureKind.RESPONSE_TOO_LARGE, status);
                }
                if (System.nanoTime() > deadlineNanos) {
                    return FetchResult.failure(FailureKind.TIMEOUT, status);
                }
                out.write(buffer, 0, read);
            }
            JsonNode root;
            try {
                root = objectMapper.readTree(out.toByteArray());
            } catch (IOException ex) {
                return FetchResult.failure(FailureKind.INVALID_RESPONSE, status);
            }
            String title = extractTitle(root);
            if (title == null) {
                return FetchResult.failure(FailureKind.INVALID_RESPONSE, status);
            }
            return FetchResult.success(title);
        } catch (HttpTimeoutException ex) {
            return FetchResult.failure(FailureKind.TIMEOUT, status);
        } catch (IOException ex) {
            return FetchResult.failure(FailureKind.NETWORK, status);
        }
    }

    /**
     * 容错提取标题：兼容根对象、data / page 包装等常见结构。找不到返回 null。
     */
    private static String extractTitle(JsonNode root) {
        if (root == null || !root.isObject()) {
            return null;
        }
        String[] pointers = {
                "/title", "/data/title", "/data/page/title", "/page/title",
                "/data/data/title", "/data/pageInfo/title", "/result/title",
                "/data/result/title", "/pageInfo/title"
        };
        for (String pointer : pointers) {
            String candidate = textTitle(root.at(pointer));
            if (candidate != null) {
                return candidate;
            }
        }
        // 兜底：广度优先在有限深度内寻找首个 title 文本字段。
        Deque<JsonNode> queue = new ArrayDeque<>();
        Deque<Integer> depths = new ArrayDeque<>();
        queue.add(root);
        depths.add(0);
        int visited = 0;
        while (!queue.isEmpty() && visited < 64) {
            JsonNode node = queue.poll();
            int depth = depths.poll();
            visited++;
            if (node.isObject()) {
                JsonNode title = node.get("title");
                String candidate = textTitle(title);
                if (candidate != null) {
                    return candidate;
                }
                if (depth < 4) {
                    Iterator<JsonNode> fields = node.elements();
                    while (fields.hasNext()) {
                        JsonNode child = fields.next();
                        if (child.isObject() || child.isArray()) {
                            queue.add(child);
                            depths.add(depth + 1);
                        }
                    }
                }
            } else if (node.isArray() && depth < 4) {
                for (JsonNode child : node) {
                    if (child.isObject() || child.isArray()) {
                        queue.add(child);
                        depths.add(depth + 1);
                    }
                }
            }
        }
        return null;
    }

    private static String textTitle(JsonNode node) {
        if (node == null || node.isMissingNode() || !node.isTextual()) {
            return null;
        }
        String text = node.asText();
        if (text == null) {
            return null;
        }
        String cleaned = text.replaceAll("[\\p{Cntrl}]+", " ").trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        return DocmostLinkExtractor.truncate(cleaned, MAX_TITLE_CODE_POINTS);
    }

    private String authHeaderValue(String token) {
        String trimmed = token.trim();
        String scheme = properties.getAuthScheme();
        if (scheme == null || scheme.isBlank()) {
            return trimmed;
        }
        String normalizedScheme = scheme.trim();
        String prefix = normalizedScheme + " ";
        if (trimmed.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return trimmed;
        }
        return prefix + trimmed;
    }

    private boolean hasToken() {
        String token = properties.getToken();
        return token != null && !token.isBlank();
    }

    private Duration requestTimeout() {
        Duration timeout = properties.getTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return Duration.ofSeconds(2);
        }
        return timeout;
    }

    private int maxResponseBytes() {
        int configured = properties.getMaxResponseBytes();
        return configured <= 0 ? 65536 : configured;
    }

    private void putCache(String key, String title, long now) {
        Duration ttl = properties.getShortCacheTtl();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return;
        }
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.clear();
        }
        cache.put(key, new CacheEntry(title, now + ttl.toNanos()));
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303
                || status == 307 || status == 308;
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // 忽略关闭异常，避免掩盖失败分类。
        }
    }

    private record CacheEntry(String title, long expiresAtNanos) {
    }
}
