package com.steadtrack.stats;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.common.metrics.SteadTrackMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.YearMonth;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * P6 可观测：登录失败、HTTP 409、统计重建/导出的 Micrometer 指标与 actuator 暴露。
 *
 * <p>指标在同一 Spring 上下文内累积，断言一律用增量（before/after）。</p>
 */
class StatsObservabilityIT extends StatsTestSupport {

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void loginFailureCounterIncrements() {
        String username = uniqueUsername();
        createUser(username);

        double before = counter(SteadTrackMetrics.LOGIN_FAILURE, "reason", "bad_credentials");
        ResponseEntity<String> response = login(username, "wrong-password");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(response).path("code").asInt()).isEqualTo(2001);

        assertThat(counter(SteadTrackMetrics.LOGIN_FAILURE, "reason", "bad_credentials"))
                .isEqualTo(before + 1.0);
    }

    @Test
    void conflictCounterIncrementsOn409() {
        String key = nextKey();
        createProject(key);

        double before = counter(SteadTrackMetrics.HTTP_CONFLICT, "code", "3002");
        ResponseEntity<String> duplicate = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(Map.of("key", key, "name", "重复项目"), adminToken()));
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(duplicate).path("code").asInt()).isEqualTo(3002);

        assertThat(counter(SteadTrackMetrics.HTTP_CONFLICT, "code", "3002"))
                .isEqualTo(before + 1.0);
    }

    @Test
    void rebuildAndExportTimersIncrement() {
        String key = nextKey();
        createProject(key);

        double rebuildsBefore = timerCount(SteadTrackMetrics.STATS_REBUILD, "manual");
        statsRebuildService.rebuildProject(projectRef(key), YearMonth.of(2026, 12),
                YearMonth.of(2026, 12));
        assertThat(timerCount(SteadTrackMetrics.STATS_REBUILD, "manual"))
                .isEqualTo(rebuildsBefore + 1.0);

        double exportBefore = exportTimerCount("monthly", "ok");
        ResponseEntity<String> exported = exchange("/api/v1/stats/export?type=monthly&project="
                + key + "&year=2026", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(exported.getStatusCode()).as(exported.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(exportTimerCount("monthly", "ok")).isEqualTo(exportBefore + 1.0);
    }

    @Test
    void actuatorMetricsEndpointIsExposedToAuthenticatedCallers() {
        // 先制造一个指标，确保 /actuator/metrics 列表里能找到前缀。
        login(uniqueUsername(), "wrong-password");

        ResponseEntity<String> response = exchange("/actuator/metrics",
                HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("steadtrack.auth.login.failure");

        ResponseEntity<String> single = exchange(
                "/actuator/metrics/steadtrack.auth.login.failure",
                HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(single.getStatusCode()).as(single.getBody()).isEqualTo(HttpStatus.OK);
    }

    private double counter(String name, String tagKey, String tagValue) {
        Counter counter = meterRegistry.find(name).tag(tagKey, tagValue).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private double timerCount(String name, String trigger) {
        Timer timer = meterRegistry.find(name).tag("trigger", trigger).timer();
        return timer == null ? 0.0 : timer.count();
    }

    private double exportTimerCount(String type, String result) {
        Timer timer = meterRegistry.find(SteadTrackMetrics.STATS_EXPORT)
                .tag("type", type).tag("result", result).timer();
        return timer == null ? 0.0 : timer.count();
    }
}