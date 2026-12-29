package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobRequest;
import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobResponse;
import com.steadtrack.ai.dto.AiDtos.LinkBugToJobsRequest;
import com.steadtrack.ai.dto.AiDtos.LinkedAiJobsResponse;
import com.steadtrack.ai.dto.AiDtos.LinkedBugSummary;
import com.steadtrack.ai.dto.AiDtos.SimilarErrorsResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.BugSubmissionRow;
import com.steadtrack.ai.repository.AiRepository.PoolJobRow;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.dto.WorkItemCreateRequest;
import com.steadtrack.workitem.dto.WorkItemResponse;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemCommandService;
import com.steadtrack.workitem.service.WorkItemQueryService;
import com.steadtrack.workitem.service.WorkItemQueryService.ItemContext;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * {@link AiJobBugLinkService} 业务单元测试（STEADTRACK-73）：
 * 覆盖相似查询聚类、幂等建单、范围越界拦截、权限校验、追加关联与 BUG 关联任务查询。
 */
@ExtendWith(MockitoExtension.class)
class AiJobBugLinkServiceTest {

    private static final OffsetDateTime NOW =
            OffsetDateTime.of(2026, 12, 23, 13, 0, 0, 0, ZoneOffset.ofHours(8));

    @Mock
    private AiRepository repository;
    @Mock
    private AiConfigService configService;
    @Mock
    private AiJobViewService jobViewService;
    @Mock
    private AiAuditService auditService;
    @Mock
    private AiWorkflowOrchestrator orchestrator;
    @Mock
    private WorkItemCommandService workItemCommandService;
    @Mock
    private WorkItemQueryService workItemQueryService;
    @Mock
    private ProjectMapper projectMapper;
    @Mock
    private WorkItemMapper workItemMapper;
    @Mock
    private WorkflowStateMapper workflowStateMapper;
    @Mock
    private PermissionService permissionService;

    private AiSanitizer sanitizer;
    private AiErrorFingerprint errorFingerprint;
    private AiJobBugLinkService service;

    @BeforeEach
    void setUp() {
        sanitizer = new AiSanitizer();
        errorFingerprint = new AiErrorFingerprint(sanitizer);
        service = new AiJobBugLinkService(
                repository,
                configService,
                jobViewService,
                auditService,
                errorFingerprint,
                sanitizer,
                orchestrator,
                workItemCommandService,
                workItemQueryService,
                projectMapper,
                workItemMapper,
                workflowStateMapper,
                permissionService);
    }

