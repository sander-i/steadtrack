// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * 迭代响应（设计 §4.4）。
 *
 * @param id        迭代 ID（序列化为字符串）
 * @param name      名称
 * @param goal      目标
 * @param status    PLANNED / ACTIVE / COMPLETED
 * @param startDate 开始日期
 * @param endDate   结束日期
 * @param sort      排序（JSON 数字）
 * @param itemTotal 未删除工作项数（JSON 数字）
 * @param itemDone  未删除且处于 done 类别的工作项数（JSON 数字）
 * @param createdAt 创建时间
 * @param updatedAt 更新时间
 */
public record IterationResponse(
        long id,
        String name,
        String goal,
        String status,
        LocalDate startDate,
        LocalDate endDate,
        int sort,
        int itemTotal,
        int itemDone,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
