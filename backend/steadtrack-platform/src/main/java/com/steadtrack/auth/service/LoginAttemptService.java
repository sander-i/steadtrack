// SPDX-License-Identifier: MIT
package com.steadtrack.auth.service;

import com.steadtrack.auth.domain.LoginAttempt;
import com.steadtrack.auth.repository.LoginAttemptMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.common.web.LockedException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录失败计数与锁定（FR-AUTH-03）。
 *
 * <p>阈值 5 次 / 锁定 15 分钟；第 5 次失败本身仍返回 401，下一次请求起返回 423。</p>
 */
@Service
public class LoginAttemptService {

    /** 连续失败阈值。 */
    static final int MAX_FAILURES = 5;

    /** 锁定时长。 */
    static final Duration LOCK_DURATION = Duration.ofMinutes(15);

    private final LoginAttemptMapper loginAttemptMapper;
    private final SteadTrackMetrics metrics;
    private final ZoneId zoneId;

    public LoginAttemptService(LoginAttemptMapper loginAttemptMapper, SteadTrackMetrics metrics,
            @org.springframework.beans.factory.annotation.Value("${steadtrack.timezone:Asia/Shanghai}")
            String timezone) {
        this.loginAttemptMapper = loginAttemptMapper;
        this.metrics = metrics;
        this.zoneId = ZoneId.of(timezone);
    }

    /**
     * 若处于锁定状态则抛 423（携带剩余秒数）。
     */
    public void assertNotLocked(String username) {
        String lower = normalize(username);
        LoginAttempt attempt = loginAttemptMapper.findByUsernameLower(lower);
        if (attempt == null || attempt.getLockedUntil() == null) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        if (attempt.getLockedUntil().isAfter(now)) {
            long retryAfter = Math.max(1L,
                    Duration.between(now, attempt.getLockedUntil()).getSeconds());
            metrics.loginFailure("locked");
            throw new LockedException(ErrorCode.ACCOUNT_LOCKED,
                    "账号已锁定，请在 " + retryAfter + " 秒后重试",
                    new RetryAfterPayload(retryAfter));
        }
    }

    /**
     * 记录一次失败（原子 upsert）。
     *
     * <p>必须用 {@code REQUIRES_NEW}：调用方随后会抛 401 并回滚业务事务，
     * 若计数跟随同一事务会被一起回滚，锁定永远不会触发。</p>
     *
     * @return 本次是否触发了锁定
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean onFailure(String username, String ip) {
        LoginAttempt result = loginAttemptMapper.recordFailure(normalize(username), normalizeIp(ip));
        metrics.loginFailure("bad_credentials");
        return result != null && result.getLockedUntil() != null
                && result.getLockedUntil().isAfter(OffsetDateTime.now(zoneId));
    }

    /**
     * 登录成功后清除计数（独立事务，避免被外层回滚）。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onSuccess(String username) {
        loginAttemptMapper.deleteByUsernameLower(normalize(username));
    }

    private String normalize(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeIp(String ip) {
        return ip == null || ip.isBlank() ? null : ip.trim();
    }

    /**
     * 423 响应体的附加字段。
     *
     * @param retryAfterSeconds 剩余锁定秒数；前端用于倒计时，必须是 JSON 数字
     */
    public record RetryAfterPayload(
            @com.fasterxml.jackson.databind.annotation.JsonSerialize(
                    using = com.steadtrack.common.api.RawLongSerializer.class)
            long retryAfterSeconds) {
    }
}
