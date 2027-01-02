// SPDX-License-Identifier: MIT
package com.steadtrack.project.api;

import java.util.Collection;
import java.util.Map;

/**
 * 工作项计数端口：由 {@code workitem} 模块提供只读实现，避免 {@code project}
 * 反向依赖 {@code workitem}（架构设计 §4.1）。
 *
 * <p>口径：</p>
 * <ul>
 *   <li>{@link #countByStateId} / {@link #stateItemCounts}：<b>包含软删</b>工作项，
 *       与 3023「状态仍被工作项引用不可删除」的校验口径一致；</li>
 *   <li>{@link #countsByProjectIds}：项目列表/详情计数，工作项数只统计未删除，
 *       完成数再限定 {@code workflow_state.category = 'done'}。</li>
 *   <li>{@link #countsByIterationIds} / {@link #countsByMilestoneIds}：迭代/里程碑
 *       进度计数，口径同 {@link #countsByProjectIds}（只统计未删除）。</li>
 * </ul>
 */
public interface WorkItemStatsPort {

    /**
     * 引用指定状态的工作项数（含软删）。
     */
    long countByStateId(long stateId);

    /**
     * 项目内各状态的工作项引用数（含软删）。
     *
     * @return stateId → 引用数；没有引用时返回空 Map
     */
    Map<Long, Long> stateItemCounts(long projectId);

    /**
     * 批量查询项目的工作项计数（一条 SQL，避免列表 N+1）。
     *
     * @return projectId → 计数；无工作项的项目不出现在 Map 中
     */
    Map<Long, ProjectItemCounts> countsByProjectIds(Collection<Long> projectIds);

    /**
     * 各迭代的工作项计数（未删除）。
     *
     * @return iterationId → 计数；无工作项的迭代不出现在 Map 中
     */
    Map<Long, ProjectItemCounts> countsByIterationIds(Collection<Long> iterationIds);

    /**
     * 各里程碑的工作项计数（未删除）。
     *
     * @return milestoneId → 计数；无工作项的里程碑不出现在 Map 中
     */
    Map<Long, ProjectItemCounts> countsByMilestoneIds(Collection<Long> milestoneIds);

    /**
     * 项目工作项计数。
     *
     * @param itemCount     未删除工作项数
     * @param doneItemCount 未删除且处于 done 类别的工作项数
     */
    record ProjectItemCounts(int itemCount, int doneItemCount) {
    }
}