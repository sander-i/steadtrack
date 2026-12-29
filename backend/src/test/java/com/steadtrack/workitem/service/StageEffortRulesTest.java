package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.workitem.domain.StageEffortAssignmentRow;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 阶段工时纯规则单测：缓冲 20% 边界、成对校验、上限/小数位、秒换算小时、
 * 开发含自测去重汇总。
 */
class StageEffortRulesTest {

    // ------------------------------------------------------------------
    // 缓冲与预估校验
    // ------------------------------------------------------------------

    @Test
    void bufferAtTwentyPercentBoundaryIsValid() {
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("10"), new BigDecimal("2"))).isNull();
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("4"), new BigDecimal("0.8"))).isNull();
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("0.05"), new BigDecimal("0.01"))).isNull();
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("10.00"), new BigDecimal("2.0000"))).isNull();
    }

    @Test
    void bufferBelowTwentyPercentIsInvalid() {
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("10"), new BigDecimal("1.99")))
                .contains("20%");
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("4"), new BigDecimal("0.79")))
                .contains("20%");
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("100"), new BigDecimal("19.99")))
                .contains("20%");
    }

    @Test
    void baseAndBufferMustBePaired() {
        assertThat(StageEffortService.estimateInvalidReason(new BigDecimal("4"), null))
                .contains("同时填写");
        assertThat(StageEffortService.estimateInvalidReason(null, new BigDecimal("1")))
                .contains("同时填写");
        assertThat(StageEffortService.estimateInvalidReason(null, null))
                .contains("同时填写");
    }

    @Test
    void estimateValuesMustBePositiveAndAtMostTwoDecimals() {
        assertThat(StageEffortService.estimateInvalidReason(
                BigDecimal.ZERO, new BigDecimal("1"))).contains("大于 0");
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("-1"), new BigDecimal("1"))).contains("大于 0");
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("4"), new BigDecimal("1.234"))).contains("2 位小数");
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("4.001"), new BigDecimal("1"))).contains("2 位小数");
        // 尾随 0 不算超过 2 位
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("4.000"), new BigDecimal("1.000"))).isNull();
    }

    @Test
    void singleAndTotalMustNotExceedMax() {
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("9999.99"), new BigDecimal("2000"))).isNotNull();
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("10000"), new BigDecimal("2000"))).contains("9999.99");
        // 合计恰好 9999.99 合法
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("8000"), new BigDecimal("1999.99"))).isNull();
        // 合计 10000 非法（即使单项都合法）
        assertThat(StageEffortService.estimateInvalidReason(
                new BigDecimal("8000"), new BigDecimal("2000"))).contains("总预估");
    }

    @Test
    void hasAtMostTwoDecimalsHandlesTrailingZeros() {
        assertThat(StageEffortService.hasAtMostTwoDecimals(new BigDecimal("1.2300"))).isTrue();
        assertThat(StageEffortService.hasAtMostTwoDecimals(new BigDecimal("1.234"))).isFalse();
        assertThat(StageEffortService.hasAtMostTwoDecimals(new BigDecimal("1E+2"))).isTrue();
    }

    // ------------------------------------------------------------------
    // 秒 → 小时（2 位小数 HALF_UP）
    // ------------------------------------------------------------------

    @Test
    void secondsToHoursRoundsHalfUpToTwoDecimals() {
        assertThat(StageEffortService.secondsToHours(0))
                .isEqualByComparingTo("0.00");
        assertThat(StageEffortService.secondsToHours(3600))
                .isEqualByComparingTo("1.00");
        assertThat(StageEffortService.secondsToHours(5400))
                .isEqualByComparingTo("1.50");
        assertThat(StageEffortService.secondsToHours(18))
                .isEqualByComparingTo("0.01");
        assertThat(StageEffortService.secondsToHours(17))
                .isEqualByComparingTo("0.00");
        assertThat(StageEffortService.secondsToHours(6500))
                .isEqualByComparingTo("1.81");
        assertThat(StageEffortService.secondsToHours(35_999_964L))
                .isEqualByComparingTo("9999.99");
    }

    // ------------------------------------------------------------------
    // 开发含自测汇总：自测不重复计入
    // ------------------------------------------------------------------

    @Test
    void requirementTotalIncludesSelfTestOnlyThroughDevelopment() {
        List<StageEffortAssignmentRow> rows = new ArrayList<>();
        rows.add(row("REQUIREMENT_REVIEW", "HUMAN", "2.00", "1.00"));
        rows.add(row("REQUIREMENT_ANALYSIS", "HUMAN", "1.00", null));
        rows.add(row("DEVELOPMENT", "HUMAN", "8.00", "7.00"));
        rows.add(row("DEVELOPMENT", "AI", "2.50", "1.80"));
        rows.add(row("SELF_TEST", "HUMAN", "2.00", "1.50"));
        rows.add(row("INTEGRATION_TEST", "HUMAN", "1.50", "0.50"));
        rows.add(row("QUALITY_CHECK", "AI", "1.00", null));
        rows.add(row("PRODUCT_ACCEPTANCE", "HUMAN", null, "0.25"));

        BigDecimal total = StageEffortService.computeRequirementTotal(rows);

        // 2 + 1 + 8 + 2.5 + 2 + 1.5 + 1 = 18；自测 2 只经开发统计计入一次
        assertThat(total).isEqualByComparingTo("18.00");
        assertThat(rows.stream()
                .filter(r -> "SELF_TEST".equals(r.getStage()))
                .map(StageEffortAssignmentRow::getEstimatedHours)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("2.00");
    }

    @Test
    void requirementTotalIsNullWhenNoValidEstimate() {
        List<StageEffortAssignmentRow> rows = List.of(
                row("DEVELOPMENT", "HUMAN", null, "1.00"),
                row("SELF_TEST", "HUMAN", null, null));
        assertThat(StageEffortService.computeRequirementTotal(rows)).isNull();
        assertThat(StageEffortService.computeRequirementTotal(List.of())).isNull();
    }

    private static StageEffortAssignmentRow row(String stage, String type,
            String estimated, String actual) {
        StageEffortAssignmentRow row = new StageEffortAssignmentRow();
        row.setStage(stage);
        row.setAssigneeType(type);
        row.setUserId("HUMAN".equals(type) ? 2L : null);
        row.setEstimatedHours(estimated == null ? null : new BigDecimal(estimated));
        row.setActualHours(actual == null ? null : new BigDecimal(actual));
        return row;
    }
}
