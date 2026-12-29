package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.CompletionOutcome;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.FailureOutcome;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.StageEffortService;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * STEADTRACK-65：AI 自动创建的开发与验收子任务状态随阶段联动更新的单元测试。
 */
class AiWorkflowOrchestratorSubtaskStateTest {

    private static final long PROJECT_ID = 7L;
    private static final long PARENT_ID = 100L;
    private static final long ACTOR_ID = 1L;
    private static final long STATE_TODO = 10L;
    private static final long STATE_DOING = 20L;
    private static final long STATE_VERIFY = 30L;
    private static final long STATE_PENDING_RELEASE = 35L;
    private static final long STATE_DONE = 40L;
    private static final long STATE_CANCELED = 50L;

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
    private Map<Long, WorkItem> store;
    private AtomicLong nextItemId;
    private AtomicLong nextSeq;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        auditService = mock(AiAuditService.class);
        fingerprint = mock(AiPrecheckFingerprint.class);
        projectMapper = mock(ProjectMapper.class);
        workflowStateMapper = mock(WorkflowStateMapper.class);
        workItemMapper = mock(WorkItemMapper.class);

        orchestrator = new AiWorkflowOrchestrator(new AiProperties(), repository, configService,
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
        parent.setTitle("子任务状态联动修复");
        parent.setStateId(STATE_TODO);
        parent.setPriority("P1");
        parent.setVersion(0L);

        store = new LinkedHashMap<>();
        store.put(PARENT_ID, parent);
        nextItemId = new AtomicLong(200L);
        nextSeq = new AtomicLong(100L);

        setupDefaultStates();
        setupDefaultItemStoreMocks();
        setupDefaultConfigMocks();
    }

    private void setupDefaultStates() {
        WorkflowState todo = state(STATE_TODO, "待办", "todo", false);
        WorkflowState doing = state(STATE_DOING, "进行中", "doing", false);
        WorkflowState verify = state(STATE_VERIFY, "待验收", "doing", true);
        WorkflowState pendingRelease = state(STATE_PENDING_RELEASE, "待发布审核", "doing", false);
        WorkflowState done = state(STATE_DONE, "已完成", "done", false);
        WorkflowState canceled = state(STATE_CANCELED, "已取消", "canceled", false);

        when(workflowStateMapper.findDefaultTodoState(PROJECT_ID)).thenReturn(todo);
        when(workflowStateMapper.findVerificationState(PROJECT_ID)).thenReturn(verify);
        when(workflowStateMapper.findDefaultDoingState(PROJECT_ID, STATE_VERIFY)).thenReturn(doing);
        when(workflowStateMapper.findDefaultDoingState(PROJECT_ID, null)).thenReturn(doing);
        when(workflowStateMapper.findDefaultDoneState(PROJECT_ID)).thenReturn(done);
        when(repository.findPendingReleaseStateId(PROJECT_ID))
                .thenReturn(Optional.of(STATE_PENDING_RELEASE));

        when(workflowStateMapper.findById(STATE_TODO, PROJECT_ID)).thenReturn(todo);
        when(workflowStateMapper.findById(STATE_DOING, PROJECT_ID)).thenReturn(doing);
        when(workflowStateMapper.findById(STATE_VERIFY, PROJECT_ID)).thenReturn(verify);
        when(workflowStateMapper.findById(STATE_PENDING_RELEASE, PROJECT_ID))
                .thenReturn(pendingRelease);
        when(workflowStateMapper.findById(STATE_DONE, PROJECT_ID)).thenReturn(done);
        when(workflowStateMapper.findById(STATE_CANCELED, PROJECT_ID)).thenReturn(canceled);

        Map<Long, String> stateNames = Map.of(
                STATE_TODO, "待办",
                STATE_DOING, "进行中",
                STATE_VERIFY, "待验收",
                STATE_PENDING_RELEASE, "待发布审核",
                STATE_DONE, "已完成",
                STATE_CANCELED, "已取消");
        when(repository.findStateNames(anyCollection())).thenAnswer(inv -> {
            Collection<Long> ids = inv.getArgument(0);
            Map<Long, String> result = new LinkedHashMap<>();
            for (Long id : ids) {
                if (stateNames.containsKey(id)) {
                    result.put(id, stateNames.get(id));
                }
            }
            return result;
        });
    }

