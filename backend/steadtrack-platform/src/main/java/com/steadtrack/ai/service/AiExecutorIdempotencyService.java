// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.IdempotencyRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * REGENT 节点 Idempotency-Key 幂等服务（T-05 / E2）。
 *
 * <p>按 {@code (nodeId|0, endpoint, key)} 在 24h 窗口内去重：请求体 SHA-256 相同 →
 * 重放首次状态码与响应体；不同 → 409 {@code IDEMPOTENCY_CONFLICT}。</p>
 */
@Service
public class AiExecutorIdempotencyService {

    public static final String HEADER = "Idempotency-Key";
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private final AiRepository repository;
    private final AiProperties properties;

    public AiExecutorIdempotencyService(AiRepository repository, AiProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    public static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(body == null ? new byte[0] : body));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static String sha256Hex(String body) {
        return sha256Hex(body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8));
    }

    public Optional<IdempotencyRecord> find(long nodeId, String endpoint, String key) {
        return repository.findIdempotency(nodeId, normalizeScope(endpoint), key);
    }

    public void save(long nodeId, String endpoint, String key, String requestHash, int httpStatus,
            String responseBody) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        OffsetDateTime expiresAt = now.plusHours(Math.max(1, properties.getExecutor()
                .getIdempotencyTtlHours()));
        repository.saveIdempotency(nodeId, normalizeScope(endpoint), key, requestHash, httpStatus,
                responseBody, expiresAt);
    }

    public int purgeExpired() {
        return repository.purgeExpiredIdempotency();
    }

    private static String normalizeScope(String endpoint) {
        if (endpoint == null) {
            return "unknown";
        }
        String trimmed = endpoint.trim();
        return trimmed.length() <= 48 ? trimmed : trimmed.substring(0, 48);
    }
}
