// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * AI 回写结果（供调用方/测试断言幂等与无效预估场景）。
 *
 * @param itemKey          工作项编号
 * @param stage            解析出的阶段；被忽略（RELEASE/未映射）时为 null
 * @param aiJobId          AI 任务 ID
 * @param attemptKey       attempt 键
 * @param applied          是否产生了实际数据变更（尝试/记录或待聚合值变化）
 * @param invalidEstimate  本次上报预估是否无效（无效不写入，仅审计）
 * @param overEstimate     聚合后 AI 实际是否超过总预估
 * @param message          结果说明
 */
public record StageEffortAiWritebackResult(
        String itemKey,
        String stage,
        Long aiJobId,
        String attemptKey,
        boolean applied,
        boolean invalidEstimate,
        boolean overEstimate,
        String message) {
}