    private void setupDefaultItemStoreMocks() {
        when(projectMapper.nextSeq(PROJECT_ID)).thenAnswer(inv -> nextSeq.incrementAndGet());
        when(workItemMapper.insert(any(WorkItem.class))).thenAnswer(inv -> {
            WorkItem item = inv.getArgument(0);
            if (item.getId() == null) {
                item.setId(nextItemId.incrementAndGet());
            }
            if (item.getVersion() == null) {
                item.setVersion(0L);
            }
            store.put(item.getId(), copyItem(item));
            return 1;
        });
        when(workItemMapper.findByIdIncludingDeleted(anyLong())).thenAnswer(inv -> {
            WorkItem found = store.get(inv.getArgument(0));
            return found == null ? null : copyItem(found);
        });
        when(workItemMapper.updateStateWithVersion(anyLong(), anyLong(), anyLong(), anyBoolean()))
                .thenAnswer(inv -> {
                    long id = inv.getArgument(0);
                    long expectedVersion = inv.getArgument(1);
                    long targetStateId = inv.getArgument(2);
                    WorkItem current = store.get(id);
                    if (current == null || current.getDeletedAt() != null) {
                        return 0;
                    }
                    long actualVersion = current.getVersion() == null ? 0L : current.getVersion();
                    if (actualVersion != expectedVersion) {
                        return 0;
                    }
                    current.setStateId(targetStateId);
                    current.setVersion(actualVersion + 1);
                    return 1;
                });
        when(repository.findOpenChildByLabel(eq(PARENT_ID), anyString())).thenAnswer(inv -> {
            String label = inv.getArgument(1);
            return store.values().stream()
                    .filter(w -> Long.valueOf(PARENT_ID).equals(w.getParentId()))
                    .filter(w -> w.getDeletedAt() == null)
                    .filter(w -> hasLabel(w, label))
                    .filter(w -> !isTerminalStateId(w.getStateId()))
                    .map(WorkItem::getId)
                    .max(Long::compareTo);
        });
    }

