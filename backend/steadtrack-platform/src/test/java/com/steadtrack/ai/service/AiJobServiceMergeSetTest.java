package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckOutcome;
import com.steadtrack.ai.domain.AiModels.PrecheckResult;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.ApproveReleaseRequest;
import com.steadtrack.ai.dto.AiDtos.PrecheckRequest;
import com.steadtrack.ai.dto.AiDtos.RetryRequest;
import com.steadtrack.ai.dto.AiDtos.TriggerRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ReleaseModels.DeliveryCandidate;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import com.steadtrack.workitem.service.WorkItemQueryService.ItemContext;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link AiJobService} 与联合迭代分支保护、单任务发布停用及重试改分支的单元测试。
 */
class AiJobServiceMergeSetTest {

    private static final long PROJECT_ID = 1L;
    private static final long ITEM_ID = 99L;
    private static final long ACTOR_ID = 9L;
    private static final long FAILED_JOB_ID = 42L;
    private static final long RELEASE_JOB_ID = 43L;
    private static final long NEW_JOB_ID = 55L;

    private final AiRepository repository = mock(AiRepository.class);
    private final AiConfigService configService = mock(AiConfigService.class);
    private final AiPrecheckService precheckService = mock(AiPrecheckService.class);
    private final AiPrecheckFingerprint fingerprint = mock(AiPrecheckFingerprint.class);
    private final AiWorkflowOrchestrator orchestrator = mock(AiWorkflowOrchestrator.class);
    private final AiJobViewService jobViewService = mock(AiJobViewService.class);
    private final AiAuditService auditService = mock(AiAuditService.class);
    private final WorkItemQueryService workItemQueryService = mock(WorkItemQueryService.class);
    private final ProjectMapper projectMapper = mock(ProjectMapper.class);
    private final WorkItemMapper workItemMapper = mock(WorkItemMapper.class);
    private final WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
    private final AiRuntimeSettings runtimeSettings = mock(AiRuntimeSettings.class);
    private final AiExecutorRegistry executorRegistry = mock(AiExecutorRegistry.class);
    private final JointIterationRepository jointIterationRepository =
            mock(JointIterationRepository.class);
    private final AiJobService service = new AiJobService(new AiProperties(), repository,
            configService, precheckService, fingerprint, orchestrator, jobViewService,
            auditService, new AiSanitizer(), workItemQueryService, projectMapper,
            workItemMapper, workflowStateMapper, runtimeSettings, executorRegistry,
            jointIterationRepository);

    private Project project;
    private WorkItem item;
    private EffectiveConfig effective;
    private AiJobResponse response;

