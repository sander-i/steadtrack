// SPDX-License-Identifier: MIT
package com.steadtrack.project.api;

import java.util.List;

/**
 * 统计模块的项目查询端口（P5）：由 {@code project} 模块实现，{@code stats} 消费。
 *
 * <p>统计接口需要「项目范围」与项目名称，但 {@code stats} 不直接 JOIN
 * {@code project}/{@code project_member} 做权限（架构设计 §4.1 模块边界）。
 * 权限判定仍由调用方通过 {@code PermissionService} 完成，本端口只做只读查询。</p>
 */
public interface StatsProjectPort {

    /**
     * 可参与「全部项目」统计的 ACTIVE 项目（未删除）。
     *
     * <p>系统管理员返回全部 ACTIVE 项目；普通用户只返回自己参与
     * （{@code project_member}）的 ACTIVE 项目。归档项目不参与。</p>
     *
     * @param userId      当前用户 ID（{@code systemAdmin=true} 时忽略）
     * @param systemAdmin 是否系统管理员
     * @return 按项目 ID 升序；无结果返回空列表
     */
    List<ProjectRef> activeProjectsFor(long userId, boolean systemAdmin);

    /**
     * 按 key 查询未删除项目（包含归档项目）。
     *
     * @return 项目不存在或已软删时返回 {@code null}
     */
    ProjectRef findByKey(String key);

    /**
     * 统计用的项目引用（只读快照）。
     *
     * @param id     项目 ID
     * @param key    项目 key
     * @param name   项目名称
     * @param status ACTIVE / ARCHIVED
     */
    record ProjectRef(long id, String key, String name, String status) {
    }
}