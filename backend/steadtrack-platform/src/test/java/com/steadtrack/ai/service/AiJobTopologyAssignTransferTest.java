package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
import com.steadtrack.ai.controller.AiJobController;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.AssignNodeRequest;
import com.steadtrack.ai.dto.AiDtos.TransferRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * STEADTRACK-82：实时链路人工指派与取消指派（解绑 targetNode）单元测试。
 */
class AiJobTopologyAssignTransferTest {

    private AiRepository repository;
    private AiConfigService configService;
    private AiWorkflowOrchestrator orchestrator;
    private AiJobViewService jobViewService;
    private AiAuditService auditService;
    private ProjectMapper projectMapper;
    private WorkItemMapper workItemMapper;
    private AiJobService jobService;

    private Project project;
    private WorkItem item;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        AiPrecheckService precheckService = mock(AiPrecheckService.class);
        auditService = mock(AiAuditService.class);
        AiPrecheckFingerprint fingerprint = mock(AiPrecheckFingerprint.class);
        AiSanitizer sanitizer = new AiSanitizer();
        orchestrator = mock(AiWorkflowOrchestrator.class);
        jobViewService = mock(AiJobViewService.class);
        WorkItemQueryService workItemQueryService = mock(WorkItemQueryService.class);
        projectMapper = mock(ProjectMapper.class);
        workItemMapper = mock(WorkItemMapper.class);
        WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
        AiRuntimeSettings runtimeSettings = mock(AiRuntimeSettings.class);

        jobService = new AiJobService(new AiProperties(), repository, configService,
                precheckService, fingerprint, orchestrator, jobViewService, auditService,
                sanitizer, workItemQueryService, projectMapper, workItemMapper,
                workflowStateMapper, runtimeSettings);

        project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");

        item = new WorkItem();
        item.setId(82L);
        item.setProjectId(7L);
        item.setItemKey("STEADTRACK-82");
        item.setType("REQUIREMENT");
        item.setTitle("实时链路拖拽指派");

        when(projectMapper.findByIdActive(7L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(82L)).thenReturn(item);
        when(fingerprint.itemFingerprint(item)).thenReturn("fp-82");
        when(configService.projectBaseBranch(eq(7L), anyString())).thenReturn("main");
        when(auditService.eventData(any())).thenReturn(Map.of());
    }

    private Job buildJob(long id, JobStatus status, String leaseOwner, String targetNode,
            Map<String, Object> payload) {
        OffsetDateTime now = OffsetDateTime.now();
        return new Job(id, 7L, 82L, Stage.CODING, status, 1, "idem-" + id,
                payload, Map.of(), null, null, leaseOwner, null, null, null, false, null,
                status == JobStatus.RUNNING ? now : null, null, 1L, now, now,
                TriggerMode.MANUAL, null, false, targetNode);
    }

    private AiJobResponse stubResponse(Job job) {
        return new AiJobResponse(job.id(), 7L, "STEADTRACK", 82L, "STEADTRACK-82",
                "CODING", "AI 开发", job.status().name(), job.attempt(), 0,
                job.idempotencyKey(), job.payload(), job.result(), null, null,
                job.leaseOwner(), null, null, null, job.cancelRequested(),
                job.cancellationReason(), job.startedAt(), job.finishedAt(), null,
                1L, "测试人", job.createdAt(), job.updatedAt(), job.status().isActive(),
                true, false, false, false, false, null, 0, List.of(),
                "SteadTrack", "REQUIREMENT", "实时链路拖拽指派", "MANUAL", null,
                job.targetNodeName(), job.status().isAssignable());
    }

