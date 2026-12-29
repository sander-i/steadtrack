// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 自助修改密码（{@code PATCH /me/password}）。
 *
 * @param currentPassword 当前密码（用于确认本人操作）
 * @param newPassword     新密码（8–128 位）
 */
public record PasswordChangeRequest(
        @NotBlank(message = "请输入当前密码") String currentPassword,
        @NotBlank(message = "请输入新密码")
        @Size(min = 8, max = 128, message = "密码长度需在 8–128 之间") String newPassword) {
}
