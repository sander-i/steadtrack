// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.time.Instant;
import java.util.UUID;

/**
 * 解析后的 access token 载荷。
 *
 * @param userId      用户 ID
 * @param username    登录名
 * @param systemAdmin 系统管理员标记
 * @param epoch       令牌纪元
 * @param jti         令牌唯一 ID
 * @param expiresAt   过期时刻
 */
public record AccessTokenClaims(long userId, String username, boolean systemAdmin, int epoch,
        UUID jti, Instant expiresAt) {

    public SteadTrackPrincipal toPrincipal() {
        return new SteadTrackPrincipal(userId, username, systemAdmin);
    }
}
