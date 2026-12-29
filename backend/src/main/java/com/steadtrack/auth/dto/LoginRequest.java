// SPDX-License-Identifier: MIT
package com.steadtrack.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 登录请求。
 *
 * @param username 登录名
 * @param password 明文密码（仅传输，服务端只存 BCrypt）
 */
public record LoginRequest(
        @NotBlank(message = "用户名不能为空")
        @Size(max = 64, message = "用户名过长")
        String username,

        @NotBlank(message = "密码不能为空")
        @Size(max = 128, message = "密码过长")
        String password) {
}
