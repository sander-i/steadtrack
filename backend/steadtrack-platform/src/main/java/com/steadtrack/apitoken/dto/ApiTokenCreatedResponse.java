// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.dto;

/**
 * 创建令牌的响应：明文 {@code token} 只在此刻返回一次，之后不可再获取。
 *
 * @param token    明文令牌（形如 {@code steadtrack_pat_xxx}）
 * @param apiToken 令牌元数据
 */
public record ApiTokenCreatedResponse(String token, ApiTokenResponse apiToken) {
}
