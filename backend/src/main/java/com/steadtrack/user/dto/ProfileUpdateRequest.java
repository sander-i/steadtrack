// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;

/**
 * 个人资料更新（{@code PATCH /me}）：字段可空，null 表示不改。
 *
 * @param displayName 昵称
 * @param avatarUrl   头像 URL
 * @param email       邮箱
 */
public record ProfileUpdateRequest(
        @Size(max = 64, message = "昵称过长") String displayName,
        @Size(max = 512, message = "头像 URL 过长") String avatarUrl,
        @Email(message = "邮箱格式非法") @Size(max = 128, message = "邮箱过长") String email) {
}
