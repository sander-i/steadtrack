// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.util.List;

/**
 * 单个阶段分组响应。
 *
 * @param stage           阶段枚举
 * @param label           中文标签
 * @param rollupIncludes  汇总时额外并入本阶段的阶段（仅 DEVELOPMENT 为 ["SELF_TEST"]）
 * @param rolledInto      本阶段被并入的阶段（仅 SELF_TEST 为 "DEVELOPMENT"）
 * @param records         全部有效记录（人工 + AI；AI 在前）
 * @param totals          本阶段小计（开发自身，不含自测）
 * @param effectiveTotals 开发统计工时（仅 DEVELOPMENT 有值；开发 + 自测）
 * @param humanTotals     本阶段人工小计
 * @param aiTotals        本阶段 AI 小计
 */
public record StageEffortStageResponse(
        String stage,
        String label,
        List<String> rollupIncludes,
        String rolledInto,
        List<StageEffortRecordResponse> records,
        StageEffortTotal totals,
        StageEffortTotal effectiveTotals,
        StageEffortTotal humanTotals,
        StageEffortTotal aiTotals) {
}
