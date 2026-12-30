// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 提交 BUG 验收结论（POST /work-items/{itemKey}/verification）。
 *
 * @param conclusion PASS（通过 → 已完成）/ FAIL（不通过 → 打回进行中）
 * @param environment 验证环境，可空，≤128
 * @param version     验证版本 / 构建号，可空，≤64
 * @param note        验证备注；打回原因建议填写，可空，≤2000
 * @param evidenceUrl 证据链接，可空，仅允许 http/https，≤1000
 */
public record VerificationCreateRequest(
        String conclusion,
        String environment,
        String version,
        String note,
        String evidenceUrl) {
}
