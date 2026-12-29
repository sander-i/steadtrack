// SPDX-License-Identifier: MIT
package com.steadtrack.ai.worker;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.service.AiJobService;
import com.steadtrack.ai.service.AiRuntimeSettings;
import com.steadtrack.ai.worker.AiStageExecutor.StageExecutionResult;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * AI 队列调度器：仅在开启功能且执行器模式为 LOCAL_MOCK 时自动拉取并执行任务。
 *
 * <p>REMOTE_AGENT 模式由外部执行器通过 {@code /api/v1/ai/executor/claim} 主动拉取，
 * 本调度器不会领取任务（仅保留队列与租约回收能力）。</p>
 */
@Component
public class AiJobDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AiJobDispatcher.class);
    private static final int MAX_JOBS_PER_TICK = 20;

    private final AiProperties properties;
    private final AiJobService jobService;
    private final List<AiStageExecutor> executors;
    private final AiRuntimeSettings runtimeSettings;

    /** 上次定时入口执行时间；用于按可配置 pollIntervalMs 节流。 */
    private volatile Instant lastPolledAt;

    /** 当前时间来源；测试可替换为固定时钟。 */
    Supplier<Instant> clock = Instant::now;

    public AiJobDispatcher(AiProperties properties, AiJobService jobService,
            List<AiStageExecutor> executors, AiRuntimeSettings runtimeSettings) {
        this.properties = properties;
        this.jobService = jobService;
        this.executors = executors;
        this.runtimeSettings = runtimeSettings;
    }

    @Scheduled(fixedDelay = 500)
    public void poll() {
        try {
            Instant now = clock.get();
            long intervalMs = Math.max(1L, runtimeSettings.pollIntervalMs());
            Instant last = lastPolledAt;
            if (last != null && !now.isBefore(last) && now.isBefore(last.plusMillis(intervalMs))) {
                return;
            }
            runOnce();
            lastPolledAt = now;
        } catch (Exception ex) {
            log.warn("ai dispatcher tick failed: {}", ex.getClass().getSimpleName());
        }
    }

    /** 执行一轮领取+执行循环，供定时任务与测试调用。 */
    public int runOnce() {
        if (!properties.isEnabled()) {
            return 0;
        }
        AiStageExecutor executor = resolveExecutor();
        if (executor == null) {
            return 0;
        }
        ExecutorPrincipal principal = localPrincipal();
        int processed = 0;
        for (int i = 0; i < MAX_JOBS_PER_TICK; i++) {
            Optional<ExecutorJobResponse> claimed;
            try {
                claimed = jobService.claim(principal);
            } catch (Exception ex) {
                log.warn("ai dispatcher claim failed: {}", ex.getClass().getSimpleName());
                break;
            }
            if (claimed.isEmpty()) {
                break;
            }
            ExecutorJobResponse job = claimed.get();
            processed++;
            executeOne(executor, principal, job);
        }
        return processed;
    }

    private void executeOne(AiStageExecutor executor, ExecutorPrincipal principal,
            ExecutorJobResponse job) {
        StageExecutionResult result;
        try {
            result = executor.execute(job);
            if (result == null) {
                result = StageExecutionResult.fail("AI_EXECUTOR_ERROR", "执行器未返回结果", null,
                        true);
            }
        } catch (Exception ex) {
            log.warn("ai local executor error jobId={} error={}", job.id(),
                    ex.getClass().getSimpleName());
            result = StageExecutionResult.fail("AI_EXECUTOR_ERROR",
                    "本地执行器异常：" + ex.getMessage(), null, true);
        }
        try {
            if (result.success()) {
                jobService.executorComplete(job.id(), principal,
                        new ExecutorCompleteRequest(result.result(), result.summary(),
                                result.logTail()));
            } else {
                jobService.executorFail(job.id(), principal,
                        new ExecutorFailRequest(result.errorCode(), result.errorMessage(),
                                result.logTail(), result.retryable()));
            }
        } catch (Exception ex) {
            log.warn("ai local executor callback failed jobId={} error={}", job.id(),
                    ex.getClass().getSimpleName());
        }
    }

    private AiStageExecutor resolveExecutor() {
        String mode = runtimeSettings.executorMode();
        if (mode == null || mode.isBlank()) {
            mode = properties.getExecutor().getMode();
        }
        if (mode == null || mode.isBlank()) {
            return null;
        }
        for (AiStageExecutor executor : executors) {
            if (executor.mode().equalsIgnoreCase(mode.trim())) {
                return executor;
            }
        }
        return null;
    }

    private ExecutorPrincipal localPrincipal() {
        return new ExecutorPrincipal(0L, properties.getExecutor().getNodeName(), "LOCAL_MOCK");
    }
}
