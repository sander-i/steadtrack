// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 迭代响应（设计 §4.4 + V33 七阶段/基线/关联工作项）。
 *
 * @param id          迭代 ID（序列化为字符串）
 * @param name        名称
 * @param goal        目标
 * @param status      七阶段代码之一
 * @param statusLabel 阶段中文标签
 * @param baseBranch  基线分支，可空
 * @param baseSha     基线分支 HEAD 快照，可空
 * @param startDate   开始日期
 * @param endDate     结束日期
 * @param sort        排序（JSON 数字）
 * @param itemTotal   未删除关联工作项数（JSON 数字）
 * @param itemDone    未删除且处于 done 类别的关联工作项数（JSON 数字）
 * @param items       挂载工作项摘要
 * @param createdAt   创建时间
 * @param updatedAt   更新时间
 */
public record IterationResponse(
        long id,
        String name,
        String goal,
        String status,
        String statusLabel,
        String baseBranch,
        String baseSha,
        LocalDate startDate,
        LocalDate endDate,
        int sort,
        int itemTotal,
        int itemDone,
        List<IterationWorkItemSummary> items,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
