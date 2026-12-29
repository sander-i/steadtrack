// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

/**
 * 项目角色查询端口（架构设计 §4.2、§5.2.2）。
 *
 * <p>接口放在 {@code common.security}，实现由 {@code project} 模块提供，避免
 * {@code common} 反向依赖业务模块。M0 不缓存，每次主键点查（架构设计 §5.2.3）。</p>
 */
public interface ProjectRolePort {

    /**
     * 查询用户在指定项目中的角色。
     *
     * @param projectKey 项目 key
     * @param userId     用户 ID
     * @return 项目角色；非成员、项目不存在或已软删时返回 {@code null}
     */
    ProjectRole roleOf(String projectKey, long userId);
}
