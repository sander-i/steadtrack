// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import java.time.OffsetDateTime;

/**
 * 用户响应。
 *
 * @param id          用户 ID
 * @param username    登录名
 * @param displayName 昵称
 * @param email       邮箱
 * @param avatarUrl   头像
 * @param status      账号状态
 * @param systemAdmin 系统管理员
 * @param lastLoginAt 最近登录时间
 * @param createdAt   创建时间
 */
public record UserResponse(long id, String username, String displayName, String email,
        String avatarUrl, String status, boolean systemAdmin, OffsetDateTime lastLoginAt,
        OffsetDateTime createdAt) {
}
