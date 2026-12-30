// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 工作台摘要（M6 / 设计 §7.1）。
 *
 * <p>只统计「指派给我且未完成」的工作项；已归档项目不参与。</p>
 *
 * @param pending  待处理（未完成）
 * @param overdue  其中已逾期
 * @param dueToday 其中今天到期
 */
public record MyWorkSummaryResponse(int pending, int overdue, int dueToday) {
}
