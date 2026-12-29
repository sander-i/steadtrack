package com.steadtrack.ai.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiRuntimeSettings;
import com.steadtrack.ai.service.AiScheduleService;
import com.steadtrack.ai.service.AiScheduleService.ScheduleWindowResult;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class AiCronSchedulerTest {

    private final AiProperties properties = new AiProperties();
    private final AiScheduleService service = mock(AiScheduleService.class);
    private final AiRepository repository = mock(AiRepository.class);
    private final AiRuntimeSettings runtimeSettings = new AiRuntimeSettings(properties, repository);
    private final AiCronScheduler scheduler =
            new AiCronScheduler(properties, service, runtimeSettings);

    @Test
    void disabledFeaturesReturnZeroAndClearCursorWithoutScanning() {
        scheduler.clock = () -> Instant.parse("2026-01-01T00:00:00Z");
        assertThat(scheduler.runTick()).isEqualTo(ScheduleWindowResult.ZERO);
        verify(service, never()).runWindow(any(), any());
        assertThat(scheduler.cursor()).isNull();

        properties.setEnabled(true);
        properties.setScheduleEnabled(false);
        assertThat(scheduler.runTick()).isEqualTo(ScheduleWindowResult.ZERO);
        verify(service, never()).runWindow(any(), any());
        assertThat(scheduler.cursor()).isNull();
    }

    @Test
    void firstTickScansCurrentSecondAndSameSecondTickDoesNotRescan() {
        properties.setEnabled(true);
        Instant fixed = Instant.parse("2026-01-01T00:00:00.987Z");
        Instant truncated = Instant.parse("2026-01-01T00:00:00Z");
        scheduler.clock = () -> fixed;
        when(service.runWindow(any(Instant.class), any(Instant.class)))
                .thenReturn(new ScheduleWindowResult(1, 2, 3, 0));

        ScheduleWindowResult result = scheduler.runTick();
        assertThat(result).isEqualTo(new ScheduleWindowResult(1, 2, 3, 0));
        verify(service).runWindow(truncated, truncated);
        assertThat(scheduler.cursor()).isEqualTo(truncated);

        assertThat(scheduler.runTick()).isEqualTo(ScheduleWindowResult.ZERO);
        verify(service, times(1)).runWindow(any(), any());
        assertThat(scheduler.cursor()).isEqualTo(truncated);
    }

    @Test
    void nextTickScansFromCursorPlusOneSecond() {
        properties.setEnabled(true);
        Instant first = Instant.parse("2026-01-01T00:00:00Z");
        Instant next = Instant.parse("2026-01-01T00:00:04Z");
        scheduler.clock = () -> first;
        when(service.runWindow(any(Instant.class), any(Instant.class)))
                .thenReturn(ScheduleWindowResult.ZERO);
        scheduler.runTick();

        scheduler.clock = () -> next;
        when(service.runWindow(any(Instant.class), any(Instant.class)))
                .thenReturn(new ScheduleWindowResult(0, 1, 0, 0));
        ScheduleWindowResult result = scheduler.runTick();

        assertThat(result.triggered()).isEqualTo(1);
        verify(service).runWindow(Instant.parse("2026-01-01T00:00:01Z"), next);
        assertThat(scheduler.cursor()).isEqualTo(next);
    }

    @Test
    void clockRollbackDoesNotScanOldWindow() {
        properties.setEnabled(true);
        scheduler.clock = () -> Instant.parse("2026-01-01T00:00:10Z");
        when(service.runWindow(any(Instant.class), any(Instant.class)))
                .thenReturn(new ScheduleWindowResult(1, 1, 0, 0));
        scheduler.runTick();

        scheduler.clock = () -> Instant.parse("2026-01-01T00:00:05Z");
        assertThat(scheduler.runTick()).isEqualTo(ScheduleWindowResult.ZERO);
        verify(service, times(1)).runWindow(any(), any());
        assertThat(scheduler.cursor()).isEqualTo(Instant.parse("2026-01-01T00:00:05Z"));
    }

    @Test
    void tickHonorsConfiguredRuntimeScheduleTickInterval() {
        properties.setEnabled(true);
        GlobalConfig config = new GlobalConfig(1L, GlobalConfig.defaults().stages(), true, true,
                1, 7200, 2, GlobalConfig.defaults().precheckRules(), false, "0 0 2 * * *",
                GlobalConfig.defaults().defaultStage(), "NEW_FEATURE_LOW_RISK", 1L, 1L, null,
                new RuntimeConfig(null, null, null, null, null, true, 5000L, null));
        when(repository.findGlobalConfig()).thenReturn(config);
        Instant first = Instant.parse("2026-01-01T00:00:00Z");
        scheduler.clock = () -> first;
        when(service.runWindow(any(Instant.class), any(Instant.class)))
                .thenReturn(new ScheduleWindowResult(0, 0, 0, 0));

        scheduler.tick();
        scheduler.clock = () -> first.plusMillis(4000);
        scheduler.tick();
        verify(service, times(1)).runWindow(any(), any());

        scheduler.clock = () -> first.plusMillis(5000);
        scheduler.tick();
        verify(service, times(2)).runWindow(any(), any());
    }

    @Test
    void failedScanKeepsCursorForRetryOnNextTick() {
        properties.setEnabled(true);
        Instant fixed = Instant.parse("2026-01-01T00:00:05Z");
        scheduler.clock = () -> fixed;
        when(service.runWindow(any(Instant.class), any(Instant.class)))
                .thenThrow(new IllegalStateException("boom"));
        scheduler.tick();
        assertThat(scheduler.cursor()).isNull();

        when(service.runWindow(any(Instant.class), any(Instant.class)))
                .thenReturn(new ScheduleWindowResult(1, 0, 0, 0));
        scheduler.tick();
        verify(service, times(2)).runWindow(fixed, fixed);
        assertThat(scheduler.cursor()).isEqualTo(fixed);
    }
}
