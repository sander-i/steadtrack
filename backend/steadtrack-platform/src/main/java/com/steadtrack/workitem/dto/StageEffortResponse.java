// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.util.List;

/**
 * 需求阶段工时查询响应（GET /api/v1/work-items/{itemKey}/stage-efforts）。
 *
 * @param itemKey 工作项编号
 * @param stages  固定 7 阶段，顺序固定
 * @param totals  需求级合计（开发含自测且自测不重复计入）
 */
public record StageEffortResponse(
        String itemKey,
        List<StageEffortStageResponse> stages,
        StageEffortTopTotals totals) {
}
