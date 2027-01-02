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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.CompletionOutcome;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.FailureOutcome;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.dto.JointIterationDtos.CreateJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationDetailResponse;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.service.JointIterationService;
import com.steadtrack.release.service.JointIterationService.CreateOutcome;
import com.steadtrack.release.service.ProjectReleasePolicyService;
import com.steadtrack.release.spi.DeliveryCandidateIngress;
import com.steadtrack.release.spi.DeliveryCandidateIngress.AiCandidateCommand;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.StageEffortService;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link AiWorkflowOrchestrator} 3 阶段收口与联合迭代 SPI 联动单元测试。
 */
class AiWorkflowOrchestratorMergeSetTest {

    private static final long PROJECT_ID = 1L;
    private static final long ITEM_ID = 99L;
    private static final long ACTOR_ID = 9L;

    private final AiRepository repository = mock(AiRepository.class);
    private final AiConfigService configService = mock(AiConfigService.class);
    private final AiAuditService auditService = mock(AiAuditService.class);
    private final AiPrecheckFingerprint fingerprint = mock(AiPrecheckFingerprint.class);
    private final ProjectMapper projectMapper = mock(ProjectMapper.class);
    private final WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
    private final WorkItemMapper workItemMapper = mock(WorkItemMapper.class);
    private final StageEffortService stageEffortService = mock(StageEffortService.class);
    private final DeliveryCandidateIngress deliveryCandidateIngress =
            mock(DeliveryCandidateIngress.class);
    private final JointIterationService jointIterationService = mock(JointIterationService.class);
    private final ProjectReleasePolicyService projectReleasePolicyService =
            mock(ProjectReleasePolicyService.class);
    private final JointIterationRepository jointIterationRepository =
            mock(JointIterationRepository.class);

    private AiWorkflowOrchestrator orchestrator;
    private EffectiveConfig effective;
    private Project project;
    private WorkItem item;

    @BeforeEach
    void setUp() {
        orchestrator = new AiWorkflowOrchestrator(new AiProperties(), repository, configService,
                auditService, new AiSanitizer(), fingerprint, projectMapper, workflowStateMapper,
                workItemMapper, stageEffortService, deliveryCandidateIngress, jointIterationService,
                projectReleasePolicyService, jointIterationRepository);
        effective = mock(EffectiveConfig.class);
        when(effective.enabled()).thenReturn(true);
        when(effective.autoAdvance()).thenReturn(false);
        when(effective.stageEnabled(any(Stage.class))).thenReturn(true);
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.maxRetries()).thenReturn(2);
        when(effective.stageTimeoutSeconds()).thenReturn(7200);

        project = new Project();
        project.setId(PROJECT_ID);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");
        item = new WorkItem();
        item.setId(ITEM_ID);
        item.setProjectId(PROJECT_ID);
        item.setItemKey("STEADTRACK-99");
        item.setType("REQUIREMENT");
        item.setTitle("标题");

