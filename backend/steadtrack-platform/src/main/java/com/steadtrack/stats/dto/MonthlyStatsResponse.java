// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.util.List;

/**
 * 月度报表响应（FR-STAT-01/03/05）。
 *
 * @param projectKey  指定项目 key；「全部项目」为 null
 * @param from        起始月 YYYY-MM
 * @param to          结束月 YYYY-MM
 * @param calcVersion 口径版本
 * @param months      区间内每一个月（含无数据月份，补 0）
 * @param totals      区间合计
 */
public record MonthlyStatsResponse(String projectKey, String from, String to, int calcVersion,
        List<MonthStats> months, MonthlyTotals totals) {
}