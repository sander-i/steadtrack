// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * 工作项响应（前端已确认契约，字段名固定）。
 *
 * <p>{@code id / seq / stateId / assigneeId / reporterId / version} 为
 * {@code long/Long}，按全局 Jackson 规则序列化为字符串；{@code estimateHours}
 * 用 {@link BigDecimal}，保持 JSON 数字；{@code labels} 输出数组（null 视为空数组）。</p>
 */
public record WorkItemResponse(
        long id,
        String itemKey,
        String projectKey,
        String projectName,
        long seq,
        String type,
        String title,
        String description,
        long stateId,
        String stateName,
        String stateCategory,
        boolean stateVerification,
        String priority,
        String severity,
        Long assigneeId,
        String assigneeName,
        String assigneeAvatarUrl,
        Long iterationId,
        String iterationName,
        Long milestoneId,
        String milestoneName,
        long reporterId,
        String reporterName,
        String module,
        String[] labels,
        BigDecimal estimateHours,
        LocalDate startDate,
        LocalDate dueDate,
        String affectedScope,
        String fixVersion,
        long version,
        OffsetDateTime closedAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        OffsetDateTime deletedAt,
        Long parentId,
        String parentKey,
        String parentTitle,
        java.util.List<ParentChainNode> parentChain,
        int childDone,
        int childTotal,
        int childPercent,
        int commentCount,
        BigDecimal worklogHours) {
}