// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

/**
 * 月度区间合计（完成项数按整个区间去重，不是各月相加）。
 */
public record MonthlyTotals(int newCnt, int doneCnt, int doneItemCnt) {
}