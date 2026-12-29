// SPDX-License-Identifier: MIT
package com.steadtrack.user.api;

/**
 * 认证所需的用户快照（不含密码以外的敏感字段，但含哈希以支持 BCrypt 校验）。
 *
 * @param id            用户 ID
 * @param username      登录名
 * @param passwordHash  BCrypt 哈希
 * @param displayName   昵称
 * @param email         邮箱
 * @param avatarUrl     头像
 * @param active        是否可登录（ACTIVE 且未删除）
 * @param systemAdmin   系统管理员
 * @param tokenEpoch    令牌纪元
 */
public record UserAuthSnapshot(long id, String username, String passwordHash, String displayName,
        String email, String avatarUrl, boolean active, boolean systemAdmin, int tokenEpoch) {
}
