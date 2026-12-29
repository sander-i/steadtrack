// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.time.Instant;
import java.util.UUID;

/**
 * 签发结果。
 *
 * @param token      紧凑格式 JWT
 * @param jti        令牌唯一 ID（登出黑名单键）
 * @param expiresAt  过期时刻
 * @param expiresIn  有效期秒数（响应体 {@code expiresIn}）
 */
public record IssuedAccessToken(String token, UUID jti, Instant expiresAt, long expiresIn) {
}
