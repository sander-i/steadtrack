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

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.AiJobPoolSummaryResponse;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.ArchiveRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.PoolJobRow;
import com.steadtrack.ai.repository.AiRepository.PoolSummary;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * STEADTRACK-71：跨项目任务池视图筛选与汇总计数口径一致性单元测试。
 */
class AiJobPoolServiceTest {

    private AiRepository repository;
    private AiJobViewService jobViewService;
    private AiJobService jobService;
    private AiAuditService auditService;
    private ProjectMapper projectMapper;
    private WorkItemMapper workItemMapper;
    private SteadTrackPrincipal admin;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        AiConfigService configService = mock(AiConfigService.class);
        AiPrecheckService precheckService = mock(AiPrecheckService.class);
        auditService = mock(AiAuditService.class);
        AiPrecheckFingerprint fingerprint = mock(AiPrecheckFingerprint.class);
        AiSanitizer sanitizer = new AiSanitizer();
        AiWorkflowOrchestrator orchestrator = mock(AiWorkflowOrchestrator.class);
        jobViewService = mock(AiJobViewService.class);
        WorkItemQueryService workItemQueryService = mock(WorkItemQueryService.class);
        projectMapper = mock(ProjectMapper.class);
        workItemMapper = mock(WorkItemMapper.class);
        WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
        AiRuntimeSettings runtimeSettings = mock(AiRuntimeSettings.class);

