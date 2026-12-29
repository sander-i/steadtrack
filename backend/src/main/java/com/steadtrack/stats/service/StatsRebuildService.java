// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.repository.StatsRebuildRepository;
import io.micrometer.core.instrument.Timer;
import java.time.LocalDate;
import java.time.YearMonth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 单项目统计重建编排：区间全量重建 + 日快照重算 + {@code stat_rebuild_log} 审计。
 *
 * <p>每次重建写一行 RUNNING，结束置 OK/FAILED（含 interval_rows 与耗时摘要）。
 * 失败时写 FAILED 后抛出 {@link StatsRebuildFailure}，由调用方决定继续下一个项目
 * 或返回 202 + FAILED 明细。</p>
 */
@Service
public class StatsRebuildService {

    /** 重建触发来源（指标 tag，低基数）。 */
    public static final String TRIGGER_MANUAL = "manual";
    public static final String TRIGGER_NIGHTLY = "nightly";
    public static final String TRIGGER_HOURLY = "hourly";
    public static final String TRIGGER_ARCHIVE = "archive";

    private static final Logger log = LoggerFactory.getLogger(StatsRebuildService.class);

    private final StatsRebuildRepository repository;
    private final IntervalRebuildService intervalRebuildService;
    private final DailySnapshotService dailySnapshotService;
    private final SteadTrackMetrics metrics;

    public StatsRebuildService(StatsRebuildRepository repository,
            IntervalRebuildService intervalRebuildService,
            DailySnapshotService dailySnapshotService, SteadTrackMetrics metrics) {
        this.repository = repository;
        this.intervalRebuildService = intervalRebuildService;
        this.dailySnapshotService = dailySnapshotService;
        this.metrics = metrics;
    }

    /**
     * 重建单项目（默认按手动触发计时）。
     */
    public RebuildOutcome rebuildProject(ProjectRef project, YearMonth from, YearMonth to) {
        return rebuildProject(project, from, to, TRIGGER_MANUAL);
    }

    /**
     * 重建单项目：区间全量 + 日快照 {@code [from, to]}（含首尾月）。
     *
     * @param trigger 触发来源，仅用于指标标签（manual/nightly/hourly/archive）
     */
    public RebuildOutcome rebuildProject(ProjectRef project, YearMonth from, YearMonth to,
            String trigger) {
        int calcVersion = repository.currentCalcVersion();
        return run(project, calcVersion, trigger,
                () -> dailySnapshotService.rebuildRange(project.id(), from, to, calcVersion));
    }

    /**
     * 刷新单项目（默认按手动触发计时）。
     */
    public RebuildOutcome refreshProject(ProjectRef project, LocalDate day) {
        return refreshProject(project, day, TRIGGER_HOURLY);
    }

    /**
     * 刷新单项目：区间全量 + 当日快照（每小时任务）。
     */
    public RebuildOutcome refreshProject(ProjectRef project, LocalDate day, String trigger) {
        int calcVersion = repository.currentCalcVersion();
        return run(project, calcVersion, trigger,
                () -> dailySnapshotService.upsertDay(project.id(), day, calcVersion));
    }

    private RebuildOutcome run(ProjectRef project, int calcVersion, String trigger,
            Runnable dailyAction) {
        long startedNanos = System.nanoTime();
        Timer.Sample sample = metrics.startTimer();
        boolean success = false;
        long logId = -1L;
        int intervalRows = 0;
        try {
            logId = repository.startRebuildLog(project.id(), calcVersion);
            intervalRows = intervalRebuildService.rebuildProject(project.id(), calcVersion);
            dailyAction.run();
            long durationMs = elapsedMs(startedNanos);
            repository.finishRebuildOk(logId, intervalRows);
            success = true;
            log.info("stats rebuild OK project={} intervalRows={} durationMs={}",
                    project.key(), intervalRows, durationMs);
            return new RebuildOutcome(project.key(), project.name(), intervalRows, durationMs,
                    true, null);
        } catch (RuntimeException ex) {
            long durationMs = elapsedMs(startedNanos);
            String summary = summarize(ex);
            if (logId > 0) {
                try {
                    repository.finishRebuildFailed(logId, intervalRows, summary);
                } catch (RuntimeException logEx) {
                    ex.addSuppressed(logEx);
                }
            }
            log.error("stats rebuild FAILED project={} intervalRows={} durationMs={}",
                    project.key(), intervalRows, durationMs, ex);
            throw new StatsRebuildFailure(new RebuildOutcome(project.key(), project.name(),
                    intervalRows, durationMs, false, summary), ex);
        } finally {
            metrics.recordRebuild(sample, trigger, success);
        }
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    private static String summarize(Throwable ex) {
        String message = ex.getMessage();
        return ex.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}