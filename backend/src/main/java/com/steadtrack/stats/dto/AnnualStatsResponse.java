// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.util.List;

/**
 * 年度报表响应（FR-STAT-02）：固定返回 year-4..year 共 5 年，无数据年份补 0。
 */
public record AnnualStatsResponse(String projectKey, int year, int calcVersion,
        List<YearStats> years, AnnualTotals totals) {
}