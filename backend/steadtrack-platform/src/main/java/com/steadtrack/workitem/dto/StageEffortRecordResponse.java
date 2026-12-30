// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 阶段工时记录响应（单条人工记录或单条 AI 聚合记录）。
 *
 * <p>ID/用户 ID/任务 ID/版本号按全局 Jackson 规则序列化为字符串；工时字段保持
 * JSON 数字，未填为 {@code null}（不伪造 0）。</p>
 *
 * @param id                 记录 ID
 * @param assigneeType       HUMAN / AI
 * @param userId             人工成员 ID；AI 行为 null
 * @param userName           人工成员昵称
 * @param executorName       AI 执行器/模型展示名；人工行通常为 null
 * @param baseEstimatedHours 基础预估（可空）
 * @param bufferHours        修复/返工缓冲（可空）
 * @param estimatedHours     总预估 = 基础 + 缓冲（可空）
 * @param actualHours        实际工时（可空）
 * @param source             MANUAL / AI_AUTO
 * @param aiJobId            最近关联 AI 任务 ID（可空，无外键）
 * @param note               备注（可空）
 * @param editable           当前请求人是否可编辑本条（AI 恒为 false）
 * @param version            记录版本（If-Match 用）
 * @param createdAt          创建时间
 * @param updatedAt          最后更新时间
 */
public record StageEffortRecordResponse(
        long id,
        String assigneeType,
        Long userId,
        String userName,
        String executorName,
        BigDecimal baseEstimatedHours,
        BigDecimal bufferHours,
        BigDecimal estimatedHours,
        BigDecimal actualHours,
        String source,
        Long aiJobId,
        String note,
        boolean editable,
        long version,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
