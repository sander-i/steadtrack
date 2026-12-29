// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;

/**
 * 需求级阶段工时合计（按开发含自测口径计算，自测不重复计入）。
 *
 * @param estimatedHours               需求总预估（可空）
 * @param actualHours                  需求总实际（可空）
 * @param missingEstimateCount         全部有效记录中未填预估数量
 * @param missingActualCount           全部有效记录中未填实际数量
 * @param developmentEffectiveTotals   开发统计工时 = 开发 + 自测
 * @param humanTotals                  人工记录合计
 * @param aiTotals                     AI 记录合计
 */
public record StageEffortTopTotals(
        BigDecimal estimatedHours,
        BigDecimal actualHours,
        int missingEstimateCount,
        int missingActualCount,
        StageEffortTotal developmentEffectiveTotals,
        StageEffortTotal humanTotals,
        StageEffortTotal aiTotals) {
}