    @Test
    void assignQueuedJobUpdatesTargetNodeInPlace() {
        Job queued = buildJob(101L, JobStatus.QUEUED, null, null,
                new LinkedHashMap<>(Map.of("branch", "agent/STEADTRACK-82")));
        Job updated = buildJob(101L, JobStatus.QUEUED, null, "win-gemini",
                Map.of("branch", "agent/STEADTRACK-82", "targetNode", "win-gemini"));
        when(repository.findJob(101L)).thenReturn(Optional.of(queued), Optional.of(updated));
        when(repository.lockJob(101L)).thenReturn(queued);
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(1L, "win-gemini", "ONLINE", Map.of(), OffsetDateTime.now(), 0, true)));
        when(jobViewService.toResponse(updated, project, item, true))
                .thenReturn(stubResponse(updated));

        AiJobResponse resp = jobService.assignNode(101L,
                new AssignNodeRequest("win-gemini", "拖拽指派"), 10L);

        assertThat(resp.targetNode()).isEqualTo("win-gemini");
        assertThat(resp.canAssign()).isTrue();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<com.steadtrack.ai.domain.AiModels.TargetNodePin> pinCaptor =
                ArgumentCaptor.forClass(com.steadtrack.ai.domain.AiModels.TargetNodePin.class);
        verify(repository).updateTargetNodePin(eq(101L), pinCaptor.capture(), payloadCaptor.capture());
        assertThat(pinCaptor.getValue().nodeName()).isEqualTo("win-gemini");
        assertThat(pinCaptor.getValue().source())
                .isEqualTo(com.steadtrack.ai.domain.AiModels.TargetNodePinSource.MANUAL_ASSIGN);
        assertThat(pinCaptor.getValue().pinnedBy()).isEqualTo(10L);
        assertThat(pinCaptor.getValue().expiresAt()).isNotNull();
        assertThat(payloadCaptor.getValue().get("targetNode")).isEqualTo("win-gemini");
        assertThat(payloadCaptor.getValue().get("assignReason")).isEqualTo("拖拽指派");
    }

    @Test
    void unassignQueuedJobClearsTargetNodeAndPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("branch", "agent/STEADTRACK-82");
        payload.put("targetNode", "win-gemini");
        payload.put("assignedBy", 10L);
        payload.put("assignReason", "原指派");
        Job queued = buildJob(102L, JobStatus.QUEUED, null, "win-gemini", payload);
        Job cleared = buildJob(102L, JobStatus.QUEUED, null, null,
                Map.of("branch", "agent/STEADTRACK-82"));
        when(repository.findJob(102L)).thenReturn(Optional.of(queued), Optional.of(cleared));
        when(repository.lockJob(102L)).thenReturn(queued);
        when(jobViewService.toResponse(cleared, project, item, true))
                .thenReturn(stubResponse(cleared));

        AiJobResponse resp = jobService.unassignNode(102L, "恢复自动调度", 10L);

        assertThat(resp.targetNode()).isNull();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).updateTargetNodePin(eq(102L),
                eq(com.steadtrack.ai.domain.AiModels.TargetNodePin.none()), payloadCaptor.capture());
        assertThat(payloadCaptor.getValue()).doesNotContainKey("targetNode");
        assertThat(payloadCaptor.getValue()).doesNotContainKey("assignedBy");
        assertThat(payloadCaptor.getValue()).doesNotContainKey("assignReason");
        verify(auditService).appendJobEvent(eq(queued), eq("NODE_UNASSIGNED"), anyString(), anyMap());
    }

    @Test
    void unassignQueuedJobWithoutTargetNodeIsIdempotent() {
        Job queued = buildJob(103L, JobStatus.QUEUED, null, null, Map.of());
        when(repository.findJob(103L)).thenReturn(Optional.of(queued));
        when(repository.lockJob(103L)).thenReturn(queued);
        when(jobViewService.toResponse(queued, project, item, true))
                .thenReturn(stubResponse(queued));

        AiJobResponse resp = jobService.unassignNode(103L, null, 10L);

        assertThat(resp.targetNode()).isNull();
        verify(repository, never()).updateTargetNodePin(anyLong(), any(), anyMap());
    }

    @Test
    void unassignRejectsRunningJob() {
        Job running = buildJob(104L, JobStatus.RUNNING, "exec-01", "exec-01", Map.of());
        when(repository.findJob(104L)).thenReturn(Optional.of(running));
        when(repository.lockJob(104L)).thenReturn(running);

        assertThatThrownBy(() -> jobService.unassignNode(104L, null, 10L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
    }

    @Test
    void unassignSupportsPayloadFallbackAndRejectsArchivedOrDeleted() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("targetNode", "exec-01");
        Job prechecking = buildJob(105L, JobStatus.PRECHECKING, null, null, payload);
        Job cleared = buildJob(105L, JobStatus.PRECHECKING, null, null, Map.of());
        when(repository.findJob(105L)).thenReturn(Optional.of(prechecking), Optional.of(cleared));
        when(repository.lockJob(105L)).thenReturn(prechecking);
        when(jobViewService.toResponse(cleared, project, item, true))
                .thenReturn(stubResponse(cleared));

        AiJobResponse resp = jobService.unassignNode(105L, "清理旧指派", 10L);
        assertThat(resp.targetNode()).isNull();
        verify(repository).updateTargetNodePin(eq(105L),
                eq(com.steadtrack.ai.domain.AiModels.TargetNodePin.none()), anyMap());

        // 项目已归档拒绝取消指派
        project.setStatus("ARCHIVED");
        assertThatThrownBy(() -> jobService.unassignNode(105L, null, 10L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
        project.setStatus("ACTIVE");

        // 工作项已删除拒绝取消指派
        item.setDeletedAt(OffsetDateTime.now());
        assertThatThrownBy(() -> jobService.unassignNode(105L, null, 10L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
    }

    @Test
    void controllerForwardsAssignUnassignAndTransferHeadersAndParams() {
        AiJobService serviceMock = mock(AiJobService.class);
        AiJobController controller = new AiJobController(serviceMock, mock(AiJobBugLinkService.class));
        SteadTrackPrincipal principal = new SteadTrackPrincipal(42L, "alice", true);
        AiJobResponse stub = stubResponse(buildJob(301L, JobStatus.QUEUED, null, "exec-02", Map.of()));

        when(serviceMock.assignNode(eq(301L), any(AssignNodeRequest.class), eq(42L)))
                .thenReturn(stub);
        when(serviceMock.unassignNode(301L, "取消原因", 42L)).thenReturn(stub);
        when(serviceMock.transfer(eq(301L), any(TransferRequest.class), eq(42L)))
                .thenReturn(stub);

        controller.assignNode(301L, "hdr-assign-key", new AssignNodeRequest("exec-02", "菜单指派"),
                principal);
        ArgumentCaptor<AssignNodeRequest> assignCaptor =
                ArgumentCaptor.forClass(AssignNodeRequest.class);
        verify(serviceMock).assignNode(eq(301L), assignCaptor.capture(), eq(42L));
        assertThat(assignCaptor.getValue().targetNode()).isEqualTo("exec-02");
        assertThat(assignCaptor.getValue().idempotencyKey()).isEqualTo("hdr-assign-key");

        controller.unassignNode(301L, "取消原因", principal);
        verify(serviceMock).unassignNode(301L, "取消原因", 42L);

        controller.transfer(301L, "hdr-transfer-key",
                new TransferRequest("exec-02", "额度耗尽"), principal);
        ArgumentCaptor<TransferRequest> transferCaptor =
                ArgumentCaptor.forClass(TransferRequest.class);
        verify(serviceMock).transfer(eq(301L), transferCaptor.capture(), eq(42L));
        assertThat(transferCaptor.getValue().targetNode()).isEqualTo("exec-02");
        assertThat(transferCaptor.getValue().reason()).isEqualTo("额度耗尽");
        assertThat(transferCaptor.getValue().idempotencyKey()).isEqualTo("hdr-transfer-key");
    }
}
