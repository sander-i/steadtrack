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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.dto.AiDtos.ExecutorHeartbeatRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorHeartbeatResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeUpdateRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.common.config.JacksonConfig;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * STEADTRACK-51 单测：节点级并发上限、夜间执行窗口、排空模式、平台化运行策略、
 * 心跳期望配置热下发与生效回传校验。
 */
class AiNodePlatformPolicyTest {

    private static final SteadTrackPrincipal ADMIN = new SteadTrackPrincipal(1L, "admin", true);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private AiRepository repository;
    private AiProperties properties;
    private AiRuntimeSettings runtimeSettings;
    private AiExecutorRegistry registry;
    private AiConfigService configService;
    private AiJobService jobService;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        properties = new AiProperties();
        properties.setEnabled(true);
        runtimeSettings = new AiRuntimeSettings(properties, repository);
        registry = new AiExecutorRegistry(properties, repository, runtimeSettings);

        AiAuditService auditService = mock(AiAuditService.class);
        when(auditService.appendGlobalConfigEvent(anyString(), anyString(), any()))
                .thenReturn(new JobEvent(1L, null, null, 1, "EVENT", "ok", Map.of(),
                        OffsetDateTime.now()));
        configService = new AiConfigService(properties, repository, registry, auditService,
                mock(AiJobViewService.class), mock(AiPrecheckFingerprint.class),
                mock(PermissionService.class), mock(WorkItemQueryService.class));

