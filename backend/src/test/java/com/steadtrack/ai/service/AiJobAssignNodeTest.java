package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.controller.AiJobController;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TargetNodePinSource;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.AssignNodeRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

/**
 * STEADTRACK-44：任务池人工指派 Agent 执行节点单元测试。
 */
class AiJobAssignNodeTest {

    private AiRepository repository;
    private AiConfigService configService;
    private AiPrecheckService precheckService;
    private AiAuditService auditService;
    private AiPrecheckFingerprint fingerprint;
    private AiWorkflowOrchestrator orchestrator;
    private AiJobViewService jobViewService;
    private WorkItemQueryService workItemQueryService;
    private ProjectMapper projectMapper;
    private WorkItemMapper workItemMapper;
    private AiRuntimeSettings runtimeSettings;
    private AiJobService jobService;

    private Project project;
    private WorkItem item;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        precheckService = mock(AiPrecheckService.class);
        auditService = mock(AiAuditService.class);
        fingerprint = mock(AiPrecheckFingerprint.class);
        AiSanitizer sanitizer = new AiSanitizer();
        orchestrator = mock(AiWorkflowOrchestrator.class);
        jobViewService = new AiJobViewService(repository, auditService);
        workItemQueryService = mock(WorkItemQueryService.class);
        projectMapper = mock(ProjectMapper.class);
        workItemMapper = mock(WorkItemMapper.class);
        WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
        runtimeSettings = mock(AiRuntimeSettings.class);

        jobService = new AiJobService(new AiProperties(), repository, configService,
                precheckService, fingerprint, orchestrator, jobViewService, auditService,
                sanitizer, workItemQueryService, projectMapper, workItemMapper,
                workflowStateMapper, runtimeSettings);

        project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");
        project.setStatus("ACTIVE");

        item = new WorkItem();
        item.setId(244L);
        item.setProjectId(7L);
        item.setItemKey("STEADTRACK-44");
        item.setType("REQUIREMENT");
        item.setTitle("任务池支持人工指派节点");
        item.setDescription("支持将非处理中及非完成状态任务人工指派给指定 Agent 节点");

        when(projectMapper.findByIdActive(7L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(244L)).thenReturn(item);
        when(auditService.displayName(anyLong())).thenReturn("管理员");
        when(auditService.eventData(any())).thenReturn(Map.of());
        when(fingerprint.itemFingerprint(item)).thenReturn("fp-44");
        when(configService.projectBaseBranch(7L, "main")).thenReturn("main");
        when(configService.projectWorkspacePath(7L)).thenReturn("C:\\workspaces\\steadtrack");
        when(repository.listEventsByJob(anyLong(), anyInt())).thenReturn(java.util.List.of());
        when(repository.latestEventByJob(anyLong())).thenReturn(Optional.empty());
        when(repository.countEventsByJob(anyLong())).thenReturn(0);
    }

