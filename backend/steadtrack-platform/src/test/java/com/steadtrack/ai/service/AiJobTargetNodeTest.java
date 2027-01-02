package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckOutcome;
import com.steadtrack.ai.domain.AiModels.PrecheckResult;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.dto.AiDtos.TriggerRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import com.steadtrack.workitem.service.WorkItemQueryService.ItemContext;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * STEADTRACK-42：指定执行器节点定向派发与领取行为单元测试。
 */
class AiJobTargetNodeTest {

    private AiRepository repository;
    private AiConfigService configService;
    private AiPrecheckService precheckService;
    private AiWorkflowOrchestrator orchestrator;
    private AiJobViewService jobViewService;
    private WorkItemQueryService workItemQueryService;
    private AiRuntimeSettings runtimeSettings;
    private AiJobService jobService;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        configService = mock(AiConfigService.class);
        precheckService = mock(AiPrecheckService.class);
        AiAuditService auditService = mock(AiAuditService.class);
        AiPrecheckFingerprint fingerprint = mock(AiPrecheckFingerprint.class);
        AiSanitizer sanitizer = new AiSanitizer();
        orchestrator = mock(AiWorkflowOrchestrator.class);
        jobViewService = mock(AiJobViewService.class);
        workItemQueryService = mock(WorkItemQueryService.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        WorkItemMapper workItemMapper = mock(WorkItemMapper.class);
        WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
        runtimeSettings = mock(AiRuntimeSettings.class);

        jobService = new AiJobService(new AiProperties(), repository, configService,
                precheckService, fingerprint, orchestrator, jobViewService, auditService,
                sanitizer, workItemQueryService, projectMapper, workItemMapper,
                workflowStateMapper, runtimeSettings);
    }

    @Test
    void claimPassesNodeNameToRepository() {
        when(runtimeSettings.maxGlobalConcurrency()).thenReturn(2);
        when(repository.findClaimableJob(2, "win-gemini", 1, java.util.List.of(),
                java.util.List.of())).thenReturn(Optional.empty());

        var principal = new AiExecutorRegistry.ExecutorPrincipal(14L, "win-gemini", "NODE");
        when(repository.findNodeById(14L)).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(), null, 0, true)));

        assertThat(jobService.claim(principal)).isEmpty();
        verify(repository).findClaimableJob(2, "win-gemini", 1, java.util.List.of(),
                java.util.List.of());
    }

    @Test
    void triggerRejectsUnknownTargetNode() {
        Project project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        WorkItem item = new WorkItem();
        item.setId(214L);
        item.setProjectId(7L);
        item.setItemKey("STEADTRACK-41");
        item.setType("REQUIREMENT");

        when(workItemQueryService.requireContext("STEADTRACK-41"))
                .thenReturn(new ItemContext(project, item));
        when(repository.findActiveJobForItem(214L)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(org.mockito.ArgumentMatchers.eq("STEADTRACK-41"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(1L)))
                .thenReturn(new PrecheckOutcome(1L, PrecheckResult.PASS, List.of(), "2026-12-v1",
                        Map.of(), "CODING", "NEW_FEATURE_LOW_RISK", null, OffsetDateTime.now()));
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.stageEnabled(Stage.CODING)).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(configService.effective(7L, 214L)).thenReturn(effective);
        when(repository.findNodeByName("missing-node")).thenReturn(Optional.empty());

        TriggerRequest req = new TriggerRequest("CODING", "NEW_FEATURE_LOW_RISK", null, null,
                true, "missing-node");
        assertThatThrownBy(() -> jobService.trigger("STEADTRACK-41", req, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void triggerRejectsDisabledTargetNode() {
        Project project = new Project();
        project.setId(7L);
        project.setKey("STEADTRACK");
        WorkItem item = new WorkItem();
        item.setId(214L);
        item.setProjectId(7L);
        item.setItemKey("STEADTRACK-41");
        item.setType("REQUIREMENT");

        when(workItemQueryService.requireContext("STEADTRACK-41"))
                .thenReturn(new ItemContext(project, item));
        when(repository.findActiveJobForItem(214L)).thenReturn(Optional.empty());
        when(precheckService.evaluateForTrigger(org.mockito.ArgumentMatchers.eq("STEADTRACK-41"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(1L)))
                .thenReturn(new PrecheckOutcome(1L, PrecheckResult.PASS, List.of(), "2026-12-v1",
                        Map.of(), "CODING", "NEW_FEATURE_LOW_RISK", null, OffsetDateTime.now()));
        EffectiveConfig effective = mock(EffectiveConfig.class);
        when(effective.stageEnabled(Stage.CODING)).thenReturn(true);
        when(effective.precheckRules()).thenReturn(PrecheckRules.defaults());
        when(configService.effective(7L, 214L)).thenReturn(effective);
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "DISABLED", Map.of(), null, 0, false)));

        TriggerRequest req = new TriggerRequest("CODING", "NEW_FEATURE_LOW_RISK", null, null,
                true, "win-gemini");
        assertThatThrownBy(() -> jobService.trigger("STEADTRACK-41", req, 1L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void legacyConstructorsKeepTargetNodeNull() {
        Job job = new Job(1L, 7L, 214L, Stage.CODING, JobStatus.QUEUED, 1, "k",
                Map.of(), Map.of(), null, null, null, null, null, null, false, null,
                null, null, 1L, OffsetDateTime.now(), OffsetDateTime.now(),
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false);
        assertThat(job.targetNodeName()).isNull();

        ExecutorJobResponse resp = new ExecutorJobResponse(1L, 7L, "STEADTRACK", 214L, "STEADTRACK-41",
                "REQUIREMENT", "t", "d", "CODING", 1, "RUNNING", Map.of(), Map.of(),
                "win-gemini", OffsetDateTime.now(), OffsetDateTime.now(), false, null,
                OffsetDateTime.now());
        assertThat(resp.targetNode()).isNull();
    }
}