        AiRuntimeSettings mockRuntime = mock(AiRuntimeSettings.class);
        when(mockRuntime.maxGlobalConcurrency()).thenReturn(10);
        when(mockRuntime.leaseSeconds()).thenReturn(120);
        jobService = new AiJobService(properties, repository, configService,
                mock(AiPrecheckService.class), mock(AiPrecheckFingerprint.class),
                mock(AiWorkflowOrchestrator.class), mock(AiJobViewService.class),
                auditService, new AiSanitizer(), mock(WorkItemQueryService.class),
                mock(ProjectMapper.class), mock(WorkItemMapper.class),
                mock(WorkflowStateMapper.class), mockRuntime);
    }

    @Test
    void scheduleWindowSupportsAllDaySameDayAndCrossMidnight() {
        assertThat(AiNodePolicySupport.normalizeScheduleWindow(null)).isNull();
        assertThat(AiNodePolicySupport.normalizeScheduleWindow("   ")).isNull();
        assertThat(AiNodePolicySupport.normalizeScheduleWindow("ALL")).isNull();
        assertThat(AiNodePolicySupport.normalizeScheduleWindow("24x7")).isNull();
        assertThat(AiNodePolicySupport.normalizeScheduleWindow("00:00-24:00")).isNull();
        assertThat(AiNodePolicySupport.normalizeScheduleWindow("22:00 - 08:00"))
                .isEqualTo("22:00-08:00");

        Instant at2300 = ZonedDateTime.of(2026, 12, 22, 23, 0, 0, 0, SHANGHAI).toInstant();
        Instant at0300 = ZonedDateTime.of(2026, 12, 23, 3, 0, 0, 0, SHANGHAI).toInstant();
        Instant at0800 = ZonedDateTime.of(2026, 12, 23, 8, 0, 0, 0, SHANGHAI).toInstant();
        Instant at1400 = ZonedDateTime.of(2026, 12, 22, 14, 0, 0, 0, SHANGHAI).toInstant();

        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at2300))
                .isTrue();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at0300))
                .isTrue();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at0800))
                .isFalse();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at1400))
                .isFalse();

        assertThat(AiNodePolicySupport.isWithinWindow("09:00-18:00", "Asia/Shanghai", at1400))
                .isTrue();
        assertThat(AiNodePolicySupport.isWithinWindow("09:00-18:00", "Asia/Shanghai", at2300))
                .isFalse();
        assertThat(AiNodePolicySupport.isWithinWindow(null, "Asia/Shanghai", at1400)).isTrue();

        assertThatThrownBy(() -> AiNodePolicySupport.normalizeScheduleWindow("22:00-22:00"))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeScheduleWindow("25:00-08:00"))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.validateMaxConcurrency(0, 1))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.validateMaxConcurrency(11, 1))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void runtimeConfigValidatesEnumsAndBlocksPlaintextCredentials() {
        Map<String, Object> normalized = AiNodePolicySupport.normalizeRuntimeConfig(Map.ofEntries(
                Map.entry("executionMode", "AUTO-EXEC"),
                Map.entry("cliEngine", "AGY"),
                Map.entry("defaultModel", "gemini-2.5-pro"),
                Map.entry("reasoningEffort", "HIGH"),
                Map.entry("jobTimeoutMinutes", 25),
                Map.entry("maxRetries", 3),
                Map.entry("retryBackoffSeconds", 30),
                Map.entry("allowedStages", List.of("coding", "TESTING")),
                Map.entry("projectTags", List.of("steadtrack", "pay")),
                Map.entry("qualityGates", List.of("typecheck", "unit-test", "build")),
                Map.entry("deliveryStrategy", "create_mr"),
                Map.entry("workRootPolicy", "auto"),
                Map.entry("credentialRef", "GITLAB_DEV_TOKEN")));

        assertThat(normalized).containsEntry("executionMode", "auto-exec")
                .containsEntry("cliEngine", "agy")
                .containsEntry("reasoningEffort", "high")
                .containsEntry("jobTimeoutMinutes", 25)
                .containsEntry("deliveryStrategy", "CREATE_MR")
                .containsEntry("credentialRef", "GITLAB_DEV_TOKEN");
        assertThat(normalized.get("allowedStages")).isEqualTo(List.of("CODING", "TESTING"));
        assertThat(normalized.get("projectTags")).isEqualTo(List.of("STEADTRACK", "PAY"));
        assertThat(AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("reasoningEffort", "AUTO")))
                .containsEntry("reasoningEffort", "auto");
        assertThat(AiNodePolicySupport.normalizeRuntimeConfig(Map.of()))
                .containsEntry("reasoningEffort", "auto");

        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("credentialRef", "glpat-secret-token-value")))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("严禁填写明文密钥");
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("credentialRef", "sk-live-1234567890")))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("cliEngine", "unknown-cli")))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void mergeRunsPolicyDefaultsAndNormalizesFlag() {
        Map<String, Object> normalized = AiNodePolicySupport.normalizeRuntimeConfig(Map.of(
                "allowedStages", List.of("CODING"), "mergeRunsEnabled", false));
        assertThat(normalized).containsEntry("allowedStages", List.of("CODING"))
                .containsEntry("mergeRunsEnabled", false);
        assertThat(AiNodePolicySupport.normalizeRuntimeConfig(Map.of("mergeRunsEnabled", "true")))
                .containsEntry("mergeRunsEnabled", true);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("mergeRunsEnabled", "maybe")))
                .isInstanceOf(BadRequestException.class);

        assertThat(AiNodePolicySupport.mergeRunsAllowed(null)).isTrue();
        assertThat(AiNodePolicySupport.mergeRunsAllowed(Map.of())).isTrue();
        assertThat(AiNodePolicySupport.mergeRunsAllowed(
                Map.of("allowedStages", List.of("CODING")))).isFalse();
        assertThat(AiNodePolicySupport.mergeRunsAllowed(
                Map.of("allowedStages", List.of("CODING"), "mergeRunsEnabled", true))).isTrue();
        assertThat(AiNodePolicySupport.mergeRunsAllowed(
                Map.of("allowedStages", List.of("CODING"), "mergeRunsEnabled", false))).isFalse();
        assertThat(AiNodePolicySupport.mergeRunsAllowed(Map.of("mergeRunsEnabled", false)))
                .isFalse();
    }

    @Test
    void executorRegistryMergeRunsAllowedResolvesNodeByIdOrName() {
        ExecutorNode restricted = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0,
                true, null, null, null, null, 2, null, "Asia/Shanghai", false, false,
                Map.of("allowedStages", List.of("CODING"), "mergeRunsEnabled", false),
                2L, 2L, Map.of());
        when(repository.findNodeById(14L)).thenReturn(Optional.of(restricted));
        assertThat(registry.mergeRunsAllowed(
                new ExecutorPrincipal(14L, "win-gemini", "ONLINE"))).isFalse();

        ExecutorNode allowedByDefault = new ExecutorNode(15L, "win-claude", "ONLINE", Map.of(),
                null, 0, true, null, null, null, null, 2, null, "Asia/Shanghai", false, false,
                Map.of(), 1L, 1L, Map.of());
        when(repository.findNodeByName("win-claude")).thenReturn(Optional.of(allowedByDefault));
        assertThat(registry.mergeRunsAllowed(
                new ExecutorPrincipal(0L, "win-claude", "ONLINE"))).isTrue();

        when(repository.findNodeByName("ghost")).thenReturn(Optional.empty());
        assertThat(registry.mergeRunsAllowed(
                new ExecutorPrincipal(0L, " ghost ", "ONLINE"))).isFalse();
        assertThat(registry.mergeRunsAllowed(null)).isFalse();
    }

    @Test
    void createAndUpdateNodePersistPlatformConfigAndBumpVersion() {
        Map<String, Object> runtime = Map.of("cliEngine", "agy", "deliveryStrategy", "CREATE_MR");
        ExecutorNode created = new ExecutorNode(14L, "win-gemini", "OFFLINE", Map.of(), null, 0,
                false, null, null, null, null, 3, "22:00-08:00", "Asia/Shanghai", true, false,
                runtime, 1L, null, Map.of());
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.empty());
        when(repository.insertExecutorNodeFull(eq("win-gemini"), anyString(), anyMap(), eq(3),
                eq("22:00-08:00"), eq("Asia/Shanghai"), eq(true), eq(false), anyMap(), eq(true),
                eq("LEGACY"), isNull()))
                .thenReturn(created);
        when(repository.countRunningJobsByOwner("win-gemini")).thenReturn(0L);

        ExecutorNodeResponse createdResp = configService.createExecutorNode(
                new ExecutorNodeCreateRequest("win-gemini", "0123456789abcdef", Map.of(),
                        3, "22:00-08:00", "Asia/Shanghai", true, false, runtime),
                ADMIN);
        assertThat(createdResp.maxConcurrency()).isEqualTo(3);
        assertThat(createdResp.scheduleWindow()).isEqualTo("22:00-08:00");
        assertThat(createdResp.nightAutoAdvance()).isTrue();
        assertThat(createdResp.configVersion()).isEqualTo(1L);
        assertThat(createdResp.configEtag()).isEqualTo("\"node-14-v1\"");
        assertThat(createdResp.configSynced()).isFalse();
        assertThat(createdResp.runtimeConfig()).containsEntry("reasoningEffort", "auto");

        ExecutorNode updated = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                OffsetDateTime.now(), 0, true, null, null, null, null, 4, null, "Asia/Shanghai",
                false, true, runtime, 2L, 1L, Map.of("maxConcurrency", 3));
        when(repository.findNodeById(14L)).thenReturn(Optional.of(created));
        when(repository.updateExecutorNode(eq(14L), isNull(), isNull(), isNull(), isNull(),
                eq(false), eq(4), eq(true), isNull(), isNull(), eq(false), eq(true), isNull(),
                eq(true))).thenReturn(Optional.of(updated));

        ExecutorNodeResponse updatedResp = configService.updateExecutorNode(14L,
                new ExecutorNodeUpdateRequest(null, null, null, null, 4, "", null, false, true,
                        null),
                ADMIN);
        assertThat(updatedResp.maxConcurrency()).isEqualTo(4);
        assertThat(updatedResp.scheduleWindow()).isNull();
        assertThat(updatedResp.drainMode()).isTrue();
        assertThat(updatedResp.configVersion()).isEqualTo(2L);
        assertThat(updatedResp.configEtag()).isEqualTo("\"node-14-v2\"");
        assertThat(updatedResp.configSynced()).isFalse();
    }

    @Test
    void heartbeatCarriesDesiredConfigAndStoresSanitizedAppliedConfig() {
        OffsetDateTime now = OffsetDateTime.now();
        Map<String, Object> runtime = Map.of("cliEngine", "agy", "reasoningEffort", "high");
        ExecutorNode node = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), now, 1, true,
                null, null, null, null, 3, "22:00-08:00", "Asia/Shanghai", true, false, runtime,
                5L, 5L, Map.of("maxConcurrency", 3));
        when(repository.toJson(any())).thenReturn("{\"maxConcurrency\":3}");
        when(repository.heartbeatNode(eq(14L), isNull(), eq(true), eq(5L), anyString()))
                .thenReturn(node);
        when(repository.findCancelRequestedJobIdsForOwner("win-gemini")).thenReturn(List.of());

        ExecutorHeartbeatResponse response = registry.heartbeat(
                new ExecutorPrincipal(14L, "win-gemini", "ONLINE"),
                new ExecutorHeartbeatRequest(null, "ONLINE", 5L,
                        Map.of("maxConcurrency", 3, "secretToken", "must-not-pass")));

        assertThat(response.configVersion()).isEqualTo(5L);
        assertThat(response.configEtag()).isEqualTo("\"node-14-v5\"");
        assertThat(response.desiredConfig().maxConcurrency()).isEqualTo(3);
        assertThat(response.desiredConfig().scheduleWindow()).isEqualTo("22:00-08:00");
        assertThat(response.desiredConfig().nightAutoAdvance()).isTrue();
        assertThat(response.desiredConfig().drainMode()).isFalse();
        assertThat(response.desiredConfig().runtimeConfig())
                .containsEntry("cliEngine", "agy")
                .containsEntry("reasoningEffort", "high");

        ExecutorNode legacy = new ExecutorNode(15L, "legacy-node", "ONLINE", Map.of(), null, 0,
                true, null, null, null, null, 1, null, "Asia/Shanghai", false, false, Map.of(),
                1L, 1L, Map.of());
        assertThat(registry.buildDesiredConfig(legacy, now.toInstant()).runtimeConfig())
                .containsEntry("reasoningEffort", "auto");
        assertThat(registry.toResponse(legacy).runtimeConfig())
                .containsEntry("reasoningEffort", "auto");

        ArgumentCaptor<Object> jsonArg = ArgumentCaptor.forClass(Object.class);
        verify(repository).toJson(jsonArg.capture());
        assertThat(jsonArg.getValue().toString()).doesNotContain("must-not-pass", "secretToken");

        ExecutorNodeResponse nodeResp = registry.toResponse(node);
        assertThat(nodeResp.configSynced()).isTrue();
        assertThat(nodeResp.appliedConfigVersion()).isEqualTo(5L);
    }

    @Test
    void claimEnforcesNodeMaxConcurrencyScheduleWindowDrainModeAndFilters() {
        ExecutorPrincipal principal = new ExecutorPrincipal(14L, "win-gemini", "ONLINE");
        Instant night2300 = ZonedDateTime.of(2026, 12, 22, 23, 0, 0, 0, SHANGHAI).toInstant();
        Instant day1400 = ZonedDateTime.of(2026, 12, 22, 14, 0, 0, 0, SHANGHAI).toInstant();

        // 1. 排空模式拒绝领新单
        ExecutorNode draining = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0,
                true, null, null, null, null, 2, null, "Asia/Shanghai", false, true, Map.of(),
                2L, 2L, Map.of());
        when(repository.findNodeById(14L)).thenReturn(Optional.of(draining));
        assertThat(jobService.claimAt(principal, night2300)).isEmpty();
        verify(repository, never()).lockClaim();

        // 2. 人工队列模式拒绝自动领单
        ExecutorNode inboxNode = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0,
                true, null, null, null, null, 2, null, "Asia/Shanghai", false, false,
                Map.of("executionMode", "inbox-queue"), 2L, 2L, Map.of());
        when(repository.findNodeById(14L)).thenReturn(Optional.of(inboxNode));
        assertThat(jobService.claimAt(principal, night2300)).isEmpty();
        verify(repository, never()).lockClaim();

        // 3. 非执行时段窗口拒绝领单（窗口 22:00-08:00，当前 14:00）
        ExecutorNode nightNode = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0,
                true, null, null, null, null, 2, "22:00-08:00", "Asia/Shanghai", true, false,
                Map.of(), 2L, 2L, Map.of());
        when(repository.findNodeById(14L)).thenReturn(Optional.of(nightNode));
        assertThat(jobService.claimAt(principal, day1400)).isEmpty();
        verify(repository, never()).lockClaim();

        // 4. 窗口内但节点已达最大并发（running=2 >= maxConcurrency=2）拒绝领单
        when(repository.countRunningJobsByOwner("win-gemini")).thenReturn(2L);
        assertThat(jobService.claimAt(principal, night2300)).isEmpty();
        verify(repository, never()).findClaimableJob(anyInt(), anyString(), anyInt(), any(), any());

        // 5. 窗口内且并发有余量（running=1 < maxConcurrency=2）正常进入队列领取（且显式携带 nodeMaxConcurrency）
        when(repository.countRunningJobsByOwner("win-gemini")).thenReturn(1L);
        when(repository.findClaimableJob(10, "win-gemini", 2, List.of(), List.of()))
                .thenReturn(Optional.empty());
        assertThat(jobService.claimAt(principal, night2300)).isEmpty();
        verify(repository).findClaimableJob(10, "win-gemini", 2, List.of(), List.of());

        // 6. 配置了阶段白名单与项目亲和性时，传递过滤条件到仓储层
        ExecutorNode filteredNode = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null,
                0, true, null, null, null, null, 3, "22:00-08:00", "Asia/Shanghai", true, false,
                Map.of("allowedStages", List.of("CODING", "TESTING"),
                        "projectTags", List.of("STEADTRACK")),
                3L, 3L, Map.of());
        when(repository.findNodeById(14L)).thenReturn(Optional.of(filteredNode));
        when(repository.countRunningJobsByOwner("win-gemini")).thenReturn(1L);
        when(repository.findClaimableJob(10, "win-gemini", 3, List.of("CODING", "TESTING"),
                List.of("STEADTRACK"))).thenReturn(Optional.empty());
        assertThat(jobService.claimAt(principal, night2300)).isEmpty();
        verify(repository).findClaimableJob(10, "win-gemini", 3, List.of("CODING", "TESTING"),
                List.of("STEADTRACK"));
    }

    @Test
    void scheduleWindowBoundariesTimezonesAndRuntimeConfigValidation() {
        // 跨午夜临界分钟：21:59 窗口外，22:00 窗口内，07:59 窗口内，08:00 窗口外
        Instant at2159 = ZonedDateTime.of(2026, 12, 22, 21, 59, 59, 0, SHANGHAI).toInstant();
        Instant at2200 = ZonedDateTime.of(2026, 12, 22, 22, 0, 0, 0, SHANGHAI).toInstant();
        Instant at0759 = ZonedDateTime.of(2026, 12, 23, 7, 59, 59, 0, SHANGHAI).toInstant();
        Instant at0800 = ZonedDateTime.of(2026, 12, 23, 8, 0, 0, 0, SHANGHAI).toInstant();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at2159))
                .isFalse();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at2200))
                .isTrue();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at0759))
                .isTrue();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-08:00", "Asia/Shanghai", at0800))
                .isFalse();

        // 结束时间支持 24:00
        assertThat(AiNodePolicySupport.normalizeScheduleWindow("18:00-24:00"))
                .isEqualTo("18:00-24:00");
        assertThat(AiNodePolicySupport.isWithinWindow("18:00-24:00", "Asia/Shanghai", at2200))
                .isTrue();

        // 不同时区判定：上海 22:00 对应 UTC 14:00
        assertThat(AiNodePolicySupport.normalizeTimezone("UTC")).isEqualTo("UTC");
        assertThat(AiNodePolicySupport.normalizeTimezone("")).isEqualTo("Asia/Shanghai");
        assertThat(AiNodePolicySupport.isWithinWindow("13:00-15:00", "UTC", at2200)).isTrue();
        assertThat(AiNodePolicySupport.isWithinWindow("22:00-23:00", "UTC", at2200)).isFalse();
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeTimezone("Mars/Olympus"))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeTimezone("a".repeat(65)))
                .isInstanceOf(BadRequestException.class);

        // runtimeConfig 全部边界校验
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("executionMode", "manual")))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("reasoningEffort", "ultra")))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("jobTimeoutMinutes", 0)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("jobTimeoutMinutes", 1441)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("maxRetries", -1)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("maxRetries", 11)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("retryBackoffSeconds", 0)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("retryBackoffSeconds", 3601)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("allowedStages", List.of("UNKNOWN_STAGE"))))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("deliveryStrategy", "FORCE_PUSH")))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("workRootPolicy", "DELETE_ALL")))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> AiNodePolicySupport.normalizeRuntimeConfig(
                Map.of("projectTags", List.of("非法中文"))))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void heartbeatSanitizesNestedSecretsAndJacksonContractMatchesExecutor() throws Exception {
        OffsetDateTime now = OffsetDateTime.now();
        ExecutorNode node = new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), now, 0, true,
                null, null, null, null, 3, "22:00-08:00", "Asia/Shanghai", true, false,
                Map.of("cliEngine", "agy"), 5L, 5L, Map.of());
        when(repository.toJson(any())).thenReturn("{}");
        when(repository.heartbeatNode(eq(14L), isNull(), eq(true), eq(5L), anyString()))
                .thenReturn(node);
        when(repository.findCancelRequestedJobIdsForOwner("win-gemini")).thenReturn(List.of());

        Map<String, Object> dirtyApplied = Map.of(
                "maxConcurrency", 3,
                "note", "glpat-leaked-in-value",
                "items", List.of("ok", "Bearer leaked-jwt",
                        Map.of("apiKey", "bad", "label", "good")));
        ExecutorHeartbeatResponse response = registry.heartbeat(
                new ExecutorPrincipal(14L, "win-gemini", "ONLINE"),
                new ExecutorHeartbeatRequest(null, "ONLINE", 5L, dirtyApplied));

        ArgumentCaptor<Object> jsonArg = ArgumentCaptor.forClass(Object.class);
        verify(repository).toJson(jsonArg.capture());
        String serializedApplied = jsonArg.getValue().toString();
        assertThat(serializedApplied)
                .contains("maxConcurrency=3", "good")
                .doesNotContain("glpat-leaked-in-value", "Bearer leaked-jwt", "apiKey", "bad");

        // 使用真实全局 JacksonConfig 校验心跳响应 JSON 契约（Long 序列化为字符串）与请求向后兼容
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().steadTrackJacksonCustomizer().customize(builder);
        ObjectMapper mapper = builder.build();

        String json = mapper.writeValueAsString(response);
        assertThat(json)
                .contains("\"configVersion\":\"5\"")
                .contains("\"configEtag\":\"\\\"node-14-v5\\\"\"")
                .contains("\"maxConcurrency\":3")
                .contains("\"scheduleWindow\":\"22:00-08:00\"");

        // 旧版节点仅发 capabilities/status，新节点发字符串或数字 appliedConfigVersion 均可解析
        ExecutorHeartbeatRequest legacyReq = mapper.readValue(
                "{\"capabilities\":{\"hostname\":\"win-runner-01\"},\"status\":\"ONLINE\"}",
                ExecutorHeartbeatRequest.class);
        assertThat(legacyReq.appliedConfigVersion()).isNull();
        assertThat(legacyReq.appliedConfig()).isNull();

        ExecutorHeartbeatRequest stringVerReq = mapper.readValue(
                "{\"appliedConfigVersion\":\"5\",\"appliedConfig\":{\"maxConcurrency\":3}}",
                ExecutorHeartbeatRequest.class);
        assertThat(stringVerReq.appliedConfigVersion()).isEqualTo(5L);
    }

    @Test
    void claimBlocksDisabledOrManualOfflineAndKeepsLegacyNodeCompatible() {
        ExecutorPrincipal principal = new ExecutorPrincipal(14L, "win-runner-01", "ONLINE");
        Instant now = ZonedDateTime.of(2026, 12, 22, 14, 0, 0, 0, SHANGHAI).toInstant();

        // DISABLED 节点拒绝领单
        ExecutorNode disabled = new ExecutorNode(14L, "win-runner-01", "DISABLED", Map.of(), null, 0,
                false);
        when(repository.findNodeById(14L)).thenReturn(Optional.of(disabled));
        assertThat(jobService.claimAt(principal, now)).isEmpty();
        verify(repository, never()).lockClaim();

        // 手动强制下线节点拒绝领单
        ExecutorNode manualOffline = new ExecutorNode(14L, "win-runner-01", "ONLINE", Map.of(), null, 0,
                false, "OFFLINE", 1L, OffsetDateTime.now(), "维护");
        when(repository.findNodeById(14L)).thenReturn(Optional.of(manualOffline));
        assertThat(jobService.claimAt(principal, now)).isEmpty();
        verify(repository, never()).lockClaim();

        // 旧版节点（使用旧构造：maxConcurrency=1，scheduleWindow=null）保持向后兼容正常进入队列
        ExecutorNode legacy = new ExecutorNode(14L, "win-runner-01", "ONLINE", Map.of(), null, 0, true);
        when(repository.findNodeById(14L)).thenReturn(Optional.of(legacy));
        when(repository.countRunningJobsByOwner("win-runner-01")).thenReturn(0L);
        when(repository.findClaimableJob(10, "win-runner-01", 1, List.of(), List.of()))
                .thenReturn(Optional.empty());
        assertThat(jobService.claimAt(principal, now)).isEmpty();
        verify(repository).findClaimableJob(10, "win-runner-01", 1, List.of(), List.of());

        // 只更新节点名（未修改平台化字段）时走旧更新路径，不递增 configVersion
        when(repository.updateExecutorNode(eq(14L), eq("win-runner-01-renamed"), isNull(), isNull(),
                isNull(), eq(false))).thenReturn(Optional.of(legacy));
        configService.updateExecutorNode(14L,
                new ExecutorNodeUpdateRequest("win-runner-01-renamed", null, null, null), ADMIN);
        verify(repository).updateExecutorNode(eq(14L), eq("win-runner-01-renamed"), isNull(), isNull(),
                isNull(), eq(false));
    }

    @Test
    void enrollDaemonScriptsSupportHotConfigStringAndNumberVersions() throws IOException {
        String sh = new ClassPathResource("enroll/daemon.sh")
                .getContentAsString(StandardCharsets.UTF_8);
        String ps1 = new ClassPathResource("enroll/daemon.ps1")
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(sh)
                .contains("supportsHotConfig")
                .contains("appliedConfigVersion")
                .contains("\"configVersion\"[[:space:]]*:[[:space:]]*\"\\{0,1\\}");
        assertThat(ps1)
                .contains("supportsHotConfig")
                .contains("appliedConfigVersion")
                .contains("[long]::TryParse");
    }
}
