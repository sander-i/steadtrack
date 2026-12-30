package com.steadtrack.stats.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.dto.WorklogStatsResponse;
import com.steadtrack.stats.repository.StatsQueryRepository;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogMonthRow;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogProjectRow;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogTotalsRow;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogUserRow;
import com.steadtrack.stats.service.StatsAccessService.StatsScope;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 工时统计服务层（STEADTRACK-25）：补 0、份额、排序、预估偏差与参数校验。
 */
class StatsQueryServiceWorklogTest {

    private static final SteadTrackPrincipal ADMIN = new SteadTrackPrincipal(1L, "admin", true);

    private StatsAccessService access;
    private StatsQueryRepository repository;
    private StatsQueryService service;

    @BeforeEach
    void setUp() {
        access = mock(StatsAccessService.class);
        repository = mock(StatsQueryRepository.class);
        service = new StatsQueryService(access, repository);
    }

    @Test
    void buildsZeroFilledMonthsAndSortedBreakdowns() {
        when(access.resolve(eq("PAY"), any())).thenReturn(new StatsScope("PAY",
                List.of(new ProjectRef(10L, "PAY", "支付", "ACTIVE"))));
        when(repository.currentCalcVersion()).thenReturn(3);
        when(repository.worklogTotals(any(), eq(LocalDate.of(2026, 1, 1)),
                eq(LocalDate.of(2027, 1, 1)))).thenReturn(new WorklogTotalsRow(
                new BigDecimal("10.00"), 4L, 2L, 2L, new BigDecimal("8.00"), 2L));
        when(repository.worklogByMonth(any(), any(), any())).thenReturn(List.of(
                new WorklogMonthRow("2026-01", new BigDecimal("2.50"), 1L, 1L, 1L),
                new WorklogMonthRow("2026-03", new BigDecimal("7.50"), 3L, 2L, 2L)));
        when(repository.worklogByUser(any(), any(), any())).thenReturn(List.of(
                new WorklogUserRow(2L, "小李", new BigDecimal("3.00"), 1L, 1L),
                new WorklogUserRow(1L, "admin", new BigDecimal("7.00"), 3L, 2L)));
        when(repository.worklogByProject(any(), any(), any())).thenReturn(List.of(
                new WorklogProjectRow(10L, new BigDecimal("10.00"), 4L, 2L, 2L)));

        WorklogStatsResponse response = service.worklogs("PAY", "2026", ADMIN);

        assertThat(response.projectKey()).isEqualTo("PAY");
        assertThat(response.year()).isEqualTo(2026);
        assertThat(response.calcVersion()).isEqualTo(3);
        assertThat(response.totals().totalHours()).isEqualByComparingTo("10.00");
        assertThat(response.totals().worklogCount()).isEqualTo(4L);
        assertThat(response.totals().itemCount()).isEqualTo(2L);
        assertThat(response.totals().userCount()).isEqualTo(2L);
        assertThat(response.totals().estimatedItemCount()).isEqualTo(2L);
        assertThat(response.totals().estimateHours()).isEqualByComparingTo("8.00");
        assertThat(response.totals().estimateVarianceHours()).isEqualByComparingTo("2.00");
        assertThat(response.totals().estimateVarianceRate()).isEqualByComparingTo("0.2500");

        assertThat(response.months()).hasSize(12);
        assertThat(response.months().get(0).month()).isEqualTo("2026-01");
        assertThat(response.months().get(0).hours()).isEqualByComparingTo("2.50");
        assertThat(response.months().get(1).hours()).isEqualByComparingTo("0.00");
        assertThat(response.months().get(2).hours()).isEqualByComparingTo("7.50");

        assertThat(response.byUser()).hasSize(2);
        assertThat(response.byUser().get(0).userId()).isEqualTo(1L);
        assertThat(response.byUser().get(0).share()).isEqualByComparingTo("0.7000");
        assertThat(response.byUser().get(1).userId()).isEqualTo(2L);
        assertThat(response.byUser().get(1).share()).isEqualByComparingTo("0.3000");

        assertThat(response.byProject()).hasSize(1);
        assertThat(response.byProject().get(0).projectKey()).isEqualTo("PAY");
        assertThat(response.byProject().get(0).share()).isEqualByComparingTo("1.0000");
    }

    @Test
    void emptyScopeReturnsZeroTotalsWithoutQueryingWorklogRows() {
        when(access.resolve(eq(null), any())).thenReturn(new StatsScope(null, List.of()));
        when(repository.currentCalcVersion()).thenReturn(1);
        when(repository.worklogTotals(any(), any(), any())).thenReturn(new WorklogTotalsRow(
                BigDecimal.ZERO, 0L, 0L, 0L, BigDecimal.ZERO, 0L));

        WorklogStatsResponse response = service.worklogs(null, "2026", ADMIN);

        assertThat(response.projectKey()).isNull();
        assertThat(response.totals().totalHours()).isEqualByComparingTo("0.00");
        assertThat(response.totals().estimateVarianceHours()).isNull();
        assertThat(response.totals().estimateVarianceRate()).isNull();
        assertThat(response.months()).hasSize(12);
        assertThat(response.months()).allSatisfy(month -> {
            assertThat(month.hours()).isEqualByComparingTo("0.00");
            assertThat(month.worklogCount()).isZero();
        });
        assertThat(response.byUser()).isEmpty();
        assertThat(response.byProject()).isEmpty();
    }

    @Test
    void withoutEstimatesVarianceIsNull() {
        when(access.resolve(eq("PAY"), any())).thenReturn(new StatsScope("PAY",
                List.of(new ProjectRef(10L, "PAY", "支付", "ACTIVE"))));
        when(repository.currentCalcVersion()).thenReturn(1);
        when(repository.worklogTotals(any(), any(), any())).thenReturn(new WorklogTotalsRow(
                new BigDecimal("4.00"), 1L, 1L, 1L, BigDecimal.ZERO, 0L));

        WorklogStatsResponse response = service.worklogs("PAY", "2026", ADMIN);

        assertThat(response.totals().estimateHours()).isEqualByComparingTo("0.00");
        assertThat(response.totals().estimateVarianceHours()).isNull();
        assertThat(response.totals().estimateVarianceRate()).isNull();
    }

    @Test
    void rejectsInvalidOrMissingYearBeforeResolvingScope() {
        assertThatThrownBy(() -> service.worklogs("PAY", null, ADMIN))
                .isInstanceOf(BadRequestException.class)
                .extracting(ex -> ((BadRequestException) ex).getErrorCode())
                .isEqualTo(ErrorCode.STATS_RANGE_INVALID);
        assertThatThrownBy(() -> service.worklogs("PAY", "abc", ADMIN))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> service.worklogs("PAY", "1999", ADMIN))
                .isInstanceOf(BadRequestException.class)
                .extracting(ex -> ((BadRequestException) ex).getErrorCode())
                .isEqualTo(ErrorCode.STATS_YEAR_OUT_OF_RANGE);
        verify(access, never()).resolve(any(), any());
    }
}
