// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 迭代/里程碑工作项计数行（{@code group by iteration_id / milestone_id}，只统计未删除）。
 *
 * <p>两个维度字段互斥：按迭代聚合时只有 {@code iterationId} 有值，按里程碑聚合时
 * 只有 {@code milestoneId} 有值。分开映射到同一行类型，避免为两个同形查询各建一个类。</p>
 */
@Getter
@Setter
public class GroupItemCountRow {

    private Long iterationId;

    private Long milestoneId;

    private Long itemCount;

    private Long doneItemCount;
}
