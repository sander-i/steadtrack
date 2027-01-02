// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.util.List;

/**
 * 周期报表响应（FR-STAT-04/05）。
 */
public record CycleStatsResponse(String projectKey, String from, String to, int calcVersion,
        List<TypeCycle> types, CycleSummary overall, ReopenStats reopens) {
}