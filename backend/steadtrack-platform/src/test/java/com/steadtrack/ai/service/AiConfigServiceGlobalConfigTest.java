package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.dto.AiDtos.AgentPoolSummaryResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AiConfigServiceGlobalConfigTest {

    private static final SteadTrackPrincipal ADMIN = new SteadTrackPrincipal(1L, "admin", true);

    private final AiRepository repository = mock(AiRepository.class);
    private final AiExecutorRegistry executorRegistry = mock(AiExecutorRegistry.class);
    private final AiProperties properties = new AiProperties();

    private AiConfigService service;

    @BeforeEach
    void setUp() {
        properties.setEnabled(true);
        when(repository.findGlobalConfig()).thenReturn(GlobalConfig.defaults());
        when(repository.listProjectConfigRows(true, ADMIN.userId())).thenReturn(List.of());
        service = new AiConfigService(
                properties,
                repository,
                executorRegistry,
                mock(AiAuditService.class),
                mock(AiJobViewService.class),
                mock(AiPrecheckFingerprint.class),
                mock(PermissionService.class),
                mock(WorkItemQueryService.class));
    }

    @Test
    void globalResponseIncludesReadOnlyExecutorConfigNodesAndConsistentPoolSummary() {
        properties.setLeaseSeconds(45);
        properties.setHeartbeatIntervalSeconds(10);
        properties.setExecutorHeartbeatTimeoutSeconds(30);
        properties.setPollIntervalMs(2500);
        properties.setMaxGlobalConcurrency(7);
        properties.setScheduleEnabled(false);
        properties.setScheduleTickMs(5000);
        properties.setScheduleMaxSlotsPerProject(4);
        properties.getExecutor().setMode("local_mock");
        properties.getExecutor().setNodeName("default-node");
        properties.getExecutor().setNodes("node-a=tok-a\nnode-b=tok-b");
        List<ExecutorNodeResponse> nodes = List.of(
                new ExecutorNodeResponse(1L, "node-a", "ONLINE", true, null, 2, Map.of()),
                new ExecutorNodeResponse(2L, "node-b", "OFFLINE", false, null, 0, Map.of()),
                new ExecutorNodeResponse(3L, "node-c", "ONLINE", false, null, 3, Map.of()));
        when(executorRegistry.listNodes()).thenReturn(nodes);

        GlobalConfigResponse response = service.getGlobalConfig(ADMIN);

        assertThat(response.executorConfig()).isEqualTo(new ExecutorConfigResponse(
                "LOCAL_MOCK", "default-node", true, 2, 45, 10, 30, 2500, 7, false, 5000, 4,
                true, true));
        assertThat(response.executorNodes()).isEqualTo(nodes);
        assertThat(response.agentPoolSummary())
                .isEqualTo(new AgentPoolSummaryResponse(3, 1, 2, 5));
        assertThat(response.toString()).doesNotContain("tok-a", "tok-b");
    }

    @Test
    void globalResponseHandlesEmptyNodesAndUnconfiguredExecutorToken() {
        properties.setScheduleEnabled(true);
        when(executorRegistry.listNodes()).thenReturn(null);

        GlobalConfigResponse response = service.getGlobalConfig(ADMIN);

        assertThat(response.executorNodes()).isEmpty();
        assertThat(response.agentPoolSummary())
                .isEqualTo(new AgentPoolSummaryResponse(0, 0, 0, 0));
        assertThat(response.executorConfig().mode()).isEqualTo("REMOTE_AGENT");
        assertThat(response.executorConfig().serviceTokenConfigured()).isFalse();
        assertThat(response.executorConfig().configuredNodeCount()).isZero();
        assertThat(response.executorConfig().scheduleEnabled()).isTrue();
        assertThat(response.executorConfig().localMock()).isFalse();
    }
}
