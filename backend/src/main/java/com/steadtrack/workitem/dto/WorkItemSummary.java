// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.time.LocalDate;

/**
 * 子项摘要（{@code GET /work-items/{itemKey}/children} 的 {@code list} 元素）。
 *
 * <p>比 {@link WorkItemResponse} 精简，但保留列表/详情页展示子项所需的核心字段；
 * {@code id / stateId / assigneeId / reporterId / version} 按全局规则序列化为字符串。</p>
 */
public record WorkItemSummary(
        long id,
        String itemKey,
        String projectKey,
        String type,
        String title,
        long stateId,
        String stateName,
        String stateCategory,
        String priority,
        String severity,
        Long assigneeId,
        String assigneeName,
        String assigneeAvatarUrl,
        long reporterId,
        String reporterName,
        LocalDate dueDate,
        long version,
        int childDone,
        int childTotal,
        int childPercent) {
}