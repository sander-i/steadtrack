// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.time.OffsetDateTime;

/**
 * 项目成员响应（含用户摘要，前端契约字段名为 {@code userId}）。
 *
 * @param userId      用户 ID（序列化为字符串）
 * @param username    登录名
 * @param displayName 昵称
 * @param avatarUrl   头像 URL
 * @param role        项目角色
 * @param joinedAt    加入时间
 */
public record MemberResponse(
        long userId,
        String username,
        String displayName,
        String avatarUrl,
        String role,
        OffsetDateTime joinedAt) {
}
