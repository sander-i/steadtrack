package com.steadtrack.integration.core.http;

import com.steadtrack.integration.spi.exception.ProviderErrorKind;
import com.steadtrack.integration.spi.exception.ProviderException;
import java.net.URI;
import java.util.Locale;

/**
 * 出站 HTTP SSRF 与同源重定向防护守卫。
 *
 * <p>强制要求基准地址为合法 {@code http}/{@code https} 绝对 URI，禁止插件通过绝对 URL、
 * 协议相对路径或跨源重定向将宿主注入的认证凭据泄露至第三方主机。</p>
 */
public final class SsrfGuard {

    private static final int DEFAULT_HTTP_PORT = 80;
    private static final int DEFAULT_HTTPS_PORT = 443;

    private SsrfGuard() {
    }

    /**
     * 校验并返回规范化后的基准 URI（必须为绝对 {@code http}/{@code https} 地址且包含非空主机名）。
     *
     * @param baseUrl 基准地址字符串
     * @return 校验通过的基准 URI
     */
    public static URI validateBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw invalidConfig("集成连接基准地址不能为空");
        }
        String trimmed = baseUrl.trim();
        if (containsUnsafeControlChars(trimmed)) {
            throw invalidConfig("集成连接基准地址包含非法字符");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig("集成连接基准地址格式非法");
        }
        if (!uri.isAbsolute() || !isHttpScheme(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank()) {
            throw invalidConfig("集成连接基准地址必须为包含有效主机名的 http/https 绝对地址");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalidConfig("集成连接基准地址不能包含认证信息、查询参数或片段");
        }
        return uri;
    }

    /**
     * 在基准 URI 下解析相对路径，并拒绝任何跨源绝对 URL 或协议相对 URL。
     *
     * @param baseUri 已校验的基准 URI
     * @param relativePath 相对路径
     * @return 同源目标 URI
     */
    public static URI resolveRelative(URI baseUri, String relativePath) {
        if (baseUri == null) {
            throw invalidConfig("基准 URI 不能为空");
        }
        if (relativePath == null || relativePath.isBlank()) {
            throw invalidConfig("请求相对路径不能为空");
        }
        String trimmed = relativePath.trim();
        if (containsUnsafeControlChars(trimmed) || trimmed.contains("\\")) {
            throw invalidConfig("请求路径包含非法字符");
        }
        URI target;
        try {
            target = baseUri.resolve(trimmed);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig("请求路径格式非法");
        }
        if (!isSameOrigin(baseUri, target)) {
            throw invalidConfig("禁止请求跨源地址");
        }
        return target;
    }

    /**
     * 校验两个 URI 是否同源（协议、主机名大小写不敏感，且有效端口一致）。
     *
     * @param baseUri 基准 URI
     * @param targetUri 目标 URI
     * @return 同源返回 {@code true}，否则返回 {@code false}
     */
    public static boolean isSameOrigin(URI baseUri, URI targetUri) {
        if (baseUri == null || targetUri == null) {
            return false;
        }
        String baseScheme = baseUri.getScheme();
        String targetScheme = targetUri.getScheme();
        if (!isHttpScheme(baseScheme) || !isHttpScheme(targetScheme)) {
            return false;
        }
        if (!baseScheme.equalsIgnoreCase(targetScheme)) {
            return false;
        }
        String baseHost = baseUri.getHost();
        String targetHost = targetUri.getHost();
        if (baseHost == null || targetHost == null || !baseHost.equalsIgnoreCase(targetHost)) {
            return false;
        }
        return effectivePort(baseUri) == effectivePort(targetUri);
    }

    /**
     * 解析并校验重定向 {@code Location} 目标，拒绝任何跨源重定向。
     *
     * @param baseUri 原始连接基准 URI
     * @param currentUri 当前请求 URI
     * @param location 响应 {@code Location} 头值
     * @return 校验通过的同源重定向目标 URI
     */
    public static URI validateRedirect(URI baseUri, URI currentUri, String location) {
        if (baseUri == null || currentUri == null) {
            throw invalidConfig("重定向校验上下文缺失");
        }
        if (location == null || location.isBlank()) {
            throw invalidConfig("重定向 Location 为空");
        }
        String trimmed = location.trim();
        if (containsUnsafeControlChars(trimmed) || trimmed.contains("\\")) {
            throw invalidConfig("重定向目标包含非法字符");
        }
        URI target;
        try {
            target = currentUri.resolve(trimmed);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig("重定向目标地址格式非法");
        }
        if (!isSameOrigin(baseUri, target)) {
            throw invalidConfig("禁止跨源重定向");
        }
        return target;
    }

    private static boolean isHttpScheme(String scheme) {
        if (scheme == null) {
            return false;
        }
        String lower = scheme.toLowerCase(Locale.ROOT);
        return "http".equals(lower) || "https".equals(lower);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? DEFAULT_HTTPS_PORT : DEFAULT_HTTP_PORT;
    }

    private static boolean containsUnsafeControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0') {
                return true;
            }
        }
        return false;
    }

    private static ProviderException invalidConfig(String message) {
        return new ProviderException(
                ProviderErrorKind.INVALID_CONFIG,
                message,
                ProviderException.NO_HTTP_STATUS,
                false,
                null,
                "SSRF_BLOCKED"
        );
    }
}