        when(configService.effective(PROJECT_ID, ITEM_ID)).thenReturn(effective);
        when(configService.projectBaseBranch(anyLong(), anyString())).thenReturn("main");
        when(configService.projectWorkspacePath(anyLong())).thenReturn(null);
        when(fingerprint.itemFingerprint(any(WorkItem.class))).thenReturn("fp-1");
        when(workItemMapper.findByIdIncludingDeleted(ITEM_ID)).thenReturn(item);
        WorkflowState todoState = new WorkflowState();
        todoState.setId(10L);
        todoState.setCategory("todo");
        when(workflowStateMapper.findDefaultTodoState(PROJECT_ID)).thenReturn(todoState);
        when(projectMapper.nextSeq(PROJECT_ID)).thenReturn(101L);
        doAnswer(inv -> {
            WorkItem child = inv.getArgument(0);
            if (child.getId() == null) {
                child.setId(901L);
            }
            return 1;
        }).when(workItemMapper).insert(any(WorkItem.class));
        when(jointIterationRepository.findActiveMemberByWorkItemId(ITEM_ID))
                .thenReturn(Optional.empty());
        when(auditService.eventData(any())).thenReturn(new LinkedHashMap<>());
        when(repository.findNodeByName(anyString())).thenReturn(Optional.empty());
        ProjectReleasePolicy defaultPolicy = new ProjectReleasePolicy();
        defaultPolicy.setProjectId(PROJECT_ID);
        defaultPolicy.setDefaultBaseRef("main");
        defaultPolicy.setAutoCreateSingleItemRelease(false);
        when(projectReleasePolicyService.getEffectivePolicy(PROJECT_ID)).thenReturn(defaultPolicy);
    }

    @Test
    void acceptanceCompleteRegistersCandidateAndMarksSucceededWithoutAdvancingToRelease() {
        String sha40 = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2";
        Job job = job(42L, Stage.ACCEPTANCE, JobStatus.RUNNING,
                new LinkedHashMap<>(Map.of("branch", "agent/STEADTRACK-99")));
        Map<String, Object> raw = Map.of(
                "accepted", true,
                "sourceBranch", "agent/STEADTRACK-99",
                "sourceSha", sha40,
                "changedFiles", List.of("src/App.java"),
                "acceptanceTestCommands", List.of("mvn -B test"),
                "acceptanceTestsRef", "https://preview.example.com/STEADTRACK-99",
                "requirementSpecRef", "STEADTRACK-99");

        CompletionOutcome outcome = orchestrator.onStageComplete(
                job, project, item, "executor-a", raw, "验收通过", null);

        assertThat(outcome).isEqualTo(new CompletionOutcome(JobStatus.SUCCEEDED, null, false));
        ArgumentCaptor<AiCandidateCommand> cmdCaptor =
                ArgumentCaptor.forClass(AiCandidateCommand.class);
        verify(deliveryCandidateIngress).registerFromAiJob(cmdCaptor.capture());
        assertThat(cmdCaptor.getValue().projectId()).isEqualTo(PROJECT_ID);
        assertThat(cmdCaptor.getValue().workItemId()).isEqualTo(ITEM_ID);
        assertThat(cmdCaptor.getValue().aiJobId()).isEqualTo(42L);
        assertThat(cmdCaptor.getValue().sourceBranch()).isEqualTo("agent/STEADTRACK-99");
        assertThat(cmdCaptor.getValue().sourceSha()).isEqualTo(sha40);
        assertThat(cmdCaptor.getValue().changedFiles()).containsExactly("src/App.java");
        assertThat(cmdCaptor.getValue().acceptanceTestCommands()).containsExactly("mvn -B test");
        assertThat(cmdCaptor.getValue().acceptanceTestsRef())
                .isEqualTo("https://preview.example.com/STEADTRACK-99");
        assertThat(cmdCaptor.getValue().requirementSpecRef()).isEqualTo("STEADTRACK-99");

        verify(deliveryCandidateIngress).markSourceUpdatedIfActive(
                ITEM_ID, "agent/STEADTRACK-99", sha40);
        verify(repository).markSucceeded(eq(42L), anyMap());
        verify(repository, never()).insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(),
                anyString(), anyMap(), anyMap(), anyLong(), any(), any(), anyBoolean(), any());
        verify(jointIterationService, never()).create(anyString(), any(), anyString(), any());
    }

    @Test
    void acceptanceCompleteAutoCreatesSingleItemJointIterationWhenPolicyEnabled() {
        ProjectReleasePolicy autoPolicy = new ProjectReleasePolicy();
        autoPolicy.setProjectId(PROJECT_ID);
        autoPolicy.setDefaultBaseRef("release/main");
        autoPolicy.setAutoCreateSingleItemRelease(true);
        when(projectReleasePolicyService.getEffectivePolicy(PROJECT_ID)).thenReturn(autoPolicy);

        JointIterationDetailResponse detail = mock(JointIterationDetailResponse.class);
        when(detail.id()).thenReturn(88L);
        when(detail.jointIterationKey()).thenReturn("JI-88");
        when(jointIterationService.create(eq("STEADTRACK"), any(CreateJointIterationRequest.class),
                eq("ai-auto-ji-42"), any(SteadTrackPrincipal.class)))
                .thenReturn(new CreateOutcome(detail, true));

        String sha40 = "f".repeat(40);
        Job job = job(42L, Stage.ACCEPTANCE, JobStatus.RUNNING,
                new LinkedHashMap<>(Map.of("branch", "agent/STEADTRACK-99")));
        when(repository.findJob(42L)).thenReturn(Optional.of(job));

        CompletionOutcome outcome = orchestrator.onStageComplete(
                job, project, item, "executor-a",
                Map.of("accepted", true, "sourceSha", sha40), "验收通过", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        ArgumentCaptor<CreateJointIterationRequest> reqCaptor =
                ArgumentCaptor.forClass(CreateJointIterationRequest.class);
        verify(jointIterationService).create(eq("STEADTRACK"), reqCaptor.capture(),
                eq("ai-auto-ji-42"), any(SteadTrackPrincipal.class));
        assertThat(reqCaptor.getValue().workItemIds()).containsExactly(ITEM_ID);
        assertThat(reqCaptor.getValue().baseRef()).isEqualTo("release/main");
        assertThat(reqCaptor.getValue().autoPrecheck()).isTrue();
        verify(auditService).appendJobEvent(eq(job), eq("JOINT_ITERATION_AUTO_CREATED"),
                contains("JI-88"), any());
    }

    @Test
    void acceptanceCompleteWithInvalidShaFailsAndBlocksCandidateRegistration() {
        Job job = job(42L, Stage.ACCEPTANCE, JobStatus.RUNNING,
                new LinkedHashMap<>(Map.of("branch", "agent/STEADTRACK-99")));

        CompletionOutcome outcome = orchestrator.onStageComplete(
                job, project, item, "executor-a",
                Map.of("accepted", true, "sourceSha", "mock-short"), "验收通过", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.FAILED);
        verify(deliveryCandidateIngress, never()).registerFromAiJob(any());
        verify(repository).markFailed(eq(42L), anyMap(), eq("AI_INVALID_OUTPUT"),
                contains("40 位十六进制"));
    }

    @Test
    void codingCompleteNotifiesSourceUpdatedIfInActiveJointIteration() {
        when(effective.autoAdvance()).thenReturn(true);
        String newSha = "b".repeat(40);
        Job job = job(41L, Stage.CODING, JobStatus.RUNNING,
                new LinkedHashMap<>(Map.of("branch", "agent/STEADTRACK-99", "itemFingerprint", "fp-1")));
        Job nextJob = job(42L, Stage.TESTING, JobStatus.QUEUED, Map.of());
        when(repository.insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(), anyString(),
                anyMap(), anyMap(), anyLong(), any(), any(), anyBoolean(), any()))
                .thenReturn(nextJob);

        CompletionOutcome outcome = orchestrator.onStageComplete(
                job, project, item, "executor-a",
                Map.of("changed", true, "commitSha", newSha), "编码完成", null);

        assertThat(outcome).isEqualTo(new CompletionOutcome(JobStatus.SUCCEEDED, 42L, false));
        verify(deliveryCandidateIngress).markSourceUpdatedIfActive(
                ITEM_ID, "agent/STEADTRACK-99", newSha);
    }

    @Test
    void deprecatedReleaseStageCompleteFailsWithDeprecatedCode() {
        Job job = job(43L, Stage.RELEASE, JobStatus.RUNNING,
                new LinkedHashMap<>(Map.of("releaseRequireApproval", false)));

        CompletionOutcome outcome = orchestrator.onStageComplete(
                job, project, item, "executor-a",
                Map.of("merged", true, "mergeCommit", "c".repeat(40)), "ok", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.FAILED);
        verify(repository).markFailed(eq(43L), anyMap(), eq("AI_STAGE_DEPRECATED"),
                contains("发布"));
        verify(repository, never()).markSucceeded(anyLong(), anyMap());
    }

    @Test
    void approvalStaleIsNeverAutoRetriedEvenWhenRetryable() {
        Job job = job(42L, Stage.RELEASE, JobStatus.RUNNING, new LinkedHashMap<>());

        FailureOutcome outcome = orchestrator.onStageFail(job, project, item, "executor-a",
                "AI_APPROVAL_STALE", "stale", Map.of(), null, true);

        assertThat(outcome).isEqualTo(new FailureOutcome(JobStatus.FAILED, 1, null));
        verify(repository).markFailed(eq(42L), anyMap(), eq("AI_APPROVAL_STALE"), eq("stale"));
        verify(repository, never()).updateResult(anyLong(), any());
        verify(repository, never()).markQueuedForRetry(anyLong(), any(), anyInt(), any());
    }

    @Test
    void autoAdvanceClearsApprovalFieldsInNextPayloadAndEnqueuesAcceptance() {
        when(effective.autoAdvance()).thenReturn(true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("branch", "agent/STEADTRACK-99");
        payload.put("itemFingerprint", "fp-1");
        payload.put("approvalSha", "old-sha");
        payload.put("mergeApproved", true);
        payload.put("releaseRequireApproval", true);
        Job job = job(42L, Stage.TESTING, JobStatus.RUNNING, payload);
        Job nextJob = job(55L, Stage.ACCEPTANCE, JobStatus.QUEUED, Map.of());
        when(repository.insertJobWithPin(anyLong(), anyLong(), any(), any(), anyInt(), anyString(),
                anyMap(), anyMap(), anyLong(), any(), any(), anyBoolean(), any()))
                .thenReturn(nextJob);

        CompletionOutcome outcome = orchestrator.onStageComplete(
                job, project, item, "executor-a",
                Map.of("passed", true, "commands", List.of("mvn -B test")), "ok", null);

        assertThat(outcome).isEqualTo(new CompletionOutcome(JobStatus.SUCCEEDED, 55L, false));
        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        verify(repository).insertJobWithPin(eq(PROJECT_ID), eq(ITEM_ID), eq(Stage.ACCEPTANCE),
                eq(JobStatus.QUEUED), eq(1), eq("auto-42-ACCEPTANCE"), payloadCaptor.capture(),
                anyMap(), eq(ACTOR_ID), eq(TriggerMode.MANUAL), isNull(), eq(false),
                eq(TargetNodePin.none()));
        assertThat(payloadCaptor.getValue())
                .containsEntry("stage", "ACCEPTANCE")
                .containsEntry("triggerType", "STAGE")
                .containsEntry("triggerMode", "MANUAL")
                .containsEntry("attempt", 1)
                .containsEntry("autoRetryCount", 0)
                .containsEntry("previousJobId", 42L)
                .containsEntry("branch", "agent/STEADTRACK-99")
                .containsEntry("baseBranch", "main")
                .containsEntry("itemFingerprint", "fp-1")
                .containsEntry("releaseRequireApproval", true)
                .containsEntry("autoMerge", false)
                .containsEntry("lastExecutorName", "executor-a")
                .containsEntry("acceptanceTestCommands", List.of("mvn -B test"))
                .doesNotContainKeys("approvalSha", "mergeApproved", "targetNode");
        verify(auditService).appendJobEvent(eq(job), eq("STAGE_SUCCEEDED"),
                contains("自动进入下一阶段"), any());
        verify(auditService).appendJobEvent(eq(job), eq("NEXT_STAGE_QUEUED"), contains("#55"),
                any());
        verify(auditService).appendWorkItemEvent(eq(ITEM_ID), eq("ai_job_created"), isNull(),
                contains("#55 ACCEPTANCE"), eq(ACTOR_ID));
    }

    @Test
    void autoRetryBackfillsCommitShaAndBaseShaFromUpstreamChain() {
        Job upstreamCoding = new Job(46L, PROJECT_ID, ITEM_ID, Stage.CODING,
                JobStatus.SUCCEEDED, 1, "idem-46",
                new LinkedHashMap<>(Map.of("branch", "agent/STEADTRACK-99", "baseSha", "base-46")),
                new LinkedHashMap<>(Map.of("commitSha", "e".repeat(40))),
                null, null, null, null, null, null, false, null,
                OffsetDateTime.now(), OffsetDateTime.now(), ACTOR_ID,
                OffsetDateTime.now(), OffsetDateTime.now());
        when(repository.findJob(46L)).thenReturn(Optional.of(upstreamCoding));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("previousJobId", 46L);
        payload.put("branch", "agent/STEADTRACK-99");
        payload.put("itemFingerprint", "fp-1");
        Job testingJob = job(137L, Stage.TESTING, JobStatus.RUNNING, payload);

        FailureOutcome outcome = orchestrator.onStageFail(testingJob, project, item, "executor-a",
                "AI_TEST_FAILED", "unit test failed", Map.of(), null, true);

        assertThat(outcome.status()).isEqualTo(JobStatus.QUEUED);
        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        verify(repository).markQueuedForRetryWithPin(eq(137L), payloadCaptor.capture(),
                eq(2), any(), any());
        assertThat(payloadCaptor.getValue())
                .containsEntry("commitSha", "e".repeat(40))
                .containsEntry("baseSha", "base-46")
                .containsEntry("branch", "agent/STEADTRACK-99");
    }

    private static Job job(long id, Stage stage, JobStatus status, Map<String, Object> payload) {
        OffsetDateTime now = OffsetDateTime.now();
        return new Job(id, PROJECT_ID, ITEM_ID, stage, status, 1, "idem-" + id, payload,
                Map.of(), null, null, null, null, null, null, false, null, now, now, ACTOR_ID,
                now, now);
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return ArgumentCaptor.forClass(Map.class);
    }
}
