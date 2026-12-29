// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

/**
 * 当前用户在某项目中的角色（架构设计 §7.2 前端路由守卫用）。
 *
 * @param role ADMIN / OWNER / MEMBER / VIEWER；系统管理员恒为 ADMIN
 */
public record MyRoleResponse(String role) {
}
