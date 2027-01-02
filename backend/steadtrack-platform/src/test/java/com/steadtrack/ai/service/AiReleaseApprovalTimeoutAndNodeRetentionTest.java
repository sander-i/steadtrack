package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.ApproveReleaseRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.dto.AiDtos.RetryRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.CompletionOutcome;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.StageEffortService;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 发布超时、审批计时排除、阶段自动推进节点保留与单任务 RELEASE 停用测试。
 */
class AiReleaseApprovalTimeoutAndNodeRetentionTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private AiProperties properties;
    private AiRepository repository;
    private AiConfigService configService;
    private AiPrecheckService precheckService;
    private AiAuditService auditService;
    private AiPrecheckFingerprint fingerprint;
    private AiSanitizer sanitizer;
    private AiWorkflowOrchestrator mockOrchestrator;
    private AiJobViewService jobViewService;
    private WorkItemQueryService workItemQueryService;
    private ProjectMapper projectMapper;
    private WorkItemMapper workItemMapper;
    private WorkflowStateMapper workflowStateMapper;
    private AiRuntimeSettings runtimeSettings;
    private AiJobService jobService;

    private Project project;
    private WorkItem item;

    @BeforeEach
    void setUp() {
        properties = new AiProperties();
        properties.setEnabled(true);
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        precheckService = mock(AiPrecheckService.class);
        auditService = mock(AiAuditService.class);
        fingerprint = mock(AiPrecheckFingerprint.class);
        sanitizer = new AiSanitizer();
        mockOrchestrator = mock(AiWorkflowOrchestrator.class);
        jobViewService = new AiJobViewService(repository, auditService);
        workItemQueryService = mock(WorkItemQueryService.class);
        projectMapper = mock(ProjectMapper.class);
        workItemMapper = mock(WorkItemMapper.class);
        workflowStateMapper = mock(WorkflowStateMapper.class);
        runtimeSettings = mock(AiRuntimeSettings.class);

        jobService = new AiJobService(properties, repository, configService, precheckService,
                fingerprint, mockOrchestrator, jobViewService, auditService, sanitizer,
                workItemQueryService, projectMapper, workItemMapper, workflowStateMapper,
                runtimeSettings);

        project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");

        item = new WorkItem();
        item.setId(59L);
        item.setProjectId(7L);
        item.setItemKey("STEADTRACK-59");
        item.setType("REQUIREMENT");
        item.setTitle("示例需求");
        item.setVersion(1L);

        when(projectMapper.findByIdActive(7L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(59L)).thenReturn(item);
        when(repository.countEventsByJob(anyLong())).thenReturn(0);
        when(repository.latestEventByJob(anyLong())).thenReturn(Optional.empty());
        when(repository.listEventsByJob(anyLong(), anyInt())).thenReturn(List.of());
    }

    @Test
    void enforceTimeoutsTriggersTimeoutWhenExecutionExceedsLimitAfterResume() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        OffsetDateTime startedAt = now.minusHours(10);
        long waitedSeconds = 27000L;
        OffsetDateTime resumedAt = startedAt.plusSeconds(waitedSeconds + 5);

        Job timedOutCandidate = buildJob(47L, Stage.ACCEPTANCE, JobStatus.RUNNING, startedAt,
                null, "win-gemini",
                Map.of(
                        AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, waitedSeconds,
                        AiJobTiming.KEY_RESUMED_AT, resumedAt.toString()),
                Map.of(), "win-gemini");

        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.stageTimeoutSeconds()).thenReturn(7200);
        when(configService.effective(7L, 59L)).thenReturn(effective);
        when(repository.findTimedOutRunning()).thenReturn(List.of(timedOutCandidate));
        when(repository.lockJob(47L)).thenReturn(timedOutCandidate);

        int processed = jobService.enforceTimeouts();
        assertThat(processed).isEqualTo(1);
        verify(mockOrchestrator).onStageTimeout(timedOutCandidate, project, item, 7200);
    }

    @Test
    void enforceTimeoutsSkipsWaitingApprovalJobEvenBeyondTimeout() {
        OffsetDateTime startedAt = OffsetDateTime.now(SHANGHAI).minusHours(10);
        Job waitingJob = buildJob(50L, Stage.RELEASE, JobStatus.WAITING_APPROVAL, startedAt, null,
                "win-gemini",
                Map.of(AiJobTiming.KEY_APPROVAL_WAITING_SINCE, startedAt.plusSeconds(3).toString()),
                Map.of(), "win-gemini");
        when(repository.findTimedOutRunning()).thenReturn(List.of(waitingJob));
        when(repository.lockJob(50L)).thenReturn(waitingJob);

        int processed = jobService.enforceTimeouts();
        assertThat(processed).isZero();
        verify(mockOrchestrator, never()).onStageTimeout(any(), any(), any(), anyInt());
    }

    @Test
    void approveReleaseAndManualRetryOnDeprecatedReleaseReturn410() {
        OffsetDateTime startedAt = OffsetDateTime.now(SHANGHAI).minusHours(3);
        Job waitingJob = buildJob(47L, Stage.RELEASE, JobStatus.WAITING_APPROVAL, startedAt, null,
                "win-gemini", Map.of(), Map.of(), "win-gemini");
        when(repository.findJob(47L)).thenReturn(Optional.of(waitingJob));

        assertThatThrownBy(() -> jobService.approveRelease(
                47L, new ApproveReleaseRequest("同意合并"), 1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("/projects/STEADTRACK/releases")
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getHttpStatusOverride()).isEqualTo(410);
                });

        Job failedRelease = buildJob(54L, Stage.RELEASE, JobStatus.FAILED, startedAt,
                startedAt.plusHours(1), null, Map.of(), Map.of(), null);
        when(repository.findJob(54L)).thenReturn(Optional.of(failedRelease));
        when(repository.lockJob(54L)).thenReturn(failedRelease);

        assertThatThrownBy(() -> jobService.retry(54L, new RetryRequest("重试发布", null), 1L))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode()).isEqualTo(ErrorCode.AI_STAGE_DISABLED);
                    assertThat(be.getHttpStatusOverride()).isEqualTo(410);
                });
    }

    @Test
    void claimRejectsDeprecatedReleaseJobsAndDoesNotDispatch() {
        Job queuedRelease = buildJob(61L, Stage.RELEASE, JobStatus.QUEUED, null, null, null,
                Map.of(), Map.of(), "win-gemini");
        when(runtimeSettings.maxGlobalConcurrency()).thenReturn(4);
        when(runtimeSettings.leaseSeconds()).thenReturn(120);
        when(repository.findNodeById(14L)).thenReturn(Optional.of(onlineNode(14L, "win-gemini")));
        when(repository.findClaimableJob(4, "win-gemini", 1, List.of(), List.of()))
                .thenReturn(Optional.of(queuedRelease));

        Optional<ExecutorJobResponse> claimed = jobService.claim(
                new ExecutorPrincipal(14L, "win-gemini", "NODE"));

        assertThat(claimed).isEmpty();
        verify(repository).markFailed(eq(61L), anyMap(), eq("AI_STAGE_DEPRECATED"), anyString());
        verify(repository, never()).markRunning(eq(61L), anyString(), anyInt());
    }

    @Test
    void autoAdvanceClearsTargetNodeAndApprovalFieldsAcrossStages() {
        AiWorkflowOrchestrator orchestrator = new AiWorkflowOrchestrator(properties, repository,
                configService, auditService, sanitizer, fingerprint, projectMapper,
                workflowStateMapper, workItemMapper, mock(StageEffortService.class));

        OffsetDateTime startedAt = OffsetDateTime.now(SHANGHAI).minusMinutes(2);
        Map<String, Object> codingPayload = new LinkedHashMap<>();
        codingPayload.put("itemFingerprint", "fp-1");
        codingPayload.put("branch", "agent/STEADTRACK-59");
        Job codingJob = buildJob(44L, Stage.CODING, JobStatus.RUNNING, startedAt, null,
                "win-gemini", codingPayload, Map.of(), null);

        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.enabled()).thenReturn(true);
        when(effective.autoAdvance()).thenReturn(true);
        when(effective.stageEnabled(Stage.TESTING)).thenReturn(true);
        when(effective.stageEnabled(Stage.ACCEPTANCE)).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(configService.effective(7L, 59L)).thenReturn(effective);
        when(configService.projectBaseBranch(7L, "main")).thenReturn("main");
        when(fingerprint.itemFingerprint(item)).thenReturn("fp-1");

        WorkflowState todo = new WorkflowState();
        todo.setId(1L);
        todo.setCategory("todo");
        when(workflowStateMapper.findDefaultTodoState(7L)).thenReturn(todo);
        when(repository.findOpenChildByLabel(59L, "agent:verify")).thenReturn(Optional.of(100L));
        WorkItem child = new WorkItem();
        child.setId(100L);
        child.setItemKey("STEADTRACK-100");
        when(workItemMapper.findByIdIncludingDeleted(100L)).thenReturn(child);

        Job createdTestingJob = buildJob(45L, Stage.TESTING, JobStatus.QUEUED, null, null, null,
                Map.of("lastExecutorName", "win-gemini"), Map.of(), null);
        when(repository.insertJobWithPin(eq(7L), eq(59L), eq(Stage.TESTING), eq(JobStatus.QUEUED),
                eq(1), anyString(), anyMap(), anyMap(), eq(1L), eq(TriggerMode.MANUAL),
                isNull(), eq(false), eq(TargetNodePin.none())))
                .thenReturn(createdTestingJob);

        CompletionOutcome outcome = orchestrator.onStageComplete(codingJob, project, item,
                "win-gemini", Map.of("success", true, "changed", true), "开发完成", null);
        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(outcome.nextJobId()).isEqualTo(45L);

        Map<String, Object> testingPayload = new LinkedHashMap<>();
        testingPayload.put("itemFingerprint", "fp-1");
        testingPayload.put("targetNode", "win-gemini");
        testingPayload.put(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, 1000L);
        testingPayload.put(AiJobTiming.KEY_RESUMED_AT, OffsetDateTime.now(SHANGHAI).toString());
        testingPayload.put(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON, "旧提示");
        Job testingJob = buildJob(63L, Stage.TESTING, JobStatus.RUNNING,
                OffsetDateTime.now(SHANGHAI).minusMinutes(1), null, "worker-02",
                testingPayload, Map.of(), "win-gemini");
        when(repository.insertJobWithPin(eq(7L), eq(59L), eq(Stage.ACCEPTANCE), eq(JobStatus.QUEUED),
                eq(1), anyString(), anyMap(), anyMap(), eq(1L), eq(TriggerMode.MANUAL),
                isNull(), eq(false), eq(TargetNodePin.none())))
                .thenReturn(buildJob(64L, Stage.ACCEPTANCE, JobStatus.QUEUED, null, null, null,
                        Map.of(), Map.of(), null));

        CompletionOutcome acceptanceQueued = orchestrator.onStageComplete(testingJob, project, item,
                "worker-02", Map.of("passed", true), "测试通过", null);
        assertThat(acceptanceQueued.nextJobId()).isEqualTo(64L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> nextPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).insertJobWithPin(eq(7L), eq(59L), eq(Stage.ACCEPTANCE), eq(JobStatus.QUEUED),
                eq(1), anyString(), nextPayloadCaptor.capture(), anyMap(), eq(1L),
                eq(TriggerMode.MANUAL), isNull(), eq(false), eq(TargetNodePin.none()));
        assertThat(nextPayloadCaptor.getValue())
                .containsEntry("lastExecutorName", "worker-02")
                .doesNotContainKey("targetNode")
                .doesNotContainKey(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS)
                .doesNotContainKey(AiJobTiming.KEY_RESUMED_AT)
                .doesNotContainKey(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON);
    }

    @Test
    void timeoutAndCancelCommentsExcludeApprovalWaitSeconds() {
        AiWorkflowOrchestrator orchestrator = new AiWorkflowOrchestrator(properties, repository,
                configService, auditService, sanitizer, fingerprint, projectMapper,
                workflowStateMapper, workItemMapper, mock(StageEffortService.class));

        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        OffsetDateTime startedAt = now.minusHours(10);
        long waitedSeconds = 28800L;
        Job realTimedOut = buildJob(67L, Stage.ACCEPTANCE, JobStatus.RUNNING, startedAt, null,
                "win-gemini",
                Map.of(
                        AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, waitedSeconds,
                        AiJobTiming.KEY_RESUMED_AT, now.minusSeconds(7200).toString()),
                Map.of(), "win-gemini");
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.stageTimeoutSeconds()).thenReturn(7200);
        when(configService.effective(7L, 59L)).thenReturn(effective);

        orchestrator.onStageTimeout(realTimedOut, project, item, 7200);
        ArgumentCaptor<String> timeoutComment = ArgumentCaptor.forClass(String.class);
        verify(auditService).addComment(eq(59L), eq(1L), timeoutComment.capture());
        assertThat(timeoutComment.getValue()).containsPattern("耗时：720[0-2] 秒");

        OffsetDateTime cancelStartedAt = now.minusHours(8);
        Job waitingToCancel = buildJob(68L, Stage.ACCEPTANCE, JobStatus.WAITING_APPROVAL,
                cancelStartedAt, null, "win-gemini",
                Map.of(AiJobTiming.KEY_APPROVAL_WAITING_SINCE,
                        cancelStartedAt.plusSeconds(5).toString()),
                Map.of(), "win-gemini");
        orchestrator.finalizeCancel(waitingToCancel, project, item, "取消验收", 2L, false);
        ArgumentCaptor<String> cancelComment = ArgumentCaptor.forClass(String.class);
        verify(auditService).addComment(eq(59L), eq(2L), cancelComment.capture());
        assertThat(cancelComment.getValue()).contains("耗时：5 秒");
    }

    private static ExecutorNode onlineNode(long id, String name) {
        return new ExecutorNode(id, name, "ONLINE", Map.of(), OffsetDateTime.now(SHANGHAI),
                0, true);
    }

    private static Job buildJob(long id, Stage stage, JobStatus status, OffsetDateTime startedAt,
            OffsetDateTime finishedAt, String leaseOwner, Map<String, Object> payload,
            Map<String, Object> result, String targetNodeName) {
        OffsetDateTime ts = startedAt == null ? OffsetDateTime.now(SHANGHAI) : startedAt;
        return new Job(id, 7L, 59L, stage, status, 1, "k-" + id,
                payload, result, null, null, leaseOwner, null, null, null, false, null,
                startedAt, finishedAt, 1L, ts, ts,
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, targetNodeName);
    }
}
