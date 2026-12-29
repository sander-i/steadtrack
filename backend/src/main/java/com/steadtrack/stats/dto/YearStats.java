// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.util.Map;

/**
 * 单年统计行；值为该年 12 个月 {@code stat_daily} 之和（FR-STAT-02 构造上一致）。
 */
public record YearStats(int year, int newCnt, int doneCnt, Map<String, Integer> doneByType) {
}