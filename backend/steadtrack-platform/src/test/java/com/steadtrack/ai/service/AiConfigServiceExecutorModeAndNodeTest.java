package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectWorkspace;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.ExecutorConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigResponse;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.ProjectWorkspaceRow;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * STEADTRACK-38 单测：全局执行器模式持久化与生效、执行器节点 CRUD 权限/校验/token 不泄露、
 * 全局配置项目工作区列表。
 */
class AiConfigServiceExecutorModeAndNodeTest {

    private static final SteadTrackPrincipal ADMIN = new SteadTrackPrincipal(1L, "admin", true);
    private static final SteadTrackPrincipal MEMBER = new SteadTrackPrincipal(2L, "member", false);
    private static final String NODE_TOKEN = "node-secret-token-123456";

    private final AiRepository repository = mock(AiRepository.class);
    private final AiExecutorRegistry executorRegistry = mock(AiExecutorRegistry.class);
    private final AiAuditService auditService = mock(AiAuditService.class);
    private final AiProperties properties = new AiProperties();
    private AiConfigService service;

    @BeforeEach
    void setUp() {
        properties.setEnabled(true);
        when(repository.findGlobalConfig()).thenReturn(GlobalConfig.defaults());
        when(repository.listProjectConfigRows(anyBoolean(), anyLong())).thenReturn(List.of());
        when(executorRegistry.listNodes()).thenReturn(List.of());
        when(auditService.appendGlobalConfigEvent(anyString(), anyString(), any()))
                .thenReturn(new JobEvent(1L, null, null, 1, "EVENT", "msg", Map.of(),
                        OffsetDateTime.now()));
        service = new AiConfigService(properties, repository, executorRegistry, auditService,
                mock(AiJobViewService.class), mock(AiPrecheckFingerprint.class),
                mock(PermissionService.class), mock(WorkItemQueryService.class));
    }

    @Test
    void updateGlobalConfigPersistsExecutorModeAndAuditsSnapshot() {
        GlobalConfig current = GlobalConfig.defaults();
        RuntimeConfig runtime = new RuntimeConfig(null, null, null, null, null, null, null, null,
                "LOCAL_MOCK");
        GlobalConfig saved = new GlobalConfig(1L, current.stages(), current.autoAdvance(),
                current.releaseRequireApproval(), current.maxConcurrency(),
                current.stageTimeoutSeconds(), current.maxRetries(), current.precheckRules(),
                current.cronEnabled(), current.cronExpression(), current.defaultStage(),
                current.defaultChangeCategory(), 1L, 1L, OffsetDateTime.now(), runtime);
        when(repository.findGlobalConfig()).thenReturn(current, saved);
        when(repository.updateGlobalConfig(any(GlobalConfig.class), eq(0L))).thenReturn(true);

        GlobalConfigResponse response = service.updateGlobalConfig(0L,
                new GlobalConfigUpdateRequest(null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null,
                        " local_mock "),
                ADMIN);

        ArgumentCaptor<GlobalConfig> configCaptor = ArgumentCaptor.forClass(GlobalConfig.class);
        verify(repository).updateGlobalConfig(configCaptor.capture(), eq(0L));
        assertThat(configCaptor.getValue().runtimeConfig().executorMode())
                .isEqualTo("LOCAL_MOCK");
        ExecutorConfigResponse executor = response.executorConfig();
        assertThat(executor.mode()).isEqualTo("LOCAL_MOCK");
        assertThat(executor.localMock()).isTrue();
        assertThat(executor.editable()).isTrue();

        ArgumentCaptor<Map<String, Object>> dataCaptor = mapCaptor();
        verify(auditService).appendGlobalConfigEvent(eq("GLOBAL_CONFIG_UPDATED"), anyString(),
                dataCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) dataCaptor.getValue().get("config");
        @SuppressWarnings("unchecked")
        Map<String, Object> runtimeSnapshot =
                (Map<String, Object>) config.get("runtimeConfig");
        assertThat(runtimeSnapshot.get("executorMode")).isEqualTo("LOCAL_MOCK");
        verify(auditService).appendGlobalConfigEvent(eq("GLOBAL_CONFIG_UPDATED"), anyString(),
                dataCaptor.capture());
    }

