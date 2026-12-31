// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.service;

import com.steadtrack.apitoken.domain.ApiToken;
import com.steadtrack.apitoken.repository.ApiTokenMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ApiTokenAuthenticationPort;
import com.steadtrack.common.security.ApiTokenIdentity;
import com.steadtrack.common.security.ApiTokenScope;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Agent API 令牌的签发、鉴权、列表与吊销。
 *
 * <p>令牌格式：{@code steadtrack_pat_} + 32 字节 {@link SecureRandom} 的 Base64URL（43 字符）。
 * 库中只存 SHA-256；展示前缀保留 {@code steadtrack_pat_} 与前 6 位随机串。</p>
 */
@Service
public class ApiTokenService implements ApiTokenAuthenticationPort {

    private static final int TOKEN_BYTES = 32;
    private static final int PREFIX_VISIBLE_CHARS = 6;
    private static final int DEFAULT_EXPIRY_DAYS = 90;
    private static final int MAX_EXPIRY_DAYS = 365;
    private static final int NAME_MAX_LENGTH = 64;

    private final ApiTokenMapper apiTokenMapper;
    private final UserQueryPort userQueryPort;
    private final ZoneId zoneId;
    private final SecureRandom secureRandom = new SecureRandom();

    public ApiTokenService(ApiTokenMapper apiTokenMapper, UserQueryPort userQueryPort,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.apiTokenMapper = apiTokenMapper;
        this.userQueryPort = userQueryPort;
        this.zoneId = ZoneId.of(timezone);
    }

    /**
     * 签发令牌。
     *
     * @param userId        所属用户
     * @param name          用途名称
     * @param scopeCodes    勾选的权限码
     * @param expiresInDays 有效天数；{@code null} 用默认 90 天
     * @return 明文令牌 + 持久化后的实体
     * @throws BusinessException 1001 名称/权限码/有效期非法
     */
    public IssuedApiToken create(long userId, String name, List<String> scopeCodes,
            Integer expiresInDays) {
        String trimmedName = name == null ? "" : name.trim();
        if (trimmedName.isEmpty() || trimmedName.length() > NAME_MAX_LENGTH) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "令牌名称不能为空且不超过 64 字符");
        }
        Set<String> scopes = normalizeScopes(scopeCodes);
        int days = expiresInDays == null ? DEFAULT_EXPIRY_DAYS : expiresInDays;
        if (days < 1 || days > MAX_EXPIRY_DAYS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "有效期需在 1–365 天之间");
        }

        String raw = PREFIX + generateRandomPart();
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        ApiToken token = new ApiToken();
        token.setId(UUID.randomUUID());
        token.setUserId(userId);
        token.setName(trimmedName);
        token.setTokenHash(sha256Hex(raw));
        token.setTokenPrefix(raw.substring(0, Math.min(raw.length(),
                PREFIX.length() + PREFIX_VISIBLE_CHARS)));
        token.setScopes(scopes.toArray(new String[0]));
        token.setExpiresAt(now.plusDays(days));
        token.setCreatedAt(now);
        apiTokenMapper.insertToken(token);
        return new IssuedApiToken(raw, token);
    }

    /**
     * 当前用户的令牌列表（含已吊销，供界面展示与审计）。
     */
    public List<ApiToken> list(long userId) {
        return apiTokenMapper.selectByUser(userId);
    }

    /**
     * 吊销本人令牌（幂等失败语义：不存在/非本人/已吊销 → 2014）。
     */
    public void revoke(long userId, UUID tokenId) {
        int affected = apiTokenMapper.revoke(tokenId, userId);
        if (affected == 0) {
            throw new BusinessException(ErrorCode.API_TOKEN_NOT_FOUND);
        }
    }

    @Override
    public ApiTokenIdentity authenticate(String rawToken) {
        if (rawToken == null) {
            throw new BusinessException(ErrorCode.API_TOKEN_INVALID);
        }
        String matchedPrefix;
        if (rawToken.startsWith(PREFIX)) {
            matchedPrefix = PREFIX;
        } else if (rawToken.startsWith(LEGACY_PREFIX)) {
            matchedPrefix = LEGACY_PREFIX;
        } else {
            throw new BusinessException(ErrorCode.API_TOKEN_INVALID);
        }
        if (rawToken.length() <= matchedPrefix.length() + 20) {
            throw new BusinessException(ErrorCode.API_TOKEN_INVALID);
        }
        ApiToken token = apiTokenMapper.findActiveByHash(sha256Hex(rawToken));
        if (token == null) {
            throw new BusinessException(ErrorCode.API_TOKEN_INVALID);
        }
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        if (token.getExpiresAt() != null && !token.getExpiresAt().isAfter(now)) {
            throw new BusinessException(ErrorCode.API_TOKEN_INVALID, "API 令牌已过期");
        }
        UserAuthSnapshot user = userQueryPort.findById(token.getUserId());
        if (user == null || !user.active()) {
            throw new BusinessException(ErrorCode.API_TOKEN_INVALID, "API 令牌所属账号不可用");
        }
        if (token.getScopes() == null || token.getScopes().length == 0) {
            throw new BusinessException(ErrorCode.API_TOKEN_INVALID, "API 令牌未授予任何权限");
        }
        // 最近使用时间：失败不影响鉴权（审计字段，非安全边界）
        try {
            apiTokenMapper.touchLastUsed(token.getId());
        } catch (RuntimeException ignored) {
            // 忽略并发/连接抖动
        }
        return new ApiTokenIdentity(user.id(), user.username(), user.systemAdmin(),
                Set.of(token.getScopes()));
    }

    private static Set<String> normalizeScopes(List<String> scopeCodes) {
        if (scopeCodes == null || scopeCodes.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "至少选择一个 API 权限");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String code : scopeCodes) {
            if (code == null || code.isBlank()) {
                continue;
            }
            ApiTokenScope scope = ApiTokenScope.fromCode(code.trim())
                    .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_FAILED,
                            "未知的权限码：" + code));
            normalized.add(scope.code());
        }
        if (normalized.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "至少选择一个 API 权限");
        }
        return normalized;
    }

    private String generateRandomPart() {
        byte[] bytes = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256Hex(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /**
     * 新签发的令牌。
     *
     * @param raw   明文令牌（仅本次响应可见）
     * @param token 持久化实体
     */
    public record IssuedApiToken(String raw, ApiToken token) {
    }
}
