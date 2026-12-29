// SPDX-License-Identifier: MIT
package com.steadtrack.auth.service;

import com.steadtrack.auth.domain.RefreshRevokeReason;
import com.steadtrack.auth.domain.RefreshToken;
import com.steadtrack.auth.repository.RefreshTokenMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 刷新令牌签发、轮换与复用检测（架构设计 §5.1.2 / §5.1.4）。
 *
 * <p>令牌为 32 字节 {@link SecureRandom} → Base64URL（43 字符），库中只存 SHA-256 哈希。</p>
 *
 * <p><b>事务边界</b>：本类刻意不用类级 {@code @Transactional}。原因：复用检测、过期吊销
 * 都要在「抛 401」之前把吊销落库；若与业务异常同事务，吊销会被回滚，
 * 复用检测就形同虚设。这里用 {@link TransactionTemplate} 把「必须提交的副作用」包成独立事务。</p>
 *
 * <p><b>轮换宽限期</b>（STEADTRACK-19）：同一 refresh 令牌可能被多个浏览器标签页 / 页面重载
 * 并发使用；一次性轮换 + 「已吊销即窃取」的严格判定会误杀正常并发，吊销整族并强制重新登录。
 * 这里对 {@code ROTATED} 的令牌保留 {@code steadtrack.jwt.refresh-grace}（默认 30 秒）宽限：
 * 宽限内再次使用只补发 access token、不更新 refresh Cookie；宽限外仍按 2008 吊销整族。</p>
 */
@Service
public class RefreshTokenService {

    private static final int TOKEN_BYTES = 32;
    private static final int MAX_UA_LENGTH = 256;

    private final RefreshTokenMapper refreshTokenMapper;
    private final UserQueryPort userQueryPort;
    private final TransactionTemplate transactionTemplate;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Duration refreshTtl;
    private final Duration refreshGrace;
    private final ZoneId zoneId;

    public RefreshTokenService(RefreshTokenMapper refreshTokenMapper, UserQueryPort userQueryPort,
            PlatformTransactionManager transactionManager,
            @Value("${steadtrack.jwt.refresh-ttl:P7D}") Duration refreshTtl,
            @Value("${steadtrack.jwt.refresh-grace:PT30S}") Duration refreshGrace,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.refreshTokenMapper = refreshTokenMapper;
        this.userQueryPort = userQueryPort;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        // REQUIRES_NEW：吊销与轮换必须独立提交，不能被外层业务异常回滚。
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.refreshTtl = refreshTtl;
        this.refreshGrace = refreshGrace == null ? Duration.ofSeconds(30) : refreshGrace;
        this.zoneId = ZoneId.of(timezone);
    }

    /**
     * 新登录：签发新令牌族。
     *
     * @return 明文令牌（只在此刻存在，随后写入 Cookie）
     */
    public IssuedRefreshToken issueNewFamily(long userId, String userAgent, String ip) {
        IssuedRefreshToken issued = transactionTemplate.execute(
                status -> issue(userId, UUID.randomUUID(), userAgent, ip));
        if (issued == null) {
            throw new IllegalStateException("签发 refresh token 失败");
        }
        return issued;
    }