    @BeforeEach
    void setUp() {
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
        item.setDescription("描述");
        effective = mock(EffectiveConfig.class);
        when(effective.stageEnabled(any())).thenReturn(true);
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(projectMapper.findByIdActive(PROJECT_ID)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(ITEM_ID)).thenReturn(item);
        when(workItemQueryService.requireContext("STEADTRACK-99"))
                .thenReturn(new ItemContext(project, item));
        when(configService.effective(PROJECT_ID, ITEM_ID)).thenReturn(effective);
        when(configService.projectBaseBranch(anyLong(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(configService.projectWorkspacePath(anyLong())).thenReturn(null);
        when(fingerprint.itemFingerprint(item)).thenReturn("fp-1");
        when(jointIterationRepository.findActiveMemberByWorkItemId(ITEM_ID))
                .thenReturn(Optional.empty());
        response = mock(AiJobResponse.class);
        when(jobViewService.toResponse(any(), any(), any(), anyBoolean())).thenReturn(response);
    }

    @Test
    void triggerAndRetryRejectProtectedJointIterationStatesWithConflict() {
        Job job = job(FAILED_JOB_ID, Stage.CODING, JobStatus.FAILED,
                Map.of("branch", "agent/STEADTRACK-99"));
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(job));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(job);

        for (JointIterationStatus protectedStatus : List.of(
                JointIterationStatus.FROZEN,
                JointIterationStatus.QUEUED,
                JointIterationStatus.PUBLISHING)) {
            mockJointIterationMembership(12L, "JI-12", protectedStatus);

            assertProtectedJointIterationConflict("JI-12", protectedStatus, () ->
                    service.trigger("STEADTRACK-99", new TriggerRequest(null, null, null, null, null),
                            ACTOR_ID));
            assertProtectedJointIterationConflict("JI-12", protectedStatus, () ->
                    service.retryBranch(FAILED_JOB_ID, new RetryRequest(null, null), ACTOR_ID));
            assertProtectedJointIterationConflict("JI-12", protectedStatus, () ->
                    service.retry(FAILED_JOB_ID, new RetryRequest(null, null), ACTOR_ID));
        }

        verify(orchestrator, never()).enqueueJob(any(), any(), any(), anyString(), any(),
                anyString(), anyLong(), anyString(), anyString(), anyBoolean());
    }

    @Test
    void approveReleaseIsDisabledAndGuidesToJointReleasesConsole() {
        Job job = job(RELEASE_JOB_ID, Stage.RELEASE, JobStatus.WAITING_APPROVAL,
                Map.of("branch", "agent/STEADTRACK-99"));
        when(repository.findJob(RELEASE_JOB_ID)).thenReturn(Optional.of(job));

        assertThatThrownBy(() -> service.approveRelease(
                RELEASE_JOB_ID, new ApproveReleaseRequest("LGTM"), ACTOR_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("/projects/STEADTRACK/releases")
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode()).isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
                    assertThat(be.getHttpStatusOverride()).isEqualTo(410);
                });
        verify(repository, never()).markQueuedForApprovalWithPin(anyLong(), any(), any());
    }

    @Test
    void retryRejectsDeprecatedReleaseStage() {
        Job job = job(FAILED_JOB_ID, Stage.RELEASE, JobStatus.FAILED,
                Map.of("branch", "agent/STEADTRACK-99"));
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(job));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(job);

        assertThatThrownBy(() -> service.retryBranch(FAILED_JOB_ID,
                new RetryRequest(null, null), ACTOR_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode()).isEqualTo(ErrorCode.AI_STAGE_DISABLED);
                    assertThat(be.getHttpStatusOverride()).isEqualTo(410);
                });
        verify(precheckService, never()).evaluateForTrigger(anyString(), any(), anyLong());
    }

    @Test
    void retryAllowedWhenJointIterationIsStillActiveAndNotFrozen() {
        mockJointIterationMembership(15L, "JI-15", JointIterationStatus.ACTIVE);
        Job job = job(FAILED_JOB_ID, Stage.CODING, JobStatus.FAILED,
                new LinkedHashMap<>(Map.of(
                        "branch", "agent/STEADTRACK-99",
                        "changeCategory", "ADD_FIELD",
                        "bugSafeConfirmed", true)));
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(job));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(job);
        when(repository.findActiveJobForItem(ITEM_ID)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(eq("STEADTRACK-99"), any(PrecheckRequest.class),
                eq(ACTOR_ID))).thenReturn(new PrecheckOutcome(10L, PrecheckResult.PASS,
                List.of(), "v1", Map.of(), "CODING", "ADD_FIELD", true, OffsetDateTime.now()));
        Job newJob = job(NEW_JOB_ID, Stage.CODING, JobStatus.QUEUED, Map.of());
        when(orchestrator.enqueueJob(any(), any(), any(), anyString(), any(), anyString(),
                anyLong(), anyString(), anyString(), anyBoolean(), any(), any(), anyBoolean(),
                any())).thenReturn(newJob);

        assertThat(service.retry(FAILED_JOB_ID, new RetryRequest(null, null), ACTOR_ID))
                .isSameAs(response);
    }

    @Test
    void retryBranchCreatesNewBranchRetryJobAndClearsApprovalState() {
        Job job = job(FAILED_JOB_ID, Stage.CODING, JobStatus.FAILED,
                new LinkedHashMap<>(Map.of(
                        "branch", "agent/STEADTRACK-99",
                        "changeCategory", "ADD_FIELD",
                        "bugSafeConfirmed", true,
                        "approvalSha", "old-sha",
                        "mergeApproved", true,
                        "autoRetryCount", 2)));
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(job));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(job);
        when(repository.findActiveJobForItem(ITEM_ID)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(eq("STEADTRACK-99"), any(PrecheckRequest.class),
                eq(ACTOR_ID))).thenReturn(new PrecheckOutcome(11L, PrecheckResult.PASS,
                List.of(), "v1", Map.of(), "CODING", "ADD_FIELD", true, OffsetDateTime.now()));
        Job newJob = job(NEW_JOB_ID, Stage.CODING, JobStatus.QUEUED, Map.of());
        when(orchestrator.enqueueJob(any(), any(), any(), anyString(), any(), anyString(),
                anyLong(), anyString(), anyString(), anyBoolean(), any(), any(), anyBoolean(),
                any())).thenReturn(newJob);

        AiJobResponse result = service.retryBranch(FAILED_JOB_ID,
                new RetryRequest("请修复", null), ACTOR_ID);

        assertThat(result).isSameAs(response);
        CapturedEnqueue enqueue = captureEnqueue();
        assertThat(enqueue.stage).isEqualTo(Stage.CODING);
        assertThat(enqueue.idempotencyKey).startsWith("retry-branch-42-2-");
        assertThat(enqueue.payload).containsEntry("branch", "agent/STEADTRACK-99-r2")
                .containsEntry("autoMerge", false)
                .containsEntry("feedback", "请修复")
                .doesNotContainKeys("approvalSha", "mergeApproved", "approvalWaitingSince",
                        "approvedAt");
        verify(repository).lockItem(ITEM_ID);
    }

    @Test
    void retryReuseBranchKeepsOriginalBranch() {
        Job job = job(FAILED_JOB_ID, Stage.CODING, JobStatus.FAILED,
                new LinkedHashMap<>(Map.of(
                        "branch", "agent/STEADTRACK-99",
                        "baseBranch", "main")));
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(job));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(job);
        when(repository.findActiveJobForItem(ITEM_ID)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(eq("STEADTRACK-99"), any(PrecheckRequest.class),
                eq(ACTOR_ID))).thenReturn(new PrecheckOutcome(12L, PrecheckResult.PASS,
                List.of(), "v1", Map.of(), "CODING", "ADD_FIELD", false, OffsetDateTime.now()));
        Job newJob = job(NEW_JOB_ID, Stage.CODING, JobStatus.QUEUED, Map.of());
        when(orchestrator.enqueueJob(any(), any(), any(), anyString(), any(), anyString(),
                anyLong(), anyString(), anyString(), anyBoolean(), any(), any(), anyBoolean(),
                any())).thenReturn(newJob);

        assertThat(service.retry(FAILED_JOB_ID, new RetryRequest(null, null), ACTOR_ID))
                .isSameAs(response);

        CapturedEnqueue enqueue = captureEnqueue();
        assertThat(enqueue.payload).containsEntry("branch", "agent/STEADTRACK-99")
                .containsEntry("attempt", 2);
    }

    @Test
    void retryAcceptanceInheritsCommitShaAndBaseShaFromUpstreamChain() {
        Job testingJob = new Job(46L, PROJECT_ID, ITEM_ID, Stage.TESTING,
                JobStatus.SUCCEEDED, 1, "idem-46",
                new LinkedHashMap<>(Map.of("branch", "agent/STEADTRACK-99", "baseSha", "base-sha-1")),
                new LinkedHashMap<>(Map.of("commitSha", "a".repeat(40))),
                null, null, null, null, null, null, false, null,
                OffsetDateTime.now(), OffsetDateTime.now(), ACTOR_ID,
                OffsetDateTime.now(), OffsetDateTime.now());
        Job failedAcceptance = job(137L, Stage.ACCEPTANCE, JobStatus.FAILED,
                new LinkedHashMap<>(Map.of(
                        "previousJobId", 46L,
                        "branch", "agent/STEADTRACK-99",
                        "changeCategory", "ADD_FIELD",
                        "bugSafeConfirmed", true)));
        Job retriedJob = job(150L, Stage.ACCEPTANCE, JobStatus.QUEUED, Map.of());
        when(repository.findJob(137L)).thenReturn(Optional.of(failedAcceptance));
        when(repository.lockJob(137L)).thenReturn(failedAcceptance);
        when(repository.findJob(46L)).thenReturn(Optional.of(testingJob));
        when(repository.findActiveJobForItem(ITEM_ID)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(eq("STEADTRACK-99"), any(PrecheckRequest.class),
                eq(ACTOR_ID))).thenReturn(new PrecheckOutcome(88L, PrecheckResult.PASS, List.of(),
                "v1", Map.of(), "ACCEPTANCE", "ADD_FIELD", true, OffsetDateTime.now()));
        when(orchestrator.enqueueJob(any(), any(), any(), anyString(), any(), anyString(),
                anyLong(), anyString(), anyString(), anyBoolean(), any(), any(), anyBoolean(),
                any())).thenReturn(retriedJob);

        service.retry(137L, new RetryRequest(null, "idem-retry-150"), ACTOR_ID);

        CapturedEnqueue captured = captureEnqueue();
        assertThat(captured.stage()).isEqualTo(Stage.ACCEPTANCE);
        assertThat(captured.triggerType()).isEqualTo("RETRY");
        assertThat(captured.payload())
                .containsEntry("retryOfJobId", 137L)
                .containsEntry("previousJobId", 46L)
                .containsEntry("branch", "agent/STEADTRACK-99")
                .containsEntry("commitSha", "a".repeat(40))
                .containsEntry("baseSha", "base-sha-1");
    }

    @Test
    void retryBranchClearsOldCommitShaForNewBranch() {
        Job failedCoding = job(FAILED_JOB_ID, Stage.CODING, JobStatus.FAILED,
                new LinkedHashMap<>(Map.of(
                        "branch", "agent/STEADTRACK-99",
                        "commitSha", "old-branch-sha",
                        "changeCategory", "ADD_FIELD",
                        "bugSafeConfirmed", true)));
        Job retriedJob = job(NEW_JOB_ID, Stage.CODING, JobStatus.QUEUED, Map.of());
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(failedCoding));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(failedCoding);
        when(repository.findActiveJobForItem(ITEM_ID)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(eq("STEADTRACK-99"), any(PrecheckRequest.class),
                eq(ACTOR_ID))).thenReturn(new PrecheckOutcome(89L, PrecheckResult.PASS, List.of(),
                "v1", Map.of(), "CODING", "ADD_FIELD", true, OffsetDateTime.now()));
        when(orchestrator.enqueueJob(any(), any(), any(), anyString(), any(), anyString(),
                anyLong(), anyString(), anyString(), anyBoolean(), any(), any(), anyBoolean(),
                any())).thenReturn(retriedJob);

        service.retryBranch(FAILED_JOB_ID, new RetryRequest(null, "idem-retry-branch"), ACTOR_ID);

        CapturedEnqueue captured = captureEnqueue();
        assertThat(captured.payload())
                .containsEntry("branch", "agent/STEADTRACK-99-r2")
                .doesNotContainKeys("commitSha", "headSha", "commit");
    }

    @Test
    void triggerAndRetryRejectRolledBackWorkItemStillOnRevertedCommit() {
        String oldSha = "1".repeat(40);
        String latestBaseSha = "2".repeat(40);
        mockRolledBackSnapshot(700L, "release/JI-88", "rollback/JI-88", oldSha,
                OffsetDateTime.now().minusMinutes(10));

        ReleaseGitLabGateway gitLabGateway = mock(ReleaseGitLabGateway.class);
        when(gitLabGateway.getBranchHeadSha(PROJECT_ID, "agent/STEADTRACK-99")).thenReturn(oldSha);
        when(gitLabGateway.getBranchHeadSha(PROJECT_ID, "main")).thenReturn(latestBaseSha);
        service.setReleaseGitLabGateway(gitLabGateway);

        Job failedCoding = job(FAILED_JOB_ID, Stage.CODING, JobStatus.FAILED,
                Map.of("branch", "agent/STEADTRACK-99", "commitSha", oldSha));
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(failedCoding));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(failedCoding);

        long failedTestingId = 44L;
        Job failedTesting = job(failedTestingId, Stage.TESTING, JobStatus.FAILED,
                Map.of("branch", "agent/STEADTRACK-99", "commitSha", oldSha));
        when(repository.findJob(failedTestingId)).thenReturn(Optional.of(failedTesting));
        when(repository.lockJob(failedTestingId)).thenReturn(failedTesting);

        assertRollbackReplayRequired(latestBaseSha, () -> service.trigger(
                "STEADTRACK-99", new TriggerRequest(null, null, null, null, null), ACTOR_ID));
        assertRollbackReplayRequired(latestBaseSha, () -> service.retry(
                FAILED_JOB_ID, new RetryRequest(null, null), ACTOR_ID));
        assertRollbackReplayRequired(latestBaseSha, () -> service.retryBranch(
                failedTestingId, new RetryRequest(null, null), ACTOR_ID));

        verify(orchestrator, never()).enqueueJob(any(), any(), any(), anyString(), any(),
                anyString(), anyLong(), anyString(), anyString(), anyBoolean(), any(), any(),
                anyBoolean(), any());
    }

    @Test
    void triggerRejectsRolledBackWorkItemWhenRemoteUnavailableAndNoReplayRecorded() {
        String oldSha = "3".repeat(40);
        OffsetDateTime rolledBackAt = OffsetDateTime.now().minusMinutes(5);
        ReleaseSnapshot snap = mockRolledBackSnapshot(701L, "release/JI-89", "rollback/JI-89",
                oldSha, rolledBackAt);
        snap.setRollbackCommitSha("4".repeat(40));

        DeliveryCandidate staleCandidate = new DeliveryCandidate();
        staleCandidate.setWorkItemId(ITEM_ID);
        staleCandidate.setSourceBranch("agent/STEADTRACK-99");
        staleCandidate.setSourceSha(oldSha);
        staleCandidate.setUpdatedAt(rolledBackAt.minusMinutes(20));
        when(jointIterationRepository.findCandidateByWorkItemId(ITEM_ID))
                .thenReturn(Optional.of(staleCandidate));

        assertRollbackReplayRequired("4".repeat(40), () -> service.trigger(
                "STEADTRACK-99", new TriggerRequest(null, null, null, null, null), ACTOR_ID));
    }

    @Test
    void retryBranchOnCodingAllowsRolledBackItemAndInjectsLatestBaseSha() {
        String oldSha = "5".repeat(40);
        String latestBaseSha = "6".repeat(40);
        mockRolledBackSnapshot(702L, "release/JI-90", "rollback/JI-90", oldSha,
                OffsetDateTime.now().minusMinutes(10));

        ReleaseGitLabGateway gitLabGateway = mock(ReleaseGitLabGateway.class);
        when(gitLabGateway.getBranchHeadSha(PROJECT_ID, "main")).thenReturn(latestBaseSha);
        service.setReleaseGitLabGateway(gitLabGateway);

        Job failedCoding = job(FAILED_JOB_ID, Stage.CODING, JobStatus.FAILED,
                new LinkedHashMap<>(Map.of(
                        "branch", "agent/STEADTRACK-99",
                        "commitSha", oldSha,
                        "changeCategory", "ADD_FIELD",
                        "bugSafeConfirmed", true)));
        when(repository.findJob(FAILED_JOB_ID)).thenReturn(Optional.of(failedCoding));
        when(repository.lockJob(FAILED_JOB_ID)).thenReturn(failedCoding);
        when(repository.findActiveJobForItem(ITEM_ID)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(eq("STEADTRACK-99"), any(PrecheckRequest.class),
                eq(ACTOR_ID))).thenReturn(new PrecheckOutcome(90L, PrecheckResult.PASS, List.of(),
                "v1", Map.of(), "CODING", "ADD_FIELD", true, OffsetDateTime.now()));
        Job newJob = job(NEW_JOB_ID, Stage.CODING, JobStatus.QUEUED, Map.of());
        when(orchestrator.enqueueJob(any(), any(), any(), anyString(), any(), anyString(),
                anyLong(), anyString(), anyString(), anyBoolean(), any(), any(), anyBoolean(),
                any())).thenReturn(newJob);

        service.retryBranch(FAILED_JOB_ID, new RetryRequest(null, "idem-replay"), ACTOR_ID);

        CapturedEnqueue captured = captureEnqueue();
        assertThat(captured.payload())
                .containsEntry("branch", "agent/STEADTRACK-99-r2")
                .containsEntry("baseSha", latestBaseSha)
                .containsEntry("reapplyFromBaseSha", latestBaseSha)
                .containsEntry("rolledBackReleaseTag", "release/JI-90");
    }

    @Test
    void triggerAllowedAfterRolledBackItemReplayedOnCleanCommit() {
        String oldSha = "7".repeat(40);
        String newReplayedSha = "8".repeat(40);
        mockRolledBackSnapshot(703L, "release/JI-91", "rollback/JI-91", oldSha,
                OffsetDateTime.now().minusMinutes(10));

        ReleaseGitLabGateway gitLabGateway = mock(ReleaseGitLabGateway.class);
        when(gitLabGateway.getBranchHeadSha(PROJECT_ID, "agent/STEADTRACK-99"))
                .thenReturn(newReplayedSha);
        service.setReleaseGitLabGateway(gitLabGateway);

        when(repository.findActiveJobForItem(ITEM_ID)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(eq("STEADTRACK-99"), any(PrecheckRequest.class),
                eq(ACTOR_ID))).thenReturn(new PrecheckOutcome(91L, PrecheckResult.PASS, List.of(),
                "v1", Map.of(), "CODING", "ADD_FIELD", true, OffsetDateTime.now()));
        Job newJob = job(NEW_JOB_ID, Stage.CODING, JobStatus.QUEUED, Map.of());
        when(orchestrator.enqueueJob(any(), any(), any(), anyString(), any(), anyString(),
                anyLong(), anyString(), anyString(), anyBoolean(), any(), any(), anyBoolean(),
                any())).thenReturn(newJob);

        service.trigger("STEADTRACK-99", new TriggerRequest("CODING", null, null, null, null),
                ACTOR_ID);

        CapturedEnqueue captured = captureEnqueue();
        assertThat(captured.payload()).containsEntry("branch", "agent/STEADTRACK-99");
    }

    private ReleaseSnapshot mockRolledBackSnapshot(long revId, String releaseTag,
            String rollbackTag, String oldSha, OffsetDateTime rolledBackAt) {
        ReleaseSnapshot snap = new ReleaseSnapshot();
        snap.setId(800L);
        snap.setProjectId(PROJECT_ID);
        snap.setRevisionId(revId);
        snap.setBaseRef("main");
        snap.setBaseShaBeforeRelease("0".repeat(40));
        snap.setReleaseTag(releaseTag);
        snap.setRolledBack(true);
        snap.setRollbackTag(rollbackTag);
        snap.setRollbackCommitSha("9".repeat(40));
        snap.setRolledBackAt(rolledBackAt);
        when(jointIterationRepository.findLatestPublishedSnapshotForWorkItem(ITEM_ID))
                .thenReturn(Optional.of(snap));

        JointIterationMember oldMember = new JointIterationMember();
        oldMember.setWorkItemId(ITEM_ID);
        oldMember.setItemKey("STEADTRACK-99");
        oldMember.setSourceBranch("agent/STEADTRACK-99");
        oldMember.setSourceSha(oldSha);
        oldMember.setEffectiveSha(oldSha);
        when(jointIterationRepository.listMembersByRevision(revId))
                .thenReturn(List.of(oldMember));
        return snap;
    }

    private static void assertRollbackReplayRequired(String expectedBaseSha,
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("新建干净分支")
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode()).isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
                    assertThat(be.getPayload()).isInstanceOf(Map.class);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> payload = (Map<String, Object>) be.getPayload();
                    assertThat(payload)
                            .containsEntry("requiresReplay", true)
                            .containsEntry("latestBaseSha", expectedBaseSha);
                });
    }

    private void mockJointIterationMembership(long jiId, String jiKey, JointIterationStatus status) {
        JointIterationMember member = new JointIterationMember();
        member.setJointIterationId(jiId);
        member.setWorkItemId(ITEM_ID);
        member.setActive(true);
        when(jointIterationRepository.findActiveMemberByWorkItemId(ITEM_ID))
                .thenReturn(Optional.of(member));
        JointIteration ji = new JointIteration();
        ji.setId(jiId);
        ji.setStatus(status);
        when(jointIterationRepository.findJointIteration(jiId)).thenReturn(Optional.of(ji));
    }

    private static void assertProtectedJointIterationConflict(String jiKey,
            JointIterationStatus status,
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(jiKey)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode()).isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
                    assertThat(be.getPayload()).isInstanceOf(Map.class);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> payload = (Map<String, Object>) be.getPayload();
                    assertThat(payload).containsEntry("jointIterationKey", jiKey)
                            .containsEntry("status", status.name());
                });
    }

    private CapturedEnqueue captureEnqueue() {
        ArgumentCaptor<Project> projectCaptor = ArgumentCaptor.forClass(Project.class);
        ArgumentCaptor<WorkItem> itemCaptor = ArgumentCaptor.forClass(WorkItem.class);
        ArgumentCaptor<Stage> stageCaptor = ArgumentCaptor.forClass(Stage.class);
        ArgumentCaptor<String> idemCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        ArgumentCaptor<String> triggerCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Long> actorCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> eventCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Boolean> notifyCaptor = ArgumentCaptor.forClass(Boolean.class);
        verify(orchestrator).enqueueJob(projectCaptor.capture(), itemCaptor.capture(),
                stageCaptor.capture(), idemCaptor.capture(), payloadCaptor.capture(),
                triggerCaptor.capture(), actorCaptor.capture(), eventCaptor.capture(),
                commentCaptor.capture(), notifyCaptor.capture(), any(), any(), anyBoolean(),
                any());
        return new CapturedEnqueue(projectCaptor.getValue(), itemCaptor.getValue(),
                stageCaptor.getValue(), idemCaptor.getValue(), payloadCaptor.getValue(),
                triggerCaptor.getValue(), actorCaptor.getValue(), eventCaptor.getValue(),
                commentCaptor.getValue(), notifyCaptor.getValue());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }

    private static Job job(long id, Stage stage, JobStatus status, Map<String, Object> payload) {
        OffsetDateTime now = OffsetDateTime.now();
        return new Job(id, PROJECT_ID, ITEM_ID, stage, status, 1, "idem-" + id, payload,
                Map.of(), null, null, null, null, null, null, false, null, now, now,
                ACTOR_ID, now, now);
    }

    private record CapturedEnqueue(Object project, Object item, Stage stage,
            String idempotencyKey, Map<String, Object> payload, String triggerType,
            long actorId, String eventMessage, String comment, boolean notifyStakeholders) {}
}
