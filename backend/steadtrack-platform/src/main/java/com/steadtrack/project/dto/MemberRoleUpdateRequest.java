// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 修改成员角色（FR-PROJ-02）。
 *
 * @param role 新角色：ADMIN / OWNER / MEMBER / VIEWER
 */
public record MemberRoleUpdateRequest(
        @NotBlank(message = "role 不能为空") String role) {
}
