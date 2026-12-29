package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyInt;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.ExecutorHeartbeatResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.NodeAuthRow;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AiExecutorRegistryTest {

    private final AiProperties properties = new AiProperties();
    private final AiRepository repository = mock(AiRepository.class);
    private final AiRuntimeSettings runtimeSettings = new AiRuntimeSettings(properties, repository);
    private final AiExecutorRegistry registry =
            new AiExecutorRegistry(properties, repository, runtimeSettings);

    @Test
    void bootstrapRegistersAllConfiguredNodesWithHashedTokens() {
        properties.setEnabled(true);
        properties.getExecutor().setNodes("node-a=token-a, node-b=token-b");
        properties.getExecutor().setToken("legacy-token");
        properties.getExecutor().setNodeName("node-legacy");
        when(repository.upsertBootstrapNode(anyString(), anyString()))
                .thenAnswer(invocation -> node(invocation.getArgument(0)));

        registry.bootstrapNode();

        verify(repository).upsertBootstrapNode("node-a",
                AiExecutorRegistry.hashToken("token-a"));
        verify(repository).upsertBootstrapNode("node-b",
                AiExecutorRegistry.hashToken("token-b"));
        verify(repository).upsertBootstrapNode("node-legacy",
                AiExecutorRegistry.hashToken("legacy-token"));
        verifyNoMoreInteractions(repository);
    }

    @Test
    void bootstrapKeepsLegacyMultiNodePrecedenceAndSkipsConflictingLegacyNode() {
        properties.setEnabled(true);
        properties.getExecutor().setNodes("node-a=nodes-token");
        properties.getExecutor().setToken("legacy-token");
        properties.getExecutor().setNodeName("node-a");
        when(repository.upsertBootstrapNode(anyString(), anyString()))
                .thenAnswer(invocation -> node(invocation.getArgument(0)));

        registry.bootstrapNode();

        verify(repository).upsertBootstrapNode("node-a",
                AiExecutorRegistry.hashToken("nodes-token"));
        verifyNoMoreInteractions(repository);
    }

    @Test
    void bootstrapContinuesWithOtherNodesWhenOneRegistrationFails() {
        properties.setEnabled(true);
        properties.getExecutor().setNodes("node-a=token-a, node-b=token-b");
        when(repository.upsertBootstrapNode(eq("node-a"), anyString()))
                .thenThrow(new IllegalStateException("db error"));
        when(repository.upsertBootstrapNode(eq("node-b"), anyString()))
                .thenAnswer(invocation -> node(invocation.getArgument(0)));

        registry.bootstrapNode();

        verify(repository).upsertBootstrapNode("node-a",
                AiExecutorRegistry.hashToken("token-a"));
        verify(repository).upsertBootstrapNode("node-b",
                AiExecutorRegistry.hashToken("token-b"));
    }

    @Test
    void bootstrapDoesNothingWhenDisabledOrUnconfigured() {
        properties.setEnabled(false);
        properties.getExecutor().setNodes("node-a=token-a");
        registry.bootstrapNode();
        verify(repository, never()).upsertBootstrapNode(anyString(), anyString());

        properties.setEnabled(true);
        properties.getExecutor().setNodes("");
        properties.getExecutor().setToken("");
        registry.bootstrapNode();
        verify(repository, never()).upsertBootstrapNode(anyString(), anyString());
    }

    @Test
    void authenticateResolvesNodeByTrimmedTokenHash() {
        when(repository.findNodeByTokenHash(AiExecutorRegistry.hashToken("token-b")))
                .thenReturn(Optional.of(new NodeAuthRow(2L, "node-b", "ONLINE")));

        Optional<ExecutorPrincipal> principal = registry.authenticate(" token-b ");

        assertThat(principal).contains(new ExecutorPrincipal(2L, "node-b", "ONLINE"));
        verify(repository).findNodeByTokenHash(AiExecutorRegistry.hashToken("token-b"));
    }

    @Test
    void heartbeatRenewsLeasesAndReadsCancelSignalsForAuthenticatedNode() {
        OffsetDateTime now = OffsetDateTime.now();
        when(repository.heartbeatNode(2L, null, true))
                .thenReturn(new ExecutorNode(2L, "node-b", "ONLINE", Map.of(), now, 1, true));
        when(repository.findCancelRequestedJobIdsForOwner("node-b")).thenReturn(List.of(7L));

        ExecutorHeartbeatResponse response = registry.heartbeat(
                new ExecutorPrincipal(2L, "node-b", "ONLINE"), null);

        verify(repository).renewLeasesForOwner("node-b", properties.getLeaseSeconds());
        verify(repository).findCancelRequestedJobIdsForOwner("node-b");
        assertThat(response.nodeName()).isEqualTo("node-b");
        assertThat(response.cancelJobIds()).containsExactly(7L);
    }

    @Test
    void effectiveStatusAndOnlineRespectManualOverrideAndRawDisabled() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        properties.setExecutorHeartbeatTimeoutSeconds(45);

        ExecutorNode fresh = new ExecutorNode(1L, "n1", "ONLINE", Map.of(), now, 0, true);
        assertThat(registry.effectiveStatus(fresh)).isEqualTo("ONLINE");
        assertThat(registry.isOnline(fresh)).isTrue();

        ExecutorNode stale = new ExecutorNode(2L, "n2", "ONLINE", Map.of(),
                now.minusSeconds(60), 0, true);
        assertThat(registry.effectiveStatus(stale)).isEqualTo("ONLINE");
        assertThat(registry.isOnline(stale)).isFalse();

        ExecutorNode manualOnline = new ExecutorNode(3L, "n3", "OFFLINE", Map.of(),
                now.minusDays(1), 0, false, "ONLINE", 1L, now, "maintenance done");
        assertThat(registry.effectiveStatus(manualOnline)).isEqualTo("ONLINE");
        assertThat(registry.isOnline(manualOnline)).isTrue();

        ExecutorNode manualOffline = new ExecutorNode(4L, "n4", "ONLINE", Map.of(), now, 1,
                true, "OFFLINE", 1L, now, "drain");
        assertThat(registry.effectiveStatus(manualOffline)).isEqualTo("OFFLINE");
        assertThat(registry.isOnline(manualOffline)).isFalse();

        ExecutorNode disabled = new ExecutorNode(5L, "n5", "DISABLED", Map.of(), now, 0, false,
                "ONLINE", 1L, now, null);
        assertThat(registry.effectiveStatus(disabled)).isEqualTo("DISABLED");
        assertThat(registry.isOnline(disabled)).isFalse();
    }

    @Test
    void responseExposesEffectiveStatusRawHeartbeatStatusAndOverrideMetadata() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        ExecutorNode manualOffline = new ExecutorNode(4L, "n4", "ONLINE",
                Map.of("os", "linux"), now, 1, true, "OFFLINE", 7L, now, "drain");
        ExecutorNodeResponse response = registry.toResponse(manualOffline);

        assertThat(response.status()).isEqualTo("OFFLINE");
        assertThat(response.online()).isFalse();
        assertThat(response.heartbeatStatus()).isEqualTo("ONLINE");
        assertThat(response.manualOverride()).isEqualTo("OFFLINE");
        assertThat(response.manualOverrideBy()).isEqualTo(7L);
        assertThat(response.manualOverrideReason()).isEqualTo("drain");
        assertThat(response.capabilities()).containsEntry("os", "linux");
        assertThat(response.tokenConfigured()).isTrue();
        assertThat(response.canDelete()).isFalse();
        verify(repository, never()).countRunningJobsByOwner("n4");
        assertThat(response.toString()).doesNotContain("tokenHash", "token_hash");
    }

    @Test
    void responseCanDeleteReflectsRunningJobsAndActiveJobs() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        ExecutorNode idle = new ExecutorNode(4L, "n4", "ONLINE", Map.of(), now, 0, true);
        when(repository.countRunningJobsByOwner("n4")).thenReturn(1L);
        assertThat(registry.toResponse(idle).canDelete()).isFalse();
        when(repository.countRunningJobsByOwner("n4")).thenReturn(0L);
        assertThat(registry.toResponse(idle).canDelete()).isTrue();

        ExecutorNode busy = new ExecutorNode(5L, "n5", "ONLINE", Map.of(), now, 2, true);
        assertThat(registry.toResponse(busy).canDelete()).isFalse();
        verify(repository, never()).countRunningJobsByOwner("n5");
    }

    @Test
    void availableForPrecheckUsesEffectiveExecutorMode() {
        properties.getExecutor().setMode("REMOTE_AGENT");
        when(repository.findGlobalConfig()).thenReturn(globalWithMode("LOCAL_MOCK"));
        assertThat(registry.availableForPrecheck()).isTrue();
        verify(repository, never()).countAvailableExecutors(anyInt());

        when(repository.findGlobalConfig()).thenReturn(globalWithMode("REMOTE_AGENT"));
        when(repository.countAvailableExecutors(anyInt())).thenReturn(0, 1);
        assertThat(registry.availableForPrecheck()).isFalse();
        assertThat(registry.availableForPrecheck()).isTrue();
        verify(repository, org.mockito.Mockito.times(2)).countAvailableExecutors(anyInt());
    }

    @Test
    void availableForPrecheckRemoteModeOverridesLocalMockEnvironment() {
        properties.getExecutor().setMode("LOCAL_MOCK");
        when(repository.findGlobalConfig()).thenReturn(globalWithMode("REMOTE_AGENT"));
        when(repository.countAvailableExecutors(anyInt())).thenReturn(0);
        assertThat(registry.availableForPrecheck()).isFalse();
    }

    private static GlobalConfig globalWithMode(String mode) {
        return new GlobalConfig(1L, List.of(Stage.CODING, Stage.TESTING, Stage.ACCEPTANCE,
                Stage.RELEASE), true, true, 1, 7200, 2, PrecheckRules.defaults(), false,
                "0 0 2 * * *", Stage.CODING, "NEW_FEATURE_LOW_RISK", 1L, 1L,
                OffsetDateTime.now(), new RuntimeConfig(null, null, null, null, null, null,
                        null, null, mode));
    }

    @Test
    void heartbeatReturnsEffectiveStatusAndRuntimeLeaseAndInterval() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        GlobalConfig config = new GlobalConfig(1L, List.of(Stage.CODING), true, true, 1, 7200,
                2, PrecheckRules.defaults(), false, "0 0 2 * * *", Stage.CODING,
                "NEW_FEATURE_LOW_RISK", 1L, 1L, now,
                new RuntimeConfig(90, 20, 45, 2000L, 3, true, 1000L, 5));
        when(repository.findGlobalConfig()).thenReturn(config);
        when(repository.heartbeatNode(4L, null, true)).thenReturn(new ExecutorNode(4L, "n4",
                "ONLINE", Map.of(), now, 0, true, "OFFLINE", 1L, now, "manual"));
        when(repository.findCancelRequestedJobIdsForOwner("n4")).thenReturn(List.of());

        ExecutorHeartbeatResponse response = registry.heartbeat(
                new ExecutorPrincipal(4L, "n4", "ONLINE"), null);

        verify(repository).renewLeasesForOwner("n4", 90);
        assertThat(response.status()).isEqualTo("OFFLINE");
        assertThat(response.leaseSeconds()).isEqualTo(90);
        assertThat(response.heartbeatIntervalSeconds()).isEqualTo(20);
    }

    @Test
    void allowReleaseRunsDispatchedInHeartbeatAndEnforcedInRegistry() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(8));
        ExecutorNode disallowed = new ExecutorNode(7L, "n7", "ONLINE", Map.of(), now, 0, true,
                null, null, null, null, 2, null, "Asia/Shanghai", false, false,
                Map.of(), 3L, 2L, Map.of(), false);
        when(repository.findGlobalConfig()).thenReturn(GlobalConfig.defaults());
        when(repository.heartbeatNode(7L, null, true)).thenReturn(disallowed);
        when(repository.findCancelRequestedJobIdsForOwner("n7")).thenReturn(List.of());
        when(repository.findNodeById(7L)).thenReturn(Optional.of(disallowed));
        when(repository.countRunningJobsByOwner("n7")).thenReturn(0L);

        ExecutorHeartbeatResponse hb = registry.heartbeat(
                new ExecutorPrincipal(7L, "n7", "ONLINE"), null);
        assertThat(hb.desiredConfig().allowReleaseRuns()).isFalse();
        assertThat(hb.desiredConfig().allowMergeRuns()).isFalse();
        assertThat(registry.toResponse(disallowed).allowReleaseRuns()).isFalse();
        assertThat(registry.releaseRunsAllowed(new ExecutorPrincipal(7L, "n7", "ONLINE")))
                .isFalse();

        ExecutorNode allowed = new ExecutorNode(8L, "n8", "ONLINE", Map.of(), now, 0, true,
                null, null, null, null, 2, null, "Asia/Shanghai", false, false,
                Map.of(), 3L, 3L, Map.of(), true);
        when(repository.findNodeById(8L)).thenReturn(Optional.of(allowed));
        when(repository.countRunningJobsByOwner("n8")).thenReturn(0L);
        assertThat(registry.toResponse(allowed).allowReleaseRuns()).isTrue();
        assertThat(registry.releaseRunsAllowed(new ExecutorPrincipal(8L, "n8", "ONLINE")))
                .isTrue();
    }

    private static ExecutorNode node(String name) {
        return new ExecutorNode(1L, name, "OFFLINE", Map.of(), null, 0, false);
    }
}
