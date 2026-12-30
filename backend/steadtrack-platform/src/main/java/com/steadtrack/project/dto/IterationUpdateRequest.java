// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/**
 * 更新迭代（PATCH）。所有字段可空，null 表示不改。
 *
 * <p>与 {@code StateUpdateRequest} 保持同一语义：PATCH 只改出现的字段。
 * 清空 {@code goal} 请传空字符串（服务层 trim 后存 NULL）。</p>
 *
 * @param name      新名称
 * @param goal      新目标
 * @param status    新状态；切到 ACTIVE 时校验项目内唯一（3015）
 * @param startDate 新开始日期
 * @param endDate   新结束日期
 * @param sort      新排序
 */
public record IterationUpdateRequest(
        @Size(max = 64, message = "迭代名称过长") String name,

        @Size(max = 512, message = "迭代目标过长") String goal,

        String status,

        LocalDate startDate,

        LocalDate endDate,

        Integer sort) {
}
