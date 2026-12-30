// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/**
 * 新建迭代（设计 §4.4）。
 *
 * @param name      迭代名称，项目内唯一，1–64 字符
 * @param goal      迭代目标，可空，≤512 字符
 * @param status    状态，可空（缺省 PLANNED）；只允许 PLANNED / ACTIVE / COMPLETED
 * @param startDate 开始日期，可空
 * @param endDate   结束日期，可空；与开始日期同时存在时不得早于开始日期
 * @param sort      排序，可空（缺省 0）
 */
public record IterationCreateRequest(
        @NotBlank(message = "迭代名称不能为空")
        @Size(max = 64, message = "迭代名称过长")
        String name,

        @Size(max = 512, message = "迭代目标过长") String goal,

        String status,

        LocalDate startDate,

        LocalDate endDate,

        Integer sort) {
}
