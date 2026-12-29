// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.util.List;

/**
 * 工时统计响应（STEADTRACK-25）：按所选项目范围与自然年汇总工时，
 * 数据实时取自 {@code worklog}，不依赖 {@code stat_daily} 快照。
 */
public record WorklogStatsResponse(String projectKey, int year, int calcVersion,
        WorklogTotals totals, List<WorklogMonthStats> months,
        List<WorklogUserStats> byUser, List<WorklogProjectStats> byProject) {
}
