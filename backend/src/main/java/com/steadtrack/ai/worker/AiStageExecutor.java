// SPDX-License-Identifier: MIT
package com.steadtrack.ai.worker;

import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import java.util.Map;

/**
 * AI 阶段执行器 SPI（STEADTRACK-31 §7）。
 *
 * <p>真实 Windows 执行器（REMOTE_AGENT）通过内部 HTTP 接口领取任务；本仓提供
 * {@code LOCAL_MOCK} 实现用于本地与自动化测试。</p>
 */
public interface AiStageExecutor {

    /** 执行器模式标识，与 {@code steadtrack.ai.executor.mode} 对应。 */
    String mode();

    /** 执行一个已领取的阶段任务并返回结构化结果。 */
    StageExecutionResult execute(ExecutorJobResponse job);

    /** 执行结果；success=false 时由调度器调用失败回调。 */
    record StageExecutionResult(
            boolean success,
            Map<String, Object> result,
            String summary,
            String logTail,
            String errorCode,
            String errorMessage,
            boolean retryable) {

        public static StageExecutionResult ok(Map<String, Object> result, String summary,
                String logTail) {
            return new StageExecutionResult(true, result, summary, logTail, null, null, false);
        }

        public static StageExecutionResult fail(String errorCode, String errorMessage,
                String logTail, boolean retryable) {
            return new StageExecutionResult(false, Map.of(), null, logTail, errorCode,
                    errorMessage, retryable);
        }
    }
}
