package com.steadtrack.ai.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.service.AiJobService;
import com.steadtrack.ai.service.AiRuntimeSettings;
import com.steadtrack.ai.worker.AiStageExecutor.StageExecutionResult;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** STEADTRACK-38 单测：调度器按生效执行器模式解析执行器并派发任务。 */
class AiJobDispatcherTest {

    private final AiProperties properties = new AiProperties();
    private final AiJobService jobService = mock(AiJobService.class);
    private final AiRuntimeSettings runtimeSettings = mock(AiRuntimeSettings.class);
    private final AiStageExecutor localExecutor = mock(AiStageExecutor.class);
    private final AiStageExecutor remoteExecutor = mock(AiStageExecutor.class);
    private AiJobDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        properties.setEnabled(true);
        properties.getExecutor().setNodeName("local-node");
        properties.getExecutor().setMode("LOCAL_MOCK");
        when(localExecutor.mode()).thenReturn("LOCAL_MOCK");
        when(remoteExecutor.mode()).thenReturn("REMOTE_AGENT");
        dispatcher = new AiJobDispatcher(properties, jobService,
                List.of(remoteExecutor, localExecutor), runtimeSettings);
    }

    @Test
    void runtimeRemoteModePreventsLocalMockDispatcherEvenWhenEnvIsLocalMock() {
        when(runtimeSettings.executorMode()).thenReturn("REMOTE_AGENT");
        AiJobDispatcher localOnly = new AiJobDispatcher(properties, jobService,
                List.of(localExecutor), runtimeSettings);

        assertThat(localOnly.runOnce()).isZero();

        verifyNoInteractions(jobService);
        verify(localExecutor, never()).execute(any());
        verify(remoteExecutor, never()).execute(any());
    }

    @Test
    void runtimeLocalMockOverridesEnvRemoteAgentAndUsesLocalPrincipal() {
        properties.getExecutor().setMode("REMOTE_AGENT");
        when(runtimeSettings.executorMode()).thenReturn(" local_mock ");
        when(jobService.claim(any())).thenReturn(Optional.empty());

        assertThat(dispatcher.runOnce()).isZero();

        ExecutorPrincipal principal = new ExecutorPrincipal(0L, "local-node", "LOCAL_MOCK");
        verify(jobService).claim(principal);
        verify(localExecutor, never()).execute(any());
        verify(remoteExecutor, never()).execute(any());
    }

    @Test
    void blankRuntimeModeFallsBackToEnvironmentMode() {
        when(runtimeSettings.executorMode()).thenReturn("   ");
        when(jobService.claim(any())).thenReturn(Optional.empty());
        assertThat(dispatcher.runOnce()).isZero();
        verify(jobService).claim(new ExecutorPrincipal(0L, "local-node", "LOCAL_MOCK"));

        when(runtimeSettings.executorMode()).thenReturn(null);
        when(jobService.claim(any())).thenReturn(Optional.empty());
        assertThat(dispatcher.runOnce()).isZero();
        verify(jobService, org.mockito.Mockito.times(2)).claim(
                new ExecutorPrincipal(0L, "local-node", "LOCAL_MOCK"));
    }

    @Test
    void returnsZeroWhenNoExecutorMatchesEffectiveMode() {
        when(runtimeSettings.executorMode()).thenReturn("REMOTE_AGENT");
        AiJobDispatcher onlyLocal = new AiJobDispatcher(properties, jobService,
                List.of(localExecutor), runtimeSettings);
        assertThat(onlyLocal.runOnce()).isZero();
        verifyNoInteractions(jobService);
    }

    @Test
    void disabledFeatureSkipsResolverAndClaim() {
        properties.setEnabled(false);
        when(runtimeSettings.executorMode()).thenReturn("LOCAL_MOCK");

        assertThat(dispatcher.runOnce()).isZero();

        verifyNoInteractions(runtimeSettings, jobService, localExecutor, remoteExecutor);
    }

    @Test
    void claimedJobRunsLocalExecutorAndReportsComplete() {
        ExecutorJobResponse job = job();
        StageExecutionResult ok = StageExecutionResult.ok(Map.of("changed", true), "完成",
                "log-tail");
        when(runtimeSettings.executorMode()).thenReturn("LOCAL_MOCK");
        when(jobService.claim(any())).thenReturn(Optional.of(job), Optional.empty());
        when(localExecutor.execute(job)).thenReturn(ok);

        assertThat(dispatcher.runOnce()).isEqualTo(1);

        ExecutorPrincipal principal = new ExecutorPrincipal(0L, "local-node", "LOCAL_MOCK");
        verify(localExecutor).execute(job);
        verify(jobService).executorComplete(9L, principal,
                new ExecutorCompleteRequest(Map.of("changed", true), "完成", "log-tail"));
        verify(jobService, never()).executorFail(anyLong(), any(), any());
    }

    @Test
    void failedExecutionReportsFailWithRetryableFlag() {
        ExecutorJobResponse job = job();
        when(runtimeSettings.executorMode()).thenReturn("LOCAL_MOCK");
        when(jobService.claim(any())).thenReturn(Optional.of(job), Optional.empty());
        when(localExecutor.execute(job))
                .thenReturn(StageExecutionResult.fail("AI_EXECUTOR_ERROR", "失败了", "tail", true));

        assertThat(dispatcher.runOnce()).isEqualTo(1);

        ExecutorPrincipal principal = new ExecutorPrincipal(0L, "local-node", "LOCAL_MOCK");
        verify(jobService).executorFail(9L, principal,
                new ExecutorFailRequest("AI_EXECUTOR_ERROR", "失败了", "tail", true));
        verify(jobService, never()).executorComplete(anyLong(), any(), any());
    }

    private static ExecutorJobResponse job() {
        return new ExecutorJobResponse(9L, 2L, "PAY", 5L, "PAY-1", "REQUIREMENT", "标题", "描述",
                "CODING", 1, "RUNNING", Map.of(), Map.of(), "local-node",
                OffsetDateTime.now().plusMinutes(1), OffsetDateTime.now(), false, null,
                OffsetDateTime.now());
    }
}
