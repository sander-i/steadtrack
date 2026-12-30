// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Docmost 基址白名单与源校验（STEADTRACK-33）。
 *
 * <p>只解析配置的基址（非用户输入）。扫描外链与 HTTP 客户端共用同一套规则：
 * 仅允许 http/https、禁止 userinfo、主机必须精确匹配、重定向必须同源。</p>
 */
final class DocmostEndpoints {

    private final boolean valid;
    private final String scheme;
    private final String host;
    private final int port;
    private final int explicitPort;
    private final String origin;
    private final String basePath;

    private DocmostEndpoints(boolean valid, String scheme, String host, int port,
            int explicitPort, String origin, String basePath) {
        this.valid = valid;
        this.scheme = scheme;
        this.host = host;
        this.port = port;
        this.explicitPort = explicitPort;
        this.origin = origin;
        this.basePath = basePath;
    }

    private static DocmostEndpoints invalid() {
        return new DocmostEndpoints(false, null, null, -1, -1, null, "");
    }

    /**
     * 解析配置基址；非法基址返回无效实例，调用方应降级为不识别/不请求。
     */
    static DocmostEndpoints parse(String rawBaseUrl) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            return invalid();
        }
        String trimmed = rawBaseUrl.trim();
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException ex) {
            return invalid();
        }
        String rawScheme = uri.getScheme();
        if (rawScheme == null) {
            return invalid();
        }
        String parsedScheme = rawScheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(parsedScheme) && !"https".equals(parsedScheme)) {
            return invalid();
        }
        if (uri.getRawUserInfo() != null || uri.getHost() == null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return invalid();
        }
        String parsedHost = uri.getHost().toLowerCase(Locale.ROOT);
        if (parsedHost.isBlank() || parsedHost.endsWith(".")) {
            return invalid();
        }
        int explicit = uri.getPort();
        if (explicit != -1 && (explicit < 1 || explicit > 65535)) {
            return invalid();
        }
        int effectivePort = explicit != -1 ? explicit : defaultPort(parsedScheme);
        String parsedOrigin = parsedScheme + "://" + parsedHost
                + (explicit != -1 ? ":" + explicit : "");
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (path.isEmpty() || "/".equals(path)) {
            path = "";
        } else {
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
        }
        try {
            // 确保拼出的源可被 URI 接受，避免后续请求阶段才失败。
            URI.create(parsedOrigin + path);
        } catch (IllegalArgumentException ex) {
            return invalid();
        }
        return new DocmostEndpoints(true, parsedScheme, parsedHost, effectivePort, explicit,
                parsedOrigin, path);
    }

    private static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    boolean isValid() {
        return valid;
    }

    String scheme() {
        return scheme;
    }

    String host() {
        return host;
    }

    int port() {
        return port;
    }

    String origin() {
        return origin;
    }

    /**
     * 用户输入的显式端口是否在白名单内：未写端口始终允许；写了端口则必须等于基址端口。
     */
    boolean allowsExplicitPort(int candidatePort) {
        if (!valid) {
            return false;
        }
        return candidatePort == -1 || candidatePort == port;
    }

    /**
     * 生成白名单源内的接口 URI（基址路径前缀 + 接口路径）。
     */
    URI endpoint(String path) {
        if (!valid) {
            throw new IllegalStateException("Docmost base URL is invalid");
        }
        String suffix = path == null || path.isBlank() ? "/" : path.trim();
        if (!suffix.startsWith("/")) {
            suffix = "/" + suffix;
        }
        return URI.create(origin + basePath + suffix);
    }

    /**
     * 重定向目标必须与基址同源（scheme / host / 有效端口一致），且不含 userinfo。
     */
    boolean isSameOrigin(URI target) {
        if (!valid || target == null || target.getScheme() == null || target.getHost() == null) {
            return false;
        }
        if (target.getRawUserInfo() != null) {
            return false;
        }
        String targetScheme = target.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(targetScheme) && !"https".equals(targetScheme)) {
            return false;
        }
        int targetPort = target.getPort() != -1 ? target.getPort()
                : defaultPort(targetScheme);
        return scheme.equals(targetScheme)
                && host.equalsIgnoreCase(target.getHost())
                && port == targetPort;
    }
}
