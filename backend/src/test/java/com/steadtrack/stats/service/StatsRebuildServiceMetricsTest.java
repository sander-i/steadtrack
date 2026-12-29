package com.steadtrack.stats.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.repository.StatsRebuildRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.YearMonth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 重建指标：成功/失败都记 timer，失败额外记 counter（P6 可观测）。
 */
class StatsRebuildServiceMetricsTest {

    private SimpleMeterRegistry registry;
    private StatsRebuildRepository repository;
    private IntervalRebuildService intervalService;
    private DailySnapshotService dailyService;
    private StatsRebuildService service;

    private final ProjectRef project = new ProjectRef(1L, "PAY", "支付", "ACTIVE");
    private final YearMonth from = YearMonth.of(2026, 1);
    private final YearMonth to = YearMonth.of(2026, 12);

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        repository = mock(StatsRebuildRepository.class);
        intervalService = mock(IntervalRebuildService.class);
        dailyService = mock(DailySnapshotService.class);
        service = new StatsRebuildService(repository, intervalService, dailyService,
                new SteadTrackMetrics(registry));
        when(repository.currentCalcVersion()).thenReturn(1);
        when(repository.startRebuildLog(anyLong(), anyInt())).thenReturn(10L);
    }

    @Test
    void successRecordsTimerWithoutFailureCounter() {
        when(intervalService.rebuildProject(1L, 1)).thenReturn(3);
        when(dailyService.rebuildRange(1L, from, to, 1)).thenReturn(36);

        RebuildOutcome outcome = service.rebuildProject(project, from, to,
                StatsRebuildService.TRIGGER_NIGHTLY);

        assertThat(outcome.success()).isTrue();
        assertThat(registry.get(SteadTrackMetrics.STATS_REBUILD)
                .tag("trigger", "nightly").timer().count()).isEqualTo(1L);
        assertThat(registry.find(SteadTrackMetrics.STATS_REBUILD_FAILURE)
                .tag("trigger", "nightly").counter()).isNull();
        verify(repository).finishRebuildOk(10L, 3);
    }

    @Test
    void failureRecordsTimerAndFailureCounter() {
        when(intervalService.rebuildProject(1L, 1))
                .thenThrow(new IllegalStateException("boom"));

        assertThatThrownBy(() -> service.rebuildProject(project, from, to,
                StatsRebuildService.TRIGGER_HOURLY))
                .isInstanceOf(StatsRebuildFailure.class);

        assertThat(registry.get(SteadTrackMetrics.STATS_REBUILD)
                .tag("trigger", "hourly").timer().count()).isEqualTo(1L);
        assertThat(registry.get(SteadTrackMetrics.STATS_REBUILD_FAILURE)
                .tag("trigger", "hourly").counter().count()).isEqualTo(1.0);
        verify(repository).finishRebuildFailed(10L, 0, "IllegalStateException: boom");
    }

    @Test
    void failureBeforeAuditStillCountsAndSkipsFinish() {
        when(repository.startRebuildLog(anyLong(), anyInt()))
                .thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.rebuildProject(project, from, to,
                StatsRebuildService.TRIGGER_MANUAL))
                .isInstanceOf(StatsRebuildFailure.class);

        assertThat(registry.get(SteadTrackMetrics.STATS_REBUILD)
                .tag("trigger", "manual").timer().count()).isEqualTo(1L);
        assertThat(registry.get(SteadTrackMetrics.STATS_REBUILD_FAILURE)
                .tag("trigger", "manual").counter().count()).isEqualTo(1.0);
        verify(repository, never()).finishRebuildFailed(anyLong(), anyInt(),
                org.mockito.ArgumentMatchers.anyString());
    }
}