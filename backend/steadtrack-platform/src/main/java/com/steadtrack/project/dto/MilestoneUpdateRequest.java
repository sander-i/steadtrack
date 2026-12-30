// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/**
 * 更新里程碑（PATCH）。所有字段可空，null 表示不改。
 *
 * <p>{@code reached} 为 true 时服务端写 {@code reached_at = now()}，
 * 为 false 时清空，保证与数据库 {@code ck_milestone_reached} 一致。</p>
 *
 * @param name        新名称
 * @param description 新描述
 * @param dueDate     新目标日期
 * @param reached     是否达成
 * @param sort        新排序
 */
public record MilestoneUpdateRequest(
        @Size(max = 64, message = "里程碑名称过长") String name,

        @Size(max = 512, message = "里程碑描述过长") String description,

        LocalDate dueDate,

        Boolean reached,

        Integer sort) {
}
