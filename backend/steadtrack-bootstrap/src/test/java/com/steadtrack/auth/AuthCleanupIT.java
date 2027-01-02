package com.steadtrack.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.auth.service.AuthCleanupJob;
import com.steadtrack.support.ApiTestSupport;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 认证数据清理任务集成测试（架构设计 §5.1.2 / §5.1.5）。
 *
 * <p>三个清理方法分别对应 03:10（refresh token）、03:20（access 黑名单）、
 * 03:30（登录锁定）。用例不等待调度，直接用 {@code JdbcTemplate} 把时间列回拨到
 * 过期/未过期两侧，再调用任务方法。时间基准统一使用 Asia/Shanghai。</p>
 */
class AuthCleanupIT extends ApiTestSupport {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired
    private AuthCleanupJob cleanupJob;

    // ------------------------------------------------------------------
    // 03:10 过期 refresh token（保留 30 天审计窗口）
    // ------------------------------------------------------------------

    @Test
    void purgesRefreshTokensExpiredBeyondThirtyDayAuditWindow() {
        OffsetDateTime now = OffsetDateTime.now(ZONE);
        long adminId = adminId();

        String expiredBeyondRetention = tokenHash('a');
        String expiredWithinRetention = tokenHash('b');
        String valid = tokenHash('c');
        String revokedValid = tokenHash('d');
        String revokedBeyondRetention = tokenHash('e');

        // 过期 31 天 → 超出 30 天保留窗口，删除。
        insertRefreshToken(adminId, expiredBeyondRetention, now.minusDays(60), now.minusDays(31));
        // 过期 10 天 → 仍在审计窗口内，保留。
        insertRefreshToken(adminId, expiredWithinRetention, now.minusDays(40), now.minusDays(10));
        // 未过期 → 保留。
        insertRefreshToken(adminId, valid, now.minusMinutes(5), now.plusDays(7));
        // 已吊销但未过期 → 保留（清理只看 expires_at）。
        long revokedValidId = insertRefreshToken(adminId, revokedValid,
                now.minusMinutes(5), now.plusDays(7));
        revoke(revokedValidId, now.minusMinutes(1), "LOGOUT");
        // 已吊销且超出窗口 → 删除（吊销状态不延长保留期）。
        long revokedBeyondId = insertRefreshToken(adminId, revokedBeyondRetention,
                now.minusDays(60), now.minusDays(31));
        revoke(revokedBeyondId, now.minusDays(40), "ROTATED");

        cleanupJob.purgeExpiredRefreshTokens();

        assertThat(refreshTokenExists(expiredBeyondRetention))
                .as("expires_at 超过 30 天应删除").isFalse();
        assertThat(refreshTokenExists(revokedBeyondRetention))
                .as("已吊销且超过 30 天也应删除").isFalse();
        assertThat(refreshTokenExists(expiredWithinRetention))
                .as("过期 10 天仍在审计窗口内应保留").isTrue();
        assertThat(refreshTokenExists(valid)).as("未过期应保留").isTrue();
        assertThat(refreshTokenExists(revokedValid)).as("已吊销但未过期应保留").isTrue();
    }

    // ------------------------------------------------------------------
    // 03:20 过期 access 黑名单（保留 1 天宽限）
    // ------------------------------------------------------------------

    @Test
    void purgesBlacklistEntriesExpiredBeyondOneDayGrace() {
        OffsetDateTime now = OffsetDateTime.now(ZONE);
        long adminId = adminId();

        UUID expiredBeyondGrace = UUID.randomUUID();
        UUID expiredWithinGrace = UUID.randomUUID();
        UUID stillValid = UUID.randomUUID();

        insertBlacklist(expiredBeyondGrace, adminId, now.minusDays(2));
        insertBlacklist(expiredWithinGrace, adminId, now.minusHours(12));
        insertBlacklist(stillValid, adminId, now.plusHours(1));

        cleanupJob.purgeExpiredBlacklist();

        assertThat(blacklistExists(expiredBeyondGrace))
                .as("expires_at 早于 now-1d 应删除").isFalse();
        assertThat(blacklistExists(expiredWithinGrace))
                .as("已过期但仍在 1 天宽限内应保留").isTrue();
        assertThat(blacklistExists(stillValid)).as("未过期应保留").isTrue();
    }