    private void setupDefaultConfigMocks() {
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.enabled()).thenReturn(true);
        when(effective.autoAdvance()).thenReturn(false);
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(effective.stageTimeoutSeconds()).thenReturn(7200);
        when(effective.maxRetries()).thenReturn(2);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.stageEnabled(any(Stage.class))).thenReturn(true);
        when(configService.effective(PROJECT_ID, PARENT_ID)).thenReturn(effective);
        when(fingerprint.itemFingerprint(any(WorkItem.class))).thenReturn("fp-1");
        when(auditService.eventData(any())).thenReturn(Map.of());
    }

    @Test
    void codingStartAndSuccessTransitionDevChildThroughDoingToDoneWithAuditEvents() {
        Job codingJob = job(90L, Stage.CODING, JobStatus.RUNNING, false, Map.of());

        orchestrator.onStageStarted(codingJob, project, parent, "win-gemini");

        WorkItem devChild = findStoredChild(AiWorkflowOrchestrator.LABEL_DEV);
        assertThat(devChild).isNotNull();
        assertThat(devChild.getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(devChild.getId(), "state_id",
                String.valueOf(STATE_TODO), String.valueOf(STATE_DOING), ACTOR_ID);

        CompletionOutcome outcome = orchestrator.onStageComplete(codingJob, project, parent,
                "win-gemini", Map.of("success", true, "changed", true), "开发完成", null);
        assertThat(outcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);

        WorkItem updatedDev = store.get(devChild.getId());
        assertThat(updatedDev.getStateId()).isEqualTo(STATE_DONE);
        verify(auditService).appendWorkItemEvent(devChild.getId(), "state_id",
                String.valueOf(STATE_DOING), String.valueOf(STATE_DONE), ACTOR_ID);

        WorkItem verifyChild = findStoredChild(AiWorkflowOrchestrator.LABEL_VERIFY);
        assertThat(verifyChild).isNotNull();
        assertThat(verifyChild.getStateId()).isEqualTo(STATE_TODO);
    }

    @Test
    void codingNoChangesAlsoMarksDevChildDone() {
        WorkItem devChild = registerChild(301L, AiWorkflowOrchestrator.LABEL_DEV, STATE_DOING);
        Job codingJob = job(91L, Stage.CODING, JobStatus.RUNNING, false, Map.of());

        CompletionOutcome outcome = orchestrator.onStageComplete(codingJob, project, parent,
                "win-gemini", Map.of("success", true, "noChanges", true), "无改动", null);

        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DONE);
        verify(auditService).appendWorkItemEvent(devChild.getId(), "state_id",
                String.valueOf(STATE_DOING), String.valueOf(STATE_DONE), ACTOR_ID);
    }

    @Test
    void testingAndAcceptanceLifecycleTransitionsVerifyChildIdempotentlyToDone() {
        WorkItem verifyChild = registerChild(302L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_TODO);
        Job testingJob = job(92L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());

        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService, times(1)).appendWorkItemEvent(
                verifyChild.getId(), "state_id",
                String.valueOf(STATE_TODO), String.valueOf(STATE_DOING), ACTOR_ID);

        // TESTING 成功时不提前标记验收子任务为已完成
        orchestrator.onStageComplete(testingJob, project, parent, "win-gemini",
                Map.of("passed", true), "测试通过", null);
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService, never()).appendWorkItemEvent(
                eq(verifyChild.getId()), eq("state_id"), any(), eq(String.valueOf(STATE_DONE)),
                anyLong());

        // ACCEPTANCE 开始时子任务已在进行中：幂等，不重复更新和写审计事件
        Job acceptanceJob = job(93L, Stage.ACCEPTANCE, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(acceptanceJob, project, parent, "win-gemini");
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(workItemMapper, times(1)).updateStateWithVersion(
                eq(verifyChild.getId()), anyLong(), eq(STATE_DOING), eq(false));
        verify(auditService, times(1)).appendWorkItemEvent(
                verifyChild.getId(), "state_id",
                String.valueOf(STATE_TODO), String.valueOf(STATE_DOING), ACTOR_ID);

        // ACCEPTANCE 成功时流转至已完成并记录 state_id 审计事件
        orchestrator.onStageComplete(acceptanceJob, project, parent, "win-gemini",
                Map.of("accepted", true), "验收通过", null);
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DONE);
        verify(auditService).appendWorkItemEvent(
                verifyChild.getId(), "state_id",
                String.valueOf(STATE_DOING), String.valueOf(STATE_DONE), ACTOR_ID);
    }

    @Test
    void directAcceptanceStartTransitionsTodoVerifyChildToDoing() {
        WorkItem verifyChild = registerChild(303L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_TODO);
        Job acceptanceJob = job(94L, Stage.ACCEPTANCE, JobStatus.RUNNING, false, Map.of());

        orchestrator.onStageStarted(acceptanceJob, project, parent, "win-gemini");

        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(
                verifyChild.getId(), "state_id",
                String.valueOf(STATE_TODO), String.valueOf(STATE_DOING), ACTOR_ID);
    }

    @Test
    void stageFailureTimeoutAndRetryNeverMarkChildDoneAndLeaveAuditNotes() {
        WorkItem devChild = registerChild(304L, AiWorkflowOrchestrator.LABEL_DEV, STATE_DOING);
        WorkItem verifyChild = registerChild(305L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_DOING);

        // 1) CODING 自动重试：不标记已完成，在子任务记录 ai_stage_retry 事件
        Job retryCodingJob = job(95L, Stage.CODING, JobStatus.RUNNING, false, Map.of());
        FailureOutcome retryOutcome = orchestrator.onStageFail(retryCodingJob, project, parent,
                "win-gemini", "AI_CODING_FAILED", "单测失败", null, null, true);
        assertThat(retryOutcome.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(eq(devChild.getId()), eq("ai_stage_retry"),
                isNull(), contains("AI_CODING_FAILED"), eq(ACTOR_ID));

        // 2) CODING 不可重试最终失败：不标记已完成，在子任务写失败事件与备注
        FailureOutcome failedOutcome = orchestrator.onStageFail(retryCodingJob, project, parent,
                "win-gemini", "AI_CODING_FAILED", "编译错误", null, null, false);
        assertThat(failedOutcome.status()).isEqualTo(JobStatus.FAILED);
        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(eq(devChild.getId()), eq("ai_stage_failed"),
                isNull(), contains("AI_CODING_FAILED"), eq(ACTOR_ID));
        verify(auditService).addComment(eq(devChild.getId()), eq(ACTOR_ID),
                contains("未标记为已完成"));

        // 3) ACCEPTANCE 显式拒绝：不标记验收子任务已完成，记录失败事件与备注
        Job acceptanceJob = job(96L, Stage.ACCEPTANCE, JobStatus.RUNNING, false, Map.of());
        CompletionOutcome rejected = orchestrator.onStageComplete(acceptanceJob, project, parent,
                "win-gemini", Map.of("accepted", false), "验收不通过", null);
        assertThat(rejected.status()).isEqualTo(JobStatus.FAILED);
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(eq(verifyChild.getId()), eq("ai_stage_failed"),
                isNull(), contains("AI_ACCEPTANCE_REJECTED"), eq(ACTOR_ID));
        verify(auditService).addComment(eq(verifyChild.getId()), eq(ACTOR_ID),
                contains("未标记为已完成"));

        // 4) 超时失败：不标记已完成，记录超时事件与备注
        Job timeoutJob = job(97L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageTimeout(timeoutJob, project, parent, 7200);
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(eq(verifyChild.getId()), eq("ai_stage_timeout"),
                isNull(), contains("AI_TIMEOUT"), eq(ACTOR_ID));

        // 5) 租约过期且超过重试上限：不标记已完成，记录失败事件与备注
        Job expiredJob = new Job(106L, PROJECT_ID, PARENT_ID, Stage.CODING, JobStatus.RUNNING, 3,
                "idem-106", Map.of(), Map.of(), null, null, "win-gemini",
                OffsetDateTime.now(ZoneOffset.ofHours(8)).minusMinutes(5),
                OffsetDateTime.now(ZoneOffset.ofHours(8)).minusMinutes(10), null,
                false, null, OffsetDateTime.now(ZoneOffset.ofHours(8)).minusMinutes(15), null,
                ACTOR_ID, OffsetDateTime.now(ZoneOffset.ofHours(8)).minusMinutes(20),
                OffsetDateTime.now(ZoneOffset.ofHours(8)), TriggerMode.MANUAL,
                ProjectConfigMode.GLOBAL, false, "win-gemini");
        FailureOutcome expiredOutcome = orchestrator.onLeaseExpired(expiredJob, project, parent);
        assertThat(expiredOutcome.status()).isEqualTo(JobStatus.FAILED);
        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(eq(devChild.getId()), eq("ai_stage_failed"),
                isNull(), contains("AI_LEASE_EXPIRED"), eq(ACTOR_ID));

        verify(workItemMapper, never()).updateStateWithVersion(
                eq(devChild.getId()), anyLong(), eq(STATE_DONE), eq(true));
        verify(workItemMapper, never()).updateStateWithVersion(
                eq(verifyChild.getId()), anyLong(), eq(STATE_DONE), eq(true));
    }

    @Test
    void cancelAndSafePointCancelNeverMarkChildDoneAndLeaveAuditNotes() {
        WorkItem devChild = registerChild(306L, AiWorkflowOrchestrator.LABEL_DEV, STATE_DOING);
        Job cancelRequestedJob = job(98L, Stage.CODING, JobStatus.RUNNING, true, Map.of());

        // 即使执行器回调 complete，因 cancelRequested=true 收敛为 CANCELED，不得把子任务标为已完成
        CompletionOutcome outcome = orchestrator.onStageComplete(cancelRequestedJob, project, parent,
                "win-gemini", Map.of("success", true, "changed", true), "安全点退出", null);
        assertThat(outcome.status()).isEqualTo(JobStatus.CANCELED);
        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(workItemMapper, never()).updateStateWithVersion(
                eq(devChild.getId()), anyLong(), eq(STATE_DONE), eq(true));
        verify(auditService).appendWorkItemEvent(eq(devChild.getId()), eq("ai_job_canceled"),
                isNull(), contains("canceled"), eq(ACTOR_ID));
        verify(auditService).addComment(eq(devChild.getId()), eq(ACTOR_ID),
                contains("未标记为已完成"));

        // 人工接管取消验收任务：同样不标为已完成
        WorkItem verifyChild = registerChild(307L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_DOING);
        Job acceptanceJob = job(99L, Stage.ACCEPTANCE, JobStatus.QUEUED, false, Map.of());
        orchestrator.finalizeCancel(acceptanceJob, project, parent, "人工接管", 2L, true);
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(auditService).appendWorkItemEvent(eq(verifyChild.getId()), eq("ai_job_canceled"),
                isNull(), contains("human takeover"), eq(2L));
        verify(auditService).addComment(eq(verifyChild.getId()), eq(2L),
                contains("已人工接管并取消"));
    }

    @Test
    void missingTargetStatesOrMissingDeletedTerminalChildrenAreSafelyIgnored() {
        // 1) 目标状态不存在时不抛异常、不阻断主流程
        when(workflowStateMapper.findDefaultDoingState(PROJECT_ID, STATE_VERIFY)).thenReturn(null);
        when(workflowStateMapper.findDefaultDoingState(PROJECT_ID, null)).thenReturn(null);
        when(workflowStateMapper.findDefaultDoneState(PROJECT_ID)).thenReturn(null);

        Job codingJob = job(101L, Stage.CODING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(codingJob, project, parent, "win-gemini");
        WorkItem devChild = findStoredChild(AiWorkflowOrchestrator.LABEL_DEV);
        assertThat(devChild).isNotNull();
        assertThat(devChild.getStateId()).isEqualTo(STATE_TODO);

        CompletionOutcome codingDone = orchestrator.onStageComplete(codingJob, project, parent,
                "win-gemini", Map.of("success", true, "changed", true), "完成", null);
        assertThat(codingDone.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_TODO);

        // 2) 恢复状态配置；子任务已手工软删除时不抛异常
        setupDefaultStates();
        WorkItem deletedVerify = registerChild(308L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_TODO);
        deletedVerify.setDeletedAt(OffsetDateTime.now(ZoneOffset.ofHours(8)));
        store.put(deletedVerify.getId(), copyItem(deletedVerify));
        when(repository.findOpenChildByLabel(PARENT_ID, AiWorkflowOrchestrator.LABEL_VERIFY))
                .thenReturn(Optional.of(deletedVerify.getId()));

        Job testingJob = job(102L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");
        Job acceptanceJob = job(103L, Stage.ACCEPTANCE, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageComplete(acceptanceJob, project, parent, "win-gemini",
                Map.of("accepted", true), "通过", null);
        verify(workItemMapper, never()).updateStateWithVersion(
                eq(deletedVerify.getId()), anyLong(), anyLong(), anyBoolean());

        // 3) 子任务已处于终态（canceled / done）时绝不覆盖终态
        WorkItem canceledVerify = registerChild(309L, AiWorkflowOrchestrator.LABEL_VERIFY,
                STATE_CANCELED);
        when(repository.findOpenChildByLabel(PARENT_ID, AiWorkflowOrchestrator.LABEL_VERIFY))
                .thenReturn(Optional.of(canceledVerify.getId()));

        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");
        orchestrator.onStageComplete(acceptanceJob, project, parent, "win-gemini",
                Map.of("accepted", true), "通过", null);
        assertThat(store.get(canceledVerify.getId()).getStateId()).isEqualTo(STATE_CANCELED);
        verify(workItemMapper, never()).updateStateWithVersion(
                eq(canceledVerify.getId()), anyLong(), anyLong(), anyBoolean());
    }

    @Test
    void optimisticLockConflictRetriesAndEventuallyTransitionsChildState() {
        WorkItem verifyChild = registerChild(310L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_TODO);
        // 首次版本冲突返回 0，并发版本号推进到 1；第二次使用 version=1 更新成功
        doAnswer(inv -> {
            store.get(verifyChild.getId()).setVersion(1L);
            return 0;
        }).when(workItemMapper).updateStateWithVersion(verifyChild.getId(), 0L, STATE_DOING, false);
        doAnswer(inv -> {
            WorkItem current = store.get(verifyChild.getId());
            current.setStateId(STATE_DOING);
            current.setVersion(2L);
            return 1;
        }).when(workItemMapper).updateStateWithVersion(verifyChild.getId(), 1L, STATE_DOING, false);

        Job testingJob = job(104L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");

        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(workItemMapper).updateStateWithVersion(verifyChild.getId(), 0L, STATE_DOING, false);
        verify(workItemMapper).updateStateWithVersion(verifyChild.getId(), 1L, STATE_DOING, false);
        verify(auditService, times(1)).appendWorkItemEvent(
                verifyChild.getId(), "state_id",
                String.valueOf(STATE_TODO), String.valueOf(STATE_DOING), ACTOR_ID);
    }

    @Test
    void concurrentTerminalTransitionDuringRetryIsNotOverwritten() {
        WorkItem verifyChild = registerChild(311L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_TODO);
        // 首次尝试冲突时，人工已将子任务手工改为已取消（终态）
        doAnswer(inv -> {
            WorkItem current = store.get(verifyChild.getId());
            current.setStateId(STATE_CANCELED);
            current.setVersion(1L);
            return 0;
        }).when(workItemMapper).updateStateWithVersion(verifyChild.getId(), 0L, STATE_DOING, false);

        Job testingJob = job(107L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");

        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_CANCELED);
        verify(workItemMapper, times(1)).updateStateWithVersion(
                verifyChild.getId(), 0L, STATE_DOING, false);
        verify(workItemMapper, never()).updateStateWithVersion(
                verifyChild.getId(), 1L, STATE_DOING, false);
        verify(auditService, never()).appendWorkItemEvent(
                eq(verifyChild.getId()), eq("state_id"), any(), any(), anyLong());
    }

    @Test
    void repeatedCodingStartCallbackIsIdempotentOnDevChildState() {
        Job codingJob = job(105L, Stage.CODING, JobStatus.RUNNING, false, Map.of());

        orchestrator.onStageStarted(codingJob, project, parent, "win-gemini");
        orchestrator.onStageStarted(codingJob, project, parent, "win-gemini");

        WorkItem devChild = findStoredChild(AiWorkflowOrchestrator.LABEL_DEV);
        assertThat(devChild).isNotNull();
        assertThat(devChild.getStateId()).isEqualTo(STATE_DOING);
        verify(workItemMapper, times(1)).updateStateWithVersion(
                eq(devChild.getId()), anyLong(), eq(STATE_DOING), eq(false));
        verify(auditService, times(1)).appendWorkItemEvent(
                devChild.getId(), "state_id",
                String.valueOf(STATE_TODO), String.valueOf(STATE_DOING), ACTOR_ID);
    }

    @Test
    void missingChildrenNeverThrowOrBlockMainWorkflow() {
        // 1) 无开发子任务时，CODING 完成不抛异常，仍创建验收子任务并推进主流程
        Job codingJob = job(108L, Stage.CODING, JobStatus.RUNNING, false, Map.of());
        CompletionOutcome codingOutcome = orchestrator.onStageComplete(codingJob, project, parent,
                "win-gemini", Map.of("success", true, "changed", true), "开发完成", null);
        assertThat(codingOutcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        WorkItem verifyChild = findStoredChild(AiWorkflowOrchestrator.LABEL_VERIFY);
        assertThat(verifyChild).isNotNull();

        // 2) 清空验收子任务（模拟手工删除导致完全缺失），TESTING/ACCEPTANCE 开始、完成、失败、取消均不阻断
        store.remove(verifyChild.getId());
        Job testingJob = job(109L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");
        CompletionOutcome testingOutcome = orchestrator.onStageComplete(testingJob, project, parent,
                "win-gemini", Map.of("passed", true), "测试通过", null);
        assertThat(testingOutcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);

        Job acceptanceJob = job(110L, Stage.ACCEPTANCE, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(acceptanceJob, project, parent, "win-gemini");
        CompletionOutcome acceptanceOutcome = orchestrator.onStageComplete(acceptanceJob, project,
                parent, "win-gemini", Map.of("accepted", true), "验收通过", null);
        assertThat(acceptanceOutcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(store.get(PARENT_ID).getStateId()).isEqualTo(STATE_PENDING_RELEASE);

        FailureOutcome failed = orchestrator.onStageFail(acceptanceJob, project, parent,
                "win-gemini", "AI_ACCEPTANCE_REJECTED", "失败无子任务", null, null, false);
        assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
        orchestrator.finalizeCancel(acceptanceJob, project, parent, "取消无子任务", ACTOR_ID, false);
    }

    @Test
    void alreadyDoneChildIsNeverRevertedOrDuplicated() {
        WorkItem doneVerify = registerChild(312L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_DONE);
        // 即使仓储异常返回了终态子任务 ID，编排器也必须二次防御并跳过
        when(repository.findOpenChildByLabel(PARENT_ID, AiWorkflowOrchestrator.LABEL_VERIFY))
                .thenReturn(Optional.of(doneVerify.getId()));

        Job testingJob = job(111L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");

        Job acceptanceJob = job(112L, Stage.ACCEPTANCE, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(acceptanceJob, project, parent, "win-gemini");
        orchestrator.onStageComplete(acceptanceJob, project, parent, "win-gemini",
                Map.of("accepted", true), "验收通过", null);
        orchestrator.onStageFail(acceptanceJob, project, parent, "win-gemini",
                "AI_ACCEPTANCE_REJECTED", "拒绝", null, null, false);
        orchestrator.finalizeCancel(acceptanceJob, project, parent, "取消", ACTOR_ID, false);

        assertThat(store.get(doneVerify.getId()).getStateId()).isEqualTo(STATE_DONE);
        verify(workItemMapper, never()).updateStateWithVersion(
                eq(doneVerify.getId()), anyLong(), anyLong(), anyBoolean());
        verify(auditService, never()).appendWorkItemEvent(
                eq(doneVerify.getId()), anyString(), any(), any(), anyLong());
        verify(auditService, never()).addComment(eq(doneVerify.getId()), anyLong(), anyString());
    }

    @Test
    void repeatedCompletionCallbacksAreIdempotent() {
        WorkItem devChild = registerChild(313L, AiWorkflowOrchestrator.LABEL_DEV, STATE_DOING);
        Job codingJob = job(113L, Stage.CODING, JobStatus.RUNNING, false, Map.of());

        orchestrator.onStageComplete(codingJob, project, parent, "win-gemini",
                Map.of("success", true, "changed", true), "第一次完成", null);
        orchestrator.onStageComplete(codingJob, project, parent, "win-gemini",
                Map.of("success", true, "changed", true), "重复完成", null);

        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DONE);
        verify(workItemMapper, times(1)).updateStateWithVersion(
                eq(devChild.getId()), anyLong(), eq(STATE_DONE), eq(true));
        verify(auditService, times(1)).appendWorkItemEvent(
                devChild.getId(), "state_id",
                String.valueOf(STATE_DOING), String.valueOf(STATE_DONE), ACTOR_ID);

        WorkItem verifyChild = findStoredChild(AiWorkflowOrchestrator.LABEL_VERIFY);
        assertThat(verifyChild).isNotNull();
        Job acceptanceJob = job(114L, Stage.ACCEPTANCE, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(acceptanceJob, project, parent, "win-gemini");
        orchestrator.onStageComplete(acceptanceJob, project, parent, "win-gemini",
                Map.of("accepted", true), "第一次验收", null);
        orchestrator.onStageComplete(acceptanceJob, project, parent, "win-gemini",
                Map.of("accepted", true), "重复验收", null);

        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DONE);
        verify(workItemMapper, times(1)).updateStateWithVersion(
                eq(verifyChild.getId()), anyLong(), eq(STATE_DONE), eq(true));
        verify(auditService, times(1)).appendWorkItemEvent(
                verifyChild.getId(), "state_id",
                String.valueOf(STATE_DOING), String.valueOf(STATE_DONE), ACTOR_ID);
    }

    @Test
    void explicitCodingAndTestingFailuresAndReleaseStageDoNotMisupdateChildren() {
        WorkItem devChild = registerChild(314L, AiWorkflowOrchestrator.LABEL_DEV, STATE_DOING);
        WorkItem verifyChild = registerChild(315L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_DOING);

        // CODING 回调 success=false：走失败逻辑，不标记开发子任务为已完成
        Job codingJob = job(115L, Stage.CODING, JobStatus.RUNNING, false, Map.of());
        CompletionOutcome codingFail = orchestrator.onStageComplete(codingJob, project, parent,
                "win-gemini", Map.of("success", false), "代码生成失败", null);
        assertThat(codingFail.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DOING);

        // TESTING 回调 passed=false：走失败逻辑，不标记验收子任务为已完成
        Job testingJob = job(116L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        CompletionOutcome testingFail = orchestrator.onStageComplete(testingJob, project, parent,
                "win-gemini", Map.of("passed", false), "测试未通过", null);
        assertThat(testingFail.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);

        // RELEASE 阶段开始、失败与取消均不影响任何开发/验收子任务
        Job releaseJob = job(117L, Stage.RELEASE, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(releaseJob, project, parent, "win-gemini");
        orchestrator.onStageFail(releaseJob, project, parent, "win-gemini",
                "AI_RELEASE_FAILED", "合并冲突", null, null, false);
        orchestrator.finalizeCancel(releaseJob, project, parent, "取消发布", ACTOR_ID, false);

        assertThat(store.get(devChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_DOING);
        verify(workItemMapper, never()).updateStateWithVersion(
                eq(devChild.getId()), anyLong(), eq(STATE_DONE), eq(true));
        verify(workItemMapper, never()).updateStateWithVersion(
                eq(verifyChild.getId()), anyLong(), eq(STATE_DONE), eq(true));
        verify(auditService, never()).addComment(eq(devChild.getId()), anyLong(), anyString());
        verify(auditService, never()).addComment(eq(verifyChild.getId()), anyLong(), anyString());
    }

    @Test
    void exhaustedOptimisticLockConflictsDoNotThrowOrWriteAuditEvent() {
        WorkItem verifyChild = registerChild(316L, AiWorkflowOrchestrator.LABEL_VERIFY, STATE_TODO);
        when(workItemMapper.updateStateWithVersion(eq(verifyChild.getId()), anyLong(),
                eq(STATE_DOING), eq(false))).thenReturn(0);

        Job testingJob = job(118L, Stage.TESTING, JobStatus.RUNNING, false, Map.of());
        orchestrator.onStageStarted(testingJob, project, parent, "win-gemini");

        assertThat(store.get(verifyChild.getId()).getStateId()).isEqualTo(STATE_TODO);
        verify(workItemMapper, times(3)).updateStateWithVersion(
                eq(verifyChild.getId()), eq(0L), eq(STATE_DOING), eq(false));
        verify(auditService, never()).appendWorkItemEvent(
                eq(verifyChild.getId()), eq("state_id"), any(), any(), anyLong());
    }

    // ------------------------------------------------------------------
    // 测试数据辅助
    // ------------------------------------------------------------------

    private WorkItem registerChild(long id, String label, long stateId) {
        WorkItem child = new WorkItem();
        child.setId(id);
        child.setProjectId(PROJECT_ID);
        child.setParentId(PARENT_ID);
        child.setItemKey("STEADTRACK-" + id);
        child.setType("TASK");
        child.setTitle("子任务-" + label);
        child.setStateId(stateId);
        child.setLabels(new String[] {label});
        child.setVersion(0L);
        store.put(id, copyItem(child));
        return child;
    }

    private WorkItem findStoredChild(String label) {
        return store.values().stream()
                .filter(w -> Long.valueOf(PARENT_ID).equals(w.getParentId()))
                .filter(w -> hasLabel(w, label))
                .findFirst()
                .orElse(null);
    }

    private boolean isTerminalStateId(Long stateId) {
        return Long.valueOf(STATE_DONE).equals(stateId)
                || Long.valueOf(STATE_CANCELED).equals(stateId);
    }

    private static boolean hasLabel(WorkItem item, String label) {
        if (item.getLabels() == null) {
            return false;
        }
        for (String candidate : item.getLabels()) {
            if (label.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static WorkflowState state(long id, String name, String category, boolean verification) {
        WorkflowState s = new WorkflowState();
        s.setId(id);
        s.setProjectId(PROJECT_ID);
        s.setName(name);
        s.setCategory(category);
        s.setActive(true);
        s.setVerification(verification);
        return s;
    }

    private static Job job(long id, Stage stage, JobStatus status, boolean cancelRequested,
            Map<String, Object> payload) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        return new Job(id, PROJECT_ID, PARENT_ID, stage, status, 1, "idem-" + id,
                payload, Map.of(), null, null, "win-gemini", now.plusMinutes(5), now, null,
                cancelRequested, cancelRequested ? "用户取消" : null, now.minusSeconds(10), null,
                ACTOR_ID, now.minusSeconds(20), now, TriggerMode.MANUAL,
                ProjectConfigMode.GLOBAL, false, "win-gemini");
    }

    private static WorkItem copyItem(WorkItem source) {
        WorkItem copy = new WorkItem();
        copy.setId(source.getId());
        copy.setProjectId(source.getProjectId());
        copy.setSeq(source.getSeq());
        copy.setItemKey(source.getItemKey());
        copy.setType(source.getType());
        copy.setParentId(source.getParentId());
        copy.setTitle(source.getTitle());
        copy.setDescription(source.getDescription());
        copy.setStateId(source.getStateId());
        copy.setPriority(source.getPriority());
        copy.setReporterId(source.getReporterId());
        copy.setLabels(source.getLabels() == null ? null : source.getLabels().clone());
        copy.setVersion(source.getVersion());
        copy.setDeletedAt(source.getDeletedAt());
        return copy;
    }
}
