// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.math.BigDecimal;

/**
 * 年度合计：newCnt/doneCnt 为请求年份 12 个月之和；完成项数与完成率按该年区间表现算。
 */
public record AnnualTotals(int year, int newCnt, int doneCnt, int doneItemCnt,
        BigDecimal doneRate) {
}