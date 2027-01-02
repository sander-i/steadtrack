// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 邀请项目成员（FR-PROJ-02）。
 *
 * @param userId 被邀请用户 ID
 * @param role   项目角色：ADMIN / OWNER / MEMBER / VIEWER（大小写不敏感，服务端归一为大写）
 */
public record MemberInviteRequest(
        @NotNull(message = "userId 不能为空") Long userId,

        @NotNull(message = "role 不能为空") String role) {
}
