// SPDX-License-Identifier: MIT
package com.steadtrack.auth.service;

import com.steadtrack.auth.repository.AccessTokenBlacklistMapper;
import com.steadtrack.auth.repository.LoginAttemptMapper;
import com.steadtrack.auth.repository.RefreshTokenMapper;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 认证数据清理任务（架构设计 §5.1.2 / §5.1.5）。
 *
 * <ul>
 *   <li>03:10 清理过期 refresh（保留 30 天供审计追溯）；</li>
 *   <li>03:20 清理过期黑名单（保留 1 天）；</li>
 *   <li>03:30 清理过期登录锁定记录（{@code locked_until} 已过；{@code NULL} 仅累计失败次数，保留）。</li>
 * </ul>
 */
@Component
public class AuthCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(AuthCleanupJob.class);

    private final RefreshTokenMapper refreshTokenMapper;
    private final AccessTokenBlacklistMapper blacklistMapper;
    private final LoginAttemptMapper loginAttemptMapper;
    private final ZoneId zoneId;

    public AuthCleanupJob(RefreshTokenMapper refreshTokenMapper,
            AccessTokenBlacklistMapper blacklistMapper, LoginAttemptMapper loginAttemptMapper,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.refreshTokenMapper = refreshTokenMapper;
        this.blacklistMapper = blacklistMapper;
        this.loginAttemptMapper = loginAttemptMapper;
        this.zoneId = ZoneId.of(timezone);
    }

    /**
     * 清理过期 refresh 令牌。
     */
    @Scheduled(cron = "0 10 3 * * *", zone = "${steadtrack.timezone:Asia/Shanghai}")
    public void purgeExpiredRefreshTokens() {
        OffsetDateTime cutoff = OffsetDateTime.now(zoneId).minusDays(30);
        int deleted = refreshTokenMapper.deleteExpiredBefore(cutoff);
        if (deleted > 0) {
            log.info("清理过期 refresh token {} 条（截止 {}）", deleted, cutoff);
        }
    }

    /**
     * 清理过期 access token 黑名单。
     */
    @Scheduled(cron = "0 20 3 * * *", zone = "${steadtrack.timezone:Asia/Shanghai}")
    public void purgeExpiredBlacklist() {
        OffsetDateTime cutoff = OffsetDateTime.now(zoneId).minusDays(1);
        int deleted = blacklistMapper.deleteExpiredBefore(cutoff);
        if (deleted > 0) {
            log.info("清理过期 access token 黑名单 {} 条（截止 {}）", deleted, cutoff);
        }
    }

    /**
     * 清理已过期的锁定记录。
     */
    @Scheduled(cron = "0 30 3 * * *", zone = "${steadtrack.timezone:Asia/Shanghai}")
    public void purgeExpiredLocks() {
        OffsetDateTime cutoff = OffsetDateTime.now(zoneId);
        int deleted = loginAttemptMapper.deleteExpiredLocks(cutoff);
        if (deleted > 0) {
            log.info("清理过期登录锁定 {} 条", deleted);
        }
    }
}
