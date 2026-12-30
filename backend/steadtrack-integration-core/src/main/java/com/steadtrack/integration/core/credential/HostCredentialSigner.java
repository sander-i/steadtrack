package com.steadtrack.integration.core.credential;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.plugin.CredentialSignerPort;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 宿主侧凭据签名与验签实现。
 *
 * <p>私钥与 Webhook 签名密钥始终停留在宿主边界内，插件仅能请求 RS256 JWT 签名结果与 HMAC 验签布尔结论。</p>
 */
public class HostCredentialSigner implements CredentialSignerPort {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String RSA_ALGORITHM = "RSA";
    private static final String RS256_SIGNATURE_ALGORITHM = "SHA256withRSA";
    private static final String SHA256_PREFIX = "sha256=";
    private static final Base64.Encoder BASE64_URL_NO_PADDING = Base64.getUrlEncoder().withoutPadding();

    private final CredentialResolutionPort credentialResolutionPort;
    private final ObjectMapper objectMapper;

    /**
     * 构造宿主凭据签名器。
     *
     * @param credentialResolutionPort 凭据解析端口
     * @param objectMapper JSON 序列化器
     */
    public HostCredentialSigner(CredentialResolutionPort credentialResolutionPort, ObjectMapper objectMapper) {
        this.credentialResolutionPort = Objects.requireNonNull(
                credentialResolutionPort, "credentialResolutionPort must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    /**
     * 使用宿主托管的 PKCS#8 PEM RSA 私钥生成紧凑 RS256 JWT。
     *
     * @param context 集成调用上下文
     * @param headers JWT 头部字段（缺省自动补齐 {@code alg=RS256} 与 {@code typ=JWT}）
     * @param claims JWT 载荷声明
     * @return 紧凑 JWT 字符串
     */
    @Override
    public String signJwtRs256(
            IntegrationCallContext context,
            Map<String, Object> headers,
            Map<String, Object> claims
    ) {
        Objects.requireNonNull(context, "context must not be null");
        ResolvedCredential resolved = credentialResolutionPort.resolve(context);
        if (resolved == null || resolved.connectionId() == null) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, "集成连接上下文缺少有效凭据标识");
        }
        Optional<String> pemOpt = credentialResolutionPort.resolveSigningPrivateKey(resolved.connectionId());
        if (pemOpt.isEmpty() || pemOpt.get().isBlank()) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, "集成连接未配置 RS256 签名私钥");
        }
        PrivateKey privateKey = parsePkcs8RsaPrivateKey(pemOpt.get());

        Map<String, Object> headerMap = new LinkedHashMap<>();
        if (headers != null) {
            headerMap.putAll(headers);
        }
        headerMap.putIfAbsent("alg", "RS256");
        headerMap.putIfAbsent("typ", "JWT");

        Map<String, Object> claimsMap = claims == null ? Map.of() : claims;
        try {
            String headerB64 = BASE64_URL_NO_PADDING.encodeToString(objectMapper.writeValueAsBytes(headerMap));
            String claimsB64 = BASE64_URL_NO_PADDING.encodeToString(objectMapper.writeValueAsBytes(claimsMap));
            String signingInput = headerB64 + "." + claimsB64;

            Signature signature = Signature.getInstance(RS256_SIGNATURE_ALGORITHM);
            signature.initSign(privateKey);
            signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
            String signatureB64 = BASE64_URL_NO_PADDING.encodeToString(signature.sign());
            return signingInput + "." + signatureB64;
        } catch (JsonProcessingException | GeneralSecurityException ex) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, "JWT RS256 签名失败");
        }
    }

    /**
     * 使用宿主托管的 Webhook 密钥以恒定时间比对 HMAC-SHA256 十六进制签名（兼容 {@code sha256=} 前缀）。
     *
     * @param context 集成调用上下文
     * @param payload 原始请求载荷字节
     * @param expectedHexSignature 预期签名（可含 {@code sha256=} 前缀）
     * @return 校验通过返回 {@code true}，否则返回 {@code false}
     */
    @Override
    public boolean verifyHmacSha256(
            IntegrationCallContext context,
            byte[] payload,
            String expectedHexSignature
    ) {
        if (context == null || payload == null || expectedHexSignature == null || expectedHexSignature.isBlank()) {
            return false;
        }
        ResolvedCredential resolved = credentialResolutionPort.resolve(context);
        if (resolved == null || resolved.connectionId() == null) {
            return false;
        }
        Optional<String> secretOpt = credentialResolutionPort.resolveWebhookSecret(resolved.connectionId());
        if (secretOpt.isEmpty() || secretOpt.get().isBlank()) {
            return false;
        }
        String normalizedHex = expectedHexSignature.trim();
        if (normalizedHex.toLowerCase(Locale.ROOT).startsWith(SHA256_PREFIX)) {
            normalizedHex = normalizedHex.substring(SHA256_PREFIX.length()).trim();
        }
        byte[] expectedBytes;
        try {
            expectedBytes = HexFormat.of().parseHex(normalizedHex);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        byte[] secretBytes = secretOpt.get().getBytes(StandardCharsets.UTF_8);
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGORITHM));
            byte[] actualBytes = mac.doFinal(payload);
            return MessageDigest.isEqual(actualBytes, expectedBytes);
        } catch (GeneralSecurityException ex) {
            return false;
        } finally {
            Arrays.fill(secretBytes, (byte) 0);
        }
    }

    private static PrivateKey parsePkcs8RsaPrivateKey(String pem) {
        String stripped = pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] derBytes;
        try {
            derBytes = Base64.getDecoder().decode(stripped);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, "RS256 签名私钥格式非法");
        }
        try {
            PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(derBytes);
            return KeyFactory.getInstance(RSA_ALGORITHM).generatePrivate(keySpec);
        } catch (GeneralSecurityException ex) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, "RS256 签名私钥解析失败");
        } finally {
            Arrays.fill(derBytes, (byte) 0);
        }
    }
}
