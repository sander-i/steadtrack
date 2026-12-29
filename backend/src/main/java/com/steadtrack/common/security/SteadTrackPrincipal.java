// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

/**
 * 当前登录用户（由 {@link JwtAuthenticationFilter} 构造，放入 SecurityContext）。
 *
 * @param userId      用户 ID
 * @param username    登录名（展示用原始大小写）
 * @param systemAdmin 是否系统管理员（全局角色，短路项目级权限）
 */
public record SteadTrackPrincipal(long userId, String username, boolean systemAdmin) {
}