    @Test
    void findSimilarErrorsMatchesByNormalizedFingerprintAndMarksDefaultSelection() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED",
                "System.IO.IOException: cannot access 'C:\\Users\\Alice\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-57-a1b2c3d4.txt' Bearer raw-secret-1");
        Job job2Similar = failedJob(58L, 10L, 102L, Stage.CODING, "AI_PIPELINE_FAILED",
                "System.IO.IOException: cannot access 'C:\\Users\\Bob\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-58-9f8e7d6c.txt' Bearer raw-secret-2");
        Job job3Linked = failedJob(59L, 10L, 103L, Stage.CODING, "AI_PIPELINE_FAILED",
                "System.IO.IOException: cannot access 'C:\\Users\\Carol\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-59-11aa22bb.txt' Bearer raw-secret-3");
        Job job4Diff = failedJob(60L, 10L, 104L, Stage.CODING, "AI_PIPELINE_FAILED",
                "agy.exe: invalid flag --unknown");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);
        when(repository.findSimilarErrorCandidates(10L, Stage.CODING, "AI_PIPELINE_FAILED", 500))
                .thenReturn(List.of(
                        poolRow(job1, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一"),
                        poolRow(job2Similar, "STEADTRACK", "SteadTrack", "STEADTRACK-2", "需求二"),
                        poolRow(job3Linked, "STEADTRACK", "SteadTrack", "STEADTRACK-3", "需求三"),
                        poolRow(job4Diff, "STEADTRACK", "SteadTrack", "STEADTRACK-4", "需求四")));

        LinkedBugSummary openBug = new LinkedBugSummary(
                900L, "STEADTRACK-99", "STEADTRACK", "已有修复单", "处理中", "doing", false);
        when(jobViewService.loadLinkedBugs(List.of(57L, 58L, 59L)))
                .thenReturn(Map.of(59L, List.of(openBug)));
        when(permissionService.has("STEADTRACK", ProjectPermission.CREATE_ITEM)).thenReturn(true);
        when(configService.canManage(project)).thenReturn(true);

        SimilarErrorsResponse response = service.findSimilarErrors(57L, 50, principal(1L));

        assertThat(response.errorFingerprint()).hasSize(16);
        assertThat(response.suggestedSeverity()).isEqualTo("major");
        assertThat(response.suggestedPriority()).isEqualTo("P1");
        assertThat(response.suggestedTitle()).startsWith("[AI 异常][CODING/AI_PIPELINE_FAILED]");
        assertThat(response.suggestedDescription()).doesNotContain("raw-secret-1");
        assertThat(response.similarJobs()).hasSize(3);
        assertThat(response.similarJobs().get(0).id()).isEqualTo(57L);
        assertThat(response.similarJobs().get(0).defaultSelected()).isTrue();
        assertThat(response.similarJobs().get(1).id()).isEqualTo(58L);
        assertThat(response.similarJobs().get(1).defaultSelected()).isTrue();
        assertThat(response.similarJobs().get(2).id()).isEqualTo(59L);
        assertThat(response.similarJobs().get(2).hasOpenLinkedBug()).isTrue();
        assertThat(response.similarJobs().get(2).defaultSelected()).isFalse();
    }

    @Test
    void createBugFromJobCreatesBugLinksAllJobsAndSupportsTakeover() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        WorkItem item2 = workItem(102L, 10L, "STEADTRACK-2", "REQUIREMENT", "需求二");
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "WriteAllText lock");
        Job job2 = failedJob(58L, 10L, 102L, Stage.CODING, "AI_PIPELINE_FAILED", "WriteAllText lock");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);
        when(workItemMapper.findByIdIncludingDeleted(102L)).thenReturn(item2);
        when(repository.findBugSubmissionByIdempotencyKey("idem-1")).thenReturn(Optional.empty());
        when(repository.findPoolJobsByIds(List.of(57L, 58L))).thenReturn(List.of(
                poolRow(job1, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一"),
                poolRow(job2, "STEADTRACK", "SteadTrack", "STEADTRACK-2", "需求二")));
        when(repository.insertJobBugLink(anyLong(), eq(800L), anyString(), eq(1L))).thenReturn(true);
        when(repository.lockJob(57L)).thenReturn(job1);
        when(repository.lockJob(58L)).thenReturn(job2);
        when(workItemCommandService.create(eq("STEADTRACK"), any(WorkItemCreateRequest.class), any()))
                .thenReturn(bugResponse(800L, "STEADTRACK-74", "STEADTRACK", "修复文件锁冲突", "待办", "todo"));

        CreateBugFromJobRequest req = new CreateBugFromJobRequest(
                "修复文件锁冲突 Bearer secret-token",
                "详情 OPENAI_API_KEY=sk-1234567890abcdef",
                "critical",
                "P0",
                List.of(57L, 58L),
                true,
                null);

        CreateBugFromJobResponse res = service.createBugFromJob(57L, req, "idem-1", principal(1L));

        assertThat(res.idempotentReplay()).isFalse();
        assertThat(res.bug().itemKey()).isEqualTo("STEADTRACK-74");
        assertThat(res.linkedJobIds()).containsExactly(57L, 58L);
        assertThat(res.takenOverJobIds()).containsExactly(57L, 58L);

        ArgumentCaptor<WorkItemCreateRequest> captor =
                ArgumentCaptor.forClass(WorkItemCreateRequest.class);
        verify(workItemCommandService).create(eq("STEADTRACK"), captor.capture(), any());
        assertThat(captor.getValue().getType()).isEqualTo("BUG");
        assertThat(captor.getValue().getTitle()).doesNotContain("secret-token");
        assertThat(captor.getValue().getDescription()).doesNotContain("sk-1234567890abcdef");
        assertThat(captor.getValue().getSeverity()).isEqualTo("critical");
        assertThat(captor.getValue().getPriority()).isEqualTo("P0");

        verify(repository).insertBugSubmission(
                eq("idem-1"), eq(10L), eq(57L), eq(800L), anyString(), eq(1L));
        verify(orchestrator).finalizeTakeover(eq(job1), eq(project), eq(item1), eq(1L), anyString());
        verify(orchestrator).finalizeTakeover(eq(job2), eq(project), eq(item2), eq(1L), anyString());
    }

    @Test
    void createBugFromJobReplaysIdempotencyKeyWithoutCreatingDuplicate() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        WorkItem existingBug = workItem(800L, 10L, "STEADTRACK-74", "BUG", "修复单");
        existingBug.setStateId(11L);
        WorkflowState state = new WorkflowState();
        state.setId(11L);
        state.setName("处理中");
        state.setCategory("doing");
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);
        when(repository.findBugSubmissionByIdempotencyKey("idem-dup"))
                .thenReturn(Optional.of(new BugSubmissionRow(
                        "idem-dup", 10L, 57L, 800L, "0123456789abcdef", 1L, NOW)));
        when(workItemMapper.findByIdIncludingDeleted(800L)).thenReturn(existingBug);
        when(workflowStateMapper.findById(11L, 10L)).thenReturn(state);
        when(repository.findLinkedJobIdsByBugItemId(800L)).thenReturn(List.of(57L, 58L));

        CreateBugFromJobResponse res = service.createBugFromJob(
                57L,
                new CreateBugFromJobRequest("标题", "描述", "major", "P1", List.of(57L), false, null),
                "idem-dup",
                principal(1L));

        assertThat(res.idempotentReplay()).isTrue();
        assertThat(res.bug().itemKey()).isEqualTo("STEADTRACK-74");
        assertThat(res.linkedJobIds()).containsExactly(57L, 58L);
        verify(workItemCommandService, never()).create(anyString(), any(), any());
    }

    @Test
    void createBugFromJobRejectsCrossProjectJobsAndNonAbnormalStatus() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");
        Job otherProjectJob = failedJob(99L, 20L, 201L, Stage.CODING, "AI_PIPELINE_FAILED", "err");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);
        when(repository.findPoolJobsByIds(List.of(57L, 99L))).thenReturn(List.of(
                poolRow(job1, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一"),
                poolRow(otherProjectJob, "OTHER", "他项", "OTHER-1", "他项需求")));

        assertThatThrownBy(() -> service.createBugFromJob(
                57L,
                new CreateBugFromJobRequest("标题", null, "major", "P1", List.of(57L, 99L), false, null),
                null,
                principal(1L)))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("跨项目");

        // 非异常状态（SUCCEEDED）拒绝
        Job succeeded = new Job(
                66L, 10L, 101L, Stage.CODING, JobStatus.SUCCEEDED, 1, "k66",
                Map.of(), Map.of(), null, null, null, null, null, null, false, null,
                NOW, NOW, 1L, NOW, NOW);
        when(repository.findJob(66L)).thenReturn(Optional.of(succeeded));
        assertThatThrownBy(() -> service.createBugFromJob(
                66L,
                new CreateBugFromJobRequest("标题", null, "major", "P1", List.of(66L), false, null),
                null,
                principal(1L)))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT));
    }

    @Test
    void createBugFromJobChecksManagePermissionWhenTakeoverEnabled() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);
        doThrow(new BusinessException(ErrorCode.AI_PERMISSION_DENIED, "需要项目负责人"))
                .when(configService).requireCanManage(project);

        assertThatThrownBy(() -> service.createBugFromJob(
                57L,
                new CreateBugFromJobRequest("标题", null, "major", "P1", List.of(57L), true, null),
                null,
                principal(2L)))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_PERMISSION_DENIED));
    }

    @Test
    void linkExistingBugRejectsCrossProjectBugAndLinksSameProjectBug() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        WorkItem otherBug = workItem(901L, 20L, "OTHER-1", "BUG", "他项 BUG");
        WorkItem sameBug = workItem(902L, 10L, "STEADTRACK-88", "BUG", "本项目 BUG");
        sameBug.setStateId(11L);
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);
        when(workItemQueryService.requireContext("OTHER-1"))
                .thenReturn(new ItemContext(project(20L, "OTHER", "他项"), otherBug));

        assertThatThrownBy(() -> service.linkExistingBug(
                57L, new LinkBugToJobsRequest("OTHER-1", List.of(57L), false), principal(1L)))
                .isInstanceOf(ForbiddenException.class);

        WorkflowState state = new WorkflowState();
        state.setId(11L);
        state.setName("待办");
        state.setCategory("todo");
        when(workItemQueryService.requireContext("STEADTRACK-88"))
                .thenReturn(new ItemContext(project, sameBug));
        when(repository.findPoolJobsByIds(List.of(57L)))
                .thenReturn(List.of(poolRow(job1, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一")));
        when(repository.insertJobBugLink(eq(57L), eq(902L), anyString(), eq(1L))).thenReturn(true);
        when(workflowStateMapper.findById(11L, 10L)).thenReturn(state);

        CreateBugFromJobResponse res = service.linkExistingBug(
                57L, new LinkBugToJobsRequest("STEADTRACK-88", List.of(57L), false), principal(1L));
        assertThat(res.bug().itemKey()).isEqualTo("STEADTRACK-88");
        assertThat(res.linkedJobIds()).containsExactly(57L);
    }

    @Test
    void listLinkedAiJobsReflectsBugCompletionAndRetryableCount() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem bug = workItem(800L, 10L, "STEADTRACK-74", "BUG", "修复单");
        bug.setStateId(12L);
        WorkflowState done = new WorkflowState();
        done.setId(12L);
        done.setName("已完成");
        done.setCategory("done");

        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");
        Job job2 = failedJob(58L, 10L, 102L, Stage.CODING, "AI_PIPELINE_FAILED", "err");
        List<PoolJobRow> rows = List.of(
                poolRow(job1, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一"),
                poolRow(job2, "STEADTRACK", "SteadTrack", "STEADTRACK-2", "需求二"));

        when(workItemQueryService.requireContext("STEADTRACK-74"))
                .thenReturn(new ItemContext(project, bug));
        when(repository.findLinkedJobsByBugItemId(800L)).thenReturn(rows);
        when(jobViewService.toPoolResponses(rows)).thenReturn(List.of(
                stubJobResponse(57L, 101L, true),
                stubJobResponse(58L, 102L, true)));
        // 模拟 102 已有活动任务，仅 57 可立即重试
        when(repository.findItemIdsWithActiveJob(anyCollection())).thenReturn(Set.of(102L));
        when(workflowStateMapper.findById(12L, 10L)).thenReturn(done);
        when(configService.canManage(project)).thenReturn(true);

        LinkedAiJobsResponse res = service.listLinkedAiJobs("STEADTRACK-74", principal(1L));

        assertThat(res.bugCompleted()).isTrue();
        assertThat(res.canManageAi()).isTrue();
        assertThat(res.retryableCount()).isEqualTo(1);
        assertThat(res.jobs()).hasSize(2);
        assertThat(res.jobs().get(0).canRetry()).isTrue();
        // 102 已有活动任务，返回的 job.canRetry 同步收敛为 false，与 retryableCount 保持一致
        assertThat(res.jobs().get(1).canRetry()).isFalse();
    }

    @Test
    void listLinkedAiJobsMarksOnlyLatestFailedJobRetryablePerSourceItem() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem bug = workItem(800L, 10L, "STEADTRACK-74", "BUG", "修复单");
        bug.setStateId(12L);
        WorkflowState done = new WorkflowState();
        done.setId(12L);
        done.setName("已完成");
        done.setCategory("done");

        // 同一来源工作项 101 的两条历史失败任务均关联到该 BUG（按时间倒序，61 更新于 57）
        Job newer = failedJob(61L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");
        Job older = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");
        List<PoolJobRow> rows = List.of(
                poolRow(newer, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一"),
                poolRow(older, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一"));

        when(workItemQueryService.requireContext("STEADTRACK-74"))
                .thenReturn(new ItemContext(project, bug));
        when(repository.findLinkedJobsByBugItemId(800L)).thenReturn(rows);
        when(jobViewService.toPoolResponses(rows)).thenReturn(List.of(
                stubJobResponse(61L, 101L, true),
                stubJobResponse(57L, 101L, true)));
        when(repository.findItemIdsWithActiveJob(anyCollection())).thenReturn(Set.of());
        when(workflowStateMapper.findById(12L, 10L)).thenReturn(done);
        when(configService.canManage(project)).thenReturn(true);

        LinkedAiJobsResponse res = service.listLinkedAiJobs("STEADTRACK-74", principal(1L));

        assertThat(res.retryableCount()).isEqualTo(1);
        assertThat(res.jobs().get(0).id()).isEqualTo(61L);
        assertThat(res.jobs().get(0).canRetry()).isTrue();
        assertThat(res.jobs().get(1).id()).isEqualTo(57L);
        assertThat(res.jobs().get(1).canRetry()).isFalse();
    }

    @Test
    void createBugFromJobValidatesFieldsAndRejectsIdempotencyConflict() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);

        // 幂等键被其他任务占用 -> 409
        when(repository.findBugSubmissionByIdempotencyKey("idem-other"))
                .thenReturn(Optional.of(new BugSubmissionRow(
                        "idem-other", 10L, 999L, 800L, "0123456789abcdef", 1L, NOW)));
        assertThatThrownBy(() -> service.createBugFromJob(
                57L,
                new CreateBugFromJobRequest("标题", null, "major", "P1", List.of(57L), false, null),
                "idem-other",
                principal(1L)))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT));

        when(repository.findPoolJobsByIds(List.of(57L)))
                .thenReturn(List.of(poolRow(job1, "STEADTRACK", "SteadTrack", "STEADTRACK-1", "需求一")));

        // 空白标题
        assertThatThrownBy(() -> service.createBugFromJob(
                57L,
                new CreateBugFromJobRequest("   ", null, "major", "P1", List.of(57L), false, null),
                null,
                principal(1L)))
                .isInstanceOf(BadRequestException.class);

        // 非法严重度
        assertThatThrownBy(() -> service.createBugFromJob(
                57L,
                new CreateBugFromJobRequest("标题", null, "urgent", "P1", List.of(57L), false, null),
                null,
                principal(1L)))
                .isInstanceOf(BadRequestException.class);

        // 非法优先级
        assertThatThrownBy(() -> service.createBugFromJob(
                57L,
                new CreateBugFromJobRequest("标题", null, "major", "P9", List.of(57L), false, null),
                null,
                principal(1L)))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void linkExistingBugRejectsNonBugAndDeletedWorkItem() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        WorkItem deletedBug = workItem(903L, 10L, "STEADTRACK-93", "BUG", "已删 BUG");
        deletedBug.setDeletedAt(NOW);
        Job job1 = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");

        when(repository.findJob(57L)).thenReturn(Optional.of(job1));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);

        when(workItemQueryService.requireContext("STEADTRACK-1"))
                .thenReturn(new ItemContext(project, item1));
        assertThatThrownBy(() -> service.linkExistingBug(
                57L, new LinkBugToJobsRequest("STEADTRACK-1", List.of(57L), false), principal(1L)))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("BUG");

        when(workItemQueryService.requireContext("STEADTRACK-93"))
                .thenReturn(new ItemContext(project, deletedBug));
        assertThatThrownBy(() -> service.linkExistingBug(
                57L, new LinkBugToJobsRequest("STEADTRACK-93", List.of(57L), false), principal(1L)))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void findSimilarErrorsValidatesLimitAndAbnormalStatus() {
        Project project = project(10L, "STEADTRACK", "SteadTrack");
        WorkItem item1 = workItem(101L, 10L, "STEADTRACK-1", "REQUIREMENT", "需求一");
        Job failed = failedJob(57L, 10L, 101L, Stage.CODING, "AI_PIPELINE_FAILED", "err");

        when(repository.findJob(57L)).thenReturn(Optional.of(failed));
        when(projectMapper.findByIdActive(10L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(101L)).thenReturn(item1);

        assertThatThrownBy(() -> service.findSimilarErrors(57L, 0, principal(1L)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> service.findSimilarErrors(57L, 101, principal(1L)))
                .isInstanceOf(BadRequestException.class);

        Job running = new Job(
                58L, 10L, 101L, Stage.CODING, JobStatus.RUNNING, 1, "k58",
                Map.of(), Map.of(), null, null, "runner-1", null, null, null, false, null,
                NOW, null, 1L, NOW, NOW);
        when(repository.findJob(58L)).thenReturn(Optional.of(running));
        assertThatThrownBy(() -> service.findSimilarErrors(58L, 50, principal(1L)))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_JOB_STATE_CONFLICT));
    }

    private static SteadTrackPrincipal principal(long userId) {
        return new SteadTrackPrincipal(userId, "user" + userId, true);
    }

    private static Project project(long id, String key, String name) {
        Project project = new Project();
        project.setId(id);
        project.setKey(key);
        project.setName(name);
        project.setStatus("ACTIVE");
        return project;
    }

    private static WorkItem workItem(long id, long projectId, String itemKey, String type,
            String title) {
        WorkItem item = new WorkItem();
        item.setId(id);
        item.setProjectId(projectId);
        item.setItemKey(itemKey);
        item.setType(type);
        item.setTitle(title);
        return item;
    }

    private static Job failedJob(long id, long projectId, long itemId, Stage stage,
            String errorCode, String errorMessage) {
        return new Job(
                id, projectId, itemId, stage, JobStatus.FAILED, 1, "idem-" + id,
                Map.of(), Map.of(), errorCode, errorMessage, "runner-1",
                null, null, null, false, null, NOW.minusMinutes(2), NOW, 1L, NOW.minusMinutes(3), NOW);
    }

    private static PoolJobRow poolRow(Job job, String projectKey, String projectName,
            String itemKey, String itemTitle) {
        return new PoolJobRow(job, projectKey, projectName, itemKey, "REQUIREMENT", itemTitle);
    }

    private static WorkItemResponse bugResponse(long id, String itemKey, String projectKey,
            String title, String stateName, String stateCategory) {
        return new WorkItemResponse(
                id, itemKey, projectKey, "SteadTrack", 74L, "BUG", title, "desc",
                11L, stateName, stateCategory, false, "P0", "critical",
                null, null, null, null, null, null, null, 1L, "admin",
                null, new String[0], null, null, null, null, null, 0L,
                null, NOW, NOW, null, null, null, null, List.of(),
                0, 0, 0, 0, null);
    }

    private static com.steadtrack.ai.dto.AiDtos.AiJobResponse stubJobResponse(
            long jobId, long itemId, boolean canRetry) {
        return new com.steadtrack.ai.dto.AiDtos.AiJobResponse(
                jobId, 10L, "STEADTRACK", itemId, "STEADTRACK-" + itemId,
                "CODING", "AI 开发", "FAILED", 1, 0, "k-" + jobId,
                Map.of(), Map.of(), "AI_PIPELINE_FAILED", "err", "runner-1",
                null, null, null, false, null, NOW, NOW, 60L, 1L, "admin",
                NOW, NOW, false, false, canRetry, true, false, false,
                "err", 1, List.of(), "SteadTrack", "REQUIREMENT", "标题", "MANUAL", null, null, false,
                List.of());
    }
}
