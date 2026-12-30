// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;

/**
 * 修改密码响应：当前设备的新 access token。
 *
 * <p>refresh 令牌不进入响应体，由 {@code Set-Cookie} 重新签发。</p>
 *
 * @param accessToken 新 JWT（{@code token_epoch} 已递增）
 * @param expiresIn   有效期（秒）；前端按 number 使用，故覆盖全局 Long→String
 */
public record PasswordChangeResponse(String accessToken,
        @JsonSerialize(using = RawLongSerializer.class) long expiresIn) {
}
