// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;

/**
 * 项目级 BUG 验收统计（STEADTRACK-20）。
 *
 * @param total            验证总次数（JSON 数字）
 * @param passed           通过次数
 * @param failed           不通过次数
 * @param passRate         通过率 0–100，保留 2 位小数；无记录为 null
 * @param avgDurationHours 平均验收时长（小时），保留 2 位小数；无记录为 null
 */
public record VerificationStatsResponse(
        long total,
        long passed,
        long failed,
        BigDecimal passRate,
        BigDecimal avgDurationHours) {
}
