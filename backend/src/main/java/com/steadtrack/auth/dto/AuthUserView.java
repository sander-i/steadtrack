// SPDX-License-Identifier: MIT
package com.steadtrack.auth.dto;

/**
 * 认证响应中的用户摘要。
 *
 * @param id          用户 ID
 * @param username    登录名
 * @param displayName 昵称
 * @param email       邮箱
 * @param avatarUrl   头像
 * @param systemAdmin 是否系统管理员
 */
public record AuthUserView(long id, String username, String displayName, String email,
        String avatarUrl, boolean systemAdmin) {
}
