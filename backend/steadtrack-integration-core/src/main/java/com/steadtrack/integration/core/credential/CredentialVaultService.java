package com.steadtrack.integration.core.credential;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.core.credential.EnvelopeEncryptor.EncryptedPayload;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.CredentialRecord;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpsertCredentialRequest;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 集成凭据托管服务：封装 AES-256-GCM 信封加密、AAD 绑定、并发刷新咨询锁与宿主机代解析。
 */
@Service
public class CredentialVaultService implements CredentialResolutionPort {

    private static final Set<String> VALID_AUTH_TYPES = Set.of(
            "PAT", "BASIC_API_TOKEN", "OAUTH2_REFRESH", "GITHUB_APP_INSTALLATION", "NONE");

    private final IntegrationCoreRepository repository;
    private final EnvelopeEncryptor encryptor;
    private final ObjectMapper objectMapper;

    public CredentialVaultService(
            IntegrationCoreRepository repository,
            EnvelopeEncryptor encryptor,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.encryptor = encryptor;
        this.objectMapper = objectMapper;
    }

    /**
     * 加密保存或轮换指定连接的凭据。
     */
    @Transactional(rollbackFor = Exception.class)
    public void upsertCredential(long connectionId, UpsertCredentialRequest request, Long actorId) {
        repository.findConnectionById(connectionId)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND,
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND.message()));
        String authType = normalizeAuthType(request.authType());
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (request.metadata() != null) {
            metadata.putAll(request.metadata());
        }
        putIfNonBlank(metadata, "username", request.username());
        putIfNonBlank(metadata, "headerName", request.headerName());
        putIfNonBlank(metadata, "headerPrefix", request.headerPrefix());

        String secretPayload = buildSecretEnvelopeJson(
                request.secret() == null ? "" : request.secret(),
                request.signingPrivateKeyPem());
        String aad = credentialAad(connectionId);
        EncryptedPayload primaryEnc = encryptor.encrypt(secretPayload, aad);

        byte[] refreshCipher = null;
        byte[] refreshIv = null;
        if (request.refreshToken() != null && !request.refreshToken().isBlank()) {
            EncryptedPayload refreshEnc = encryptor.encrypt(request.refreshToken(), refreshAad(connectionId));
            refreshCipher = refreshEnc.ciphertext();
            refreshIv = refreshEnc.iv();
        }
        // 私钥已随 secretPayload 加密落库，避免在 metadata_json 明文存储
        metadata.remove("signingPrivateKeyPem");

        repository.upsertCredential(
                connectionId,
                authType,
                primaryEnc.ciphertext(),
                primaryEnc.iv(),
                primaryEnc.keyVersion(),
                refreshCipher,
                refreshIv,
                metadata,
                request.scopes() == null ? List.of() : request.scopes(),
                request.expiresAt(),
                actorId);
    }

    /**
     * 加密 Webhook Secret（用于存入 {@code integration_connection}）。
     */
    public EncryptedPayload encryptWebhookSecret(String connectionKey, String webhookSecret) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            return null;
        }
        return encryptor.encrypt(webhookSecret.trim(), webhookAad(connectionKey));
    }

    /**
     * 供宿主机 {@code IntegrationHttpExecutor} 在发请求前最后一刻解析明文认证材料。
     */
    @Override
    public ResolvedCredential resolve(IntegrationCallContext context) {
        ConnectionRecord conn = repository.findConnectionByKey(context.connectionKey())
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND,
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND.message()));
        Long projectId = context.projectId();
        if (!conn.enabled() || (projectId != null && !conn.visibleTo(projectId))) {
            throw new BusinessException(ErrorCode.INTEGRATION_CONNECTION_ACCESS_DENIED,
                    ErrorCode.INTEGRATION_CONNECTION_ACCESS_DENIED.message());
        }
        Optional<CredentialRecord> credOpt = repository.findCredentialByConnectionId(conn.id());
        if (credOpt.isEmpty()) {
            return new ResolvedCredential(
                    "NONE", conn.baseUrl(), conn.tlsCaCertPath(),
                    null, null, null, null,
                    conn.id(), conn.vendor(), conn.domain());
        }
        CredentialRecord cred = credOpt.get();
        String primarySecret = extractPrimarySecret(decryptPrimaryEnvelope(cred));
        Map<String, Object> meta = cred.metadata() == null ? Map.of() : cred.metadata();
        return new ResolvedCredential(
                cred.authType(),
                conn.baseUrl(),
                conn.tlsCaCertPath(),
                primarySecret,
                str(meta.get("username")),
                str(meta.get("headerName")),
                str(meta.get("headerPrefix")),
                conn.id(),
                conn.vendor(),
                conn.domain());
    }

    @Override
    public Optional<String> resolveWebhookSecret(long connectionId) {
        Optional<ConnectionRecord> connOpt = repository.findConnectionById(connectionId);
        if (connOpt.isEmpty()) {
            return Optional.empty();
        }
        ConnectionRecord conn = connOpt.get();
        if (conn.webhookSecretEnc() == null || conn.webhookSecretIv() == null
                || conn.webhookKeyVer() == null) {
            return Optional.empty();
        }
        EncryptedPayload payload = new EncryptedPayload(
                conn.webhookSecretEnc(), conn.webhookSecretIv(), conn.webhookKeyVer());
        return Optional.of(encryptor.decrypt(payload, webhookAad(conn.connectionKey())));
    }

    @Override
    public Optional<String> resolveSigningPrivateKey(long connectionId) {
        Optional<CredentialRecord> credOpt = repository.findCredentialByConnectionId(connectionId);
        if (credOpt.isEmpty()) {
            return Optional.empty();
        }
        String raw = decryptPrimaryEnvelope(credOpt.get());
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> envelope = objectMapper.readValue(raw, Map.class);
            Object pem = envelope.get("signingPrivateKeyPem");
            return pem instanceof String s && !s.isBlank() ? Optional.of(s) : Optional.empty();
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    /**
     * 在 PostgreSQL 事务咨询锁保护下执行令牌刷新，防止并发刷新雪崩。
     */
    @Transactional(rollbackFor = Exception.class)
    public <T> T refreshWithAdvisoryLock(long connectionId, Function<Optional<CredentialRecord>, T> action) {
        repository.acquireCredentialRefreshLock(connectionId);
        Optional<CredentialRecord> latest = repository.findCredentialByConnectionId(connectionId);
        return action.apply(latest);
    }

    public void updateScopes(long connectionId, Collection<String> scopes) {
        repository.updateCredentialScopes(connectionId, scopes);
    }

    private String decryptPrimaryEnvelope(CredentialRecord cred) {
        if ("NONE".equalsIgnoreCase(cred.authType())) {
            return "";
        }
        EncryptedPayload payload = new EncryptedPayload(
                cred.ciphertext(), cred.iv(), cred.keyVersion());
        return encryptor.decrypt(payload, credentialAad(cred.connectionId()));
    }

    private String buildSecretEnvelopeJson(String primarySecret, String signingPrivateKeyPem) {
        if (signingPrivateKeyPem == null || signingPrivateKeyPem.isBlank()) {
            return primarySecret;
        }
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("secret", primarySecret);
            envelope.put("signingPrivateKeyPem", signingPrivateKeyPem);
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception ex) {
            throw new IllegalStateException("凭据信封序列化失败", ex);
        }
    }

    private String extractPrimarySecret(String decrypted) {
        if (decrypted == null || decrypted.isEmpty()) {
            return null;
        }
        if (decrypted.startsWith("{") && decrypted.contains("\"signingPrivateKeyPem\"")) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> envelope = objectMapper.readValue(decrypted, Map.class);
                Object secret = envelope.get("secret");
                return secret == null ? null : String.valueOf(secret);
            } catch (Exception ignored) {
                return decrypted;
            }
        }
        return decrypted;
    }

    private static String normalizeAuthType(String authType) {
        String upper = authType == null ? "" : authType.trim().toUpperCase(Locale.ROOT);
        if (!VALID_AUTH_TYPES.contains(upper)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "不支持的认证类型：" + authType);
        }
        return upper;
    }

    private static void putIfNonBlank(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value.trim());
        }
    }

    private static String str(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    public static String credentialAad(long connectionId) {
        return "integration_credential:" + connectionId;
    }

    public static String refreshAad(long connectionId) {
        return "integration_credential_refresh:" + connectionId;
    }

    public static String webhookAad(String connectionKey) {
        return "integration_webhook_secret:" + connectionKey;
    }
}
