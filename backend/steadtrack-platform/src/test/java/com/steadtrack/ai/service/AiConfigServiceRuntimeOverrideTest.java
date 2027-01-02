package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.dto.AiDtos.ExecutorConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigResponse;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.NodeManualOverrideRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AiConfigServiceRuntimeOverrideTest {

    private static final SteadTrackPrincipal ADMIN = new SteadTrackPrincipal(1L, "admin", true);
    private static final SteadTrackPrincipal MEMBER = new SteadTrackPrincipal(2L, "member", false);

    private final AiRepository repository = mock(AiRepository.class);
    private final AiExecutorRegistry executorRegistry = mock(AiExecutorRegistry.class);
    private final AiAuditService auditService = mock(AiAuditService.class);
    private final AiTargetNodePinReconciler pinReconciler = mock(AiTargetNodePinReconciler.class);
    private final AiProperties properties = new AiProperties();
    private AiConfigService service;

    @BeforeEach
    void setUp() {
        properties.setEnabled(true);
        when(repository.findGlobalConfig()).thenReturn(GlobalConfig.defaults());
        when(repository.listProjectConfigRows(any(Boolean.class), anyLong())).thenReturn(List.of());
        when(executorRegistry.listNodes()).thenReturn(List.of());
        when(auditService.appendGlobalConfigEvent(anyString(), anyString(), any()))
                .thenReturn(new JobEvent(1L, null, null, 1, "EVENT", "msg", Map.of(),
                        OffsetDateTime.now()));
        service = new AiConfigService(properties, repository, executorRegistry, auditService,
                mock(AiJobViewService.class), mock(AiPrecheckFingerprint.class),
                mock(PermissionService.class), mock(WorkItemQueryService.class));
        service.setPinReconciler(pinReconciler);
    }

    @Test
    void updateGlobalConfigPersistsMergedRuntimeFieldsAndReturnsEffectiveValues() {
        GlobalConfig current = GlobalConfig.defaults();
        GlobalConfig saved = new GlobalConfig(1L, current.stages(), current.autoAdvance(),
                current.releaseRequireApproval(), current.maxConcurrency(),
                current.stageTimeoutSeconds(), current.maxRetries(), current.precheckRules(),
                current.cronEnabled(), current.cronExpression(), current.defaultStage(),
                current.defaultChangeCategory(), 1L, 1L, OffsetDateTime.now(),
                new RuntimeConfig(120, 20, 50, 1500L, 4, false, 2500L, 6));
        when(repository.findGlobalConfig()).thenReturn(current, saved);
        when(repository.updateGlobalConfig(any(GlobalConfig.class), eq(0L))).thenReturn(true);

        GlobalConfigUpdateRequest request = new GlobalConfigUpdateRequest(null, null, null, null,
                null, null, null, null, null, null, null, 120, 20, 50, 1500L, 4, false, 2500L,
                6);
        GlobalConfigResponse response = service.updateGlobalConfig(0L, request, ADMIN);

        ArgumentCaptor<GlobalConfig> captor = ArgumentCaptor.forClass(GlobalConfig.class);
        verify(repository).updateGlobalConfig(captor.capture(), eq(0L));
        assertThat(captor.getValue().runtimeConfig()).isEqualTo(saved.runtimeConfig());
        assertThat(captor.getValue().updatedBy()).isEqualTo(1L);
        ExecutorConfigResponse executor = response.executorConfig();
        assertThat(executor.leaseSeconds()).isEqualTo(120);
        assertThat(executor.heartbeatIntervalSeconds()).isEqualTo(20);
        assertThat(executor.executorHeartbeatTimeoutSeconds()).isEqualTo(50);
        assertThat(executor.pollIntervalMs()).isEqualTo(1500L);
        assertThat(executor.maxGlobalConcurrency()).isEqualTo(4);
        assertThat(executor.scheduleEnabled()).isFalse();
        assertThat(executor.scheduleTickMs()).isEqualTo(2500L);
        assertThat(executor.scheduleMaxSlotsPerProject()).isEqualTo(6);
        assertThat(executor.editable()).isTrue();
        verify(auditService).appendGlobalConfigEvent(eq("GLOBAL_CONFIG_UPDATED"), anyString(),
                any());
    }

    @Test
    void updateGlobalConfigKeepsPreviousRuntimeWhenRequestFieldsOmitted() {
        RuntimeConfig previous = new RuntimeConfig(90, 10, 30, 800L, 2, true, 1200L, 4);
        GlobalConfig current = new GlobalConfig(1L, GlobalConfig.defaults().stages(), true, true,
                1, 7200, 2, GlobalConfig.defaults().precheckRules(), false, "0 0 2 * * *",
                GlobalConfig.defaults().defaultStage(), "NEW_FEATURE_LOW_RISK", 5L, 1L,
                OffsetDateTime.now(), previous);
        GlobalConfig saved = new GlobalConfig(1L, current.stages(), true, true, 1, 7200, 2,
                current.precheckRules(), false, "0 0 2 * * *", current.defaultStage(),
                "NEW_FEATURE_LOW_RISK", 6L, 1L, OffsetDateTime.now(), previous);
        when(repository.findGlobalConfig()).thenReturn(current, saved);
        when(repository.updateGlobalConfig(any(GlobalConfig.class), eq(5L))).thenReturn(true);

        service.updateGlobalConfig(5L,
                new GlobalConfigUpdateRequest(null, null, null, null, null, null, null, null,
                        null, null, null, 100, null, null, null, null, null, null, null),
                ADMIN);

        ArgumentCaptor<GlobalConfig> captor = ArgumentCaptor.forClass(GlobalConfig.class);
        verify(repository).updateGlobalConfig(captor.capture(), eq(5L));
        assertThat(captor.getValue().runtimeConfig())
                .isEqualTo(new RuntimeConfig(100, 10, 30, 800L, 2, true, 1200L, 4));
    }

    @Test
    void updateGlobalConfigRejectsOutOfRangeRuntimeFieldsBeforePersisting() {
        assertBadRuntime(new GlobalConfigUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, 4, null, null, null, null, null, null, null), "租约时长");
        assertBadRuntime(new GlobalConfigUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, null, 0, null, null, null, null, null, null), "心跳间隔");
        assertBadRuntime(new GlobalConfigUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, null, null, 3601, null, null, null, null, null),
                "执行器心跳超时");
        assertBadRuntime(new GlobalConfigUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, 400L, null, null, null, null),
                "调度轮询间隔");
        assertBadRuntime(new GlobalConfigUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, 101, null, null, null),
                "全局最大并发数");
        assertBadRuntime(new GlobalConfigUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, 6000000L, null),
                "Cron 调度轮询间隔");
        assertBadRuntime(new GlobalConfigUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, 1001),
                "最大槽位数");
        verify(repository, never()).updateGlobalConfig(any(), anyLong());
    }

    @Test
    void updateGlobalConfigRejectsNonAdminWithPermissionDenied() {
        assertThatThrownBy(() -> service.updateGlobalConfig(0L,
                new GlobalConfigUpdateRequest(null, null, null, null, null, null, null, null,
                        null, null, null, 100, null, null, null, null, null, null, null),
                MEMBER))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_PERMISSION_DENIED));
        verify(repository, never()).updateGlobalConfig(any(), anyLong());
    }

    @Test
    void forceOfflinePersistsAuditsReconcilesPinsAndReturnsRegistryResponse() {
        OffsetDateTime now = OffsetDateTime.now();
        ExecutorNode before = new ExecutorNode(3L, "worker-02", "ONLINE", Map.of(), now, 0, true);
        ExecutorNode after = new ExecutorNode(3L, "worker-02", "ONLINE", Map.of(), now, 0, true,
                "OFFLINE", 1L, now, "drain node");
        ExecutorNodeResponse mapped = new ExecutorNodeResponse(3L, "worker-02", "OFFLINE", false,
                now, 0, Map.of(), "ONLINE", "OFFLINE", 1L, now, "drain node");
        when(repository.findNodeById(3L)).thenReturn(Optional.of(before));
        when(repository.updateNodeManualOverride(3L, "OFFLINE", 1L, "drain node"))
                .thenReturn(Optional.of(after));
        when(executorRegistry.toResponse(after)).thenReturn(mapped);

        ExecutorNodeResponse response = service.updateNodeManualOverride(3L,
                new NodeManualOverrideRequest(" offline ", " drain node "), ADMIN);

        assertThat(response).isSameAs(mapped);
        verify(repository).updateNodeManualOverride(3L, "OFFLINE", 1L, "drain node");
        verify(auditService).appendGlobalConfigEvent("AI_EXECUTOR_NODE_OVERRIDE_UPDATED",
                "管理员强制设置执行器节点「worker-02」下线",
                Map.of("actorId", 1L, "nodeId", 3L, "nodeName", "worker-02",
                        "manualOverride", "OFFLINE", "heartbeatStatus", "ONLINE", "reason", "drain node"));
        verify(pinReconciler).reconcileForNode(eq("worker-02"), eq("NODE_MANUAL_OFFLINE"),
                eq("NODE_MANUAL_OFFLINE"), anyString());
    }

    @Test
    void onlineOverrideIsRejectedBeforeNodeAccessAuditOrPinReconciliation() {
        assertThatThrownBy(() -> service.updateNodeManualOverride(3L,
                new NodeManualOverrideRequest(" onLine ", null), ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("强制上线已移除");

        verifyNoInteractions(repository, auditService, pinReconciler, executorRegistry);
    }

    @Test
    void manualOverrideValidatesAdminNodeStatusAndReason() {
        assertThatThrownBy(() -> service.updateNodeManualOverride(3L,
                new NodeManualOverrideRequest("OFFLINE", null), MEMBER))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_PERMISSION_DENIED));

        assertThatThrownBy(() -> service.updateNodeManualOverride(3L,
                new NodeManualOverrideRequest("BUSY", null), ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("OFFLINE");

        assertThatThrownBy(() -> service.updateNodeManualOverride(3L,
                new NodeManualOverrideRequest("OFFLINE", "x".repeat(501)), ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("500");

        when(repository.findNodeById(3L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.updateNodeManualOverride(3L,
                new NodeManualOverrideRequest("OFFLINE", null), ADMIN))
                .isInstanceOf(NotFoundException.class);

        ExecutorNode disabled = new ExecutorNode(4L, "dead", "DISABLED", Map.of(), null, 0,
                false);
        when(repository.findNodeById(4L)).thenReturn(Optional.of(disabled));
        assertThatThrownBy(() -> service.updateNodeManualOverride(4L,
                new NodeManualOverrideRequest("OFFLINE", null), ADMIN))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT));
        verify(repository, never()).updateNodeManualOverride(anyLong(), anyString(), anyLong(),
                any());
        verifyNoInteractions(auditService, pinReconciler);
    }

    @Test
    void clearManualOverrideRestoresHeartbeatStatusAndAudits() {
        OffsetDateTime now = OffsetDateTime.now();
        ExecutorNode before = new ExecutorNode(3L, "worker-02", "OFFLINE", Map.of(), null, 0,
                false, "OFFLINE", 1L, now, "force");
        ExecutorNode after = new ExecutorNode(3L, "worker-02", "OFFLINE", Map.of(), null, 0,
                false);
        ExecutorNodeResponse mapped = new ExecutorNodeResponse(3L, "worker-02", "OFFLINE", false,
                null, 0, Map.of(), "OFFLINE", null, null, null, null);
        when(repository.findNodeById(3L)).thenReturn(Optional.of(before));
        when(repository.clearNodeManualOverride(3L)).thenReturn(Optional.of(after));
        when(executorRegistry.toResponse(after)).thenReturn(mapped);

        ExecutorNodeResponse response = service.clearNodeManualOverride(3L, ADMIN);

        assertThat(response).isSameAs(mapped);
        verify(repository).clearNodeManualOverride(3L);
        verify(auditService).appendGlobalConfigEvent("AI_EXECUTOR_NODE_OVERRIDE_CLEARED",
                "取消执行器节点「worker-02」手动覆盖，恢复心跳自检",
                Map.of("actorId", 1L, "nodeId", 3L, "nodeName", "worker-02",
                        "previousManualOverride", "OFFLINE", "heartbeatStatus", "OFFLINE"));
        verifyNoInteractions(pinReconciler);
    }

    @Test
    void clearManualOverrideRejectsNonAdminAndMissingNode() {
        assertThatThrownBy(() -> service.clearNodeManualOverride(3L, MEMBER))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_PERMISSION_DENIED));
        verifyNoInteractions(repository);

        when(repository.findNodeById(99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.clearNodeManualOverride(99L, ADMIN))
                .isInstanceOf(NotFoundException.class);
        verify(repository, never()).clearNodeManualOverride(anyLong());
    }

    private void assertBadRuntime(GlobalConfigUpdateRequest request, String messagePart) {
        assertThatThrownBy(() -> service.updateGlobalConfig(0L, request, ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining(messagePart);
    }
}
