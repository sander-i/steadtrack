package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.ApproveReleaseRequest;
import com.steadtrack.ai.dto.AiDtos.AssignNodeRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.worker.AiStageExecutor.StageExecutionResult;
import com.steadtrack.ai.worker.LocalMockExecutor;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.util.TlsHttpClients;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.StageEffortService;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.net.http.HttpClient;
import java.time.Instant;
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
 * AI 自动化与并发控制长期根治回归测试：
 * 覆盖审批 SHA 权威解析、节点指派策略拦截与脏 SHA 清理、合并集节点并发准入、
 * HANDOFF UTF-8 字节限制与 baseBranch 保留、短/长 SHA 兼容匹配与自定义 CA 安全回退。
 */
class AiAutomationRootFixTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private AiRepository repository;
    private AiConfigService configService;
    private AiPrecheckService precheckService;
    private AiPrecheckFingerprint fingerprint;
    private AiWorkflowOrchestrator orchestrator;
    private AiAuditService auditService;
    private AiSanitizer sanitizer;
    private ProjectMapper projectMapper;
    private WorkItemMapper workItemMapper;
    private WorkflowStateMapper workflowStateMapper;
    private AiRuntimeSettings runtimeSettings;
    private AiJobService jobService;
    private ReleaseGitLabGateway releaseGitLabGateway;

    private Project project;
    private WorkItem item;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        precheckService = mock(AiPrecheckService.class);
        fingerprint = mock(AiPrecheckFingerprint.class);
        auditService = mock(AiAuditService.class);
        sanitizer = new AiSanitizer();
        projectMapper = mock(ProjectMapper.class);
        workItemMapper = mock(WorkItemMapper.class);
        workflowStateMapper = mock(WorkflowStateMapper.class);
        runtimeSettings = mock(AiRuntimeSettings.class);
        orchestrator = mock(AiWorkflowOrchestrator.class);
        releaseGitLabGateway = mock(ReleaseGitLabGateway.class);

        AiJobViewService viewService = new AiJobViewService(repository, auditService);
        jobService = new AiJobService(new AiProperties(), repository, configService,
                precheckService, fingerprint, orchestrator, viewService, auditService, sanitizer,
                mock(WorkItemQueryService.class), projectMapper, workItemMapper,
                workflowStateMapper, runtimeSettings);
        jobService.setReleaseGitLabGateway(releaseGitLabGateway);

        project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");
        project.setStatus("ACTIVE");

        item = new WorkItem();
        item.setId(232L);
        item.setProjectId(7L);
        item.setItemKey("STEADTRACK-59");
        item.setType("REQUIREMENT");
        item.setTitle("发布审批与并发根治验证");
        item.setDescription("验证完整 40 位审批 SHA 与节点指派策略拦截");

        when(projectMapper.findByIdActive(7L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(232L)).thenReturn(item);
        when(auditService.displayName(anyLong())).thenReturn("管理员");
        when(auditService.eventData(any())).thenReturn(Map.of());
        when(fingerprint.itemFingerprint(item)).thenReturn("fp-59");
        when(configService.projectBaseBranch(7L, "main")).thenReturn("main");
        when(repository.listEventsByJob(anyLong(), anyInt())).thenReturn(List.of());
        when(repository.latestEventByJob(anyLong())).thenReturn(Optional.empty());
        when(repository.countEventsByJob(anyLong())).thenReturn(0);
    }

    @Test
    void approveReleaseIsDisabledWith410Redirect() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Job waiting = new Job(194L, 7L, 232L, Stage.RELEASE, JobStatus.WAITING_APPROVAL, 15,
                "k-194", Map.of("branch", "agent/STEADTRACK-59", "commitSha", "2bbfe19"),
                Map.of("headSha", "2bbfe1955f000000000000000000000000000000"),
                null, null, "win-claude", null, now, null, false, null, now.minusMinutes(10),
                null, 1L, now.minusMinutes(10), now, TriggerMode.MANUAL, ProjectConfigMode.GLOBAL,
                false, null);

        when(repository.findJob(194L)).thenReturn(Optional.of(waiting));

        assertThatThrownBy(() -> jobService.approveRelease(
                194L, new ApproveReleaseRequest("确认合并"), 1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("/projects/STEADTRACK/releases")
                .satisfies(ex -> assertThat(((BusinessException) ex).getHttpStatusOverride())
                        .isEqualTo(410));
    }

    @Test
    void assignNodeRejectsIncompatibleStageProjectOrInboxQueueAndClearsStaleApprovalSha() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> failedPayload = new LinkedHashMap<>();
        failedPayload.put("branch", "agent/STEADTRACK-59");
        failedPayload.put("approvalSha", "11a3b8d");
        Job failedRelease = new Job(201L, 7L, 232L, Stage.RELEASE, JobStatus.FAILED, 16,
                "k-201", failedPayload, Map.of(), "AI_APPROVAL_STALE", "stale", null, null, null,
                null, false, null, now.minusMinutes(2), now, 1L, now.minusMinutes(3), now,
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, null);

        when(repository.findJob(201L)).thenReturn(Optional.of(failedRelease));
        when(repository.lockJob(201L)).thenReturn(failedRelease);

        // 1) 阶段不匹配（仅允许 CODING 的节点不可指派 RELEASE）
        ExecutorNode codingOnly = new ExecutorNode(75L, "nas-claude", "ONLINE", Map.of(), now, 0,
                true, null, null, null, null, 2, null, "Asia/Shanghai", false, false,
                Map.of("allowedStages", List.of("CODING")), 1L, 1L, Map.of());
        when(repository.findNodeByName("nas-claude")).thenReturn(Optional.of(codingOnly));

        assertThatThrownBy(() -> jobService.assignNode(201L,
                new AssignNodeRequest("nas-claude", "测试阶段拦截"), 1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅允许执行阶段 CODING");

        // 2) 项目标签不匹配
        ExecutorNode navOnly = new ExecutorNode(76L, "nav-node", "ONLINE", Map.of(), now, 0,
                true, null, null, null, null, 2, null, "Asia/Shanghai", false, false,
                Map.of("projectTags", List.of("NAV")), 1L, 1L, Map.of());
        when(repository.findNodeByName("nav-node")).thenReturn(Optional.of(navOnly));

        assertThatThrownBy(() -> jobService.assignNode(201L,
                new AssignNodeRequest("nav-node", "测试项目拦截"), 1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅允许执行项目 NAV");

        // 3) 兼容节点重新入队时，必须清除过期的 approvalSha
        ExecutorNode fullNode = new ExecutorNode(1L, "win-claude", "ONLINE", Map.of(), now, 0,
                true, null, null, null, null, 3, null, "Asia/Shanghai", false, false,
                Map.of(), 1L, 1L, Map.of());
        when(repository.findNodeByName("win-claude")).thenReturn(Optional.of(fullNode));
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.stageEnabled(Stage.RELEASE)).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(configService.effective(7L, 232L)).thenReturn(effective);
        when(repository.findActiveJobForItem(232L)).thenReturn(Optional.empty());
        Job created = new Job(202L, 7L, 232L, Stage.RELEASE, JobStatus.QUEUED, 17, "k-202",
                Map.of(), Map.of(), null, null, null, null, null, null, false, null, null, null,
                1L, now, now, TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, "win-claude");
        when(orchestrator.enqueueJob(eq(project), eq(item), eq(Stage.RELEASE), anyString(),
                anyMap(), eq("ASSIGN"), eq(1L), anyString(), anyString(), eq(true),
                eq(TriggerMode.MANUAL), any(), eq(false), any())).thenReturn(created);

        jobService.assignNode(201L, new AssignNodeRequest("win-claude", "重跑发布"), 1L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(orchestrator).enqueueJob(eq(project), eq(item), eq(Stage.RELEASE), anyString(),
                payloadCaptor.capture(), eq("ASSIGN"), eq(1L), anyString(), anyString(), eq(true),
                eq(TriggerMode.MANUAL), any(), eq(false), any());
        assertThat(payloadCaptor.getValue()).doesNotContainKey("approvalSha");
    }

    @Test
    void localMockExecutorAllowsShortPrefixMatchAgainstFull40CharHeadSha() {
        String fullSha = "2bbfe1955f8a7c4d3e2f109876543210abcdef12";
        assertThat(LocalMockExecutor.shaMatches("2bbfe19", fullSha)).isTrue();
        assertThat(LocalMockExecutor.shaMatches("2bbfe1", fullSha)).isFalse();

        LocalMockExecutor mockExecutor = new LocalMockExecutor(new AiProperties());
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        ExecutorJobResponse acceptanceJob = new ExecutorJobResponse(1L, 7L, "STEADTRACK", 232L,
                "STEADTRACK-59", "REQUIREMENT", "测试标题", "测试描述", "ACCEPTANCE", 1, "RUNNING",
                Map.of(
                        "headSha", fullSha,
                        "projectKey", "STEADTRACK",
                        "branch", "agent/STEADTRACK-59"),
                Map.of(), "win-claude", now.plusMinutes(5), now, false, null, now, null);
        StageExecutionResult matched = mockExecutor.execute(acceptanceJob);
        assertThat(matched.success()).isTrue();
        assertThat(matched.result()).containsEntry("sourceSha", fullSha);
    }

    @Test
    void mergeRunsAllowedEnforcesConcurrencyDrainWindowAndManualOffline() {
        AiExecutorRegistry registry = new AiExecutorRegistry(new AiProperties(), repository,
                runtimeSettings);
        ExecutorPrincipal principal = new ExecutorPrincipal(1L, "win-claude", "ONLINE");
        Instant day1400 = Instant.parse("2026-12-27T06:00:00Z"); // 14:00 Asia/Shanghai
        Instant night2300 = Instant.parse("2026-12-27T15:00:00Z"); // 23:00 Asia/Shanghai

        ExecutorNode node = new ExecutorNode(1L, "win-claude", "ONLINE", Map.of(), null, 0, true,
                null, null, null, null, 2, "22:00-08:00", "Asia/Shanghai", false, false,
                Map.of("mergeRunsEnabled", true), 1L, 1L, Map.of());
        when(repository.findNodeById(1L)).thenReturn(Optional.of(node));

        // 窗口外拒绝
        assertThat(registry.mergeRunsAllowedAt(principal, day1400)).isFalse();
        // 窗口内并发已满拒绝
        when(repository.countRunningJobsByOwner("win-claude")).thenReturn(2L);
        assertThat(registry.mergeRunsAllowedAt(principal, night2300)).isFalse();
        // 窗口内有余量允许
        when(repository.countRunningJobsByOwner("win-claude")).thenReturn(1L);
        assertThat(registry.mergeRunsAllowedAt(principal, night2300)).isTrue();
        // 排空模式拒绝
        ExecutorNode draining = new ExecutorNode(1L, "win-claude", "ONLINE", Map.of(), null, 0,
                true, null, null, null, null, 2, null, "Asia/Shanghai", false, true,
                Map.of("mergeRunsEnabled", true), 1L, 1L, Map.of());
        when(repository.findNodeById(1L)).thenReturn(Optional.of(draining));
        assertThat(registry.mergeRunsAllowedAt(principal, night2300)).isFalse();
    }

    @Test
    void handoffChecksUtf8BytesAndPreservesOriginalBaseBranch() {
        AiProperties props = new AiProperties();
        AiWorkflowOrchestrator realOrchestrator = new AiWorkflowOrchestrator(props, repository,
                configService, auditService, sanitizer, fingerprint, projectMapper,
                workflowStateMapper, workItemMapper, mock(StageEffortService.class));
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        // 1) 22000 个汉字（22000 chars < 65536，但 UTF-8 = 66000 bytes > 65536）应判定为 too_large_content
        String cjkOverBytes = "汉".repeat(22000);
        Job job1 = new Job(301L, 7L, 232L, Stage.CODING, JobStatus.RUNNING, 1, "k-301",
                Map.of("branch", "agent/STEADTRACK-59", "baseBranch", "release/v2"), Map.of(),
                null, null, "win-claude", null, now, null, false, null, now, null, 1L, now, now,
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, null);
        AiWorkflowOrchestrator.CompletionOutcome tooLarge = realOrchestrator.onStageComplete(
                job1, project, item, "win-claude",
                Map.of("handoffReady", true, "handoffContent", cjkOverBytes), "交接", null);
        assertThat(tooLarge.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        verify(repository).markWaitingHuman(eq(301L), anyMap(), eq("HANDOFF_MISSING"), anyString());

        // 2) 合法交接保留原自定义 baseBranch（不被项目默认 main 覆盖）
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(effective.releaseRequireApproval()).thenReturn(true);
        when(configService.effective(7L, 232L)).thenReturn(effective);
        when(configService.projectBaseBranch(7L, "main")).thenReturn("main");
        when(repository.findJobByIdempotencyKey("handoff-302-1")).thenReturn(Optional.empty());
        Job nextJob = new Job(303L, 7L, 232L, Stage.CODING, JobStatus.QUEUED, 1, "handoff-302-1",
                Map.of(), Map.of(), null, null, null, null, null, null, false, null, null, null,
                1L, now, now, TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, null);
        when(repository.insertJobWithPin(eq(7L), eq(232L), eq(Stage.CODING), eq(JobStatus.QUEUED),
                eq(1), eq("handoff-302-1"), anyMap(), anyMap(), eq(1L), eq(TriggerMode.MANUAL),
                any(), eq(false), eq(TargetNodePin.none()))).thenReturn(nextJob);

        Job job2 = new Job(302L, 7L, 232L, Stage.CODING, JobStatus.RUNNING, 1, "k-302",
                Map.of("branch", "agent/STEADTRACK-59", "baseBranch", "release/v2"), Map.of(),
                null, null, "win-claude", null, now, null, false, null, now, null, 1L, now, now,
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, null);
        AiWorkflowOrchestrator.CompletionOutcome ok = realOrchestrator.onStageComplete(
                job2, project, item, "win-claude",
                Map.of("handoffReady", true, "handoffContent", "## 背景\nok"), "交接", null);
        assertThat(ok.status()).isEqualTo(JobStatus.SUCCEEDED);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> nextPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(repository).insertJobWithPin(eq(7L), eq(232L), eq(Stage.CODING), eq(JobStatus.QUEUED),
                eq(1), eq("handoff-302-1"), nextPayloadCaptor.capture(), anyMap(), eq(1L),
                eq(TriggerMode.MANUAL), any(), eq(false), eq(TargetNodePin.none()));
        assertThat(nextPayloadCaptor.getValue()).containsEntry("baseBranch", "release/v2");
    }

    @Test
    void tlsHttpClientsGracefullyFallsBackWhenCaFileMissing() {
        HttpClient.Builder builder = HttpClient.newBuilder();
        HttpClient client = TlsHttpClients.applyCaCert(builder, "/nonexistent/ca-bundle.crt")
                .build();
        assertThat(client).isNotNull();
        assertThat(TlsHttpClients.loadSslContext("/nonexistent/ca-bundle.crt")).isNull();
    }
}
