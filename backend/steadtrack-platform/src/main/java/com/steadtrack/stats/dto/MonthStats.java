// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 单月统计行。
 *
 * @param month            月份 YYYY-MM
 * @param byType           当月完成次数（stat_daily.done_cnt 按类求和），三个键恒存在
 * @param newCnt           当月新增
 * @param doneCnt          当月完成次数（重开再完成计多次）
 * @param doneItemCnt      当月去重完成项数（区间表现算，完成率分子）
 * @param openingCnt       期初未完成（上月最后一天日终 open_cnt）
 * @param doneRate         完成率，上限 1.0；分母 0 → null
 * @param reopenCnt        当月重开次数
 * @param canceledCnt      当月取消次数
 * @param avgCycleHours    当月平均周期（日快照周期合计/次数）
 * @param medianCycleHours 当月周期中位数（按最终完成现算）
 * @param overdueCnt       当月日终逾期数之和
 */
public record MonthStats(String month, Map<String, Integer> byType, int newCnt, int doneCnt,
        int doneItemCnt, int openingCnt, BigDecimal doneRate, int reopenCnt, int canceledCnt,
        BigDecimal avgCycleHours, BigDecimal medianCycleHours, int overdueCnt) {
}