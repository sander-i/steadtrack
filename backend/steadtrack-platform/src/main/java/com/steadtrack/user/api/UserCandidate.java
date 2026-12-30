// SPDX-License-Identifier: MIT
package com.steadtrack.user.api;

/**
 * 邀请成员候选用户（只暴露选择器所需字段）。
 *
 * @param userId      用户 ID
 * @param username    登录名
 * @param displayName 昵称
 * @param avatarUrl   头像 URL
 */
public record UserCandidate(long userId, String username, String displayName, String avatarUrl) {
}
