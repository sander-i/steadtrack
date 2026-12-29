package com.steadtrack.stats.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BadRequestException;
import java.time.YearMonth;
import org.junit.jupiter.api.Test;

/**
 * 统计日期/年份参数解析与校验（5001/5002）。
 */
class StatsPeriodParserTest {

    @Test
    void parsesValidMonths() {
        assertThat(StatsPeriodParser.requireMonth("2026-01", "from"))
                .isEqualTo(YearMonth.of(2026, 1));
        assertThat(StatsPeriodParser.requireMonth(" 2026-12 ", "to"))
                .isEqualTo(YearMonth.of(2026, 12));
    }

    @Test
    void rejectsMissingOrMalformedMonthsWith5001() {
        assertCode(() -> StatsPeriodParser.requireMonth(null, "from"), 5001);
        assertCode(() -> StatsPeriodParser.requireMonth(" ", "from"), 5001);
        assertCode(() -> StatsPeriodParser.requireMonth("2026-13", "from"), 5001);
        assertCode(() -> StatsPeriodParser.requireMonth("2026-1", "from"), 5001);
        assertCode(() -> StatsPeriodParser.requireMonth("abc", "from"), 5001);
    }

    @Test
    void validatesRangeOrderAndSpan() {
        StatsPeriodParser.requireRange(YearMonth.of(2026, 1), YearMonth.of(2026, 12));
        StatsPeriodParser.requireRange(YearMonth.of(2026, 1), YearMonth.of(2028, 12));

        assertCode(() -> StatsPeriodParser.requireRange(YearMonth.of(2026, 2),
                YearMonth.of(2026, 1)), 5001);
        assertCode(() -> StatsPeriodParser.requireRange(YearMonth.of(2026, 1),
                YearMonth.of(2029, 1)), 5001);
    }

    @Test
    void parsesYearsAndEnforcesBounds() {
        assertThat(StatsPeriodParser.requireYear("2026")).isEqualTo(2026);
        assertThat(StatsPeriodParser.requireYear("2000")).isEqualTo(2000);
        assertThat(StatsPeriodParser.requireYear("2100")).isEqualTo(2100);

        assertCode(() -> StatsPeriodParser.requireYear(null), 5001);
        assertCode(() -> StatsPeriodParser.requireYear("abc"), 5001);
        assertCode(() -> StatsPeriodParser.requireYear("1999"), 5002);
        assertCode(() -> StatsPeriodParser.requireYear("2101"), 5002);
    }

    @Test
    void optionalMonthAndDefaultYearForExport() {
        assertThat(StatsPeriodParser.optionalMonth(null)).isNull();
        assertThat(StatsPeriodParser.optionalMonth(" ")).isNull();
        assertThat(StatsPeriodParser.optionalMonth("2026-12")).isEqualTo(YearMonth.of(2026, 12));
        assertCode(() -> StatsPeriodParser.optionalMonth("2026-13"), 5001);

        assertThat(StatsPeriodParser.yearOrDefault(null)).isEqualTo(
                java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).getYear());
        assertThat(StatsPeriodParser.yearOrDefault("2026")).isEqualTo(2026);
        assertCode(() -> StatsPeriodParser.yearOrDefault("1999"), 5002);
    }

    private static void assertCode(Runnable action, int expectedCode) {
        assertThatThrownBy(action::run)
                .isInstanceOf(BadRequestException.class)
                .extracting(ex -> ((BadRequestException) ex).getErrorCode())
                .isEqualTo(expectedCode == 5001
                        ? ErrorCode.STATS_RANGE_INVALID
                        : ErrorCode.STATS_YEAR_OUT_OF_RANGE);
    }
}