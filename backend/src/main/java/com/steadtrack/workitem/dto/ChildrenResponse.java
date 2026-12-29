// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 子项列表响应（FR-ITEM-05 / STEADTRACK-18）。
 *
 * @param parentKey  父项编号
 * @param parentType 父项类型（成功挂载时恒为 REQUIREMENT）
 * @param depth      父项自身层级（根 = 1）
 * @param maxDepth   允许的最大层级（{@code steadtrack.workitem.max-depth}，默认 5）
 * @param progress   子项完成进度（done / total / percent，按直接子项统计）
 * @param list       未删除的直接子项
 */
public record ChildrenResponse(
        String parentKey,
        String parentType,
        int depth,
        int maxDepth,
        ChildProgress progress,
        java.util.List<WorkItemSummary> list) {

    /**
     * 子项进度：percent = round(done * 100 / total)，total 为 0 时 percent 为 0。
     */
    public record ChildProgress(int done, int total, int percent) {
    }
}