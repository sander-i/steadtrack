package com.steadtrack.common.security;

import java.util.Optional;

/**
 * 项目基础标识与角色查询端口（解耦集成治理层与 {@code project} 业务模块）。
 */
public interface ProjectIdentityPort {

    /**
     * 项目只读引用视图。
     *
     * @param id 项目 ID
     * @param key 项目 Key
     * @param name 项目名称
     * @param archived 是否已归档
     */
    record ProjectRef(long id, String key, String name, boolean archived) {
    }

    /**
     * 按项目 Key 查询活跃（未删除）项目。
     *
     * @param projectKey 项目 Key
     * @return 项目引用（不存在或已软删则为空）
     */
    Optional<ProjectRef> findActiveByKey(String projectKey);

    /**
     * 按项目 ID 查询活跃（未删除）项目。
     *
     * @param projectId 项目 ID
     * @return 项目引用（不存在或已软删则为空）
     */
    Optional<ProjectRef> findActiveById(long projectId);

    /**
     * 查询指定用户在项目 ID 下的项目角色。
     *
     * @param projectId 项目 ID
     * @param userId 用户 ID
     * @return 项目角色；非成员返回 {@code null}
     */
    ProjectRole roleOfProjectId(long projectId, long userId);
}
