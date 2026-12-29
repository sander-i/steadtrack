package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiJobCommitResolver.CommitResolution;
import com.steadtrack.ai.service.AiJobCommitResolver.InheritedMetadata;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link AiJobCommitResolver} 多级提交 SHA 解析、上游链回溯、跨分支隔离与异常降级单元测试（STEADTRACK-115）。
 */
class AiJobCommitResolverTest {

    private static final long PROJECT_ID = 7L;
    private static final long ITEM_ID = 59L;

    @Test
    void extractDirectCommitFollowsResultThenPayloadThenSnapshotPriority() {
        Job fromResult = job(1L, Stage.RELEASE, JobStatus.WAITING_APPROVAL,
                map("commitSha", "payload-sha", "progressSnapshot", map("commitSha", "snap-sha")),
                map("headSha", "  result-sha  "));
        assertThat(AiJobCommitResolver.extractDirectCommit(fromResult))
                .contains(new CommitResolution("result-sha", AiJobCommitResolver.SOURCE_JOB_RESULT, 1L));

        Job fromPayload = job(2L, Stage.RELEASE, JobStatus.WAITING_APPROVAL,
                map("sourceSha", "payload-source-sha", "progressSnapshot", map("commitSha", "snap-sha")),
                map("commitSha", "   "));
        assertThat(AiJobCommitResolver.extractDirectCommit(fromPayload))
                .contains(new CommitResolution("payload-source-sha", AiJobCommitResolver.SOURCE_JOB_PAYLOAD, 2L));

        Job fromSnapshot = job(3L, Stage.CODING, JobStatus.FAILED,
                map("progressSnapshot", map("commit", "snap-commit-sha")),
                map());
        assertThat(AiJobCommitResolver.extractDirectCommit(fromSnapshot))
                .contains(new CommitResolution("snap-commit-sha", AiJobCommitResolver.SOURCE_JOB_SNAPSHOT, 3L));
    }

    @Test
    void resolveCommitShaTraversesMultiHopUpstreamChainAndAvoidsCycles() {
        AiRepository repository = mock(AiRepository.class);
        Job job46 = job(46L, Stage.ACCEPTANCE, JobStatus.SUCCEEDED,
                map("branch", "agent/STEADTRACK-59"),
                map("commitSha", "2bbfe19"));
        Job job101 = job(101L, Stage.RELEASE, JobStatus.FAILED,
                map("previousJobId", 46L, "retryOfJobId", 150L, "branch", "agent/STEADTRACK-59"),
                map());
        Job job137 = job(137L, Stage.RELEASE, JobStatus.FAILED,
                map("transferredFromJobId", 101L, "branch", "agent/STEADTRACK-59"),
                map());
        Job job150 = job(150L, Stage.RELEASE, JobStatus.WAITING_APPROVAL,
                map("retryOfJobId", 137L, "branch", "agent/STEADTRACK-59"),
                map("waitingApproval", true));

        when(repository.findJob(137L)).thenReturn(Optional.of(job137));
        when(repository.findJob(101L)).thenReturn(Optional.of(job101));
        when(repository.findJob(46L)).thenReturn(Optional.of(job46));

        Optional<CommitResolution> resolved = AiJobCommitResolver.resolveCommitSha(
                job150, repository, "agent/STEADTRACK-59", () -> "remote-sha");

        assertThat(resolved).contains(
                new CommitResolution("2bbfe19", AiJobCommitResolver.SOURCE_UPSTREAM_JOB, 46L));
    }

    @Test
    void resolveCommitShaDoesNotLeakCommitFromDifferentBranchAfterRetryBranch() {
        AiRepository repository = mock(AiRepository.class);
        Job oldBranchJob = job(42L, Stage.CODING, JobStatus.SUCCEEDED,
                map("branch", "agent/STEADTRACK-59", "baseSha", "old-base"),
                map("commitSha", "old-branch-sha"));
        Job newBranchRetryJob = job(55L, Stage.CODING, JobStatus.FAILED,
                map("retryOfJobId", 42L, "branch", "agent/STEADTRACK-59-r2"),
                map());

        when(repository.findJob(42L)).thenReturn(Optional.of(oldBranchJob));
        when(repository.listJobsByItem(ITEM_ID, 50, 0)).thenReturn(List.of(newBranchRetryJob, oldBranchJob));
        when(repository.findLatestSucceededCodingSha(ITEM_ID)).thenReturn(Optional.of("old-branch-sha"));

        Optional<CommitResolution> resolvedWithoutRemote = AiJobCommitResolver.resolveCommitSha(
                newBranchRetryJob, repository, "agent/STEADTRACK-59-r2", () -> null);
        assertThat(resolvedWithoutRemote).isEmpty();
        verify(repository, never()).findLatestSucceededCodingSha(ITEM_ID);

        Optional<CommitResolution> resolvedFromRemote = AiJobCommitResolver.resolveCommitSha(
                newBranchRetryJob, repository, "agent/STEADTRACK-59-r2", () -> "new-branch-remote-head");
        assertThat(resolvedFromRemote).contains(
                new CommitResolution("new-branch-remote-head", AiJobCommitResolver.SOURCE_REMOTE_BRANCH, null));

        InheritedMetadata inherited = AiJobCommitResolver.resolveInheritedMetadata(
                newBranchRetryJob, null, repository);
        assertThat(inherited.branch()).isEqualTo("agent/STEADTRACK-59-r2");
        assertThat(inherited.commitSha()).isNull();
        assertThat(inherited.baseSha()).isNull();
    }

