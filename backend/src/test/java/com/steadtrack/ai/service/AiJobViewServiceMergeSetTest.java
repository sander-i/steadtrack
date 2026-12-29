package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.domain.AiMergeModels.MergeSet;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.AiMergeSetSummary;
import com.steadtrack.ai.repository.AiMergeSetRepository;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.project.domain.Project;
import com.steadtrack.workitem.domain.WorkItem;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** STEADTRACK-99：任务响应中的合并集字段与按钮标记单元测试。 */
class AiJobViewServiceMergeSetTest {

    private static final long PROJECT_ID = 7L;
    private static final long ITEM_ID = 100L;
    private static final long JOB_ID = 42L;
    private static final long ACTOR_ID = 9L;

    private final AiRepository repository = mock(AiRepository.class);
    private final AiAuditService auditService = mock(AiAuditService.class);
    private final AiMergeSetRepository mergeSetRepository = mock(AiMergeSetRepository.class);
    private final AiJobViewService viewService =
            new AiJobViewService(repository, auditService, mergeSetRepository);

    private Project project;
    private WorkItem item;

    @BeforeEach
    void setUp() {
        when(repository.findLinkedBugsByJobIds(any())).thenReturn(Map.of());
        when(repository.listEventsByJob(anyLong(), anyInt())).thenReturn(List.of());
        when(repository.countEventsByJob(anyLong())).thenReturn(0);
        when(repository.latestEventByJob(anyLong())).thenReturn(Optional.empty());
        when(auditService.displayName(anyLong())).thenReturn("张三");
        project = new Project();
        project.setId(PROJECT_ID);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");
        item = new WorkItem();
        item.setId(ITEM_ID);
        item.setProjectId(PROJECT_ID);
        item.setItemKey("STEADTRACK-99");
        item.setType("REQUIREMENT");
        item.setTitle("标题");
    }

    @Test
    void activeMergeSetDisablesRetryApproveAndMergeAndExposesSummary() {
        when(mergeSetRepository.activeMergeSetIdForTask(ITEM_ID)).thenReturn(Optional.of(5L));
        when(mergeSetRepository.findSet(5L)).thenReturn(Optional.of(set(5L, "ACTIVE", null)));

        Job failedCoding = job(JOB_ID, Stage.CODING, JobStatus.FAILED, null);
        AiJobResponse coding = viewService.toResponse(failedCoding, project, item, true);

        assertThat(coding.inMergeSet()).isTrue();
        assertThat(coding.mergeSetId()).isEqualTo(5L);
        assertThat(coding.canRetry()).isFalse();
        assertThat(coding.canTakeover()).isTrue();
        assertThat(coding.mergeSet()).isEqualTo(new AiMergeSetSummary(5L, "MS-5", "ACTIVE",
                "agent/ms-5", "main", "https://gitlab.example.com/mr/5", null));
        assertThat(coding.canApproveRelease()).isFalse();
        assertThat(coding.canMerge()).isFalse();

        Job waitingRelease = job(JOB_ID + 1, Stage.RELEASE, JobStatus.WAITING_APPROVAL, null);
        AiJobResponse release = viewService.toResponse(waitingRelease, project, item, false);

        assertThat(release.inMergeSet()).isTrue();
        assertThat(release.mergeSetId()).isEqualTo(5L);
        assertThat(release.canApproveRelease()).isFalse();
        assertThat(release.canMerge()).isFalse();
        assertThat(release.canCancel()).isTrue();
        verify(mergeSetRepository, org.mockito.Mockito.atLeastOnce()).findSet(5L);
    }

    @Test
    void inactiveSetDoesNotBlockButtonsAndKeepsHistoricalSetSummary() {
        when(mergeSetRepository.activeMergeSetIdForTask(ITEM_ID)).thenReturn(Optional.empty());
        MergeSet merged = set(9L, "MERGED", 12L);
        merged.setMrUrl("https://gitlab.example.com/mr/9");
        when(mergeSetRepository.findSet(9L)).thenReturn(Optional.of(merged));

        Job failedCoding = job(JOB_ID, Stage.CODING, JobStatus.FAILED, 9L);
        AiJobResponse coding = viewService.toResponse(failedCoding, project, item, false);

        assertThat(coding.inMergeSet()).isFalse();
        assertThat(coding.mergeSetId()).isEqualTo(9L);
        assertThat(coding.mergeSet()).isEqualTo(new AiMergeSetSummary(9L, "MS-9", "MERGED",
                "agent/ms-9", "main", "https://gitlab.example.com/mr/9", 12L));
        assertThat(coding.canRetry()).isTrue();
        assertThat(coding.canApproveRelease()).isFalse();
        assertThat(coding.canMerge()).isFalse();

        Job waitingRelease = job(JOB_ID + 1, Stage.RELEASE, JobStatus.WAITING_APPROVAL, 9L);
        AiJobResponse release = viewService.toResponse(waitingRelease, project, item, false);

        assertThat(release.inMergeSet()).isFalse();
        assertThat(release.mergeSetId()).isEqualTo(9L);
        assertThat(release.canApproveRelease()).isFalse();
        assertThat(release.canMerge()).isFalse();
    }

