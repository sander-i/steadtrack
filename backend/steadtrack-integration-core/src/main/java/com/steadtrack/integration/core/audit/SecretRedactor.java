package com.steadtrack.integration.core.audit;

import com.steadtrack.integration.spi.plugin.SecretRedactorPort;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 敏感凭据与令牌脱敏器实现。
 *
 * <p>在审计落库、异常消息封装与 Webhook 收件箱落盘前统一擦除常见令牌前缀、认证头、
 * URL 用户信息、JSON/查询串敏感键值以及调用方提供的动态密钥明文。</p>
 */
public class SecretRedactor implements SecretRedactorPort {

    /** 统一脱敏占位符。 */
    public static final String REDACTED = "<REDACTED>";

    private static final int MIN_DYNAMIC_SECRET_LENGTH = 4;

    private static final List<Pattern> DIRECT_TOKEN_PATTERNS = List.of(
            Pattern.compile("glpat-[A-Za-z0-9_-]+"),
            Pattern.compile("ghp_[A-Za-z0-9]+"),
            Pattern.compile("gho_[A-Za-z0-9]+"),
            Pattern.compile("github_pat_[A-Za-z0-9_]+"),
            Pattern.compile("sk-[A-Za-z0-9_-]+")
    );

    private static final Pattern BEARER_PATTERN =
            Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+");
    private static final Pattern BASIC_PATTERN =
            Pattern.compile("(?i)(Basic\\s+)[A-Za-z0-9+/=]+");
    private static final Pattern PRIVATE_TOKEN_PATTERN =
            Pattern.compile("(?i)(PRIVATE-TOKEN\\s*[:=]\\s*)[^\\s,;\"']+");
    private static final Pattern URL_USERINFO_PATTERN =
            Pattern.compile("(https?://)([^/:\\s]+):([^@\\s]+)@");

    private static final String SENSITIVE_KEY_ALT =
            "token|secret|password|passwd|credential|authorization|api[_-]?key|private[_-]?key";

    private static final Pattern JSON_QUOTED_KV_PATTERN = Pattern.compile(
            "(?i)(\"(?:[A-Za-z0-9_.-]*?(?:" + SENSITIVE_KEY_ALT + "))\"\\s*:\\s*\")"
                    + "([^\"\\\\]*(?:\\\\.[^\"\\\\]*)*)(\")");

    private static final Pattern QUERY_KV_PATTERN = Pattern.compile(
            "(?i)([?&](?:[A-Za-z0-9_.-]*?(?:" + SENSITIVE_KEY_ALT + "))=)([^&#\\s]+)");

    private static final Pattern PLAIN_ASSIGNMENT_PATTERN = Pattern.compile(
            "(?i)((?:^|[\\s,;{}])['\"]?(?:[A-Za-z0-9_.-]*?(?:" + SENSITIVE_KEY_ALT + "))['\"]?\\s*=\\s*)"
                    + "([^&#\\s,;\"'}]+)");

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization",
            "proxy-authorization",
            "private-token",
            "cookie",
            "set-cookie",
            "x-gitlab-token",
            "x-api-key",
            "x-auth-token",
            "x-hub-signature",
            "x-hub-signature-256"
    );

    private static final String REDACTED_REPLACEMENT = Matcher.quoteReplacement(REDACTED);

    /**
     * 对输入文本执行通用敏感规则脱敏。
     *
     * @param text 原始文本
     * @return 脱敏后的安全文本
     */
    @Override
    public String redact(String text) {
        return redact(text, null);
    }

    /**
     * 先按字面值替换动态已知密钥（长度不小于 4），再执行正则脱敏规则。
     *
     * @param text 原始文本
     * @param dynamicSecrets 当前调用上下文持有的动态明文密钥集合，可为 {@code null}
     * @return 脱敏后的安全文本
     */
    public String redact(String text, Collection<String> dynamicSecrets) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = replaceDynamicSecrets(text, dynamicSecrets);
        result = URL_USERINFO_PATTERN.matcher(result).replaceAll("$1" + REDACTED_REPLACEMENT + ":" + REDACTED_REPLACEMENT + "@");
        result = JSON_QUOTED_KV_PATTERN.matcher(result).replaceAll("$1" + REDACTED_REPLACEMENT + "$3");
        result = QUERY_KV_PATTERN.matcher(result).replaceAll("$1" + REDACTED_REPLACEMENT);
        result = PLAIN_ASSIGNMENT_PATTERN.matcher(result).replaceAll("$1" + REDACTED_REPLACEMENT);
        result = PRIVATE_TOKEN_PATTERN.matcher(result).replaceAll("$1" + REDACTED_REPLACEMENT);
        result = BEARER_PATTERN.matcher(result).replaceAll("$1" + REDACTED_REPLACEMENT);
        result = BASIC_PATTERN.matcher(result).replaceAll("$1" + REDACTED_REPLACEMENT);
        for (Pattern pattern : DIRECT_TOKEN_PATTERNS) {
            result = pattern.matcher(result).replaceAll(REDACTED_REPLACEMENT);
        }
        return result;
    }

    /**
     * 对 HTTP 请求/响应头多值映射执行脱敏，供审计日志与 Webhook 收件箱安全落盘。
     *
     * @param headers 原始头映射
     * @return 脱敏后的单值有序映射
     */
    public Map<String, String> redactHeaders(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> sanitized = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            if (name == null) {
                return;
            }
            if (isSensitiveHeader(name)) {
                sanitized.put(name, REDACTED);
                return;
            }
            String joined = values == null || values.isEmpty() ? "" : String.join(", ", values);
            sanitized.put(name, redact(joined));
        });
        return sanitized;
    }

    private static String replaceDynamicSecrets(String text, Collection<String> dynamicSecrets) {
        if (dynamicSecrets == null || dynamicSecrets.isEmpty()) {
            return text;
        }
        List<String> candidates = new ArrayList<>();
        for (String secret : dynamicSecrets) {
            if (secret != null && !secret.isBlank() && secret.length() >= MIN_DYNAMIC_SECRET_LENGTH) {
                candidates.add(secret);
            }
        }
        if (candidates.isEmpty()) {
            return text;
        }
        // 长密钥优先替换，避免短子串提前破坏完整匹配。
        candidates.sort(Comparator.comparingInt(String::length).reversed());
        String result = text;
        for (String secret : candidates) {
            result = result.replace(secret, REDACTED);
        }
        return result;
    }

    private static boolean isSensitiveHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (SENSITIVE_HEADERS.contains(lower)) {
            return true;
        }
        return lower.contains("token")
                || lower.contains("secret")
                || lower.contains("password")
                || lower.contains("authorization")
                || lower.contains("api-key")
                || lower.contains("apikey")
                || lower.contains("signature");
    }
}