    @Test
    void resolveCommitShaPrefersSameBranchSucceededHistoryOverFailedAndLatestCodingFallback() {
        AiRepository repository = mock(AiRepository.class);
        Job target = job(150L, Stage.RELEASE, JobStatus.WAITING_APPROVAL,
                map("branch", "agent/STEADTRACK-59"),
                map());
        Job failedRelease = job(137L, Stage.RELEASE, JobStatus.FAILED,
                map("branch", "agent/STEADTRACK-59"),
                map("commitSha", "failed-sha"));
        Job succeededAcceptance = job(46L, Stage.ACCEPTANCE, JobStatus.SUCCEEDED,
                map("branch", "agent/STEADTRACK-59"),
                map("commitSha", "2bbfe19"));

        when(repository.listJobsByItem(ITEM_ID, 50, 0))
                .thenReturn(List.of(target, failedRelease, succeededAcceptance));

        Optional<CommitResolution> resolved = AiJobCommitResolver.resolveCommitSha(
                target, repository, "agent/STEADTRACK-59", () -> "remote-head");
        assertThat(resolved).contains(
                new CommitResolution("2bbfe19", AiJobCommitResolver.SOURCE_ITEM_HISTORY, 46L));
    }

    @Test
    void resolveCommitShaFallsBackToLatestSucceededCodingShaWhenHistoryEmpty() {
        AiRepository repository = mock(AiRepository.class);
        Job target = job(150L, Stage.RELEASE, JobStatus.WAITING_APPROVAL,
                map("branch", "agent/STEADTRACK-59"),
                map());
        when(repository.listJobsByItem(ITEM_ID, 50, 0)).thenReturn(List.of());
        when(repository.findLatestSucceededCodingSha(ITEM_ID)).thenReturn(Optional.of("coding-sha-1"));

        Optional<CommitResolution> resolved = AiJobCommitResolver.resolveCommitSha(
                target, repository, "agent/STEADTRACK-59", () -> "remote-head");
        assertThat(resolved).contains(
                new CommitResolution("coding-sha-1", AiJobCommitResolver.SOURCE_ITEM_HISTORY, null));
    }

    @Test
    void resolveCommitShaGracefullyHandlesRepositoryAndRemoteExceptions() {
        AiRepository repository = mock(AiRepository.class);
        Job target = job(150L, Stage.RELEASE, JobStatus.WAITING_APPROVAL,
                map("retryOfJobId", 137L, "branch", "agent/STEADTRACK-59"),
                map());
        when(repository.findJob(137L)).thenThrow(new IllegalStateException("db down"));
        when(repository.listJobsByItem(ITEM_ID, 50, 0)).thenThrow(new IllegalStateException("db down"));
        when(repository.findLatestSucceededCodingSha(ITEM_ID)).thenThrow(new IllegalStateException("db down"));

        Optional<CommitResolution> resolved = AiJobCommitResolver.resolveCommitSha(
                target, repository, "agent/STEADTRACK-59", () -> {
                    throw new RuntimeException("gitlab timeout");
                });
        assertThat(resolved).isEmpty();
    }

    @Test
    void resolveInheritedMetadataPrefersExtraResultAndCompletesMissingFieldsFromUpstream() {
        AiRepository repository = mock(AiRepository.class);
        Job upstream = job(46L, Stage.ACCEPTANCE, JobStatus.SUCCEEDED,
                map("branch", "agent/STEADTRACK-59", "baseSha", "base-sha-46"),
                map("commitSha", "old-sha-46"));
        Job current = job(150L, Stage.RELEASE, JobStatus.RUNNING,
                map("previousJobId", 46L),
                map());
        when(repository.findJob(46L)).thenReturn(Optional.of(upstream));

        InheritedMetadata inherited = AiJobCommitResolver.resolveInheritedMetadata(
                current, map("commitSha", "fresh-sha-150"), repository);

        assertThat(inherited.commitSha()).isEqualTo("fresh-sha-150");
        assertThat(inherited.branch()).isEqualTo("agent/STEADTRACK-59");
        assertThat(inherited.baseSha()).isEqualTo("base-sha-46");
        assertThat(AiJobCommitResolver.resolveBranch(current, repository, "fallback"))
                .isEqualTo("agent/STEADTRACK-59");
        assertThat(AiJobCommitResolver.resolveBaseSha(current, repository))
                .isEqualTo("base-sha-46");
    }

    private static Job job(long id, Stage stage, JobStatus status,
            Map<String, Object> payload, Map<String, Object> result) {
        OffsetDateTime now = OffsetDateTime.now();
        return new Job(id, PROJECT_ID, ITEM_ID, stage, status, 1, "idem-" + id,
                payload, result, null, null, null, null, null, null, false, null,
                now, now, 1L, now, now);
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return map;
    }
}
