// SPDX-License-Identifier: MIT
package com.steadtrack.auth.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;

/**
 * 登录/刷新成功响应（refresh 令牌不出现在 body，只走 httpOnly Cookie）。
 *
 * @param accessToken JWT
 * @param expiresIn   access token 有效期（秒）；前端按 number 使用，故覆盖全局 Long→String
 * @param user        当前用户摘要
 */
public record TokenResponse(String accessToken,
        @JsonSerialize(using = RawLongSerializer.class) long expiresIn, AuthUserView user) {
}
