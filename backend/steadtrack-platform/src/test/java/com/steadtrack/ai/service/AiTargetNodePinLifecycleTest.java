package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TargetNodePinSource;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.StageEffortService;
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
 * 长期并发调度语义专项单元测试：
 * 覆盖显式 pin 生命周期、reconciler 自愈幂等、重试/租约回收行与 payload 同步、
 * 以及历史冲突码 {@code AI_RELEASE_MERGE_CONFLICT} 兼容归一化。
 */
class AiTargetNodePinLifecycleTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private AiRepository repository;
    private AiProperties properties;
    private AiAuditService auditService;
    private AiTargetNodePinReconciler reconciler;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        properties = new AiProperties();
        properties.setEnabled(true);
        properties.setExecutorHeartbeatTimeoutSeconds(45);
        properties.getPin().setDefaultTtlSeconds(86400);
        properties.getPin().setOfflineGraceSeconds(60);
        auditService = mock(AiAuditService.class);
        when(auditService.eventData(any())).thenAnswer(inv -> {
            Object[] args = inv.getArguments();
            Map<String, Object> map = new LinkedHashMap<>();
            for (int i = 0; i + 1 < args.length; i += 2) {
                map.put(String.valueOf(args[i]), args[i + 1]);
            }
            return map;
        });
        reconciler = new AiTargetNodePinReconciler(repository, properties, auditService);
    }

    @Test
    void resolvePinHandlesLegacyExpiredDriftAndGraceWindow() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        // 1) 存量 LEGACY_IMPLICIT 绑定必须立即释放
        Job legacy = queuedJob(137L, "win claude cli",
                Map.of("targetNode", "win claude cli"),
                TargetNodePinSource.LEGACY_IMPLICIT.name(), now.minusHours(1), now);
        AiTargetNodeResolver.Resolution legacyRes =
                AiTargetNodeResolver.resolvePin(repository, properties, legacy, now);
        assertThat(legacyRes.fallbackToAny()).isTrue();
        assertThat(legacyRes.releaseReasonCode()).isEqualTo("LEGACY_IMPLICIT");

        // 2) 已过期人工硬绑定必须立即释放
        Job expired = queuedJob(138L, "win-gemini",
                Map.of("targetNode", "win-gemini"),
                TargetNodePinSource.MANUAL_ASSIGN.name(), now.minusHours(25), now.minusSeconds(1));
        AiTargetNodeResolver.Resolution expiredRes =
                AiTargetNodeResolver.resolvePin(repository, properties, expired, now);
        assertThat(expiredRes.fallbackToAny()).isTrue();
        assertThat(expiredRes.releaseReasonCode()).isEqualTo("PIN_EXPIRED");

        // 3) 列已空但 payload 残留 targetNode 必须识别为漂移清理
        Job drift = queuedJob(139L, null, Map.of("targetNode", "win claude cli"),
                null, null, null);
        AiTargetNodeResolver.Resolution driftRes =
                AiTargetNodeResolver.resolvePin(repository, properties, drift, now);
        assertThat(driftRes.fallbackToAny()).isTrue();
        assertThat(driftRes.releaseReasonCode()).isEqualTo("PAYLOAD_DRIFT_CLEANUP");

        // 4) 有效人工绑定在节点在线时保留
        Job valid = queuedJob(140L, "win-gemini",
                Map.of("targetNode", "win-gemini"),
                TargetNodePinSource.MANUAL_START.name(), now.minusMinutes(5), now.plusHours(23));
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                        now.minusSeconds(10), 0, true)));
        AiTargetNodeResolver.Resolution validRes =
                AiTargetNodeResolver.resolvePin(repository, properties, valid, now);
        assertThat(validRes.retained()).isTrue();
        assertThat(validRes.targetNode()).isEqualTo("win-gemini");
        assertThat(validRes.notice()).isNull();

        // 5) 心跳超时超过 45+60=105 秒后自动释放
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "OFFLINE", Map.of(),
                        now.minusSeconds(110), 0, false)));
        AiTargetNodeResolver.Resolution offlineExpired =
                AiTargetNodeResolver.resolvePin(repository, properties, valid, now);
        assertThat(offlineExpired.fallbackToAny()).isTrue();
        assertThat(offlineExpired.releaseReasonCode()).isEqualTo("NODE_HEARTBEAT_OFFLINE");
    }

    @Test
    void reconcilerReleasesLegacyAndSkipsAlreadyClaimedOrConcurrentRelease() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job legacy = queuedJob(137L, "win claude cli",
                Map.of("targetNode", "win claude cli"),
                TargetNodePinSource.LEGACY_IMPLICIT.name(), now.minusHours(2), now.minusMinutes(1));
        Job concurrentReleased = queuedJob(139L, "win claude cli",
                Map.of("targetNode", "win claude cli"),
                TargetNodePinSource.LEGACY_IMPLICIT.name(), now.minusHours(2), now.minusMinutes(1));
        Job onlineManual = queuedJob(140L, "win-gemini",
                Map.of("targetNode", "win-gemini"),
                TargetNodePinSource.MANUAL_ASSIGN.name(), now.minusMinutes(5), now.plusHours(10));

        when(repository.databaseNow()).thenReturn(now);
        when(repository.findQueuedJobsWithTargetPin())
                .thenReturn(List.of(legacy, concurrentReleased, onlineManual));
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                        now.minusSeconds(5), 0, true)));
        // 137 成功释放；139 模拟已被其他后端实例释放或刚被领取为 RUNNING（影响行数 0）
        when(repository.releaseQueuedTargetNodePin(eq(137L), anyString())).thenReturn(1);
        when(repository.releaseQueuedTargetNodePin(eq(139L), anyString())).thenReturn(0);

        int count = reconciler.reconcileAll("LEASE_SWEEP");

        assertThat(count).isEqualTo(1);
        verify(auditService).appendJobEvent(eq(legacy), eq("TARGET_NODE_RELEASED"),
                anyString(), anyMap());
        verify(auditService, never()).appendJobEvent(eq(concurrentReleased),
                eq("TARGET_NODE_RELEASED"), anyString(), anyMap());
        verify(auditService, never()).appendJobEvent(eq(onlineManual),
                eq("TARGET_NODE_RELEASED"), anyString(), anyMap());
    }

    @Test
    void autoRetryClearsLegacyPinAndLeaseReclaimRetainsValidManualPin() {
        AiConfigService configService = mock(AiConfigService.class);
        AiSanitizer sanitizer = new AiSanitizer();
        AiPrecheckFingerprint fingerprint = mock(AiPrecheckFingerprint.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
        WorkItemMapper workItemMapper = mock(WorkItemMapper.class);
        AiWorkflowOrchestrator orchestrator = new AiWorkflowOrchestrator(properties, repository,
                configService, auditService, sanitizer, fingerprint, projectMapper,
                workflowStateMapper, workItemMapper, mock(StageEffortService.class));

        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Project project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        WorkItem item = new WorkItem();
        item.setId(59L);
        item.setItemKey("STEADTRACK-59");
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.maxRetries()).thenReturn(2);
        when(configService.effective(7L, 59L)).thenReturn(effective);

        // 1) legacy 隐式绑定自动重试：必须清空行级绑定与 payload.targetNode
        Job legacyRunning = new Job(201L, 7L, 59L, Stage.RELEASE, JobStatus.RUNNING, 1,
                "idem-201", Map.of("targetNode", "win claude cli"), Map.of(), null, null,
                "win claude cli", now.plusMinutes(5), now, null, false, null,
                now.minusMinutes(1), null, 1L, now.minusMinutes(2), now,
                TriggerMode.MANUAL, null, false, "win claude cli", null,
                TargetNodePinSource.LEGACY_IMPLICIT.name(), 1L, now.minusHours(1), now, "legacy");
        orchestrator.onStageFail(legacyRunning, project, item, "win claude cli",
                "AI_RELEASE_MERGE_TIMEOUT", "timeout", null, null, true, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> retryPayload = ArgumentCaptor.forClass(Map.class);
        verify(repository).markQueuedForRetryWithPin(eq(201L), retryPayload.capture(), eq(2),
                any(OffsetDateTime.class), eq(TargetNodePin.none()));
        assertThat(retryPayload.getValue()).doesNotContainKey("targetNode");

        // 2) 有效显式人工绑定且节点在线的租约回收：保留原 pin 元数据
        Job manualRunning = new Job(202L, 7L, 59L, Stage.TESTING, JobStatus.RUNNING, 1,
                "idem-202", Map.of("targetNode", "win-gemini"), Map.of(), null, null,
                "win-gemini", now.minusSeconds(10), now.minusMinutes(2), null, false, null,
                now.minusMinutes(3), null, 1L, now.minusMinutes(4), now,
                TriggerMode.MANUAL, null, false, "win-gemini", null,
                TargetNodePinSource.MANUAL_ASSIGN.name(), 10L, now.minusMinutes(10),
                now.plusHours(20), "人工指派");
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                        now.minusSeconds(5), 0, true)));
        orchestrator.onLeaseExpired(manualRunning, project, item);

        ArgumentCaptor<TargetNodePin> retainedPin = ArgumentCaptor.forClass(TargetNodePin.class);
        verify(repository).markQueuedForRetryWithPin(eq(202L), anyMap(), eq(2),
                any(OffsetDateTime.class), retainedPin.capture());
        assertThat(retainedPin.getValue().nodeName()).isEqualTo("win-gemini");
        assertThat(retainedPin.getValue().source()).isEqualTo(TargetNodePinSource.MANUAL_ASSIGN);
    }

    @Test
    void legacyConflictErrorCodeNormalizesToCanonicalAndIsNonRetryable() {
        AiConfigService configService = mock(AiConfigService.class);
        AiWorkflowOrchestrator orchestrator = new AiWorkflowOrchestrator(properties, repository,
                configService, auditService, new AiSanitizer(), mock(AiPrecheckFingerprint.class),
                mock(ProjectMapper.class), mock(WorkflowStateMapper.class),
                mock(WorkItemMapper.class), mock(StageEffortService.class));

        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Project project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        WorkItem item = new WorkItem();
        item.setId(59L);
        item.setItemKey("STEADTRACK-59");
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.maxRetries()).thenReturn(3);
        when(configService.effective(7L, 59L)).thenReturn(effective);
        when(configService.projectBaseBranch(7L, "main")).thenReturn("main");

        Job releaseJob = new Job(301L, 7L, 59L, Stage.RELEASE, JobStatus.RUNNING, 1,
                "idem-301", Map.of("baseBranch", "main"), Map.of(), null, null,
                "win claude cli", now.plusMinutes(5), now, null, false, null,
                now.minusMinutes(1), null, 1L, now.minusMinutes(2), now);

        AiWorkflowOrchestrator.FailureOutcome outcome = orchestrator.onStageFail(
                releaseJob, project, item, "win claude cli",
                "AI_RELEASE_MERGE_CONFLICT", "MR !21 conflict", null, null, true, null);

        assertThat(outcome.status()).isEqualTo(JobStatus.FAILED);
        verify(repository, never()).markQueuedForRetryWithPin(anyLong(), anyMap(),
                org.mockito.ArgumentMatchers.anyInt(), any(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> resultCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).markFailed(eq(301L), resultCaptor.capture(),
                eq("AI_RELEASE_CONFLICT"), eq("MR !21 conflict"));
        assertThat(resultCaptor.getValue())
                .containsEntry("errorCode", "AI_RELEASE_CONFLICT")
                .containsEntry("rawErrorCode", "AI_RELEASE_MERGE_CONFLICT")
                .containsEntry("legacyErrorCodeAlias", true);
    }

    private static Job queuedJob(long id, String targetNodeName, Map<String, Object> payload,
            String pinSource, OffsetDateTime pinAt, OffsetDateTime pinExpiresAt) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        return new Job(id, 7L, 59L, Stage.RELEASE, JobStatus.QUEUED, 1, "idem-" + id,
                payload, Map.of(), null, null, null, null, null, null,
                false, null, null, null, 1L, now.minusMinutes(5), now,
                TriggerMode.MANUAL, null, false, targetNodeName, null,
                pinSource, 1L, pinAt, pinExpiresAt, "test");
    }
}
