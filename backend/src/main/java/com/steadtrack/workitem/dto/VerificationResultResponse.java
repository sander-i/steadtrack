// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 提交验收后的响应：更新后的工作项 + 本次验证记录。
 */
public record VerificationResultResponse(
        WorkItemResponse item,
        VerificationResponse verification) {
}
