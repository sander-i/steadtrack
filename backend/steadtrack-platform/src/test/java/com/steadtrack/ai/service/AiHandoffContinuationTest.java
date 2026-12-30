package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.CompletionOutcome;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.StageEffortService;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.invocation.InvocationOnMock;

/**
 * 自动交接（HANDOFF.md）后端编排单元测试。
 */
class AiHandoffContinuationTest {

    private static final long PROJECT_ID = 7L;
    private static final long PARENT_ID = 100L;
    private static final long ACTOR_ID = 1L;
    private static final String HANDOFF_BODY = "# HANDOFF\n\n当前总目标与验收标准\n已完成改动清单\n"
            + "已运行验证与真实结果\n未完成事项与下一步第一条指令\n关键约束与已排雷结论\n";

    private AiProperties properties;
    private AiRepository repository;
    private AiConfigService configService;
    private AiAuditService auditService;
    private AiPrecheckFingerprint fingerprint;
    private ProjectMapper projectMapper;
    private WorkflowStateMapper workflowStateMapper;
    private WorkItemMapper workItemMapper;
    private AiWorkflowOrchestrator orchestrator;
    private Project project;
    private WorkItem parent;
    private final AtomicLong nextJobId = new AtomicLong(500L);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new AiProperties();
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        auditService = mock(AiAuditService.class);
        fingerprint = mock(AiPrecheckFingerprint.class);
        projectMapper = mock(ProjectMapper.class);
        workflowStateMapper = mock(WorkflowStateMapper.class);
        workItemMapper = mock(WorkItemMapper.class);
        orchestrator = new AiWorkflowOrchestrator(properties, repository, configService,
                auditService, new AiSanitizer(), fingerprint, projectMapper,
                workflowStateMapper, workItemMapper, mock(StageEffortService.class));

