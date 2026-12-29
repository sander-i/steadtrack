// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * 项目权限判定（架构设计 §5.2.2，ADR-05）。
 *
 * <p>命名为 {@code perm}，供 {@code @PreAuthorize("@perm.has(...)")} 使用。
 * 只依赖 {@link ProjectRolePort}，不 import 任何业务模块，避免
 * {@code common → project} 反向依赖。</p>
 *
 * <p>系统管理员（{@code system_admin = true}）对所有项目短路放行。</p>
 */
@Component("perm")
public class PermissionService {

    private final ProjectRolePort projectRolePort;

    public PermissionService(ProjectRolePort projectRolePort) {
        this.projectRolePort = projectRolePort;
    }

    /**
     * 当前用户对 projectKey 是否具备指定动作权限。
     *
     * @return 未登录 {@code false}；系统管理员 {@code true}；否则按项目角色能力集判断
     */
    public boolean has(String projectKey, ProjectPermission action) {
        SteadTrackPrincipal principal = currentPrincipal();
        if (principal == null) {
            return false;
        }
        if (principal.systemAdmin()) {
            return true;
        }
        ProjectRole role = projectRolePort.roleOf(projectKey, principal.userId());
        return role != null && role.allows(action);
    }

    /**
     * 当前用户是否为项目成员（系统管理员视为所有项目成员）。
     */
    public boolean isMember(String projectKey) {
        SteadTrackPrincipal principal = currentPrincipal();
        if (principal == null) {
            return false;
        }
        if (principal.systemAdmin()) {
            return true;
        }
        return projectRolePort.roleOf(projectKey, principal.userId()) != null;
    }

    private static SteadTrackPrincipal currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        return authentication.getPrincipal() instanceof SteadTrackPrincipal principal ? principal : null;
    }
}
