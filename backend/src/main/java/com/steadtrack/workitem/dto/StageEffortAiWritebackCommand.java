// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * AI 生命周期回写阶段工时的命令（STEADTRACK-32 §4.3）。
 *
 * <p>由 AI 任务生命周期（STEADTRACK-31 的 {@code ai_job}）调用
 * {@code StageEffortService.writebackAi(command)}；本分支不依赖 STEADTRACK-31 代码或
 * {@code ai_job} 表。同一 {@code (itemId, stage, aiJobId, attemptKey)} 重复回调幂等。</p>
 *
 * <p>预估：必须同时提供 {@code baseEstimatedHours} 与 {@code bufferHours}，且
 * {@code buffer >= base * 20%}；无效时本次预估不写入（已有有效预估保留），但仍可
 * 记录实际耗时并写审计。实际耗时优先使用 {@code actualSeconds}（秒），未提供时使用
 * {@code actualHours}（小时，最多 2 位小数，换算为秒）。</p>
 *
 * @param itemId             工作项 ID（与 itemKey 二选一，优先）
 * @param itemKey            工作项编号（可替代 itemId）
 * @param aiJobId            AI 任务 ID（必填，> 0；无外键）
 * @param attemptKey         attempt 唯一键（空按 "default"）
 * @param aiTaskType         AI 任务类型：CODING/TESTING/ACCEPTANCE 自动映射；RELEASE 忽略
 * @param effortStage        显式阶段覆盖（7 个阶段枚举之一；可空）
 * @param baseEstimatedHours 基础预估（可空；与 buffer 成对）
 * @param bufferHours        修复/返工缓冲（可空；与 base 成对）
 * @param actualSeconds      本 attempt 实际执行秒数（可空）
 * @param actualHours        本 attempt 实际小时（actualSeconds 为空时使用，可空）
 * @param executorName       执行器/模型展示名（可空）
 * @param reportedAt         本次上报时间（可空，默认当前时间）
 */
public record StageEffortAiWritebackCommand(
        Long itemId,
        String itemKey,
        Long aiJobId,
        String attemptKey,
        String aiTaskType,
        String effortStage,
        BigDecimal baseEstimatedHours,
        BigDecimal bufferHours,
        Long actualSeconds,
        BigDecimal actualHours,
        String executorName,
        OffsetDateTime reportedAt) {
}