    /**
     * 校验 refresh 令牌并轮换（同族新令牌，旧令牌吊销）。
     *
     * <p>复用检测：令牌已吊销却被再次使用 → 若属于宽限期内的正常轮换并发，
     * 只补发 access token（不更新 refresh Cookie）；否则吊销整族并 401。</p>
     *
     * @return 新明文令牌（宽限期重放时为 {@code null}）与所属用户
     * @throws BusinessException 2006/2007/2008，或 2002（账号停用）
     */
    public RotatedRefreshToken rotate(String rawToken, String userAgent, String ip) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_INVALID);
        }
        String tokenHash = sha256Hex(rawToken);
        RefreshToken existing = refreshTokenMapper.findByHash(tokenHash);
        if (existing == null) {
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_INVALID);
        }
        if (existing.getRevokedAt() != null) {
            return replayRevoked(existing);
        }
        if (existing.getExpiresAt() == null
                || !existing.getExpiresAt().isAfter(OffsetDateTime.now(zoneId))) {
            String hash = existing.getTokenHash();
            transactionTemplate.executeWithoutResult(status -> refreshTokenMapper
                    .revokeByHash(hash, RefreshRevokeReason.EXPIRED.name()));
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_INVALID, "refresh token 已过期");
        }

        UserAuthSnapshot user = userQueryPort.findById(existing.getUserId());
        if (user == null || !user.active()) {
            throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
        }

        try {
            IssuedRefreshToken rotated = transactionTemplate.execute(status -> {
                IssuedRefreshToken fresh = issue(existing.getUserId(), existing.getFamilyId(),
                        userAgent, ip);
                int affected = refreshTokenMapper.markRotated(existing.getId(), fresh.id());
                if (affected == 0) {
                    // 被并发刷新抢先：抛出内部异常使事务回滚，刚插入的新令牌一并作废
                    throw new ConcurrentRotationException();
                }
                return fresh;
            });
            if (rotated == null) {
                throw new ConcurrentRotationException();
            }
            return new RotatedRefreshToken(rotated.raw(), user, true);
        } catch (ConcurrentRotationException ex) {
            // 并发刷新的另一方已抢先提交轮换：重新读取并按宽限期判定，
            // 不能把正常并发当成令牌窃取。
            RefreshToken latest = refreshTokenMapper.findByHash(tokenHash);
            if (latest != null && latest.getRevokedAt() != null) {
                return replayRevoked(latest);
            }
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_REVOKED);
        }
    }

    /**
     * 已吊销令牌被再次使用：轮换宽限内视为并发刷新，否则按复用检测吊销整族。
     *
     * <p>宽限期只覆盖 {@code ROTATED} 且轮换链上的新令牌仍可用的场景；
     * 登出、改密、管理员吊销、复用检测过的令牌仍立即 2008。</p>
     */
    private RotatedRefreshToken replayRevoked(RefreshToken existing) {
        if (isWithinRotationGrace(existing)) {
            UserAuthSnapshot user = userQueryPort.findById(existing.getUserId());
            if (user == null || !user.active()) {
                throw new BusinessException(ErrorCode.ACCOUNT_DISABLED);
            }
            // 不签发新 refresh：浏览器 Cookie 仍是另一次刷新写入的新令牌。
            return new RotatedRefreshToken(null, user, false);
        }
        UUID familyId = existing.getFamilyId();
        transactionTemplate.executeWithoutResult(status -> refreshTokenMapper
                .revokeFamily(familyId, RefreshRevokeReason.REUSE.name()));
        throw new BusinessException(ErrorCode.REFRESH_TOKEN_REUSE_DETECTED);
    }

    /**
     * 是否处于轮换宽限期：吊销原因是 ROTATED、轮换时间距今不超过宽限，
     * 且轮换链上的新令牌仍然有效（整族已被吊销时不再放行）。
     */
    private boolean isWithinRotationGrace(RefreshToken token) {
        if (!RefreshRevokeReason.ROTATED.name().equals(token.getRevokeReason())
                || token.getReplacedBy() == null
                || token.getRevokedAt() == null
                || refreshGrace.isZero() || refreshGrace.isNegative()) {
            return false;
        }
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        if (!token.getRevokedAt().isAfter(now.minus(refreshGrace))) {
            return false;
        }
        RefreshToken replaced = refreshTokenMapper.selectById(token.getReplacedBy());
        return replaced != null
                && replaced.getRevokedAt() == null
                && replaced.getExpiresAt() != null
                && replaced.getExpiresAt().isAfter(now);
    }

    /**
     * 登出：按令牌哈希吊销（幂等）。
     */
    public void revokeForLogout(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        String hash = sha256Hex(rawToken);
        transactionTemplate.executeWithoutResult(status -> refreshTokenMapper
                .revokeByHash(hash, RefreshRevokeReason.LOGOUT.name()));
    }

    /**
     * 吊销某用户全部有效令牌（改密、停用、强制下线）。
     */
    public void revokeAllOfUser(long userId, RefreshRevokeReason reason) {
        transactionTemplate.executeWithoutResult(status -> refreshTokenMapper
                .revokeAllOfUser(userId, reason.name()));
    }

    /**
     * refresh 令牌在 Cookie 中的存活秒数。
     */
    public long ttlSeconds() {
        return refreshTtl.toSeconds();
    }

    private IssuedRefreshToken issue(long userId, UUID familyId, String userAgent, String ip) {
        String raw = generateRawToken();
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        RefreshToken token = new RefreshToken();
        token.setUserId(userId);
        token.setTokenHash(sha256Hex(raw));
        token.setFamilyId(familyId);
        token.setIssuedAt(now);
        token.setExpiresAt(now.plus(refreshTtl));
        token.setUserAgent(truncate(userAgent, MAX_UA_LENGTH));
        token.setIp(ip);
        refreshTokenMapper.insertToken(token);
        return new IssuedRefreshToken(raw, token.getId());
    }

    private String generateRawToken() {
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

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * 并发轮换冲突的内部信号（触发事务回滚）。
     */
    private static final class ConcurrentRotationException extends RuntimeException {
        ConcurrentRotationException() {
            super(null, null, false, false);
        }
    }

    /**
     * 新签发的 refresh 令牌。
     *
     * @param raw 明文令牌（仅写 Cookie）
     * @param id  数据库行 ID
     */
    public record IssuedRefreshToken(String raw, long id) {
    }

    /**
     * 轮换结果。
     *
     * @param raw     新明文令牌；{@code null} 表示宽限期重放，不更新 Cookie
     * @param user    令牌所属用户
     * @param rotated 是否真正完成了轮换（false = 宽限期内重放旧令牌）
     */
    public record RotatedRefreshToken(String raw, UserAuthSnapshot user, boolean rotated) {
        public RotatedRefreshToken {
            if (rotated && (raw == null || raw.isBlank())) {
                throw new IllegalArgumentException("轮换成功时必须返回新 refresh 令牌");
            }
            if (!rotated && raw != null) {
                throw new IllegalArgumentException("宽限期重放不得返回新 refresh 令牌");
            }
        }
    }
}
