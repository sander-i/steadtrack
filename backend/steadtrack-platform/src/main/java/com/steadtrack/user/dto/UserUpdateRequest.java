// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;

/**
 * 更新用户（管理员）：所有字段可空，null 表示不改。
 *
 * <p>{@code status} 取值 ACTIVE / DISABLED；{@code password} 非空即重置密码。</p>
 *
 * @param displayName 昵称
 * @param email       邮箱
 * @param status      账号状态
 * @param password    新密码（重置）
 * @param systemAdmin 系统管理员标记
 */
public record UserUpdateRequest(
        @Size(max = 64, message = "昵称过长") String displayName,
        @Email(message = "邮箱格式非法") @Size(max = 128, message = "邮箱过长") String email,
        String status,
        @Size(min = 8, max = 128, message = "密码长度需在 8–128 之间") String password,
        Boolean systemAdmin) {
}