    @Test
    void jobStatusIsAssignableAndViewServiceCanAssignMatchRule() {
        for (JobStatus status : new JobStatus[] {
                JobStatus.PRECHECKING, JobStatus.QUEUED, JobStatus.WAITING_HUMAN,
                JobStatus.FAILED, JobStatus.CANCELED}) {
            assertThat(status.isAssignable()).as(status.name()).isTrue();
            AiJobResponse response = jobViewService.toResponse(makeJob(1L, status, 1, null),
                    project, item, false);
            assertThat(response.canAssign()).as(status.name()).isTrue();
        }
        for (JobStatus status : new JobStatus[] {
                JobStatus.RUNNING, JobStatus.WAITING_APPROVAL, JobStatus.SUCCEEDED}) {
            assertThat(status.isAssignable()).as(status.name()).isFalse();
            AiJobResponse response = jobViewService.toResponse(makeJob(2L, status, 1, null),
                    project, item, false);
            assertThat(response.canAssign()).as(status.name()).isFalse();
        }
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"QUEUED", "PRECHECKING"})
    void assignNodeUpdatesTargetInPlaceForQueuedAndPrechecking(JobStatus status) {
        Job existing = makeJob(25L, status, 1, "old-node");
        Job refreshed = makeJob(25L, status, 1, "win-gemini");
        when(repository.findJob(25L)).thenReturn(Optional.of(existing), Optional.of(refreshed));
        when(repository.lockJob(25L)).thenReturn(existing);
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0, true)));

        AiJobResponse response = jobService.assignNode(25L,
                new AssignNodeRequest("  win-gemini  ", "优先 Windows 节点执行"), 99L);

        assertThat(response.id()).isEqualTo(25L);
        assertThat(response.targetNode()).isEqualTo("win-gemini");
        assertThat(response.canAssign()).isTrue();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<TargetNodePin> pinCaptor = ArgumentCaptor.forClass(TargetNodePin.class);
        verify(repository).updateTargetNodePin(eq(25L), pinCaptor.capture(),
                payloadCaptor.capture());
        assertThat(pinCaptor.getValue().nodeName()).isEqualTo("win-gemini");
        assertThat(pinCaptor.getValue().source()).isEqualTo(TargetNodePinSource.MANUAL_ASSIGN);
        assertThat(pinCaptor.getValue().pinnedBy()).isEqualTo(99L);
        assertThat(pinCaptor.getValue().reason()).isEqualTo("优先 Windows 节点执行");
        assertThat(payloadCaptor.getValue())
                .containsEntry("targetNode", "win-gemini")
                .containsEntry("assignedBy", 99L)
                .containsEntry("assignReason", "优先 Windows 节点执行");
        verify(auditService).appendJobEvent(eq(existing), eq("NODE_ASSIGNED"),
                org.mockito.ArgumentMatchers.contains("win-gemini"), anyMap());
        verify(auditService).appendWorkItemEvent(eq(244L), eq("ai_job_node_assigned"),
                eq("old-node"), org.mockito.ArgumentMatchers.contains("win-gemini"), eq(99L));
        verify(orchestrator, never()).enqueueJob(any(), any(), any(), anyString(), anyMap(),
                anyString(), anyLong(), anyString(), anyString(), anyBoolean());
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"FAILED", "CANCELED", "WAITING_HUMAN"})
    void assignNodeRequeuesWithTargetNodeForStoppedAndWaitingHumanJobs(JobStatus status) {
        Map<String, Object> oldPayload = new LinkedHashMap<>();
        oldPayload.put("branch", "agent/STEADTRACK-44");
        oldPayload.put("humanHandled", true);
        oldPayload.put("lastErrorCode", "AI_STAGE_FAILED");
        oldPayload.put("mergeApproved", true);
        Job existing = makeJob(30L, status, 2, null, oldPayload);
        Job created = makeJob(31L, JobStatus.QUEUED, 3, "win-gemini");

        when(repository.findJob(30L)).thenReturn(Optional.of(existing));
        when(repository.lockJob(30L)).thenReturn(existing);
        // 离线但未禁用节点同样允许指派（上线后自动领取）
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "OFFLINE", Map.of(), null, 0, false)));
        when(repository.findActiveJobForItem(244L)).thenReturn(Optional.empty());

        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.stageEnabled(Stage.CODING)).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(configService.effective(7L, 244L)).thenReturn(effective);

        when(orchestrator.enqueueJob(eq(project), eq(item), eq(Stage.CODING), anyString(),
                anyMap(), eq("ASSIGN"), eq(99L), anyString(), anyString(), eq(true),
                eq(TriggerMode.MANUAL), isNull(), eq(false), any(TargetNodePin.class)))
                .thenReturn(created);

        AiJobResponse response = jobService.assignNode(30L,
                new AssignNodeRequest("win-gemini", "改由 win-gemini 重新执行", "assign-key-30"),
                99L);

        assertThat(response.id()).isEqualTo(31L);
        assertThat(response.status()).isEqualTo("QUEUED");
        assertThat(response.targetNode()).isEqualTo("win-gemini");
        assertThat(response.attempt()).isEqualTo(3);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<TargetNodePin> enqueuePinCaptor = ArgumentCaptor.forClass(
                TargetNodePin.class);
        verify(orchestrator).enqueueJob(eq(project), eq(item), eq(Stage.CODING),
                eq("assign-key-30"), payloadCaptor.capture(), eq("ASSIGN"), eq(99L),
                anyString(), anyString(), eq(true), eq(TriggerMode.MANUAL), isNull(), eq(false),
                enqueuePinCaptor.capture());
        assertThat(enqueuePinCaptor.getValue().nodeName()).isEqualTo("win-gemini");
        assertThat(enqueuePinCaptor.getValue().source())
                .isEqualTo(TargetNodePinSource.MANUAL_ASSIGN);
        assertThat(enqueuePinCaptor.getValue().pinnedBy()).isEqualTo(99L);
        Map<String, Object> nextPayload = payloadCaptor.getValue();
        assertThat(nextPayload)
                .containsEntry("targetNode", "win-gemini")
                .containsEntry("triggerType", "ASSIGN")
                .containsEntry("attempt", 3)
                .containsEntry("assignedFromJobId", 30L)
                .containsEntry("retryOfJobId", 30L)
                .containsEntry("assignReason", "改由 win-gemini 重新执行")
                .doesNotContainKeys("humanHandled", "lastErrorCode", "mergeApproved");

        verify(auditService).appendJobEvent(eq(created), eq("NODE_ASSIGNED"),
                org.mockito.ArgumentMatchers.contains("win-gemini"), anyMap());
        verify(auditService).appendJobEvent(eq(existing), eq("NODE_ASSIGNED"),
                org.mockito.ArgumentMatchers.contains("#31"), anyMap());
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"RUNNING", "WAITING_APPROVAL", "SUCCEEDED"})
    void assignNodeRejectsProcessingAndCompletedJobs(JobStatus status) {
        Job existing = makeJob(40L, status, 1, null);
        when(repository.findJob(40L)).thenReturn(Optional.of(existing));
        when(repository.lockJob(40L)).thenReturn(existing);
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0, true)));

        assertThatThrownBy(() -> jobService.assignNode(40L,
                new AssignNodeRequest("win-gemini", null), 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
        verify(repository, never()).updateTargetNodePin(anyLong(), any(TargetNodePin.class),
                anyMap());
    }

    @Test
    void assignNodeRejectsBlankMissingAndDisabledTargetNode() {
        Job existing = makeJob(50L, JobStatus.QUEUED, 1, null);
        when(repository.findJob(50L)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> jobService.assignNode(50L, new AssignNodeRequest("  ", null), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        when(repository.findNodeByName("missing-node")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> jobService.assignNode(50L,
                new AssignNodeRequest("missing-node", null), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        when(repository.findNodeByName("disabled-node")).thenReturn(Optional.of(
                new ExecutorNode(15L, "disabled-node", "DISABLED", Map.of(), null, 0, false)));
        assertThatThrownBy(() -> jobService.assignNode(50L,
                new AssignNodeRequest("disabled-node", null), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void assignNodeEnforcesManageProjectPermission() {
        Job existing = makeJob(60L, JobStatus.QUEUED, 1, null);
        when(repository.findJob(60L)).thenReturn(Optional.of(existing));
        doThrow(new BusinessException(ErrorCode.AI_PERMISSION_DENIED, "无权限：需要项目负责人"))
                .when(configService).requireCanManage(project);

        assertThatThrownBy(() -> jobService.assignNode(60L,
                new AssignNodeRequest("win-gemini", null), 2L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_PERMISSION_DENIED);
        verify(repository, never()).lockJob(anyLong());
    }

    @Test
    void assignNodeRejectsRequeueWhenItemAlreadyHasActiveJob() {
        Job existing = makeJob(70L, JobStatus.FAILED, 1, null);
        Job active = makeJob(71L, JobStatus.RUNNING, 2, "win-gemini");
        when(repository.findJob(70L)).thenReturn(Optional.of(existing));
        when(repository.lockJob(70L)).thenReturn(existing);
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0, true)));
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.stageEnabled(Stage.CODING)).thenReturn(true);
        when(configService.effective(7L, 244L)).thenReturn(effective);
        when(repository.findActiveJobForItem(244L)).thenReturn(Optional.of(active));

        assertThatThrownBy(() -> jobService.assignNode(70L,
                new AssignNodeRequest("win-gemini", null), 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_ACTIVE);
    }

    @Test
    void assignNodeReplaysIdempotencyKeyAndRejectsCrossItemCollision() {
        Job existing = makeJob(80L, JobStatus.FAILED, 1, null);
        Job replay = makeJob(81L, JobStatus.QUEUED, 2, "win-gemini");
        when(repository.findJob(80L)).thenReturn(Optional.of(existing));
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0, true)));
        when(repository.findJobByIdempotencyKey("idem-80")).thenReturn(Optional.of(replay));

        AiJobResponse response = jobService.assignNode(80L,
                new AssignNodeRequest("win-gemini", null, "idem-80"), 99L);
        assertThat(response.id()).isEqualTo(81L);
        verify(repository, never()).lockJob(80L);

        Job otherItemJob = new Job(82L, 7L, 999L, Stage.CODING, JobStatus.QUEUED, 1, "idem-other",
                Map.of(), Map.of(), null, null, null, null, null, null, false, null,
                null, null, 1L, OffsetDateTime.now(), OffsetDateTime.now(),
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, "win-gemini");
        when(repository.findJobByIdempotencyKey("idem-other")).thenReturn(Optional.of(otherItemJob));

        assertThatThrownBy(() -> jobService.assignNode(80L,
                new AssignNodeRequest("win-gemini", null, "idem-other"), 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
    }

    @Test
    void controllerForwardsIdempotencyHeaderToService() {
        AiJobService serviceMock = mock(AiJobService.class);
        AiJobController controller = new AiJobController(serviceMock,
                mock(AiJobBugLinkService.class));
        AiJobResponse expected = jobViewService.toResponse(
                makeJob(90L, JobStatus.QUEUED, 1, "win-gemini"), project, item, false);
        when(serviceMock.assignNode(eq(90L), any(AssignNodeRequest.class), eq(77L)))
                .thenReturn(expected);

        SteadTrackPrincipal principal = new SteadTrackPrincipal(77L, "admin", true);
        var resp = controller.assignNode(90L, "hdr-key-90",
                new AssignNodeRequest("win-gemini", "手动指定"), principal);

        assertThat(resp.data()).isEqualTo(expected);
        ArgumentCaptor<AssignNodeRequest> captor = ArgumentCaptor.forClass(AssignNodeRequest.class);
        verify(serviceMock).assignNode(eq(90L), captor.capture(), eq(77L));
        assertThat(captor.getValue().targetNode()).isEqualTo("win-gemini");
        assertThat(captor.getValue().reason()).isEqualTo("手动指定");
        assertThat(captor.getValue().idempotencyKey()).isEqualTo("hdr-key-90");
    }

    @Test
    void assignNodeRejectsArchivedProjectDeletedItemDisabledStageAndMissingJob() {
        when(repository.findJob(404L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> jobService.assignNode(404L,
                new AssignNodeRequest("win-gemini", null), 1L))
                .isInstanceOf(NotFoundException.class);

        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0, true)));

        // 归档项目：QUEUED 与 FAILED 均拒绝
        project.setStatus("ARCHIVED");
        Job queued = makeJob(91L, JobStatus.QUEUED, 1, null);
        when(repository.findJob(91L)).thenReturn(Optional.of(queued));
        when(repository.lockJob(91L)).thenReturn(queued);
        assertThatThrownBy(() -> jobService.assignNode(91L,
                new AssignNodeRequest("win-gemini", null), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
        verify(repository, never()).updateTargetNodePin(eq(91L), any(TargetNodePin.class),
                anyMap());
        project.setStatus("ACTIVE");

        // 已删除工作项：QUEUED 拒绝
        item.setDeletedAt(OffsetDateTime.now());
        assertThatThrownBy(() -> jobService.assignNode(91L,
                new AssignNodeRequest("win-gemini", null), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
        verify(repository, never()).updateTargetNodePin(eq(91L), any(TargetNodePin.class),
                anyMap());
        item.setDeletedAt(null);

        // 阶段未启用：FAILED 重新入队返回 AI_STAGE_DISABLED
        Job failed = makeJob(92L, JobStatus.FAILED, 1, null);
        when(repository.findJob(92L)).thenReturn(Optional.of(failed));
        when(repository.lockJob(92L)).thenReturn(failed);
        EffectiveConfig disabledStage = mock(EffectiveConfig.class);
        when(disabledStage.stageEnabled(Stage.CODING)).thenReturn(false);
        when(configService.effective(7L, 244L)).thenReturn(disabledStage);
        assertThatThrownBy(() -> jobService.assignNode(92L,
                new AssignNodeRequest("win-gemini", null), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_STAGE_DISABLED);
    }

    private static Job makeJob(long id, JobStatus status, int attempt, String targetNode) {
        return makeJob(id, status, attempt, targetNode, Map.of());
    }

    private static Job makeJob(long id, JobStatus status, int attempt, String targetNode,
            Map<String, Object> payload) {
        OffsetDateTime now = OffsetDateTime.now();
        return new Job(id, 7L, 244L, Stage.CODING, status, attempt, "key-" + id,
                payload, Map.of(), null, null, null, null, null, null, false, null,
                null, null, 1L, now, now, TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false,
                targetNode);
    }
}