        jobService = new AiJobService(new AiProperties(), repository, configService,
                precheckService, fingerprint, orchestrator, jobViewService, auditService,
                sanitizer, workItemQueryService, projectMapper, workItemMapper,
                workflowStateMapper, runtimeSettings);
        admin = new SteadTrackPrincipal(1L, "admin", true);
    }

    @Test
    void parsePoolViewSupportsActiveAndMatchesAllExpectedStatuses() {
        assertThat(AiJobService.parsePoolView("ACTIVE"))
                .containsExactlyInAnyOrder(
                        JobStatus.PRECHECKING,
                        JobStatus.QUEUED,
                        JobStatus.RUNNING,
                        JobStatus.WAITING_APPROVAL,
                        JobStatus.WAITING_HUMAN)
                .doesNotContain(JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELED);
        assertThat(AiJobService.parsePoolView("active")).hasSize(5);
        assertThat(AiJobService.parsePoolView("PROCESSING"))
                .containsExactly(JobStatus.RUNNING, JobStatus.WAITING_APPROVAL,
                        JobStatus.WAITING_HUMAN);
        assertThat(AiJobService.parsePoolView("PENDING"))
                .containsExactly(JobStatus.PRECHECKING, JobStatus.QUEUED);
        assertThat(AiJobService.parsePoolView("COMPLETED"))
                .containsExactlyInAnyOrder(JobStatus.SUCCEEDED, JobStatus.CANCELED);
        assertThat(AiJobService.parsePoolView("EXCEPTION"))
                .containsExactly(JobStatus.FAILED);
        assertThat(AiJobService.parsePoolView("ALL")).isNull();
        assertThatThrownBy(() -> AiJobService.parsePoolView("INVALID"))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void listPoolJobsActiveExcludesSucceededAndPaginatesAccurately() {
        List<JobStatus> expectedStatuses = List.of(
                JobStatus.PRECHECKING,
                JobStatus.QUEUED,
                JobStatus.RUNNING,
                JobStatus.WAITING_APPROVAL,
                JobStatus.WAITING_HUMAN);
        Job job = new Job(101L, 1L, 12L, Stage.CODING, JobStatus.RUNNING, 1, "k-1",
                Map.of(), Map.of(), null, null, "win-gemini", null, null, null,
                false, null, OffsetDateTime.now(), null, 1L, OffsetDateTime.now(),
                OffsetDateTime.now());
        PoolJobRow row = new PoolJobRow(job, "STEADTRACK", "SteadTrack", "STEADTRACK-71", "BUG", "标题");
        AiJobResponse dto = mock(AiJobResponse.class);

        when(repository.countPoolJobs(eq(true), eq(1L), eq(expectedStatuses), eq("STEADTRACK"),
                isNull(), isNull(), isNull())).thenReturn(7L);
        when(repository.listPoolJobs(eq(true), eq(1L), eq(expectedStatuses), eq("STEADTRACK"),
                isNull(), isNull(), isNull(), eq(20), eq(0))).thenReturn(List.of(row));
        when(jobViewService.toPoolResponses(List.of(row))).thenReturn(List.of(dto));

        PageResult<AiJobResponse> result = jobService.listPoolJobs(
                "ACTIVE", "steadtrack", null, null, null, null, 1, 20, admin);

        assertThat(result.total()).isEqualTo(7L);
        assertThat(result.list()).containsExactly(dto);
    }

    @Test
    void listPoolJobsActiveWithSucceededStatusReturnsEmptyWithoutQueryingRepository() {
        PageResult<AiJobResponse> result = jobService.listPoolJobs(
                "ACTIVE", null, null, null, "SUCCEEDED", null, 1, 20, admin);

        assertThat(result.total()).isZero();
        assertThat(result.list()).isEmpty();
        verify(repository, never()).countPoolJobs(anyBoolean(), anyLong(), any(), any(), any(),
                any(), any());
        verify(repository, never()).listPoolJobs(anyBoolean(), anyLong(), any(), any(), any(),
                any(), any(), anyInt(), anyInt());
    }

    @Test
    void summarizePoolJobsExposesActiveAndWaitingApprovalCounts() {
        when(repository.summarizePoolJobs(true, 1L, "STEADTRACK", "BUG", Stage.RELEASE, "kw"))
                .thenReturn(new PoolSummary(2L, 4L, 5L, 3L, 14L, 9L, 2L));

        AiJobPoolSummaryResponse summary = jobService.summarizePoolJobs(
                "steadtrack", "bug", "release", " kw ", admin);

        assertThat(summary.pending()).isEqualTo(2L);
        assertThat(summary.processing()).isEqualTo(4L);
        assertThat(summary.completed()).isEqualTo(5L);
        assertThat(summary.exception()).isEqualTo(3L);
        assertThat(summary.total()).isEqualTo(14L);
        assertThat(summary.active()).isEqualTo(9L);
        assertThat(summary.waitingApproval()).isEqualTo(2L);
    }

    @Test
    void archiveRecordsMetadataWithoutChangingJobStatusAndRejectsNonException() {
        Project project = new Project();
        project.setId(1L);
        project.setKey("STEADTRACK");
        WorkItem item = new WorkItem();
        item.setId(12L);
        item.setProjectId(1L);
        item.setItemKey("STEADTRACK-71");
        when(projectMapper.findByIdActive(1L)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(12L)).thenReturn(item);

        Job failed = new Job(201L, 1L, 12L, Stage.RELEASE, JobStatus.FAILED, 1, "k-201",
                Map.of(), Map.of(), "AI_RELEASE_NOT_MERGED", "未合并", null, null, null, null,
                false, null, OffsetDateTime.now(), OffsetDateTime.now(), 1L,
                OffsetDateTime.now(), OffsetDateTime.now());
        when(repository.findJob(201L)).thenReturn(Optional.of(failed));
        when(repository.lockJob(201L)).thenReturn(failed);
        AiJobResponse dto = mock(AiJobResponse.class);
        when(jobViewService.toResponse(failed, project, item, true)).thenReturn(dto);

        AiJobResponse response = jobService.archive(201L,
                new ArchiveRequest("MR 已合并"), 1L);

        assertThat(response).isSameAs(dto);
        verify(repository).archiveJob(201L, 1L, "MR 已合并");
        verify(auditService).appendJobEvent(eq(failed), eq("JOB_ARCHIVED"), anyString(),
                anyMap());
        verify(repository, never()).markFailed(anyLong(), anyMap(), anyString(), anyString());

        Job running = new Job(202L, 1L, 12L, Stage.RELEASE, JobStatus.RUNNING, 1, "k-202",
                Map.of(), Map.of(), null, null, "exec-1", null, null, null,
                false, null, OffsetDateTime.now(), null, 1L,
                OffsetDateTime.now(), OffsetDateTime.now());
        when(repository.findJob(202L)).thenReturn(Optional.of(running));
        when(repository.lockJob(202L)).thenReturn(running);
        assertThatThrownBy(() -> jobService.archive(202L, null, 1L))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void legacyFiveArgConstructorsRemainCompatible() {
        PoolSummary legacyRepoSummary = new PoolSummary(2L, 3L, 4L, 1L, 10L);
        assertThat(legacyRepoSummary.active()).isEqualTo(5L);
        assertThat(legacyRepoSummary.waitingApproval()).isZero();

        AiJobPoolSummaryResponse legacyDto = new AiJobPoolSummaryResponse(2L, 3L, 4L, 1L, 10L);
        assertThat(legacyDto.active()).isEqualTo(5L);
        assertThat(legacyDto.waitingApproval()).isZero();
    }

    @Test
    void listPoolJobsProcessingAndWaitingApprovalMatchSummaryDefinitions() {
        List<JobStatus> processingStatuses = List.of(
                JobStatus.RUNNING, JobStatus.WAITING_APPROVAL, JobStatus.WAITING_HUMAN);
        when(repository.countPoolJobs(eq(true), eq(1L), eq(processingStatuses),
                isNull(), isNull(), isNull(), isNull())).thenReturn(3L);
        when(repository.listPoolJobs(eq(true), eq(1L), eq(processingStatuses),
                isNull(), isNull(), isNull(), isNull(), eq(20), eq(0))).thenReturn(List.of());

        PageResult<AiJobResponse> processingPage = jobService.listPoolJobs(
                "PROCESSING", null, null, null, null, null, 1, 20, admin);
        assertThat(processingPage.total()).isEqualTo(3L);

        List<JobStatus> approvalStatuses = List.of(JobStatus.WAITING_APPROVAL);
        when(repository.countPoolJobs(eq(true), eq(1L), eq(approvalStatuses),
                isNull(), isNull(), isNull(), isNull())).thenReturn(1L);
        when(repository.listPoolJobs(eq(true), eq(1L), eq(approvalStatuses),
                isNull(), isNull(), isNull(), isNull(), eq(20), eq(0))).thenReturn(List.of());

        PageResult<AiJobResponse> approvalPage = jobService.listPoolJobs(
                "ALL", null, null, null, "WAITING_APPROVAL", null, 1, 20, admin);
        assertThat(approvalPage.total()).isEqualTo(1L);
    }

    @Test
    void listPoolJobsActivePaginationAndNonAdminVisibility() {
        SteadTrackPrincipal member = new SteadTrackPrincipal(42L, "dev", false);
        List<JobStatus> activeStatuses = AiJobService.parsePoolView("ACTIVE");
        when(repository.countPoolJobs(eq(false), eq(42L), eq(activeStatuses),
                eq("PAY"), isNull(), isNull(), isNull())).thenReturn(5L);
        when(repository.listPoolJobs(eq(false), eq(42L), eq(activeStatuses),
                eq("PAY"), isNull(), isNull(), isNull(), eq(2), eq(2))).thenReturn(List.of());

        PageResult<AiJobResponse> page2 = jobService.listPoolJobs(
                "ACTIVE", "pay", null, null, null, null, 2, 2, member);

        assertThat(page2.total()).isEqualTo(5L);
        assertThat(page2.page()).isEqualTo(2);
        assertThat(page2.size()).isEqualTo(2);
        verify(repository).listPoolJobs(eq(false), eq(42L), eq(activeStatuses),
                eq("PAY"), isNull(), isNull(), isNull(), eq(2), eq(2));

        when(repository.summarizePoolJobs(false, 42L, "PAY", null, null, null))
                .thenReturn(new PoolSummary(1L, 2L, 3L, 2L, 8L, 5L, 1L));
        AiJobPoolSummaryResponse summary = jobService.summarizePoolJobs(
                "pay", null, null, null, member);
        assertThat(summary.active()).isEqualTo(5L);
        assertThat(summary.waitingApproval()).isEqualTo(1L);
    }
}
