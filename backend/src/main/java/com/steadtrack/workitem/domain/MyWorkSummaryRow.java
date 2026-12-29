// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 工作台摘要查询行：待处理 / 逾期 / 今日到期（均只统计未完成工作项）。
 */
@Getter
@Setter
public class MyWorkSummaryRow {

    private Long pending;

    private Long overdue;

    private Long dueToday;
}
