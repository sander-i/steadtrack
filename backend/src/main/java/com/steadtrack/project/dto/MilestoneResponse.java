// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * 里程碑响应（设计 §4.4）。
 *
 * @param id          里程碑 ID（序列化为字符串）
 * @param name        名称
 * @param description 描述
 * @param dueDate     目标日期
 * @param reached     是否达成
 * @param reachedAt   达成时间；未达成时为 null
 * @param sort        排序（JSON 数字）
 * @param itemTotal   未删除工作项数（JSON 数字）
 * @param itemDone    未删除且处于 done 类别的工作项数（JSON 数字）
 * @param createdAt   创建时间
 * @param updatedAt   更新时间
 */
public record MilestoneResponse(
        long id,
        String name,
        String description,
        LocalDate dueDate,
        boolean reached,
        OffsetDateTime reachedAt,
        int sort,
        int itemTotal,
        int itemDone,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