    // ------------------------------------------------------------------
    // 03:30 过期登录锁定
    // ------------------------------------------------------------------

    @Test
    void purgesOnlyExpiredLoginLocks() {
        OffsetDateTime now = OffsetDateTime.now(ZONE);
        String expiredLock = uniqueName("lock-expired");
        String activeLock = uniqueName("lock-active");
        String neverLocked = uniqueName("lock-none");

        insertLoginAttempt(expiredLock, 5, now.minusHours(1));
        insertLoginAttempt(activeLock, 5, now.plusMinutes(15));
        jdbcTemplate.update("""
                INSERT INTO login_attempt (username_lower, fail_count, locked_until)
                VALUES (?, 3, NULL)
                """, neverLocked);

        cleanupJob.purgeExpiredLocks();

        assertThat(loginAttemptExists(expiredLock)).as("锁定已过期应删除").isFalse();
        assertThat(loginAttemptExists(activeLock)).as("锁定仍有效应保留").isTrue();
        assertThat(loginAttemptExists(neverLocked))
                .as("从未锁定（仅累计失败次数）不属于清理范围").isTrue();
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private long adminId() {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM app_user WHERE username_lower = 'admin'", Long.class);
        assertThat(id).isNotNull();
        return id;
    }

    /** 64 个相同字符，满足 {@code token_hash char(64)} 且用例之间互不冲突。 */
    private static String tokenHash(char fill) {
        return String.valueOf(fill).repeat(64);
    }

    private long insertRefreshToken(long userId, String hash, OffsetDateTime issuedAt,
            OffsetDateTime expiresAt) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO refresh_token
                    (user_id, token_hash, family_id, issued_at, expires_at)
                VALUES (?, ?, ?::uuid, ?::timestamptz, ?::timestamptz)
                RETURNING id
                """, Long.class, userId, hash, UUID.randomUUID().toString(),
                issuedAt.toString(), expiresAt.toString());
        assertThat(id).isNotNull();
        return id;
    }

    private void revoke(long id, OffsetDateTime revokedAt, String reason) {
        jdbcTemplate.update("""
                UPDATE refresh_token
                   SET revoked_at = ?::timestamptz, revoke_reason = ?
                 WHERE id = ?
                """, revokedAt.toString(), reason, id);
    }

    private boolean refreshTokenExists(String hash) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM refresh_token WHERE token_hash = ?)",
                Boolean.class, hash);
        return Boolean.TRUE.equals(exists);
    }

    private void insertBlacklist(UUID jti, long userId, OffsetDateTime expiresAt) {
        jdbcTemplate.update("""
                INSERT INTO access_token_blacklist (jti, user_id, expires_at)
                VALUES (?::uuid, ?, ?::timestamptz)
                """, jti.toString(), userId, expiresAt.toString());
    }

    private boolean blacklistExists(UUID jti) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM access_token_blacklist WHERE jti = ?::uuid)",
                Boolean.class, jti.toString());
        return Boolean.TRUE.equals(exists);
    }

    private void insertLoginAttempt(String usernameLower, int failCount,
            OffsetDateTime lockedUntil) {
        jdbcTemplate.update("""
                INSERT INTO login_attempt (username_lower, fail_count, locked_until)
                VALUES (?, ?, ?::timestamptz)
                """, usernameLower, failCount, lockedUntil.toString());
    }

    private boolean loginAttemptExists(String usernameLower) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM login_attempt WHERE username_lower = ?)",
                Boolean.class, usernameLower);
        return Boolean.TRUE.equals(exists);
    }

    /** {@code username_lower} 为 varchar(64)，UUID 后缀保证跨用例/跨类唯一。 */
    private static String uniqueName(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }
}
