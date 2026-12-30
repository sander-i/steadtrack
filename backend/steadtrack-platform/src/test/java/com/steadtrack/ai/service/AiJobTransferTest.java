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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.controller.AiJobController;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEventRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEventResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.dto.AiDtos.TransferRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.workitem.service.StageEffortService;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * STEADTRACK-83：运行中/排队中 AI 任务安全取消并转移节点（同步进度快照）单元测试。
 */
class AiJobTransferTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private AiRepository repository;
    private AiConfigService configService;
    private AiPrecheckService precheckService;
    private AiAuditService auditService;
    private AiWorkflowOrchestrator orchestrator;
    private AiJobViewService jobViewService;
    private ProjectMapper projectMapper;
    private WorkItemMapper workItemMapper;
    private AiRuntimeSettings runtimeSettings;
    private AiExecutorRegistry executorRegistry;
    private AiJobService jobService;

    private Project project;
    private WorkItem item;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        precheckService = mock(AiPrecheckService.class);
        auditService = mock(AiAuditService.class);
        AiPrecheckFingerprint fingerprint = mock(AiPrecheckFingerprint.class);
        AiSanitizer sanitizer = new AiSanitizer();
        orchestrator = mock(AiWorkflowOrchestrator.class);
        jobViewService = mock(AiJobViewService.class);
        WorkItemQueryService workItemQueryService = mock(WorkItemQueryService.class);
        projectMapper = mock(ProjectMapper.class);
        workItemMapper = mock(WorkItemMapper.class);
        WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
        runtimeSettings = mock(AiRuntimeSettings.class);
        executorRegistry = mock(AiExecutorRegistry.class);

        when(auditService.eventData(any())).thenAnswer(invocation -> {
            Object[] pairs = invocation.getArguments();
            Map<String, Object> map = new LinkedHashMap<>();
            if (pairs != null && pairs.length == 1 && pairs[0] instanceof Object[] varargs) {
                pairs = varargs;
            }
            if (pairs != null) {
                for (int i = 0; i + 1 < pairs.length; i += 2) {
                    map.put(String.valueOf(pairs[i]), pairs[i + 1]);
                }
            }
            return map;
        });
        when(configService.projectBaseBranch(anyLong(), anyString())).thenReturn("main");
        when(runtimeSettings.leaseSeconds()).thenReturn(120);
        when(runtimeSettings.maxGlobalConcurrency()).thenReturn(4);

        jobService = new AiJobService(new AiProperties(), repository, configService,
                precheckService, fingerprint, orchestrator, jobViewService, auditService,
                sanitizer, workItemQueryService, projectMapper, workItemMapper,
                workflowStateMapper, runtimeSettings, executorRegistry);

        project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");

        item = new WorkItem();
        item.setId(283L);
        item.setProjectId(7L);
        item.setItemKey("STEADTRACK-83");
        item.setType("REQUIREMENT");
        item.setTitle("AI 任务运行中节点转移");
        item.setDescription("支持取消原节点任务并将进度快照同步至目标节点继续执行");

        when(projectMapper.findByIdActive(7L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(283L)).thenReturn(item);
    }

    @Test
    @SuppressWarnings("unchecked")
    void transferRunningJobCancelsSourceReleasesSlotAndEnqueuesRelayWithProgressSnapshot() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job runningJob = new Job(
                82L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 1, "start-283",
                Map.of(
                        "branch", "agent/STEADTRACK-83",
                        "baseBranch", "main",
                        "repositoryUrl", "https://gitlab.example.com/steadtrack.git",
                        "changeCategory", "NEW_FEATURE_LOW_RISK"),
                Map.of("summary", "已完成后端控制器骨架", "logTail", "compiled ok"),
                null, null, "win-claude", now.plusMinutes(2), now, null,
                false, null, now.minusMinutes(5), null, 10L, now.minusMinutes(6), now,
                TriggerMode.MANUAL, null, false, "win-claude");

        ExecutorNode targetNode = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                now, 0, true);
        when(repository.findJob(82L)).thenReturn(Optional.of(runningJob));
        when(repository.lockJob(82L)).thenReturn(runningJob);
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(targetNode));
        when(executorRegistry.isOnline(targetNode)).thenReturn(true);
        when(repository.findJobByIdempotencyKey("transfer-82")).thenReturn(Optional.empty());
        when(repository.findActiveJobForItem(283L)).thenReturn(Optional.empty());
        when(repository.listEventsByJob(82L, 200)).thenReturn(List.of(
                new JobEvent(1L, 82L, 7L, 1, "STAGE_STARTED", "AI 开发开始执行",
                        Map.of("executor", "win-claude"), now.minusMinutes(5)),
                new JobEvent(2L, 82L, 7L, 2, "PROGRESS", "已提交阶段性改动",
                        Map.of(
                                "commitSha", "abc1234567890def",
                                "pushed", true,
                                "step", "新增转移接口 DTO 与 Controller",
                                "testsRun", List.of("mvn test -Dtest=AiJobTargetNodeTest")),
                        now.minusMinutes(1))));

        AtomicReference<Map<String, Object>> capturedPayload = new AtomicReference<>();
        AtomicReference<String> capturedNewJobEventMessage = new AtomicReference<>();
        when(orchestrator.enqueueJob(
                eq(project), eq(item), eq(Stage.CODING), eq("transfer-82"), anyMap(),
                eq("TRANSFER"), eq(99L), anyString(), anyString(), eq(false),
                eq(TriggerMode.MANUAL), eq(null), eq(false), any()))
                .thenAnswer(invocation -> {
                    Map<String, Object> payload = invocation.getArgument(4);
                    capturedPayload.set(payload);
                    capturedNewJobEventMessage.set(invocation.getArgument(7));
                    return new Job(
                            83L, 7L, 283L, Stage.CODING, JobStatus.QUEUED, 2, "transfer-82",
                            payload, Map.of(), null, null, null, null, null, null,
                            false, null, null, null, 99L, now, now,
                            TriggerMode.MANUAL, null, false, "win-gemini");
                });

        AiJobResponse expectedResp = mock(AiJobResponse.class);
        when(jobViewService.toResponse(any(Job.class), eq(project), eq(item), eq(true)))
                .thenReturn(expectedResp);

        AiJobResponse response = jobService.transfer(82L,
                new TransferRequest("win-gemini", "订阅额度耗尽"), 99L);

        assertThat(response).isSameAs(expectedResp);
        // 锁顺序与唯一活跃态释放
        verify(configService).requireCanManage(project);
        verify(repository).lockItem(283L);
        verify(repository).lockJob(82L);
        verify(repository).markCanceled(eq(82L), anyMap(),
                eq("已从节点 win-claude 转移至节点 win-gemini（原因：订阅额度耗尽）"));
        verify(repository).recomputeActiveJobs();

        // 验证接力任务 payload 与 progressSnapshot 透传
        Map<String, Object> newPayload = capturedPayload.get();
        assertThat(newPayload).isNotNull();
        assertThat(newPayload.get("targetNode")).isEqualTo("win-gemini");
        assertThat(newPayload.get("transferredFromJobId")).isEqualTo(82L);
        assertThat(newPayload.get("transferredFromNode")).isEqualTo("win-claude");
        assertThat(newPayload.get("transferReason")).isEqualTo("订阅额度耗尽");
        assertThat(newPayload.get("triggerType")).isEqualTo("TRANSFER");
        assertThat(newPayload.get("attempt")).isEqualTo(2);

        Map<String, Object> snapshot = (Map<String, Object>) newPayload.get("progressSnapshot");
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.get("fromJobId")).isEqualTo(82L);
        assertThat(snapshot.get("fromNode")).isEqualTo("win-claude");
        assertThat(snapshot.get("targetNode")).isEqualTo("win-gemini");
        assertThat(snapshot.get("branch")).isEqualTo("agent/STEADTRACK-83");
        assertThat(snapshot.get("baseBranch")).isEqualTo("main");
        assertThat(snapshot.get("commitSha")).isEqualTo("abc1234567890def");
        assertThat(snapshot.get("pushed")).isEqualTo(true);
        assertThat(snapshot.get("summary")).isEqualTo("已完成后端控制器骨架");
        assertThat(snapshot.get("logTail")).isEqualTo("compiled ok");
        assertThat((List<?>) snapshot.get("recentEvents")).hasSize(2);
        assertThat((List<String>) snapshot.get("completedSteps"))
                .contains("新增转移接口 DTO 与 Controller", "已提交阶段性改动");
        Map<String, Object> verification = (Map<String, Object>) snapshot.get("verification");
        assertThat(verification.get("testsRun"))
                .isEqualTo(List.of("mvn test -Dtest=AiJobTargetNodeTest"));

        // 验证原任务 payload / result 已记录转移目标与原因
        ArgumentCaptor<Map<String, Object>> oldPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).updatePayload(eq(82L), oldPayloadCaptor.capture());
        assertThat(oldPayloadCaptor.getValue().get("transferredToJobId")).isEqualTo(83L);
        assertThat(oldPayloadCaptor.getValue().get("transferTargetNode")).isEqualTo("win-gemini");
        assertThat(oldPayloadCaptor.getValue().get("transferReason")).isEqualTo("订阅额度耗尽");

        ArgumentCaptor<Map<String, Object>> oldResultCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).updateResult(eq(82L), oldResultCaptor.capture());
        assertThat(oldResultCaptor.getValue().get("transferredToJobId")).isEqualTo(83L);
        assertThat(oldResultCaptor.getValue().get("transferred")).isEqualTo(true);
        assertThat(oldResultCaptor.getValue().get("canceled")).isEqualTo(true);
        assertThat(oldResultCaptor.getValue().get("transferReason")).isEqualTo("订阅额度耗尽");

        // 验证审计时间线清晰展示「已从节点 A 转移至节点 B（原因：...）」
        assertThat(capturedNewJobEventMessage.get())
                .contains("已从节点 win-claude 转移至节点 win-gemini（原因：订阅额度耗尽）");
        verify(auditService).appendJobEvent(eq(runningJob), eq("JOB_TRANSFER_REQUESTED"),
                eq("已从节点 win-claude 转移至节点 win-gemini（原因：订阅额度耗尽），接力任务 #83"),
                anyMap());
        verify(auditService).appendJobEvent(eq(runningJob), eq("JOB_CANCELED"),
                anyString(), anyMap());
        verify(auditService).appendWorkItemEvent(eq(283L), eq("ai_job_transferred"),
                eq("win-claude #82"), eq("win-gemini #83（订阅额度耗尽）"), eq(99L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void claimByTargetNodeReceivesFullProgressSnapshotAndTargetNode() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> snapshot = Map.of(
                "fromNode", "win-claude",
                "branch", "agent/STEADTRACK-83",
                "baseBranch", "main",
                "commitSha", "deadbeef01",
                "pushed", true,
                "summary", "前序进度摘要",
                "recentEvents", List.of(Map.of("seq", 1, "eventType", "PROGRESS", "message", "ok")));
        Map<String, Object> relayPayload = Map.of(
                "branch", "agent/STEADTRACK-83",
                "baseBranch", "main",
                "targetNode", "win-gemini",
                "transferredFromJobId", 82L,
                "progressSnapshot", snapshot);
        Job queuedRelay = new Job(
                83L, 7L, 283L, Stage.CODING, JobStatus.QUEUED, 2, "transfer-82",
                relayPayload, Map.of(), null, null, null, null, null, null,
                false, null, null, null, 99L, now, now,
                TriggerMode.MANUAL, null, false, "win-gemini");
        Job runningRelay = new Job(
                83L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 2, "transfer-82",
                relayPayload, Map.of(), null, null, "win-gemini", now.plusMinutes(2), now, null,
                false, null, now, null, 99L, now, now,
                TriggerMode.MANUAL, null, false, "win-gemini");

        // 其他节点无法领取定向任务
        when(repository.findNodeById(13L)).thenReturn(Optional.of(
                new ExecutorNode(13L, "win-claude", "ONLINE", Map.of(), now, 0, true)));
        when(repository.findClaimableJob(4, "win-claude", 1, List.of(), List.of()))
                .thenReturn(Optional.empty());
        assertThat(jobService.claim(new ExecutorPrincipal(13L, "win-claude", "ONLINE"))).isEmpty();

        // 仅目标节点可领取，并完整收到 progressSnapshot
        when(repository.findNodeById(14L)).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), now, 0, true)));
        when(repository.findClaimableJob(4, "win-gemini", 1, List.of(), List.of()))
                .thenReturn(Optional.of(queuedRelay));
        when(repository.markRunning(83L, "win-gemini", 120)).thenReturn(runningRelay);

        Optional<ExecutorJobResponse> claimed = jobService.claim(
                new ExecutorPrincipal(14L, "win-gemini", "ONLINE"));
        assertThat(claimed).isPresent();
        ExecutorJobResponse jobResp = claimed.get();
        assertThat(jobResp.id()).isEqualTo(83L);
        assertThat(jobResp.targetNode()).isEqualTo("win-gemini");
        assertThat(jobResp.payload().get("transferredFromJobId")).isEqualTo(82L);
        Map<String, Object> receivedSnapshot =
                (Map<String, Object>) jobResp.payload().get("progressSnapshot");
        assertThat(receivedSnapshot.get("branch")).isEqualTo("agent/STEADTRACK-83");
        assertThat(receivedSnapshot.get("commitSha")).isEqualTo("deadbeef01");
        assertThat(receivedSnapshot.get("summary")).isEqualTo("前序进度摘要");
        assertThat((List<?>) receivedSnapshot.get("recentEvents")).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void transferTestingJobInheritsCommitShaFromPreviousSucceededCodingJob() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job testingRunning = new Job(
                90L, 7L, 283L, Stage.TESTING, JobStatus.RUNNING, 1, "auto-80-TESTING",
                Map.of("branch", "agent/STEADTRACK-83", "baseBranch", "main"),
                Map.of(), null, null, "node-a", now.plusMinutes(2), now, null,
                false, null, now.minusMinutes(2), null, 10L, now.minusMinutes(3), now,
                TriggerMode.MANUAL, null, false, null);
        Job succeededCoding = new Job(
                80L, 7L, 283L, Stage.CODING, JobStatus.SUCCEEDED, 1, "start-283",
                Map.of("branch", "agent/STEADTRACK-83"),
                Map.of("commitSha", "cafe1234babe", "pushed", true, "branch", "agent/STEADTRACK-83"),
                null, null, "node-a", null, now, null,
                false, null, now.minusMinutes(10), now.minusMinutes(4), 10L,
                now.minusMinutes(11), now.minusMinutes(4),
                TriggerMode.MANUAL, null, false, null);

        ExecutorNode nodeB = new ExecutorNode(2L, "node-b", "ONLINE", Map.of(), now, 0, true);
        when(repository.findJob(90L)).thenReturn(Optional.of(testingRunning));
        when(repository.lockJob(90L)).thenReturn(testingRunning);
        when(repository.findNodeByName("node-b")).thenReturn(Optional.of(nodeB));
        when(executorRegistry.isOnline(nodeB)).thenReturn(true);
        when(repository.findJobByIdempotencyKey("transfer-90")).thenReturn(Optional.empty());
        when(repository.findActiveJobForItem(283L)).thenReturn(Optional.empty());
        when(repository.listEventsByJob(90L, 200)).thenReturn(List.of());
        when(repository.findLatestJobByStage(283L))
                .thenReturn(Map.of(Stage.CODING, succeededCoding, Stage.TESTING, testingRunning));

        AtomicReference<Map<String, Object>> capturedPayload = new AtomicReference<>();
        when(orchestrator.enqueueJob(eq(project), eq(item), eq(Stage.TESTING), eq("transfer-90"),
                anyMap(), eq("TRANSFER"), eq(1L), anyString(), anyString(), eq(false),
                eq(TriggerMode.MANUAL), eq(null), eq(false), any()))
                .thenAnswer(inv -> {
                    capturedPayload.set(inv.getArgument(4));
                    return new Job(91L, 7L, 283L, Stage.TESTING, JobStatus.QUEUED, 2,
                            "transfer-90", inv.getArgument(4), Map.of(), null, null, null, null,
                            null, null, false, null, null, null, 1L, now, now,
                            TriggerMode.MANUAL, null, false, "node-b");
                });
        when(jobViewService.toResponse(any(Job.class), eq(project), eq(item), eq(true)))
                .thenReturn(mock(AiJobResponse.class));

        jobService.transfer(90L, new TransferRequest("node-b", "本机异常"), 1L);

        Map<String, Object> snapshot =
                (Map<String, Object>) capturedPayload.get().get("progressSnapshot");
        assertThat(snapshot.get("commitSha")).isEqualTo("cafe1234babe");
        assertThat(snapshot.get("pushed")).isEqualTo(true);
        assertThat(snapshot.get("branch")).isEqualTo("agent/STEADTRACK-83");
    }

    @Test
    void transferRejectsInvalidTargetNodeOrUnsupportedStatusWithoutMutatingSourceJob() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job runningJob = new Job(
                82L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 1, "k",
                Map.of("branch", "agent/STEADTRACK-83"), Map.of(), null, null,
                "win-claude", now.plusMinutes(2), now, null, false, null, now, null, 1L, now, now,
                TriggerMode.MANUAL, null, false, null);
        when(repository.findJob(82L)).thenReturn(Optional.of(runningJob));
        when(repository.lockJob(82L)).thenReturn(runningJob);

        // 1) targetNode 为空
        assertThatThrownBy(() -> jobService.transfer(82L, new TransferRequest("  ", "原因"), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        // 2) 目标节点不存在
        when(repository.findNodeByName("missing-node")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> jobService.transfer(82L,
                new TransferRequest("missing-node", "原因"), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        // 3) 目标节点已禁用
        ExecutorNode disabled = new ExecutorNode(15L, "disabled-node", "DISABLED", Map.of(),
                now, 0, false);
        when(repository.findNodeByName("disabled-node")).thenReturn(Optional.of(disabled));
        assertThatThrownBy(() -> jobService.transfer(82L,
                new TransferRequest("disabled-node", "原因"), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        // 4) 目标节点离线不可用
        ExecutorNode offline = new ExecutorNode(16L, "offline-node", "OFFLINE", Map.of(),
                now.minusHours(1), 0, false);
        when(repository.findNodeByName("offline-node")).thenReturn(Optional.of(offline));
        when(executorRegistry.isOnline(offline)).thenReturn(false);
        assertThatThrownBy(() -> jobService.transfer(82L,
                new TransferRequest("offline-node", "原因"), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_EXECUTOR_UNAVAILABLE);

        // 5) 目标节点与原节点相同
        ExecutorNode sameNode = new ExecutorNode(13L, "win-claude", "ONLINE", Map.of(),
                now, 1, true);
        when(repository.findNodeByName("win-claude")).thenReturn(Optional.of(sameNode));
        when(executorRegistry.isOnline(sameNode)).thenReturn(true);
        assertThatThrownBy(() -> jobService.transfer(82L,
                new TransferRequest("win-claude", "原因"), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        // 6) 原任务状态不支持（SUCCEEDED）
        Job succeededJob = new Job(
                85L, 7L, 283L, Stage.CODING, JobStatus.SUCCEEDED, 1, "k2",
                Map.of(), Map.of(), null, null, "win-claude", null, now, null,
                false, null, now.minusMinutes(2), now, 1L, now.minusMinutes(3), now,
                TriggerMode.MANUAL, null, false, null);
        when(repository.findJob(85L)).thenReturn(Optional.of(succeededJob));
        when(repository.lockJob(85L)).thenReturn(succeededJob);
        assertThatThrownBy(() -> jobService.transfer(85L,
                new TransferRequest("win-gemini", "原因"), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);

        // 7) 校验上述任何失败场景都未改动原任务或创建新任务
        verify(repository, never()).markCanceled(anyLong(), any(), any());
        verify(repository, never()).updatePayload(anyLong(), any());
        verify(repository, never()).updateResult(anyLong(), any());
        verify(orchestrator, never()).enqueueJob(any(), any(), any(), any(), any(), any(),
                anyLong(), any(), any(), anyBoolean(), any(), any(), anyBoolean());
    }

    @Test
    void transferRequiresProjectOrSystemManageRole() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job runningJob = new Job(
                82L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 1, "k",
                Map.of(), Map.of(), null, null, "win-claude", now.plusMinutes(2), now, null,
                false, null, now, null, 1L, now, now,
                TriggerMode.MANUAL, null, false, null);
        when(repository.findJob(82L)).thenReturn(Optional.of(runningJob));
        doThrow(new BusinessException(ErrorCode.AI_PERMISSION_DENIED, "无权限"))
                .when(configService).requireCanManage(project);

        assertThatThrownBy(() -> jobService.transfer(82L,
                new TransferRequest("win-gemini", "原因"), 2L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_PERMISSION_DENIED);
        verify(repository, never()).lockItem(anyLong());
        verify(repository, never()).markCanceled(anyLong(), any(), any());
    }

    @Test
    void concurrentDuplicateTransferProducesOnlyOneRelayJob() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job initialRunning = new Job(
                82L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 1, "start-283",
                Map.of("branch", "agent/STEADTRACK-83", "baseBranch", "main"), Map.of(),
                null, null, "win-claude", now.plusMinutes(2), now, null,
                false, null, now, null, 1L, now, now,
                TriggerMode.MANUAL, null, false, null);

        AtomicReference<Job> dbJobState = new AtomicReference<>(initialRunning);
        ReentrantLock dbItemLock = new ReentrantLock();
        AtomicInteger enqueueCalls = new AtomicInteger(0);

        ExecutorNode target = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                now, 0, true);
        when(repository.findJob(82L)).thenAnswer(inv -> Optional.of(dbJobState.get()));
        doAnswer(inv -> {
            dbItemLock.lock();
            return null;
        }).when(repository).lockItem(283L);
        when(repository.lockJob(82L)).thenAnswer(inv -> dbJobState.get());
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(target));
        when(executorRegistry.isOnline(target)).thenReturn(true);
        when(repository.findJobByIdempotencyKey("transfer-82")).thenReturn(Optional.empty());
        when(repository.findActiveJobForItem(283L)).thenReturn(Optional.empty());
        when(repository.listEventsByJob(82L, 200)).thenReturn(List.of());
        when(repository.markCanceled(eq(82L), anyMap(), anyString())).thenAnswer(inv -> {
            Job current = dbJobState.get();
            dbJobState.set(new Job(
                    current.id(), current.projectId(), current.itemId(), current.stage(),
                    JobStatus.CANCELED, current.attempt(), current.idempotencyKey(),
                    current.payload(), inv.getArgument(1), "AI_JOB_CANCELED", null,
                    current.leaseOwner(), null, current.heartbeatAt(), null,
                    true, inv.getArgument(2), current.startedAt(), now, current.createdBy(),
                    current.createdAt(), now, current.triggerMode(), current.configSource(),
                    current.scheduledStart(), current.targetNodeName()));
            return 1;
        });
        when(repository.updatePayload(eq(82L), anyMap())).thenAnswer(inv -> {
            Job current = dbJobState.get();
            dbJobState.set(new Job(
                    current.id(), current.projectId(), current.itemId(), current.stage(),
                    current.status(), current.attempt(), current.idempotencyKey(),
                    inv.getArgument(1), current.result(), current.errorCode(),
                    current.errorMessage(), current.leaseOwner(), current.leaseExpiresAt(),
                    current.heartbeatAt(), current.nextAttemptAt(), current.cancelRequested(),
                    current.cancellationReason(), current.startedAt(), current.finishedAt(),
                    current.createdBy(), current.createdAt(), now, current.triggerMode(),
                    current.configSource(), current.scheduledStart(), current.targetNodeName()));
            return 1;
        });
        when(orchestrator.enqueueJob(eq(project), eq(item), eq(Stage.CODING), eq("transfer-82"),
                anyMap(), eq("TRANSFER"), eq(1L), anyString(), anyString(), eq(false),
                eq(TriggerMode.MANUAL), eq(null), eq(false), any()))
                .thenAnswer(inv -> {
                    int n = enqueueCalls.incrementAndGet();
                    return new Job(82L + n, 7L, 283L, Stage.CODING, JobStatus.QUEUED, 2,
                            "transfer-82", inv.getArgument(4), Map.of(), null, null, null, null,
                            null, null, false, null, null, null, 1L, now, now,
                            TriggerMode.MANUAL, null, false, "win-gemini");
                });
        when(jobViewService.toResponse(any(Job.class), eq(project), eq(item), eq(true)))
                .thenReturn(mock(AiJobResponse.class));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> f1 = pool.submit(() -> runLockedTransfer(ready, go, dbItemLock));
            Future<Object> f2 = pool.submit(() -> runLockedTransfer(ready, go, dbItemLock));
            ready.await();
            go.countDown();
            Object r1 = f1.get();
            Object r2 = f2.get();

            int succeeded = (r1 instanceof AiJobResponse ? 1 : 0)
                    + (r2 instanceof AiJobResponse ? 1 : 0);
            int conflicts = (r1 instanceof BusinessException be1
                    && be1.getErrorCode() == ErrorCode.AI_JOB_STATE_CONFLICT ? 1 : 0)
                    + (r2 instanceof BusinessException be2
                    && be2.getErrorCode() == ErrorCode.AI_JOB_STATE_CONFLICT ? 1 : 0);
            assertThat(succeeded).isEqualTo(1);
            assertThat(conflicts).isEqualTo(1);
            assertThat(enqueueCalls.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private Object runLockedTransfer(CountDownLatch ready, CountDownLatch go,
            ReentrantLock dbItemLock) {
        ready.countDown();
        try {
            go.await();
            return jobService.transfer(82L, new TransferRequest("win-gemini", "额度耗尽"), 1L);
        } catch (BusinessException ex) {
            return ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ex;
        } finally {
            if (dbItemLock.isHeldByCurrentThread()) {
                dbItemLock.unlock();
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void sourceExecutorReceivesCancelSignalOnEventAndReleasesSlotOnFailAck() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job transferredCanceled = new Job(
                82L, 7L, 283L, Stage.CODING, JobStatus.CANCELED, 1, "start-283",
                Map.of("transferredToJobId", 83L, "transferTargetNode", "win-gemini"),
                Map.of("canceled", true, "transferred", true, "transferredToJobId", 83L),
                "AI_JOB_CANCELED", null, "win-claude", null, now.minusSeconds(10), null,
                true, "已从节点 win-claude 转移至节点 win-gemini（原因：额度耗尽）",
                now.minusMinutes(3), now, 1L, now.minusMinutes(4), now,
                TriggerMode.MANUAL, null, false, null);

        when(repository.lockJob(82L)).thenReturn(transferredCanceled);
        ExecutorPrincipal sourcePrincipal = new ExecutorPrincipal(13L, "win-claude", "ONLINE");
        ExecutorPrincipal otherPrincipal = new ExecutorPrincipal(14L, "win-gemini", "ONLINE");

        // 1) 原执行器上报事件 → 立即返回 cancelRequested=true 且不续租不写垃圾事件
        ExecutorEventResponse eventResp = jobService.executorEvent(82L, sourcePrincipal,
                new ExecutorEventRequest("progress", "仍在执行中", Map.of()));
        assertThat(eventResp.cancelRequested()).isTrue();
        assertThat(eventResp.leaseExpiresAt()).isNull();
        verify(repository, never()).renewJobLease(anyLong(), anyInt());
        verify(auditService, never()).appendJobEvent(any(), anyString(), anyString(), any());

        // 2) 非原执行器对已取消任务上报事件 → 仍报状态冲突
        assertThatThrownBy(() -> jobService.executorEvent(82L, otherPrincipal,
                new ExecutorEventRequest("progress", "other", Map.of())))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);

        // 3) 原执行器中止进程后上报 fail(AI_CANCELLED) → 幂等确认退出并刷新槽位
        ExecutorFailResponse failResp = jobService.executorFail(82L, sourcePrincipal,
                new ExecutorFailRequest("AI_CANCELLED", "executor cancelled job", null, false));
        assertThat(failResp.status()).isEqualTo("CANCELED");
        assertThat(failResp.idempotentReplay()).isTrue();
        ArgumentCaptor<Map<String, Object>> resultCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).updateResult(eq(82L), resultCaptor.capture());
        assertThat(resultCaptor.getValue().get("executorCancelAcked")).isEqualTo(true);
        verify(repository, times(1)).recomputeActiveJobs();

        // 4) 若原执行器在安全点调用 complete → 同样幂等返回 CANCELED 并刷新槽位
        ExecutorCompleteResponse completeResp = jobService.executorComplete(82L, sourcePrincipal,
                new ExecutorCompleteRequest(Map.of(), "stopped", null));
        assertThat(completeResp.status()).isEqualTo("CANCELED");
        assertThat(completeResp.idempotentReplay()).isTrue();
        verify(repository, times(2)).recomputeActiveJobs();
    }

    @Test
    @SuppressWarnings("unchecked")
    void transferQueuedJobAndIdempotentReplayWithSameKey() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job queuedJob = new Job(
                95L, 7L, 283L, Stage.CODING, JobStatus.QUEUED, 1, "start-283",
                Map.of("branch", "agent/STEADTRACK-83", "baseBranch", "main"),
                Map.of(), null, null, null, null, null, null,
                false, null, null, null, 10L, now.minusMinutes(1), now,
                TriggerMode.MANUAL, null, false, null);
        ExecutorNode target = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                now, 0, true);
        when(repository.findJob(95L)).thenReturn(Optional.of(queuedJob));
        when(repository.lockJob(95L)).thenReturn(queuedJob);
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(target));
        when(executorRegistry.isOnline(target)).thenReturn(true);
        when(repository.findJobByIdempotencyKey("idem-transfer-95")).thenReturn(Optional.empty());
        when(repository.findActiveJobForItem(283L)).thenReturn(Optional.empty());
        when(repository.listEventsByJob(95L, 200)).thenReturn(List.of());

        Job relayJob = new Job(
                96L, 7L, 283L, Stage.CODING, JobStatus.QUEUED, 2, "idem-transfer-95",
                Map.of("targetNode", "win-gemini", "transferredFromJobId", 95L),
                Map.of(), null, null, null, null, null, null,
                false, null, null, null, 1L, now, now,
                TriggerMode.MANUAL, null, false, "win-gemini");
        when(orchestrator.enqueueJob(eq(project), eq(item), eq(Stage.CODING),
                eq("idem-transfer-95"), anyMap(), eq("TRANSFER"), eq(1L),
                anyString(), anyString(), eq(false), eq(TriggerMode.MANUAL), eq(null), eq(false),
                any()))
                .thenReturn(relayJob);
        AiJobResponse expectedResp = mock(AiJobResponse.class);
        when(jobViewService.toResponse(relayJob, project, item, true)).thenReturn(expectedResp);

        // 首次转移 QUEUED 任务成功（原节点未分配，默认原因）
        AiJobResponse first = jobService.transfer(95L,
                new TransferRequest("win-gemini", null, "idem-transfer-95"), 1L);
        assertThat(first).isSameAs(expectedResp);
        verify(auditService).appendJobEvent(eq(queuedJob), eq("JOB_TRANSFER_REQUESTED"),
                eq("已从节点 未分配节点 转移至节点 win-gemini（原因：手动转移执行节点），接力任务 #96"),
                anyMap());

        // 使用同一 Idempotency-Key 重放 → 幂等返回同一接力任务，不重复取消或入队
        when(repository.findJobByIdempotencyKey("idem-transfer-95"))
                .thenReturn(Optional.of(relayJob));
        AiJobResponse replay = jobService.transfer(95L,
                new TransferRequest("win-gemini", null, "idem-transfer-95"), 1L);
        assertThat(replay).isSameAs(expectedResp);
        verify(orchestrator, times(1)).enqueueJob(any(), any(), any(), any(), any(), any(),
                anyLong(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void transferRejectsIdempotencyKeyBelongingToUnrelatedJobOnSameItem() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job runningJob = new Job(
                82L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 1, "start-283",
                Map.of("branch", "agent/STEADTRACK-83"), Map.of(), null, null,
                "win-claude", now.plusMinutes(2), now, null, false, null, now, null, 1L, now, now,
                TriggerMode.MANUAL, null, false, null);
        Job unrelatedJobOnSameItem = new Job(
                80L, 7L, 283L, Stage.CODING, JobStatus.SUCCEEDED, 1, "start-283",
                Map.of("branch", "agent/STEADTRACK-83"), Map.of(), null, null,
                "win-claude", null, now, null, false, null, now.minusMinutes(10), now.minusMinutes(5),
                1L, now.minusMinutes(11), now.minusMinutes(5), TriggerMode.MANUAL, null, false, null);
        when(repository.findJob(82L)).thenReturn(Optional.of(runningJob));
        when(repository.findJobByIdempotencyKey("start-283"))
                .thenReturn(Optional.of(unrelatedJobOnSameItem));

        assertThatThrownBy(() -> jobService.transfer(82L,
                new TransferRequest("win-gemini", "额度耗尽", "start-283"), 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT);
        verify(repository, never()).markCanceled(anyLong(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void chainedTransferPreservesPreviousProgressSnapshotAndMergesNewSteps() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> prevSnapshot = Map.of(
                "fromJobId", 82L,
                "fromNode", "win-claude",
                "branch", "agent/STEADTRACK-83",
                "baseBranch", "main",
                "commitSha", "aaa111222",
                "pushed", true,
                "summary", "第一节点完成接口骨架",
                "completedSteps", List.of("实现接口骨架"),
                "verification", Map.of("testsRun", List.of("mvn test -Dtest=FirstTest")));
        Job relayRunning = new Job(
                83L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 2, "transfer-82",
                Map.of(
                        "branch", "agent/STEADTRACK-83",
                        "baseBranch", "main",
                        "targetNode", "win-gemini",
                        "transferredFromJobId", 82L,
                        "progressSnapshot", prevSnapshot),
                Map.of(), null, null, "win-gemini", now.plusMinutes(2), now, null,
                false, null, now.minusMinutes(2), null, 1L, now.minusMinutes(3), now,
                TriggerMode.MANUAL, null, false, "win-gemini");
        ExecutorNode nodeC = new ExecutorNode(16L, "win-codex", "ONLINE", Map.of(), now, 0, true);
        when(repository.findJob(83L)).thenReturn(Optional.of(relayRunning));
        when(repository.lockJob(83L)).thenReturn(relayRunning);
        when(repository.findNodeByName("win-codex")).thenReturn(Optional.of(nodeC));
        when(executorRegistry.isOnline(nodeC)).thenReturn(true);
        when(repository.findJobByIdempotencyKey("transfer-83")).thenReturn(Optional.empty());
        when(repository.findActiveJobForItem(283L)).thenReturn(Optional.empty());
        when(repository.listEventsByJob(83L, 200)).thenReturn(List.of(
                new JobEvent(1L, 83L, 7L, 1, "PROGRESS", "补充执行器接力测试",
                        Map.of("commitSha", "bbb333444", "pushed", true, "step", "补齐执行器测试"),
                        now.minusSeconds(20))));

        AtomicReference<Map<String, Object>> capturedPayload = new AtomicReference<>();
        when(orchestrator.enqueueJob(eq(project), eq(item), eq(Stage.CODING), eq("transfer-83"),
                anyMap(), eq("TRANSFER"), eq(1L), anyString(), anyString(), eq(false),
                eq(TriggerMode.MANUAL), eq(null), eq(false), any()))
                .thenAnswer(inv -> {
                    capturedPayload.set(inv.getArgument(4));
                    return new Job(84L, 7L, 283L, Stage.CODING, JobStatus.QUEUED, 3,
                            "transfer-83", inv.getArgument(4), Map.of(), null, null, null, null,
                            null, null, false, null, null, null, 1L, now, now,
                            TriggerMode.MANUAL, null, false, "win-codex");
                });
        when(jobViewService.toResponse(any(Job.class), eq(project), eq(item), eq(true)))
                .thenReturn(mock(AiJobResponse.class));

        jobService.transfer(83L, new TransferRequest("win-codex", "节点重启维护"), 1L);

        Map<String, Object> snapshot =
                (Map<String, Object>) capturedPayload.get().get("progressSnapshot");
        assertThat(snapshot.get("fromJobId")).isEqualTo(83L);
        assertThat(snapshot.get("fromNode")).isEqualTo("win-gemini");
        assertThat(snapshot.get("targetNode")).isEqualTo("win-codex");
        assertThat(snapshot.get("commitSha")).isEqualTo("bbb333444");
        assertThat((List<String>) snapshot.get("completedSteps"))
                .contains("实现接口骨架", "补齐执行器测试", "补充执行器接力测试");
        assertThat(((Map<String, Object>) snapshot.get("verification")).get("testsRun"))
                .isEqualTo(List.of("mvn test -Dtest=FirstTest"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void orchestratorAdvanceAfterTransferredJobStripsTransferMetadataFromNextStagePayload() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        AiPrecheckFingerprint realFingerprint = mock(AiPrecheckFingerprint.class);
        when(realFingerprint.itemFingerprint(item)).thenReturn("fp-stable");
        WorkflowStateMapper wfMapper = mock(WorkflowStateMapper.class);
        AiWorkflowOrchestrator realOrchestrator = new AiWorkflowOrchestrator(
                new AiProperties(), repository, configService, auditService, new AiSanitizer(),
                realFingerprint, projectMapper, wfMapper, workItemMapper,
                mock(StageEffortService.class));

        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.enabled()).thenReturn(true);
        when(effective.autoAdvance()).thenReturn(true);
        when(effective.stageEnabled(Stage.TESTING)).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(configService.effective(7L, 283L)).thenReturn(effective);
        when(repository.findOpenChildByLabel(283L, "agent:verify")).thenReturn(Optional.of(500L));
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), now, 0, true)));
        WorkItem verifyChild = new WorkItem();
        verifyChild.setId(500L);
        verifyChild.setItemKey("STEADTRACK-84");
        when(workItemMapper.findByIdIncludingDeleted(500L)).thenReturn(verifyChild);

        Map<String, Object> relayPayload = new LinkedHashMap<>();
        relayPayload.put("branch", "agent/STEADTRACK-83");
        relayPayload.put("baseBranch", "main");
        relayPayload.put("itemFingerprint", "fp-stable");
        relayPayload.put("targetNode", "win-gemini");
        relayPayload.put("transferredFromJobId", 82L);
        relayPayload.put("transferredFromNode", "win-claude");
        relayPayload.put("transferReason", "订阅额度耗尽");
        relayPayload.put("progressSnapshot", Map.of("fromNode", "win-claude", "summary", "old"));

        Job relayCoding = new Job(
                83L, 7L, 283L, Stage.CODING, JobStatus.RUNNING, 2, "transfer-82",
                relayPayload, Map.of(), null, null, "win-gemini", now.plusMinutes(2), now, null,
                false, null, now.minusMinutes(1), null, 1L, now.minusMinutes(2), now,
                TriggerMode.MANUAL, null, false, "win-gemini");

        ArgumentCaptor<Map<String, Object>> nextPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        when(repository.insertJobWithPin(eq(7L), eq(283L), eq(Stage.TESTING), eq(JobStatus.QUEUED),
                eq(1), eq("auto-83-TESTING"), nextPayloadCaptor.capture(), anyMap(), eq(1L),
                eq(TriggerMode.MANUAL), eq(null), eq(false),
                eq(com.steadtrack.ai.domain.AiModels.TargetNodePin.none())))
                .thenAnswer(inv -> new Job(
                        84L, 7L, 283L, Stage.TESTING, JobStatus.QUEUED, 1, "auto-83-TESTING",
                        inv.getArgument(6), Map.of(), null, null, null, null, null, null,
                        false, null, null, null, 1L, now, now,
                        TriggerMode.MANUAL, null, false, null));

        var outcome = realOrchestrator.onStageComplete(relayCoding, project, item, "win-gemini",
                Map.of("success", true, "changed", true, "commit", "deadbeef"),
                "接力编码完成", "ok");

        assertThat(outcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(outcome.nextJobId()).isEqualTo(84L);
        Map<String, Object> nextPayload = nextPayloadCaptor.getValue();
        assertThat(nextPayload).doesNotContainKeys(
                "progressSnapshot", "transferredFromJobId", "transferredFromNode",
                "transferReason", "transferredToJobId", "transferTargetNode", "transferredAt",
                "targetNode");
        assertThat(nextPayload.get("lastExecutorName")).isEqualTo("win-gemini");
    }

    @Test
    void findCancelRequestedJobIdsForOwnerSqlHasSingleJdbcPlaceholder() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AiRepository realRepo = new AiRepository(jdbc, new ObjectMapper());
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.queryForList(sqlCaptor.capture(), eq(Long.class), eq("win-claude")))
                .thenReturn(List.of(82L));

        List<Long> ids = realRepo.findCancelRequestedJobIdsForOwner("win-claude");

        assertThat(ids).containsExactly(82L);
        String sql = sqlCaptor.getValue();
        long placeholderCount = sql.chars().filter(ch -> ch == '?').count();
        assertThat(placeholderCount)
                .as("SQL 不得使用 JSONB '?' 操作符以免与 JDBC 参数占位符冲突: %s", sql)
                .isEqualTo(1L);
        assertThat(sql).contains("payload->>'transferredToJobId'");
        assertThat(sql).contains("executorCancelAcked");
    }

    @Test
    void controllerTransferFallsBackToIdempotencyHeaderWhenBodyKeyBlank() {
        AiJobService mockService = mock(AiJobService.class);
        AiJobController controller = new AiJobController(mockService, mock(AiJobBugLinkService.class));
        AiJobResponse expected = mock(AiJobResponse.class);
        ArgumentCaptor<TransferRequest> reqCaptor = ArgumentCaptor.forClass(TransferRequest.class);
        when(mockService.transfer(eq(82L), reqCaptor.capture(), eq(42L))).thenReturn(expected);

        var resp = controller.transfer(82L, "hdr-idem-82",
                new TransferRequest("win-gemini", "额度耗尽", " "),
                new SteadTrackPrincipal(42L, "admin", true));

        assertThat(resp.data()).isSameAs(expected);
        assertThat(reqCaptor.getValue().targetNode()).isEqualTo("win-gemini");
        assertThat(reqCaptor.getValue().reason()).isEqualTo("额度耗尽");
        assertThat(reqCaptor.getValue().idempotencyKey()).isEqualTo("hdr-idem-82");
    }
}
