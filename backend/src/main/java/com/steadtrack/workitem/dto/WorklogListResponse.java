// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * 工时列表响应（设计 §4.4）。
 *
 * @param list          工时明细，按 {@code work_date DESC, id DESC}
 * @param totalHours    工时合计；无记录时为 0
 * @param estimateHours 工作项预估工时，可空
 */
public record WorklogListResponse(
        List<WorklogResponse> list,
        BigDecimal totalHours,
        BigDecimal estimateHours) {
}
