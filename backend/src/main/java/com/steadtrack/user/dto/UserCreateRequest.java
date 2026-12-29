// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 创建用户（管理员）。
 *
 * @param username    登录名
 * @param displayName 昵称
 * @param email       邮箱，可空
 * @param password    初始密码（明文，服务端 BCrypt）
 * @param systemAdmin 是否系统管理员
 */
public record UserCreateRequest(
        @NotBlank(message = "用户名不能为空")
        @Size(min = 3, max = 64, message = "用户名长度需在 3–64 之间")
        @Pattern(regexp = "^[A-Za-z0-9._-]+$", message = "用户名只允许字母、数字、点、下划线、连字符")
        String username,

        @NotBlank(message = "昵称不能为空")
        @Size(max = 64, message = "昵称过长")
        String displayName,

        @Email(message = "邮箱格式非法")
        @Size(max = 128, message = "邮箱过长")
        String email,

        @NotBlank(message = "密码不能为空")
        @Size(min = 8, max = 128, message = "密码长度需在 8–128 之间")
        String password,

        Boolean systemAdmin) {
}
