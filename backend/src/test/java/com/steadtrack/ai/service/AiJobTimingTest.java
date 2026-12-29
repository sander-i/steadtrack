package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * STEADTRACK-64：{@link AiJobTiming} 审批等待时长扣除、超时判定与有效耗时计算单元测试。
 */
class AiJobTimingTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    @Test
    void waitingApprovalLongerThanTimeoutDoesNotTimeOutAndFreezesElapsed() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 25, 41, 0, SHANGHAI);
        OffsetDateTime waitingSince = OffsetDateTime.of(2026, 12, 23, 2, 25, 43, 0, SHANGHAI);
        OffsetDateTime now = OffsetDateTime.of(2026, 12, 23, 10, 21, 31, 0, SHANGHAI);

        Job job = job(JobStatus.WAITING_APPROVAL, startedAt, null, waitingSince,
                Map.of(AiJobTiming.KEY_APPROVAL_WAITING_SINCE, waitingSince.toString()),
                Map.of());

        assertThat(AiJobTiming.isTimedOut(job, 7200, now)).isFalse();
        assertThat(AiJobTiming.elapsedSeconds(job, now)).isEqualTo(2L);
    }

    @Test
    void resumedAfterLongApprovalWaitDoesNotTriggerFalseTimeout() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 25, 41, 0, SHANGHAI);
        OffsetDateTime resumedAt = OffsetDateTime.of(2026, 12, 23, 10, 21, 32, 0, SHANGHAI);
        OffsetDateTime oneSecondLater = resumedAt.plusSeconds(1);
        // 02:25:43 -> 10:21:32 实际等待 28549 秒
        long waitedSeconds = 28549L;

        Job job = job(JobStatus.RUNNING, startedAt, null, resumedAt,
                Map.of(
                        AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, waitedSeconds,
                        AiJobTiming.KEY_RESUMED_AT, resumedAt.toString()),
                Map.of());

        assertThat(AiJobTiming.isTimedOut(job, 7200, oneSecondLater)).isFalse();
        assertThat(AiJobTiming.elapsedSeconds(job, oneSecondLater)).isEqualTo(3L);
    }

    @Test
    void resumedJobStillTimesOutWhenActualExecutionExceedsLimitAgain() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 25, 41, 0, SHANGHAI);
        OffsetDateTime resumedAt = OffsetDateTime.of(2026, 12, 23, 10, 21, 32, 0, SHANGHAI);
        long waitedSeconds = 28549L;
        // 审批前已执行 2 秒；恢复后再执行 7198 秒即满 7200 秒触发超时
        OffsetDateTime exactTimeout = resumedAt.plusSeconds(7198);
        OffsetDateTime justBeforeTimeout = resumedAt.plusSeconds(7197);

        Job job = job(JobStatus.RUNNING, startedAt, null, resumedAt,
                Map.of(
                        AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, waitedSeconds,
                        AiJobTiming.KEY_RESUMED_AT, resumedAt.toString()),
                Map.of());

        assertThat(AiJobTiming.isTimedOut(job, 7200, justBeforeTimeout)).isFalse();
        assertThat(AiJobTiming.isTimedOut(job, 7200, exactTimeout)).isTrue();
        assertThat(AiJobTiming.elapsedSeconds(job, exactTimeout)).isEqualTo(7200L);
    }

    @Test
    void resumedAtFallbackWorksWhenApprovalWaitedSecondsMissing() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 0, 0, 0, SHANGHAI);
        OffsetDateTime resumedAt = OffsetDateTime.of(2026, 12, 23, 10, 0, 0, 0, SHANGHAI);

        Job job = job(JobStatus.RUNNING, startedAt, null, resumedAt,
                Map.of(AiJobTiming.KEY_RESUMED_AT, resumedAt.toString()),
                Map.of());

        assertThat(AiJobTiming.isTimedOut(job, 7200, resumedAt.plusSeconds(60))).isFalse();
        assertThat(AiJobTiming.elapsedSeconds(job, resumedAt.plusSeconds(60))).isEqualTo(60L);
        assertThat(AiJobTiming.isTimedOut(job, 7200, resumedAt.plusSeconds(7200))).isTrue();
    }

    @Test
    void legacyWaitingApprovalJobInfersWaitingSinceFromResultOrUpdatedAt() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 25, 41, 0, SHANGHAI);
        OffsetDateTime waitingAt = OffsetDateTime.of(2026, 12, 23, 2, 25, 46, 0, SHANGHAI);
        OffsetDateTime now = OffsetDateTime.of(2026, 12, 23, 10, 0, 0, 0, SHANGHAI);

        Job legacyFromResult = job(JobStatus.WAITING_APPROVAL, startedAt, null, waitingAt.plusMinutes(1),
                Map.of(), Map.of("finishedAt", waitingAt.toString()));
        assertThat(AiJobTiming.inferApprovalWaitingSince(legacyFromResult)).isEqualTo(waitingAt);
        assertThat(AiJobTiming.elapsedSeconds(legacyFromResult, now)).isEqualTo(5L);

        Job legacyFromUpdatedAt = job(JobStatus.WAITING_APPROVAL, startedAt, null, waitingAt,
                Map.of(), Map.of());
        assertThat(AiJobTiming.inferApprovalWaitingSince(legacyFromUpdatedAt)).isEqualTo(waitingAt);
        assertThat(AiJobTiming.elapsedSeconds(legacyFromUpdatedAt, now)).isEqualTo(5L);
    }

    @Test
    void finishedJobExcludesApprovalWaitedSecondsFromElapsed() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 25, 41, 0, SHANGHAI);
        OffsetDateTime resumedAt = OffsetDateTime.of(2026, 12, 23, 10, 21, 32, 0, SHANGHAI);
        OffsetDateTime finishedAt = OffsetDateTime.of(2026, 12, 23, 10, 21, 45, 0, SHANGHAI);

        Job succeeded = job(JobStatus.SUCCEEDED, startedAt, finishedAt, finishedAt,
                Map.of(
                        AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, 28549L,
                        AiJobTiming.KEY_RESUMED_AT, resumedAt.toString()),
                Map.of("merged", true));

        // 审批前 2 秒 + 审批后 13 秒 = 15 秒
        assertThat(AiJobTiming.elapsedSeconds(succeeded)).isEqualTo(15L);
    }

    @Test
    void clearApprovalTimingFieldsRemovesApprovalAndResumeMetadata() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("branch", "agent/STEADTRACK-64");
        payload.put(AiJobTiming.KEY_APPROVAL_WAITING_SINCE, "2026-12-23T02:25:43+08:00");
        payload.put(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, 28549L);
        payload.put(AiJobTiming.KEY_RESUMED_AT, "2026-12-23T10:21:32+08:00");
        payload.put(AiJobTiming.KEY_APPROVED_AT, "2026-12-23T10:21:31+08:00");
        payload.put("approvedBy", 1L);
        payload.put("approvalNote", "同意");
        payload.put(AiJobTiming.KEY_APPROVAL_REQUESTED_BY_NODE, "win-gemini");
        payload.put(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON, "回退");

        AiJobTiming.clearApprovalTimingFields(payload);

        assertThat(payload).containsOnlyKeys("branch");
    }

    @Test
    void queuedAfterApprovalAndCanceledDuringApprovalExcludeWaitingWindowFromElapsed() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 25, 41, 0, SHANGHAI);
        OffsetDateTime waitingSince = OffsetDateTime.of(2026, 12, 23, 2, 25, 44, 0, SHANGHAI);
        OffsetDateTime checkAt = OffsetDateTime.of(2026, 12, 23, 10, 30, 0, 0, SHANGHAI);

        // 审批已通过、任务重新入队等待原节点恢复：尚未被领取期间不应把排队时间计入执行耗时，也不触发超时
        Job queuedAfterApproval = job(JobStatus.QUEUED, startedAt, null, checkAt.minusMinutes(5),
                Map.of(
                        "mergeApproved", true,
                        AiJobTiming.KEY_APPROVAL_WAITING_SINCE, waitingSince.toString()),
                Map.of());
        assertThat(AiJobTiming.isTimedOut(queuedAfterApproval, 7200, checkAt)).isFalse();
        assertThat(AiJobTiming.elapsedSeconds(queuedAfterApproval, checkAt)).isEqualTo(3L);

        // 在等待审批期间被取消：finishedAt 记为取消时刻，但有效耗时仍为审批前执行的 3 秒
        Job canceledDuringApproval = job(JobStatus.CANCELED, startedAt, checkAt, checkAt,
                Map.of(AiJobTiming.KEY_APPROVAL_WAITING_SINCE, waitingSince.toString()),
                Map.of("canceled", true));
        assertThat(AiJobTiming.elapsedSeconds(canceledDuringApproval)).isEqualTo(3L);
    }

    @Test
    void handlesMalformedOrNegativeApprovalWaitedSecondsSafely() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 10, 0, 0, 0, SHANGHAI);
        OffsetDateTime now = startedAt.plusSeconds(100);

        Job negative = job(JobStatus.RUNNING, startedAt, null, now,
                Map.of(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, -500L), Map.of());
        assertThat(AiJobTiming.accumulatedApprovalWaitedSeconds(negative)).isZero();
        assertThat(AiJobTiming.elapsedSeconds(negative, now)).isEqualTo(100L);

        Job malformed = job(JobStatus.RUNNING, startedAt, null, now,
                Map.of(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, "not-a-number"), Map.of());
        assertThat(AiJobTiming.accumulatedApprovalWaitedSeconds(malformed)).isZero();
        assertThat(AiJobTiming.elapsedSeconds(malformed, now)).isEqualTo(100L);
    }

    @Test
    void timeoutBaselineCapsAdjustedAtResumedAtWhenWaitedExceedsGap() {
        OffsetDateTime startedAt = OffsetDateTime.of(2026, 12, 23, 2, 0, 0, 0, SHANGHAI);
        OffsetDateTime resumedAt = OffsetDateTime.of(2026, 12, 23, 10, 0, 0, 0, SHANGHAI);

        // 异常数据：approvalWaitedSeconds 大于 startedAt 到 resumedAt 的跨度，仍以 resumedAt 为上限
        Job job = job(JobStatus.RUNNING, startedAt, null, resumedAt,
                Map.of(
                        AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, 99999L,
                        AiJobTiming.KEY_RESUMED_AT, resumedAt.toString()),
                Map.of());

        assertThat(AiJobTiming.timeoutBaseline(job)).isEqualTo(resumedAt);
        assertThat(AiJobTiming.isTimedOut(job, 7200, resumedAt.plusSeconds(7199))).isFalse();
        assertThat(AiJobTiming.isTimedOut(job, 7200, resumedAt.plusSeconds(7200))).isTrue();
    }

    @Test
    void retriedAttemptWithFreshStartedAtGetsFullTimeoutWindow() {
        OffsetDateTime newStartedAt = OffsetDateTime.of(2026, 12, 24, 18, 30, 0, 0, SHANGHAI);
        Job retried = job(JobStatus.RUNNING, newStartedAt, null, newStartedAt,
                Map.of("attempt", 12, "mergeApproved", true), Map.of());

        assertThat(AiJobTiming.isTimedOut(retried, 7200, newStartedAt.plusSeconds(7199))).isFalse();
        assertThat(AiJobTiming.isTimedOut(retried, 7200, newStartedAt.plusSeconds(7200))).isTrue();
        assertThat(AiJobTiming.elapsedSeconds(retried, newStartedAt.plusSeconds(60)))
                .isEqualTo(60L);
    }

    private static Job job(JobStatus status, OffsetDateTime startedAt, OffsetDateTime finishedAt,
            OffsetDateTime updatedAt, Map<String, Object> payload, Map<String, Object> result) {
        return new Job(47L, 7L, 59L, Stage.RELEASE, status, 1, "k-47",
                payload, result, null, null, "win-gemini", null, null, null, false, null,
                startedAt, finishedAt, 1L, startedAt, updatedAt,
                TriggerMode.MANUAL, ProjectConfigMode.GLOBAL, false, "win-gemini");
    }
}
