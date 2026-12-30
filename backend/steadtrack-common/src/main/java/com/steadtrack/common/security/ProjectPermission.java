// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

/**
 * 项目级动作权限（架构设计 §5.2.1，需求 §5 角色能力表）。
 *
 * <p>权限只描述「动作」，具体能否执行由 {@link ProjectRole#allows(ProjectPermission)} 与
 * {@link PermissionService} 判定。系统管理员短路为全部允许。</p>
 */
public enum ProjectPermission {

    /** 查看项目与项目内数据。 */
    VIEW,

    /** 创建任务。 */
    CREATE_ITEM,

    /** 编辑任意任务。 */
    EDIT_ANY,

    /** 编辑自己创建/负责的任务。 */
    EDIT_OWN,

    /**
     * 提交 BUG 验收结论（STEADTRACK-20）：项目角色 MEMBER 及以上。
     *
     * <p>与 EDIT_OWN 分开：验证人不一定是工作项负责人；四眼原则要求
     * 修复人不能自验，由服务层按项目策略二次判定。</p>
     */
    VERIFY_ITEM,

    /** 删除任务（软删）。 */
    DELETE_ITEM,

    /** 修改项目基本信息、归档项目。 */
    MANAGE_PROJECT,

    /** 邀请/移除成员、修改成员角色。 */
    MANAGE_MEMBER,

    /** 增删改状态配置。 */
    CONFIG_STATE,

    /**
     * 增删改迭代与里程碑。
     *
     * <p>与 {@link #CONFIG_STATE} 分开：迭代/里程碑是交付节奏配置，不是工作流配置，
     * 合并会让 MEMBER 间接获得状态配置能力（设计 §2 D-9）。</p>
     */
    MANAGE_ITERATION,

    /** 导出报表。 */
    EXPORT
}
