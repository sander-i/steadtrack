package com.steadtrack.stats.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/**
 * 完成率/普通比率的计算与上限（FR-STAT-03 / D-10）。
 */
class StatsMetricsTest {

    @Test
    void doneRateRoundsToFourDecimals() {
        assertThat(StatsMetrics.doneRate(15, 32)).isEqualByComparingTo(new BigDecimal("0.4688"));
        assertThat(StatsMetrics.doneRate(1, 1)).isEqualByComparingTo(new BigDecimal("1.0000"));
    }

    @Test
    void doneRateCapsAtOne() {
        assertThat(StatsMetrics.doneRate(5, 4)).isEqualByComparingTo(new BigDecimal("1.0000"));
    }

    @Test
    void doneRateIsNullWhenDenominatorIsZero() {
        assertThat(StatsMetrics.doneRate(3, 0)).isNull();
        assertThat(StatsMetrics.doneRate(0, 0)).isNull();
        assertThat(StatsMetrics.doneRate(0, -1)).isNull();
    }

    @Test
    void rateIsNullWhenDenominatorIsZero() {
        assertThat(StatsMetrics.rate(0, 0)).isNull();
        assertThat(StatsMetrics.rate(7, 60)).isEqualByComparingTo(new BigDecimal("0.1167"));
    }
}