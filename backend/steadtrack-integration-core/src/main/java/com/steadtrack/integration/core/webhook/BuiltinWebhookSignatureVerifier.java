package com.steadtrack.integration.core.webhook;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 内置标准厂商 Webhook 验签器（当外部插件未提供自定义 {@code WebhookAdapter} 时兜底）。
 */
public final class BuiltinWebhookSignatureVerifier {

    private static final String HMAC_SHA256 = "HmacSHA256";

    private BuiltinWebhookSignatureVerifier() {
    }

    /**
     * 按厂商标准算法执行常量时间签名校验。
     *
     * @param vendor 厂商标识（github / gitlab / gitee / jenkins 等）
     * @param secret 连接配置的 Webhook Secret 明文
     * @param headers 请求头（键小写）
     * @param rawBody 原始请求体字节
     * @param timestampWindowSeconds 允许的时间戳偏差秒数（防重放）
     * @param now 当前时间
     * @return 验签是否通过
     */
    public static boolean verify(
            String vendor,
            String secret,
            Map<String, String> headers,
            byte[] rawBody,
            long timestampWindowSeconds,
            Instant now) {
        if (secret == null || secret.isBlank()) {
            return false;
        }
        String normalizedVendor = vendor == null ? "" : vendor.trim().toLowerCase(Locale.ROOT);
        return switch (normalizedVendor) {
            case "github" -> verifyGitHub(secret, headers.get("x-hub-signature-256"), rawBody);
            case "gitlab" -> constantTimeEquals(secret, headers.get("x-gitlab-token"));
            case "gitee" -> verifyGitee(secret, headers.get("x-gitee-token"),
                    headers.get("x-gitee-timestamp"), timestampWindowSeconds, now);
            default -> verifyGenericSecret(secret, headers);
        };
    }

    private static boolean verifyGitHub(String secret, String headerSig, byte[] rawBody) {
        if (headerSig == null || !headerSig.startsWith("sha256=")) {
            return false;
        }
        String providedHex = headerSig.substring("sha256=".length()).trim().toLowerCase(Locale.ROOT);
        byte[] expected = hmacSha256(secret.getBytes(StandardCharsets.UTF_8), rawBody);
        String expectedHex = HexFormat.of().formatHex(expected);
        return constantTimeEquals(expectedHex, providedHex);
    }

    private static boolean verifyGitee(
            String secret, String tokenHeader, String timestampHeader,
            long timestampWindowSeconds, Instant now) {
        if (tokenHeader == null || tokenHeader.isBlank()) {
            return false;
        }
        if (timestampHeader == null || timestampHeader.isBlank()) {
            return constantTimeEquals(secret, tokenHeader.trim());
        }
        long tsMillis;
        try {
            long parsed = Long.parseLong(timestampHeader.trim());
            tsMillis = parsed < 10_000_000_000L ? parsed * 1000L : parsed;
        } catch (NumberFormatException ex) {
            return false;
        }
        long skewMillis = Math.abs(now.toEpochMilli() - tsMillis);
        if (skewMillis > Math.max(10L, timestampWindowSeconds) * 1000L) {
            return false;
        }
        String stringToSign = timestampHeader.trim() + "\n" + secret;
        byte[] mac = hmacSha256(secret.getBytes(StandardCharsets.UTF_8),
                stringToSign.getBytes(StandardCharsets.UTF_8));
        String base64 = Base64.getEncoder().encodeToString(mac);
        String encoded = URLEncoder.encode(base64, StandardCharsets.UTF_8);
        String provided = tokenHeader.trim();
        return constantTimeEquals(base64, provided) || constantTimeEquals(encoded, provided);
    }

    private static boolean verifyGenericSecret(String secret, Map<String, String> headers) {
        String header = headers.get("x-steadtrack-webhook-secret");
        if (header == null) {
            header = headers.get("x-webhook-secret");
        }
        return constantTimeEquals(secret, header);
    }

    private static byte[] hmacSha256(byte[] key, byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(key, HMAC_SHA256));
            return mac.doFinal(payload);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("HMAC-SHA256 计算失败", ex);
        }
    }

    /**
     * 常量时间字符串比对，防止时序攻击。
     */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