    @Test
    void updateGlobalConfigNullModePreservesCurrentAndRejectsInvalidMode() {
        RuntimeConfig previous = new RuntimeConfig(90, 10, 30, 800L, 2, true, 1200L, 4,
                "LOCAL_MOCK");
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
                        null, null, null, null, null, null, null, null, null, null, null, null),
                ADMIN);

        ArgumentCaptor<GlobalConfig> configCaptor = ArgumentCaptor.forClass(GlobalConfig.class);
        verify(repository).updateGlobalConfig(configCaptor.capture(), eq(5L));
        assertThat(configCaptor.getValue().runtimeConfig().executorMode())
                .isEqualTo("LOCAL_MOCK");

        when(repository.findGlobalConfig()).thenReturn(current);
        assertThatThrownBy(() -> service.updateGlobalConfig(5L,
                new GlobalConfigUpdateRequest(null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null,
                        "BOGUS"),
                ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("REMOTE_AGENT")
                .hasMessageContaining("LOCAL_MOCK");
        assertThatThrownBy(() -> service.updateGlobalConfig(5L,
                new GlobalConfigUpdateRequest(null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null, "  "),
                ADMIN))
                .isInstanceOf(BadRequestException.class);
        verify(repository, never()).updateGlobalConfig(any(GlobalConfig.class), eq(6L));
    }

    @Test
    void globalResponseUsesEffectiveExecutorModeAndAdminProjectWorkspaces() {
        properties.getExecutor().setMode("LOCAL_MOCK");
        GlobalConfig remote = new GlobalConfig(1L, GlobalConfig.defaults().stages(), true, true,
                1, 7200, 2, PrecheckRules.defaults(), false, "0 0 2 * * *", Stage.CODING,
                "NEW_FEATURE_LOW_RISK", 1L, 1L, OffsetDateTime.now(),
                new RuntimeConfig(null, null, null, null, null, null, null, null,
                        "REMOTE_AGENT"));
        when(repository.findGlobalConfig()).thenReturn(remote);
        ProjectWorkspace workspace = new ProjectWorkspace(1L, 10L, " ", "/w", "https://git.example.com/x.git",
                "42", "main", "https://preview.example.com/{itemKey}", 3L, 7L, OffsetDateTime.now());
        when(repository.listProjectWorkspaceRows()).thenReturn(List.of(
                new ProjectWorkspaceRow(10L, "PRJ", "项目一", workspace, "张三"),
                new ProjectWorkspaceRow(20L, "PRJ2", "项目二", null, null)));

        GlobalConfigResponse dbOverride = service.getGlobalConfig(ADMIN);
        assertThat(dbOverride.executorConfig().mode()).isEqualTo("REMOTE_AGENT");
        assertThat(dbOverride.executorConfig().localMock()).isFalse();
        List<ProjectWorkspaceResponse> workspaces = dbOverride.projectWorkspaces();
        assertThat(workspaces).hasSize(2);
        ProjectWorkspaceResponse first = workspaces.get(0);
        assertThat(first.projectKey()).isEqualTo("PRJ");
        assertThat(first.name()).isEqualTo("项目一");
        assertThat(first.hasRepositoryLink()).isTrue();
        assertThat(first.hasPreviewTemplate()).isTrue();
        assertThat(first.repositoryMappingComplete()).isTrue();
        assertThat(first.version()).isEqualTo(3L);
        assertThat(first.updatedByName()).isEqualTo("张三");
        ProjectWorkspaceResponse second = workspaces.get(1);
        assertThat(second.projectKey()).isEqualTo("PRJ2");
        assertThat(second.name()).isEqualTo("项目二");
        assertThat(second.workspacePath()).isEmpty();
        assertThat(second.version()).isZero();
        assertThat(second.hasRepositoryLink()).isFalse();
        assertThat(second.hasPreviewTemplate()).isFalse();
        assertThat(second.repositoryMappingComplete()).isFalse();

        when(repository.findGlobalConfig()).thenReturn(GlobalConfig.defaults());
        GlobalConfigResponse envFallback = service.getGlobalConfig(ADMIN);
        assertThat(envFallback.executorConfig().mode()).isEqualTo("LOCAL_MOCK");
        assertThat(envFallback.executorConfig().localMock()).isTrue();
    }

    @Test
    void globalResponseReturnsEmptyProjectWorkspacesForNonAdmin() {
        GlobalConfigResponse response = service.getGlobalConfig(MEMBER);

        assertThat(response.projectWorkspaces()).isEmpty();
        verify(repository, never()).listProjectWorkspaceRows();
    }

    @Test
    void createNodeHashesTokenAuditsWithoutLeakingAndReturnsRegistryResponse() {
        ArgumentCaptor<Map<String, Object>> dataCaptor = mapCaptor();
        ExecutorNode created = new ExecutorNode(11L, "node-new", "OFFLINE",
                Map.of("os", "linux"), null, 0, false);
        ExecutorNodeResponse mapped = new ExecutorNodeResponse(11L, "node-new", "OFFLINE", false,
                null, 0, Map.of("os", "linux"), "OFFLINE", null, null, null, null, true, true);
        String expectedHash = AiExecutorRegistry.hashToken(NODE_TOKEN);
        when(repository.findNodeByName("node-new")).thenReturn(Optional.empty());
        when(repository.insertExecutorNodeFull(eq("node-new"), eq(expectedHash), anyMap(),
                anyInt(), any(), anyString(), anyBoolean(), anyBoolean(), anyMap(), anyBoolean(),
                any(), any())).thenReturn(created);
        when(executorRegistry.toResponse(created)).thenReturn(mapped);

        ExecutorNodeResponse response = service.createExecutorNode(
                new ExecutorNodeCreateRequest(" node-new ", NODE_TOKEN, Map.of("os", "linux")),
                ADMIN);

        assertThat(response).isSameAs(mapped);
        verify(repository).insertExecutorNodeFull(eq("node-new"), eq(expectedHash),
                eq(Map.of("os", "linux")), eq(1), isNull(), eq("Asia/Shanghai"), eq(false),
                eq(false), anyMap(), eq(true), eq("LEGACY"), isNull());
        verify(auditService).appendGlobalConfigEvent(eq("AI_EXECUTOR_NODE_CREATED"),
                eq("新增执行器节点「node-new」"), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("nodeId", 11L)
                .containsEntry("nodeName", "node-new")
                .containsEntry("status", "OFFLINE");
        assertThat(dataCaptor.getValue().toString()).doesNotContain(NODE_TOKEN, expectedHash);
        assertThat(response.toString()).doesNotContain(NODE_TOKEN, expectedHash);
    }

    @Test
    void createNodeRejectsNonAdminDisabledFeatureInvalidInputAndConflicts() {
        assertThrown(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("node-x", NODE_TOKEN, null), MEMBER),
                BusinessException.class, ErrorCode.AI_PERMISSION_DENIED);

        properties.setEnabled(false);
        assertThrown(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("node-x", NODE_TOKEN, null), ADMIN),
                BusinessException.class, ErrorCode.AI_DISABLED);
        properties.setEnabled(true);

        assertBadRequest(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("  ", NODE_TOKEN, null), ADMIN), "名称");
        assertBadRequest(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("x".repeat(65), NODE_TOKEN, null), ADMIN), "64");
        assertBadRequest(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("node-x", "short", null), ADMIN), "长度");
        assertBadRequest(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("node-x", "t".repeat(257), null), ADMIN), "长度");

        ExecutorNode existing = new ExecutorNode(3L, "dup", "OFFLINE", Map.of(), null, 0, false);
        when(repository.findNodeByName("dup")).thenReturn(Optional.of(existing));
        assertThrown(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("dup", NODE_TOKEN, null), ADMIN),
                ConflictException.class, ErrorCode.DATABASE_CONSTRAINT_VIOLATION);

        when(repository.findNodeByName("race")).thenReturn(Optional.empty());
        when(repository.insertExecutorNodeFull(eq("race"), anyString(), anyMap(),
                anyInt(), any(), anyString(), anyBoolean(), anyBoolean(), anyMap(), anyBoolean(),
                any(), any())).thenThrow(new DataIntegrityViolationException("duplicate"));
        assertThrown(() -> service.createExecutorNode(
                new ExecutorNodeCreateRequest("race", NODE_TOKEN, null), ADMIN),
                ConflictException.class, ErrorCode.DATABASE_CONSTRAINT_VIOLATION);
        verify(auditService, never()).appendGlobalConfigEvent(anyString(), anyString(), any());
    }

    @Test
    void updateNodeRenamesRotatesTokenUpdatesCapabilitiesAndAuditsWithoutSecrets() {
        ArgumentCaptor<Map<String, Object>> dataCaptor = mapCaptor();
        OffsetDateTime now = OffsetDateTime.now();
        ExecutorNode existing = new ExecutorNode(11L, "node-old", "ONLINE", Map.of(), now, 1,
                true);
        ExecutorNode updated = new ExecutorNode(11L, "node-new", "ONLINE",
                Map.of("arch", "x86"), now, 1, true);
        ExecutorNodeResponse mapped = new ExecutorNodeResponse(11L, "node-new", "ONLINE", true,
                now, 1, Map.of("arch", "x86"), "ONLINE", null, null, null, null, true, false);
        String expectedHash = AiExecutorRegistry.hashToken(NODE_TOKEN);
        when(repository.findNodeById(11L)).thenReturn(Optional.of(existing));
        when(repository.findNodeByName("node-new")).thenReturn(Optional.empty());
        when(repository.updateExecutorNode(11L, "node-new", expectedHash,
                Map.of("arch", "x86"), null, false)).thenReturn(Optional.of(updated));
        when(executorRegistry.toResponse(updated)).thenReturn(mapped);

        ExecutorNodeResponse response = service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest(" node-new ", " " + NODE_TOKEN + " ",
                        Map.of("arch", "x86"), null),
                ADMIN);

        assertThat(response).isSameAs(mapped);
        verify(repository).updateExecutorNode(11L, "node-new", expectedHash,
                Map.of("arch", "x86"), null, false);
        verify(auditService).appendGlobalConfigEvent(eq("AI_EXECUTOR_NODE_UPDATED"),
                eq("更新执行器节点「node-new」"), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("tokenRotated", true)
                .containsEntry("capabilitiesUpdated", true)
                .containsEntry("previousName", "node-old")
                .containsEntry("enabled", true);
        assertThat(dataCaptor.getValue().toString()).doesNotContain(NODE_TOKEN, expectedHash);
    }

    @Test
    void updateNodeBlankTokenKeepsHashAndDisableEnableTransitionsStatus() {
        OffsetDateTime now = OffsetDateTime.now();
        ExecutorNode existing = new ExecutorNode(11L, "node-a", "ONLINE", Map.of(), now, 1,
                true, "ONLINE", 1L, now, "maintenance");
        ExecutorNode disabled = new ExecutorNode(11L, "node-a", "DISABLED", Map.of(), now, 0,
                false);
        when(repository.findNodeById(11L)).thenReturn(Optional.of(existing), Optional.of(disabled));
        when(repository.updateExecutorNode(11L, null, null, null, "DISABLED", true))
                .thenReturn(Optional.of(disabled));
        when(repository.updateExecutorNode(11L, null, null, null, "OFFLINE", false))
                .thenReturn(Optional.of(new ExecutorNode(11L, "node-a", "OFFLINE", Map.of(), now,
                        0, false)));
        when(executorRegistry.toResponse(any(ExecutorNode.class))).thenAnswer(invocation -> {
            ExecutorNode node = invocation.getArgument(0);
            return new ExecutorNodeResponse(node.id(), node.name(), node.status(), false,
                    node.lastHeartbeatAt(), node.activeJobs(), Map.of(), node.status(), null,
                    null, null, null, true, true);
        });

        ExecutorNodeResponse disabledResponse = service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest(null, "   ", null, false), ADMIN);
        assertThat(disabledResponse.status()).isEqualTo("DISABLED");
        verify(repository).updateExecutorNode(11L, null, null, null, "DISABLED", true);

        ExecutorNodeResponse enabledResponse = service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest(null, null, null, true), ADMIN);
        assertThat(enabledResponse.status()).isEqualTo("OFFLINE");
        verify(repository).updateExecutorNode(11L, null, null, null, "OFFLINE", false);

        ArgumentCaptor<Map<String, Object>> dataCaptor = mapCaptor();
        verify(auditService, org.mockito.Mockito.times(2)).appendGlobalConfigEvent(
                eq("AI_EXECUTOR_NODE_UPDATED"), anyString(), dataCaptor.capture());
        assertThat(dataCaptor.getAllValues().get(1)).containsEntry("tokenRotated", false)
                .containsEntry("enabled", true);
    }

    @Test
    void updateNodeRejectsRenameWhileRunningJobsExist() {
        ExecutorNode existing = new ExecutorNode(11L, "node-a", "ONLINE", Map.of(), null, 1,
                true);
        when(repository.findNodeById(11L)).thenReturn(Optional.of(existing));
        when(repository.countRunningJobsByOwner("node-a")).thenReturn(1L);

        assertThrown(() -> service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest("node-b", null, null, null), ADMIN),
                BusinessException.class, ErrorCode.AI_JOB_STATE_CONFLICT);
        verify(repository, never()).updateExecutorNode(anyLong(), any(), any(), any(), any(),
                anyBoolean());

        ExecutorNode updated = new ExecutorNode(11L, "node-a", "ONLINE",
                Map.of("os", "linux"), null, 1, true);
        when(repository.updateExecutorNode(11L, "node-a", null, Map.of("os", "linux"), null, false))
                .thenReturn(Optional.of(updated));
        when(executorRegistry.toResponse(updated)).thenReturn(new ExecutorNodeResponse(11L,
                "node-a", "ONLINE", true, null, 1, Map.of("os", "linux"), "ONLINE", null, null,
                null, null, true, false));
        service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest("node-a", null, Map.of("os", "linux"), null), ADMIN);
        verify(repository).updateExecutorNode(11L, "node-a", null, Map.of("os", "linux"), null,
                false);
    }

    @Test
    void updateNodeRejectsNonAdminMissingDuplicateAndInvalidToken() {
        assertThrown(() -> service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest("x", null, null, null), MEMBER),
                BusinessException.class, ErrorCode.AI_PERMISSION_DENIED);

        when(repository.findNodeById(99L)).thenReturn(Optional.empty());
        assertThrown(() -> service.updateExecutorNode(99L,
                new ExecutorNodeUpdateRequest("x", null, null, null), ADMIN),
                NotFoundException.class, null);

        ExecutorNode existing = new ExecutorNode(11L, "node-a", "ONLINE", Map.of(), null, 0,
                true);
        when(repository.findNodeById(11L)).thenReturn(Optional.of(existing));
        assertBadRequest(() -> service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest(null, "short", null, null), ADMIN), "长度");
        assertBadRequest(() -> service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest("x".repeat(65), null, null, null), ADMIN), "64");

        when(repository.findNodeByName("taken")).thenReturn(Optional.of(
                new ExecutorNode(12L, "taken", "OFFLINE", Map.of(), null, 0, false)));
        assertThrown(() -> service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest("taken", null, null, null), ADMIN),
                ConflictException.class, ErrorCode.DATABASE_CONSTRAINT_VIOLATION);

        when(repository.findNodeByName("race")).thenReturn(Optional.empty());
        when(repository.updateExecutorNode(11L, "race", null, null, null, false))
                .thenThrow(new DataIntegrityViolationException("dup"));
        assertThrown(() -> service.updateExecutorNode(11L,
                new ExecutorNodeUpdateRequest("race", null, null, null), ADMIN),
                ConflictException.class, ErrorCode.DATABASE_CONSTRAINT_VIOLATION);
    }

    @Test
    void deleteNodeRejectsRunningJobsThenDeletesAndAudits() {
        ExecutorNode existing = new ExecutorNode(11L, "node-a", "ONLINE", Map.of(), null, 0,
                true);
        ExecutorNodeResponse mapped = new ExecutorNodeResponse(11L, "node-a", "ONLINE", true,
                null, 0, Map.of(), "ONLINE", null, null, null, null, true, true);
        when(repository.findNodeById(11L)).thenReturn(Optional.of(existing));
        when(repository.countRunningJobsByOwner("node-a")).thenReturn(1L, 0L);
        when(repository.deleteExecutorNodeWithTombstone(11L)).thenReturn(Optional.of("node-a"));
        when(executorRegistry.toResponse(existing)).thenReturn(mapped);

        assertThrown(() -> service.deleteExecutorNode(11L, ADMIN), BusinessException.class,
                ErrorCode.AI_JOB_STATE_CONFLICT);
        verify(repository, never()).deleteExecutorNode(11L);

        ExecutorNodeResponse response = service.deleteExecutorNode(11L, ADMIN);
        assertThat(response).isSameAs(mapped);
        verify(repository).deleteExecutorNodeWithTombstone(11L);
        ArgumentCaptor<Map<String, Object>> dataCaptor = mapCaptor();
        verify(auditService).appendGlobalConfigEvent(eq("AI_EXECUTOR_NODE_DELETED"),
                eq("删除执行器节点「node-a」"), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("nodeId", 11L)
                .containsEntry("nodeName", "node-a");
    }

    @Test
    void deleteNodeRejectsNonAdminMissingDeleteRaceAndFeatureOff() {
        assertThrown(() -> service.deleteExecutorNode(11L, MEMBER), BusinessException.class,
                ErrorCode.AI_PERMISSION_DENIED);

        properties.setEnabled(false);
        assertThrown(() -> service.deleteExecutorNode(11L, ADMIN), BusinessException.class,
                ErrorCode.AI_DISABLED);
        properties.setEnabled(true);

        when(repository.findNodeById(99L)).thenReturn(Optional.empty());
        assertThrown(() -> service.deleteExecutorNode(99L, ADMIN), NotFoundException.class, null);

        ExecutorNode existing = new ExecutorNode(11L, "node-a", "OFFLINE", Map.of(), null, 0,
                false);
        when(repository.findNodeById(11L)).thenReturn(Optional.of(existing));
        when(repository.countRunningJobsByOwner("node-a")).thenReturn(0L);
        when(repository.deleteExecutorNodeWithTombstone(11L)).thenReturn(Optional.empty());
        assertThrown(() -> service.deleteExecutorNode(11L, ADMIN), NotFoundException.class, null);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }

    private static void assertBadRequest(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
            String messagePart) {
        assertThatThrownBy(call::call)
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining(messagePart);
    }

    private static void assertThrown(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
            Class<? extends Throwable> type, ErrorCode errorCode) {
        assertThatThrownBy(call::call).isInstanceOf(type).satisfies(ex -> {
            if (errorCode != null) {
                assertThat(((BusinessException) ex).getErrorCode()).isEqualTo(errorCode);
            }
        });
    }

    private static Map<String, Object> caps() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("os", "linux");
        return map;
    }
}
