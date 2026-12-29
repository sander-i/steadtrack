// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/**
 * 新建里程碑（设计 §4.4）。
 *
 * <p>里程碑没有状态枚举，只有 {@code reached} 布尔；新建时固定为未达成，
 * 达成时间由 PATCH 切换 {@code reached} 时服务端写入。</p>
 *
 * @param name        里程碑名称，项目内唯一，1–64 字符
 * @param description 描述，可空，≤512 字符
 * @param dueDate     目标日期，可空
 * @param sort        排序，可空（缺省 0）
 */
public record MilestoneCreateRequest(
        @NotBlank(message = "里程碑名称不能为空")
        @Size(max = 64, message = "里程碑名称过长")
        String name,

        @Size(max = 512, message = "里程碑描述过长") String description,

        LocalDate dueDate,

        Integer sort) {
}