    @Test
    void activeSetWinsOverJobMergeSetId() {
        when(mergeSetRepository.activeMergeSetIdForTask(ITEM_ID)).thenReturn(Optional.of(5L));
        when(mergeSetRepository.findSet(5L)).thenReturn(Optional.of(set(5L, "ACTIVE", null)));

        AiJobResponse response = viewService.toResponse(
                job(JOB_ID, Stage.CODING, JobStatus.RUNNING, 9L), project, item, false);

        assertThat(response.inMergeSet()).isTrue();
        assertThat(response.mergeSetId()).isEqualTo(5L);
        assertThat(response.mergeSet().id()).isEqualTo(5L);
    }

    @Test
    void legacyTwoArgConstructorDegradesWithoutMergeSetRepository() {
        AiJobViewService legacy = new AiJobViewService(repository, auditService);

        AiJobResponse failed = legacy.toResponse(
                job(JOB_ID, Stage.CODING, JobStatus.FAILED, 9L), project, item, false);
        assertThat(failed.mergeSetId()).isEqualTo(9L);
        assertThat(failed.mergeSet()).isNull();
        assertThat(failed.inMergeSet()).isFalse();
        assertThat(failed.canRetry()).isTrue();

        AiJobResponse waiting = legacy.toResponse(
                job(JOB_ID + 1, Stage.RELEASE, JobStatus.WAITING_APPROVAL, null),
                project, item, false);
        assertThat(waiting.canApproveRelease()).isFalse();
        assertThat(waiting.canMerge()).isFalse();
    }

    @Test
    void withCanRetryNeverAllowsRetryInsideActiveMergeSet() {
        AiJobResponse inside = response(true, true, true);
        AiJobResponse insideResult = AiJobViewService.withCanRetry(inside, true);
        assertThat(insideResult.canRetry()).isFalse();
        assertThat(insideResult.inMergeSet()).isTrue();
        assertThat(insideResult.canMerge()).isTrue();
        assertThat(insideResult.mergeSetId()).isEqualTo(5L);
        assertThat(insideResult.mergeSet()).isNotNull();

        AiJobResponse outsideRetryable = response(false, false, false);
        AiJobResponse promoted = AiJobViewService.withCanRetry(outsideRetryable, true);
        assertThat(promoted.canRetry()).isTrue();
        assertThat(AiJobViewService.withCanRetry(outsideRetryable, false)).isSameAs(
                outsideRetryable);
        AiJobResponse insideNoRetry = response(true, false, false);
        assertThat(AiJobViewService.withCanRetry(insideNoRetry, true)).isSameAs(insideNoRetry);
        assertThat(AiJobViewService.withCanRetry(insideNoRetry, false)).isSameAs(insideNoRetry);
        assertThat(AiJobViewService.withCanRetry(null, true)).isNull();
    }

    @Test
    void batchItemResponsesPreloadBugsAndApplyMergeSetFlagsPerJob() {
        Job insideJob = job(JOB_ID, Stage.CODING, JobStatus.FAILED, null);
        Job outsideJob = job(JOB_ID + 1, Stage.CODING, JobStatus.FAILED, 9L);
        when(mergeSetRepository.activeMergeSetIdForTask(ITEM_ID))
                .thenReturn(Optional.of(5L), Optional.empty());
        when(mergeSetRepository.findSet(5L)).thenReturn(Optional.of(set(5L, "ACTIVE", null)));
        when(mergeSetRepository.findSet(9L))
                .thenReturn(Optional.of(set(9L, "MERGED", null)));

        List<AiJobResponse> rows = viewService.toItemResponses(
                List.of(insideJob, outsideJob), project, item);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).inMergeSet()).isTrue();
        assertThat(rows.get(0).canRetry()).isFalse();
        assertThat(rows.get(1).inMergeSet()).isFalse();
        assertThat(rows.get(1).canRetry()).isTrue();
        assertThat(rows.get(1).mergeSet()).isNotNull();
        verify(repository).findLinkedBugsByJobIds(List.of(JOB_ID, JOB_ID + 1));
    }

    private static MergeSet set(long id, String status, Long supersededBy) {
        MergeSet set = new MergeSet();
        set.setId(id);
        set.setProjectId(PROJECT_ID);
        set.setStatus(status);
        set.setBranchName("agent/ms-" + id);
        set.setBaseBranch("main");
        set.setMrUrl("https://gitlab.example.com/mr/" + id);
        set.setSupersededBySetId(supersededBy);
        return set;
    }

    private static Job job(long id, Stage stage, JobStatus status, Long mergeSetId) {
        OffsetDateTime now = OffsetDateTime.now();
        Job job = new Job(id, PROJECT_ID, ITEM_ID, stage, status, 1, "idem-" + id, Map.of(),
                Map.of(), null, null, null, null, null, null, false, null, now, now,
                ACTOR_ID, now, now);
        return mergeSetId == null ? job : job.withMergeSetId(mergeSetId);
    }

    private static AiJobResponse response(boolean inMergeSet, boolean canRetry, boolean canMerge) {
        return new AiJobResponse(JOB_ID, PROJECT_ID, "STEADTRACK", ITEM_ID, "STEADTRACK-99", "CODING",
                "开发", "FAILED", 1, 0, "idem-42", Map.of(), Map.of(), null, null, null, null,
                null, null, false, null, null, null, 10L, ACTOR_ID, "张三", null, null, false,
                false, canRetry, true, false, false, null, 0, List.of(), "SteadTrack", "REQUIREMENT",
                "标题", "MANUAL", null, null, true, List.of(), 5L,
                new AiMergeSetSummary(5L, "MS-5", "ACTIVE", "agent/ms-5", "main", null, null),
                inMergeSet, canMerge);
    }
}
