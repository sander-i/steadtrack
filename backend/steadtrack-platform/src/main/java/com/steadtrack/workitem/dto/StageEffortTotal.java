// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;

/**
 * 阶段/子集工时小计（仅统计已填值；无有效值为 {@code null}，不伪造 0）。
 *
 * @param estimatedHours     总预估合计（可空）
 * @param actualHours        实际合计（可空）
 * @param missingEstimateCount 已指派但未填预估的记录数
 * @param missingActualCount   已指派但未填实际的记录数
 */
public record StageEffortTotal(
        BigDecimal estimatedHours,
        BigDecimal actualHours,
        int missingEstimateCount,
        int missingActualCount) {

    public static StageEffortTotal empty() {
        return new StageEffortTotal(null, null, 0, 0);
    }
}
