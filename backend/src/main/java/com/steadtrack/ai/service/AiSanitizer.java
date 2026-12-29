// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 日志/事件/评论脱敏（STEADTRACK-31 §9）。
 *
 * <p>用于所有对外展示的执行结果、错误信息、事件数据与评论，避免 Service Token、
 * PAT、Authorization 头等密钥泄漏。规则保守：命中即遮蔽。</p>
 */
@Component
public class AiSanitizer {

    private static final Pattern BEARER = Pattern.compile(
            "(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+");
    private static final Pattern BASIC_AUTH = Pattern.compile(
            "(?i)(basic\\s+)[A-Za-z0-9._~+/=-]+");
    private static final Pattern STEADTRACK_TOKEN = Pattern.compile(
            "(?i)steadtrack_(?:pat|svc|token)_[A-Za-z0-9._-]+");
    private static final Pattern GITLAB_TOKEN = Pattern.compile(
            "(?i)glpat-[A-Za-z0-9._-]+");
    private static final Pattern GITHUB_TOKEN = Pattern.compile(
            "\\b(?:ghp|gho|ghu|ghs|ghr|github_pat)_[A-Za-z0-9_]+\\b");
    private static final Pattern OPENAI_KEY = Pattern.compile(
            "\\bsk-[A-Za-z0-9_-]{12,}\\b");
    private static final Pattern JWT_TOKEN = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\b");
    private static final Pattern URL_CREDENTIAL = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://)[^/\\s@]+:[^/\\s@]+@");
    private static final Pattern ENV_SECRET = Pattern.compile(
            "\\b([A-Z][A-Z0-9_]*(?:TOKEN|SECRET|PASSWORD|PASSWD|API_?KEY|PRIVATE_?KEY|"
                    + "CREDENTIAL|COOKIE|AUTH)\\s*=\\s*)"
                    + "(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;\"']+)");
    private static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)(\"?(?:access_?token|refresh_?token|service_?token|token|secret|password|passwd|"
                    + "authorization|api_?key|private_?key)\"?\\s*[:=]\\s*)"
                    + "(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;\"'}\\]]+)");
    private static final List<String> SENSITIVE_KEY_PARTS = List.of(
            "token", "secret", "password", "passwd", "authorization", "cookie", "api_key",
            "apikey", "private_key", "credential", "session");

    /** 遮蔽字符串中的密钥；null 返回 null。 */
    public String mask(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String masked = BEARER.matcher(value).replaceAll("$1***");
        masked = BASIC_AUTH.matcher(masked).replaceAll("$1***");
        masked = STEADTRACK_TOKEN.matcher(masked).replaceAll("steadtrack_***");
        masked = GITLAB_TOKEN.matcher(masked).replaceAll("glpat-***");
        masked = GITHUB_TOKEN.matcher(masked).replaceAll("gh_***");
        masked = OPENAI_KEY.matcher(masked).replaceAll("sk-***");
        masked = JWT_TOKEN.matcher(masked).replaceAll("jwt.***");
        masked = URL_CREDENTIAL.matcher(masked).replaceAll("$1***@");
        masked = ENV_SECRET.matcher(masked).replaceAll("$1***");
        masked = KEY_VALUE.matcher(masked).replaceAll("$1***");
        return masked;
    }

    /** 遮蔽并截断。 */
    public String maskAndTrim(String value, int maxLength) {
        String masked = mask(value);
        if (masked == null) {
            return null;
        }
        return masked.length() <= maxLength ? masked : masked.substring(0, maxLength);
    }

    /** 递归脱敏 Map（保留 null 值）。 */
    public Map<String, Object> maskMap(Map<String, Object> input) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (input == null) {
            return result;
        }
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            String key = entry.getKey();
            if (isSensitiveKey(key)) {
                result.put(key, "***");
            } else {
                result.put(key, maskValue(entry.getValue()));
            }
        }
        return result;
    }

    /** 递归脱敏任意值。 */
    @SuppressWarnings("unchecked")
    public Object maskValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String str) {
            return mask(str);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                copy.put(key, isSensitiveKey(key) ? "***" : maskValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(maskValue(item));
            }
            return copy;
        }
        return value;
    }

    public boolean isSensitiveKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        for (String part : SENSITIVE_KEY_PARTS) {
            if (lower.contains(part)) {
                return true;
            }
        }
        return false;
    }
}
