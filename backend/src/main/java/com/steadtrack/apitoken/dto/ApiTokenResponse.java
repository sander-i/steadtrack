// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * API 令牌视图（不含明文）。
 *
 * @param id          令牌 ID
 * @param name        用途名称
 * @param tokenPrefix 展示前缀
 * @param scopes      权限范围码
 * @param expiresAt   过期时间；为空表示不过期
 * @param lastUsedAt  最近使用时间
 * @param revokedAt   吊销时间；非空表示已失效
 * @param createdAt   创建时间
 */
public record ApiTokenResponse(UUID id, String name, String tokenPrefix, List<String> scopes,
        OffsetDateTime expiresAt, OffsetDateTime lastUsedAt, OffsetDateTime revokedAt,
        OffsetDateTime createdAt) {
}
