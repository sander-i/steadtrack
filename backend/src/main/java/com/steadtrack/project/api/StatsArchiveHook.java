// SPDX-License-Identifier: MIT
package com.steadtrack.project.api;

/**
 * 项目归档前置钩子：归档动作会先调用本接口，再置 {@code ARCHIVED}（评审决策 D-07）。
 *
 * <p>P2 阶段使用空实现；P5 统计子系统提供真实实现（区间表 + 日快照最终重建）。
 * 接口放在 {@code project.api}，便于 {@code stats} 模块实现，且不产生反向依赖。</p>
 */
public interface StatsArchiveHook {

    /**
     * 对项目执行一次最终统计重建（归档前）。
     *
     * @param projectId  项目 ID
     * @param projectKey 项目 key（日志/定位用）
     */
    void rebuildBeforeArchive(long projectId, String projectKey);
}
