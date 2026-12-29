// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.util.Set;

/**
 * 通过 API 令牌认证成功后得到的身份。
 *
 * <p>{@code userId}/{@code username}/{@code systemAdmin} 来自令牌所属用户，
 * 用于构造 {@link SteadTrackPrincipal} 并沿用现有项目权限；{@code scopes} 是该令牌
 * 被授予的接口范围码。</p>
 *
 * @param userId      用户 ID
 * @param username    登录名
 * @param systemAdmin 是否系统管理员
 * @param scopes      权限范围码（如 {@code workitem:write}）
 */
public record ApiTokenIdentity(long userId, String username, boolean systemAdmin,
        Set<String> scopes) {
}