        project = new Project();
        project.setId(PROJECT_ID);
        project.setKey("STEADTRACK");
        parent = new WorkItem();
        parent.setId(PARENT_ID);
        parent.setProjectId(PROJECT_ID);
        parent.setItemKey("STEADTRACK-65");
        parent.setType("REQUIREMENT");
        parent.setTitle("自动交接续接");
        parent.setStateId(10L);
        parent.setPriority("P1");
        parent.setVersion(0L);

        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.enabled()).thenReturn(true);
        when(effective.autoAdvance()).thenReturn(false);
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(effective.stageTimeoutSeconds()).thenReturn(7200);
        when(effective.maxRetries()).thenReturn(2);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.stageEnabled(any(Stage.class))).thenReturn(true);
        when(configService.effective(PROJECT_ID, PARENT_ID)).thenReturn(effective);
        when(configService.projectBaseBranch(anyLong(), anyString())).thenReturn("main");
        when(configService.projectWorkspacePath(anyLong())).thenReturn(null);
        when(fingerprint.itemFingerprint(any(WorkItem.class))).thenReturn("fp-1");
        when(auditService.eventData(any())).thenAnswer(inv -> new LinkedHashMap<>());
        when(repository.findJobByIdempotencyKey(anyString())).thenReturn(Optional.empty());
        when(repository.insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(), any(),
                any(), any(), anyLong(), any(), any(), anyBoolean(), any()))
                .thenAnswer(this::insertedJob);
    }

    private Job insertedJob(InvocationOnMock inv) {
        long id = nextJobId.getAndIncrement();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        TargetNodePin pin = inv.getArgument(12);
        String targetNode = pin != null && pin.isPresent() ? pin.nodeName() : null;
        return new Job(id, inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                inv.getArgument(3), inv.getArgument(4), inv.getArgument(5), inv.getArgument(6),
                inv.getArgument(7), null, null, null, null, null, null, false, null, null, null,
                inv.getArgument(8), now, now, inv.getArgument(9), inv.getArgument(10),
                inv.getArgument(11), targetNode);
    }

    private Map<String, Object> readyResult() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("changed", true);
        result.put("pushed", true);
        result.put("branch", "agent/STEADTRACK-65");
        result.put("commit", "abc123");
        result.put("commitSha", "abc123");
        result.put("summary", "开发进度");
        result.put("handoffReady", true);
        result.put("handoffContent", HANDOFF_BODY);
        result.put("handoffSha256", "sha-1");
        result.put("handoffSizeBytes", 64);
        result.put("handoffTurns", 80);
        result.put("handoffInputCount", 190000);
        result.put("handoffOutputCount", 5000);
        result.put("handoffContextCount", 190000);
        result.put("handoffModel", "gpt-5");
        result.put("handoffPushed", true);
        result.put("handoffChanged", true);
        return result;
    }

    @Test
    @SuppressWarnings("unchecked")
    void readyMarksParentSucceededThenEnqueuesSoftScheduledContinuation() {
        Job job = job(90L, Stage.CODING, Map.of("branch", "agent/STEADTRACK-65",
                "triggerType", "START"));

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", readyResult(), "开发进度", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(outcome.nextJobId()).isEqualTo(500L);
        assertThat(outcome.waitingHuman()).isFalse();

        ArgumentCaptor<Map<String, Object>> payloadCaptor =
                ArgumentCaptor.forClass(Map.class);
        InOrder order = inOrder(repository);
        order.verify(repository).findJobByIdempotencyKey("handoff-90-1");
        order.verify(repository).markSucceeded(eq(90L), anyMap());
        order.verify(repository).insertJobWithPin(eq(PROJECT_ID), eq(PARENT_ID), eq(Stage.CODING),
                eq(JobStatus.QUEUED), eq(1), eq("handoff-90-1"), payloadCaptor.capture(),
                anyMap(), eq(ACTOR_ID), eq(TriggerMode.MANUAL), isNull(), eq(false),
                eq(TargetNodePin.none()));
        ArgumentCaptor<Map<String, Object>> resultCaptor = ArgumentCaptor.forClass(Map.class);
        order.verify(repository).updateResult(eq(90L), resultCaptor.capture());

        Map<String, Object> payload = payloadCaptor.getValue();
        assertThat(payload)
                .containsEntry("triggerType", "HANDOFF")
                .containsEntry("stage", "CODING")
                .containsEntry("previousJobId", 90L)
                .containsEntry("handoffFromJobId", 90L)
                .containsEntry("handoffRef", "ai-job-90:HANDOFF.md")
                .containsEntry("handoffCount", 1)
                .containsEntry("handoffBranch", "agent/STEADTRACK-65")
                .containsEntry("handoffCommitSha", "abc123")
                .containsEntry("handoffSha256", "sha-1")
                .containsEntry("handoffContent", HANDOFF_BODY)
                .containsEntry("autoMerge", false)
                .doesNotContainKeys("targetNode", "targetNodeName");
        assertThat(resultCaptor.getValue())
                .containsEntry("handoffNextJobId", 500L)
                .containsEntry("handoffRef", "ai-job-90:HANDOFF.md")
                .containsEntry("handoffCount", 1);

        verify(auditService).appendJobEvent(eq(job), eq("HANDOFF_CONTINUATION_QUEUED"),
                anyString(), anyMap());
        verify(auditService).appendWorkItemEvent(eq(PARENT_ID), eq("ai_handoff_queued"),
                isNull(), anyString(), eq(ACTOR_ID));
        verify(repository, never()).markWaitingHuman(anyLong(), any(), any(), any());
        verify(repository, never()).markFailed(anyLong(), any(), any(), any());
    }

    @Test
    void readyReusesExistingIdempotentContinuationWithoutInsertingAgain() {
        Job existing = job(555L, Stage.CODING, Map.of("triggerType", "HANDOFF"));
        when(repository.findJobByIdempotencyKey("handoff-90-1"))
                .thenReturn(Optional.of(existing));
        Job job = job(90L, Stage.CODING, Map.of("branch", "agent/STEADTRACK-65"));

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", readyResult(), "开发进度", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(outcome.nextJobId()).isEqualTo(555L);
        verify(repository).markSucceeded(eq(90L), anyMap());
        verify(repository, never()).insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(),
                any(), any(), any(), anyLong(), any(), any(), anyBoolean(), any());
        ArgumentCaptor<Map<String, Object>> resultCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).updateResult(eq(90L), resultCaptor.capture());
        assertThat(resultCaptor.getValue()).containsEntry("handoffNextJobId", 555L);
    }

    @Test
    void chainedHandoffIncrementsCountAndStripsTransientOrOldHandoffFields() {
        Map<String, Object> parentPayload = new LinkedHashMap<>();
        parentPayload.put("branch", "agent/STEADTRACK-65");
        parentPayload.put("handoffFromJobId", 80L);
        parentPayload.put("handoffRef", "ai-job-80:HANDOFF.md");
        parentPayload.put("handoffCount", 1);
        parentPayload.put("handoffContent", "旧内容");
        parentPayload.put("handoffNextJobId", 90L);
        parentPayload.put("progressSnapshot", "旧进度");
        parentPayload.put("feedback", "旧反馈");
        parentPayload.put("approvalWaitingSince", "2026-12-27T00:00:00Z");
        parentPayload.put("targetNode", "win-gemini");
        parentPayload.put("targetNodeName", "win-gemini");
        Job job = job(91L, Stage.CODING, parentPayload);

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", readyResult(), "开发进度", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        ArgumentCaptor<Map<String, Object>> payloadCaptor =
                ArgumentCaptor.forClass(Map.class);
        verify(repository).insertJobWithPin(eq(PROJECT_ID), eq(PARENT_ID), eq(Stage.CODING),
                eq(JobStatus.QUEUED), eq(1), eq("handoff-91-2"), payloadCaptor.capture(),
                anyMap(), eq(ACTOR_ID), eq(TriggerMode.MANUAL), isNull(), eq(false),
                eq(TargetNodePin.none()));
        Map<String, Object> payload = payloadCaptor.getValue();
        assertThat(payload)
                .containsEntry("handoffFromJobId", 91L)
                .containsEntry("handoffRef", "ai-job-91:HANDOFF.md")
                .containsEntry("handoffCount", 2)
                .containsEntry("handoffContent", HANDOFF_BODY)
                .doesNotContainKeys("targetNode", "targetNodeName", "progressSnapshot",
                        "feedback", "approvalWaitingSince", "handoffNextJobId");
    }

    @Test
    void handoffCountReachingConfiguredMaxQueuesContinuation() {
        properties.setHandoffMaxCount(5);
        Job job = job(90L, Stage.CODING, Map.of("handoffCount", 4));

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", readyResult(), "开发进度", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        verify(repository).insertJobWithPin(eq(PROJECT_ID), eq(PARENT_ID), eq(Stage.CODING),
                eq(JobStatus.QUEUED), eq(1), eq("handoff-90-5"), anyMap(), anyMap(),
                eq(ACTOR_ID), eq(TriggerMode.MANUAL), isNull(), eq(false),
                eq(TargetNodePin.none()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handoffCountExceedingMaxWaitsHumanWithoutContinuation() {
        properties.setHandoffMaxCount(5);
        Job job = job(90L, Stage.CODING, Map.of("handoffCount", 5));

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", readyResult(), "开发进度", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        assertThat(outcome.nextJobId()).isNull();
        assertThat(outcome.waitingHuman()).isTrue();
        ArgumentCaptor<Map<String, Object>> resultCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).markWaitingHuman(eq(90L), resultCaptor.capture(),
                eq("HANDOFF_LIMIT_REACHED"), contains("已达上限"));
        assertThat(resultCaptor.getValue())
                .containsEntry("handoffLimitReached", true)
                .containsEntry("handoffNextCount", 6)
                .containsEntry("handoffMaxCount", 5)
                .containsEntry("waitingReason", "HANDOFF_LIMIT_REACHED");
        verify(repository, never()).markSucceeded(anyLong(), any());
        verify(repository, never()).insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(),
                any(), any(), any(), anyLong(), any(), any(), anyBoolean(), any());
        verify(auditService).appendJobEvent(eq(job), eq("HANDOFF_LIMIT_REACHED"),
                anyString(), anyMap());
        verify(auditService).appendJobEvent(eq(job), eq("STAGE_WAITING_HUMAN"),
                anyString(), anyMap());
        verify(auditService).appendWorkItemEvent(eq(PARENT_ID), eq("ai_handoff_limit_reached"),
                isNull(), anyString(), eq(ACTOR_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingHandoffWaitsHumanWithoutRetryOrContinuation() {
        Job job = job(90L, Stage.CODING, Map.of("branch", "agent/STEADTRACK-65"));
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("success", false);
        raw.put("handoffMissing", true);
        raw.put("handoffMissingReason", "missing_sections");
        raw.put("handoffMissingDetail", "缺少章节: 关键约束");
        raw.put("handoffTurns", 80);
        raw.put("handoffContextCount", 190000);
        raw.put("handoffModel", "gpt-5");
        raw.put("branch", "agent/STEADTRACK-65");
        raw.put("commit", "abc123");

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", raw, "达到交接点", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        assertThat(outcome.nextJobId()).isNull();
        assertThat(outcome.waitingHuman()).isTrue();
        ArgumentCaptor<Map<String, Object>> resultCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).markWaitingHuman(eq(90L), resultCaptor.capture(),
                eq("HANDOFF_MISSING"), contains("未就绪"));
        assertThat(resultCaptor.getValue())
                .containsEntry("handoffReady", false)
                .containsEntry("handoffMissing", true)
                .containsEntry("handoffMissingReason", "missing_sections")
                .containsEntry("handoffTurns", 80)
                .containsEntry("waitingReason", "HANDOFF_MISSING")
                .containsEntry("waitingHuman", true)
                .doesNotContainKey("handoffContent");
        verify(repository, never()).markSucceeded(anyLong(), any());
        verify(repository, never()).insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(),
                any(), any(), any(), anyLong(), any(), any(), anyBoolean(), any());
        verify(repository, never()).markFailed(anyLong(), any(), any(), any());
        verify(repository, never()).markQueuedForRetryWithPin(anyLong(), any(), anyInt(), any(), any());
        verify(auditService).appendJobEvent(eq(job), eq("HANDOFF_MISSING"), anyString(),
                anyMap());
        verify(auditService).appendJobEvent(eq(job), eq("STAGE_WAITING_HUMAN"), anyString(),
                anyMap());
        verify(auditService).appendWorkItemEvent(eq(PARENT_ID), eq("ai_handoff_missing"),
                isNull(), anyString(), eq(ACTOR_ID));
    }

    @Test
    void blankHandoffContentTreatedAsMissing() {
        Job job = job(90L, Stage.CODING, Map.of());
        Map<String, Object> raw = readyResult();
        raw.put("handoffContent", "  \n\t");

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", raw, "开发进度", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        verify(repository).markWaitingHuman(eq(90L), anyMap(), eq("HANDOFF_MISSING"),
                contains("empty_content"));
        verify(repository, never()).insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(),
                any(), any(), any(), anyLong(), any(), any(), anyBoolean(), any());
    }

    @Test
    void oversizedHandoffContentTreatedAsMissing() {
        Job job = job(90L, Stage.CODING, Map.of());
        Map<String, Object> raw = readyResult();
        raw.put("handoffContent", "a".repeat(65537));

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", raw, "开发进度", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        verify(repository).markWaitingHuman(eq(90L), anyMap(), eq("HANDOFF_MISSING"),
                contains("too_large_content"));
        verify(repository, never()).insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(),
                any(), any(), any(), anyLong(), any(), any(), anyBoolean(), any());
    }

    @Test
    void nonCodingStageWithHandoffFlagsNeverEntersHandoffFlow() {
        Job job = job(95L, Stage.TESTING, Map.of());
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("success", false);
        raw.put("handoffReady", true);
        raw.put("handoffMissing", true);
        raw.put("handoffMissingReason", "missing");
        raw.put("errorCode", "AI_TEST_FAILED");
        raw.put("errorMessage", "测试失败");

        CompletionOutcome outcome = orchestrator.onStageComplete(job, project, parent,
                "win-gemini", raw, "测试失败", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.QUEUED);
        verify(repository, never()).markWaitingHuman(anyLong(), any(), any(), any());
        verify(repository, never()).insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(),
                any(), any(), any(), anyLong(), any(), any(), anyBoolean(), any());
        verify(repository).markQueuedForRetryWithPin(eq(95L), anyMap(), eq(2), any(),
                eq(TargetNodePin.none()));
    }

    private static Job job(long id, Stage stage, Map<String, Object> payload) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        return new Job(id, PROJECT_ID, PARENT_ID, stage, JobStatus.RUNNING, 1, "idem-" + id,
                payload, Map.of(), null, null, "win-gemini", now.plusMinutes(5), now, null,
                false, null, now.minusSeconds(10), null, ACTOR_ID, now.minusSeconds(20), now,
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, "win-gemini");
    }
}
