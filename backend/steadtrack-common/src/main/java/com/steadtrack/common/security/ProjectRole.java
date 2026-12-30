// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 项目内角色（{@code project_member.role}，架构设计 §5.2.1）。
 *
 * <p>角色携带能力集，避免权限判断散落成 if。取值与数据库 CHECK 约束一致：
 * {@code ADMIN / OWNER / MEMBER / VIEWER}。</p>
 *
 * <p>系统管理员是全局标记（{@code app_user.system_admin}），不落 {@code project_member}；
 * 权限判定时由 {@link PermissionService} 短路为全部允许。</p>
 */
public enum ProjectRole {

    /** 项目管理员：全部能力。 */
    ADMIN(EnumSet.allOf(ProjectPermission.class)),

    /** 项目负责人：除系统管理外与管理员同权（需求 §5 表格）。 */
    OWNER(EnumSet.of(
            ProjectPermission.VIEW,
            ProjectPermission.CREATE_ITEM,
            ProjectPermission.EDIT_ANY,
            ProjectPermission.EDIT_OWN,
            ProjectPermission.VERIFY_ITEM,
            ProjectPermission.DELETE_ITEM,
            ProjectPermission.MANAGE_PROJECT,
            ProjectPermission.MANAGE_MEMBER,
            ProjectPermission.CONFIG_STATE,
            ProjectPermission.MANAGE_ITERATION,
            ProjectPermission.EXPORT)),

    /** 成员：建/改自己的任务、查看、导出。 */
    MEMBER(EnumSet.of(
            ProjectPermission.VIEW,
            ProjectPermission.CREATE_ITEM,
            ProjectPermission.EDIT_OWN,
            ProjectPermission.VERIFY_ITEM,
            ProjectPermission.EXPORT)),

    /** 只读：查看与导出。 */
    VIEWER(EnumSet.of(
            ProjectPermission.VIEW,
            ProjectPermission.EXPORT));

    private final Set<ProjectPermission> permissions;

    ProjectRole(Set<ProjectPermission> permissions) {
        this.permissions = Collections.unmodifiableSet(permissions);
    }

    /**
     * 判断该角色是否具备某个动作权限。
     */
    public boolean allows(ProjectPermission permission) {
        return permission != null && permissions.contains(permission);
    }
}
