// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.dto.AnnualStatsResponse;
import com.steadtrack.stats.dto.AnnualTotals;
import com.steadtrack.stats.dto.CycleStatsResponse;
import com.steadtrack.stats.dto.CycleSummary;
import com.steadtrack.stats.dto.MonthStats;
import com.steadtrack.stats.dto.MonthlyStatsResponse;
import com.steadtrack.stats.dto.MonthlyTotals;
import com.steadtrack.stats.dto.OverdueProject;
import com.steadtrack.stats.dto.OverdueStatsResponse;
import com.steadtrack.stats.dto.OverdueType;
import com.steadtrack.stats.dto.ReopenStats;
import com.steadtrack.stats.dto.TypeCycle;
import com.steadtrack.stats.dto.WorklogMonthStats;
import com.steadtrack.stats.dto.WorklogProjectStats;
import com.steadtrack.stats.dto.WorklogStatsResponse;
import com.steadtrack.stats.dto.WorklogTotals;
import com.steadtrack.stats.dto.WorklogUserStats;
import com.steadtrack.stats.dto.YearStats;
import com.steadtrack.stats.repository.StatsQueryRepository;
import com.steadtrack.stats.repository.StatsQueryRepository.CycleRow;
import com.steadtrack.stats.repository.StatsQueryRepository.MonthCountRow;
import com.steadtrack.stats.repository.StatsQueryRepository.MonthMedianRow;
import com.steadtrack.stats.repository.StatsQueryRepository.MonthlyTypeRow;
import com.steadtrack.stats.repository.StatsQueryRepository.OverdueRow;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogMonthRow;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogProjectRow;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogTotalsRow;
import com.steadtrack.stats.repository.StatsQueryRepository.WorklogUserRow;
import com.steadtrack.stats.repository.StatsQueryRepository.YearTypeRow;
import com.steadtrack.stats.service.StatsAccessService.StatsScope;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 统计报表查询（FR-STAT-01 ~ 08）。
 *
 * <p>月度/年度汇总读 {@code stat_daily}；完成率分子、周期中位数等按统计窗口从
 * {@code fact_state_interval} 现算（ADR-14 / D-03 / D-04）。</p>
 */
@Service
public class StatsQueryService {

    static final List<String> TYPES = List.of("REQUIREMENT", "BUG", "TASK");
    private static final int MONTHS_PER_YEAR = 12;
    private static final int RECENT_YEARS = 5;

    private final StatsAccessService accessService;
    private final StatsQueryRepository repository;

    public StatsQueryService(StatsAccessService accessService, StatsQueryRepository repository) {
        this.accessService = accessService;
        this.repository = repository;
    }

    // ------------------------------------------------------------------
    // 月度
    // ------------------------------------------------------------------

    /**
     * 月度报表：区间内每个自然月都返回（无数据补 0）。
     */
    public MonthlyStatsResponse monthly(String projectKey, String fromRaw, String toRaw,
            SteadTrackPrincipal principal) {
        YearMonth from = StatsPeriodParser.requireMonth(fromRaw, "from");
        YearMonth to = StatsPeriodParser.requireMonth(toRaw, "to");
        StatsPeriodParser.requireRange(from, to);
        StatsScope scope = accessService.resolve(projectKey, principal);
        List<Long> ids = scope.projectIds();
        int calcVersion = repository.currentCalcVersion();

        Map<String, long[]> agg = new LinkedHashMap<>();
        Map<String, BigDecimal> cycleSums = new HashMap<>();
        Map<String, Map<String, Long>> doneByType = new HashMap<>();
        for (YearMonth m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            agg.put(m.toString(), new long[6]);
            cycleSums.put(m.toString(), BigDecimal.ZERO);
            doneByType.put(m.toString(), emptyTypeCounts());
        }

        for (MonthlyTypeRow row : repository.monthlyTypeTotals(ids, from.atDay(1),
                to.plusMonths(1).atDay(1))) {
            long[] values = agg.get(row.ym());
            if (values == null) {
                continue;
            }
            values[0] += row.newCnt();
            values[1] += row.doneCnt();
            values[2] += row.reopenCnt();
            values[3] += row.canceledCnt();
            values[4] += row.overdueCnt();
            values[5] += row.cycleCnt();
            cycleSums.merge(row.ym(), nullToZero(row.cycleSumHours()), BigDecimal::add);
            doneByType.get(row.ym()).merge(row.itemType(), row.doneCnt(), Long::sum);
        }

        Map<String, Long> doneItems = new HashMap<>();
        for (MonthCountRow row : repository.monthlyDoneItems(ids, monthStart(from),
                monthStart(to.plusMonths(1)))) {
            doneItems.put(row.ym(), row.cnt());
        }
        Map<String, BigDecimal> medians = new HashMap<>();
        for (MonthMedianRow row : repository.monthlyMedianCycle(ids, monthStart(from),
                monthStart(to.plusMonths(1)))) {
            medians.put(row.ym(), row.medianHours());
        }
        List<LocalDate> openingDates = new ArrayList<>();
        for (YearMonth m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            openingDates.add(m.minusMonths(1).atEndOfMonth());
        }
        Map<LocalDate, Long> openings = repository.openingCounts(ids, openingDates);

        List<MonthStats> months = new ArrayList<>();
        long totalNew = 0;
        long totalDone = 0;
        for (YearMonth m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            String key = m.toString();
            long[] values = agg.get(key);
            int newCnt = (int) values[0];
            int doneCnt = (int) values[1];
            int openingCnt = (int) (long) openings.getOrDefault(m.minusMonths(1).atEndOfMonth(),
                    0L);
            int doneItemCnt = (int) (long) doneItems.getOrDefault(key, 0L);
            BigDecimal avg = values[5] == 0 ? null
                    : cycleSums.get(key).divide(BigDecimal.valueOf(values[5]), 2,
                            RoundingMode.HALF_UP);
            months.add(new MonthStats(key, toTypeMap(doneByType.get(key)), newCnt, doneCnt,
                    doneItemCnt, openingCnt,
                    StatsMetrics.doneRate(doneItemCnt, (long) openingCnt + newCnt),
                    (int) values[2], (int) values[3], avg, medians.get(key), (int) values[4]));
            totalNew += newCnt;
            totalDone += doneCnt;
        }
        int totalDoneItems = (int) repository.countDoneItems(ids, monthStart(from),
                monthStart(to.plusMonths(1)));
        return new MonthlyStatsResponse(scope.projectKey(), from.toString(), to.toString(),
                calcVersion, List.copyOf(months),
                new MonthlyTotals((int) totalNew, (int) totalDone, totalDoneItems));
    }

    // ------------------------------------------------------------------
    // 年度
    // ------------------------------------------------------------------

    /**
     * 年度报表：固定 year-4..year 共 5 年，无数据补 0；年度 = 12 个月之和。
     */
    public AnnualStatsResponse annual(String projectKey, String yearRaw,
            SteadTrackPrincipal principal) {
        int year = StatsPeriodParser.requireYear(yearRaw);
        StatsScope scope = accessService.resolve(projectKey, principal);
        List<Long> ids = scope.projectIds();
        int calcVersion = repository.currentCalcVersion();
        int firstYear = year - RECENT_YEARS + 1;

        Map<Integer, long[]> perYear = new LinkedHashMap<>();
        Map<Integer, Map<String, Long>> typeCounts = new HashMap<>();
        for (int y = firstYear; y <= year; y++) {
            perYear.put(y, new long[2]);
            typeCounts.put(y, emptyTypeCounts());
        }
        for (YearTypeRow row : repository.annualTypeTotals(ids,
                LocalDate.of(firstYear, 1, 1), LocalDate.of(year + 1, 1, 1))) {
            long[] values = perYear.get(row.year());
            if (values == null) {
                continue;
            }
            values[0] += row.newCnt();
            values[1] += row.doneCnt();
            typeCounts.get(row.year()).merge(row.itemType(), row.doneCnt(), Long::sum);
        }

        List<YearStats> years = new ArrayList<>();
        for (int y = firstYear; y <= year; y++) {
            long[] values = perYear.get(y);
            years.add(new YearStats(y, (int) values[0], (int) values[1],
                    toTypeMap(typeCounts.get(y))));
        }

        long[] requested = perYear.get(year);
        int newCnt = (int) requested[0];
        int doneCnt = (int) requested[1];
        OffsetDateTime yearStart = monthStart(YearMonth.of(year, 1));
        OffsetDateTime yearEnd = monthStart(YearMonth.of(year + 1, 1));
        int doneItemCnt = (int) repository.countDoneItems(ids, yearStart, yearEnd);
        long opening = repository.openingCounts(ids,
                List.of(LocalDate.of(year - 1, MONTHS_PER_YEAR, 31))).values().stream()
                .mapToLong(Long::longValue).sum();
        BigDecimal doneRate = StatsMetrics.doneRate(doneItemCnt, opening + newCnt);
        return new AnnualStatsResponse(scope.projectKey(), year, calcVersion, List.copyOf(years),
                new AnnualTotals(year, newCnt, doneCnt, doneItemCnt, doneRate));
    }

    /**
     * 年度导出数据：在年度报表基础上补齐每年「去重完成数 / 完成率」。
     *
     * <p>年度接口只对请求年份计算 totals，导出需要最近 5 年每年一行；这里复用
     * 同一套 {@code fact_state_interval} 口径现算，保证与月度/年度接口一致。
     * 同时按导出契约校验 {@code EXPORT} 能力。</p>
     */
    public AnnualExport annualForExport(String projectKey, String yearRaw,
            SteadTrackPrincipal principal) {
        int year = StatsPeriodParser.yearOrDefault(yearRaw);
        AnnualStatsResponse response = annual(projectKey, String.valueOf(year), principal);
        StatsScope scope = accessService.resolveExport(projectKey, principal);
        List<Long> ids = scope.projectIds();
        List<AnnualExportRow> rows = new ArrayList<>(response.years().size());
        for (YearStats stats : response.years()) {
            int y = stats.year();
            long doneItems = repository.countDoneItems(ids,
                    monthStart(YearMonth.of(y, 1)), monthStart(YearMonth.of(y + 1, 1)));
            long opening = repository.openingCounts(ids,
                    List.of(LocalDate.of(y - 1, MONTHS_PER_YEAR, 31))).values().stream()
                    .mapToLong(Long::longValue).sum();
            rows.add(new AnnualExportRow(y, stats.newCnt(), stats.doneCnt(),
                    stats.doneByType(), doneItems,
                    StatsMetrics.doneRate(doneItems, opening + stats.newCnt())));
        }
        return new AnnualExport(response.projectKey(), response.year(), response.calcVersion(),
                List.copyOf(rows));
    }

    // ------------------------------------------------------------------
    // 周期 / 重开
    // ------------------------------------------------------------------

    /**
     * 类型周期（中位数 / P90）与重开统计。
     */
    public CycleStatsResponse cycle(String projectKey, String fromRaw, String toRaw,
            SteadTrackPrincipal principal) {
        YearMonth from = StatsPeriodParser.requireMonth(fromRaw, "from");
        YearMonth to = StatsPeriodParser.requireMonth(toRaw, "to");
        StatsPeriodParser.requireRange(from, to);
        StatsScope scope = accessService.resolve(projectKey, principal);
        List<Long> ids = scope.projectIds();
        int calcVersion = repository.currentCalcVersion();
        OffsetDateTime fromTs = monthStart(from);
        OffsetDateTime toTs = monthStart(to.plusMonths(1));

        CycleRow overallRow = null;
        Map<String, CycleRow> rowsByType = new HashMap<>();
        for (CycleRow row : repository.cycleStats(ids, fromTs, toTs)) {
            if (row.itemType() == null) {
                overallRow = row;
            } else {
                rowsByType.put(row.itemType(), row);
            }
        }
        List<TypeCycle> types = new ArrayList<>(TYPES.size());
        for (String type : TYPES) {
            CycleRow row = rowsByType.get(type);
            types.add(row == null
                    ? new TypeCycle(type, null, null, 0L)
                    : new TypeCycle(type, row.medianHours(), row.p90Hours(), row.cnt()));
        }
        CycleSummary overall = overallRow == null
                ? new CycleSummary(null, null, 0L)
                : new CycleSummary(overallRow.medianHours(), overallRow.p90Hours(),
                        overallRow.cnt());

        long reopenCount = repository.reopenCount(ids, fromTs, toTs);
        long redone = repository.redoneItemCount(ids, fromTs, toTs);
        long doneCount = repository.doneCount(ids, from.atDay(1),
                to.plusMonths(1).atDay(1));
        return new CycleStatsResponse(scope.projectKey(), from.toString(), to.toString(),
                calcVersion, List.copyOf(types), overall,
                new ReopenStats(reopenCount, StatsMetrics.rate(reopenCount, doneCount), redone));
    }

    // ------------------------------------------------------------------
    // 逾期（当前时点快照）
    // ------------------------------------------------------------------

    /**
     * 当前时点逾期数 / 逾期率 / 平均逾期天数，按类型与项目分布。
     */
    public OverdueStatsResponse overdue(String projectKey, SteadTrackPrincipal principal) {
        StatsScope scope = accessService.resolve(projectKey, principal);
        List<Long> ids = scope.projectIds();
        int calcVersion = repository.currentCalcVersion();
        LocalDate today = LocalDate.now(StatsAccessService.SHANGHAI);
        List<OverdueRow> rows = repository.overdueByProjectAndType(ids, today);

        Map<Long, List<OverdueRow>> rowsByProject = new HashMap<>();
        Map<String, Long> countByType = emptyTypeCounts();
        long totalOverdue = 0;
        long totalOpen = 0;
        BigDecimal weightedDays = BigDecimal.ZERO;
        for (OverdueRow row : rows) {
            rowsByProject.computeIfAbsent(row.projectId(), key -> new ArrayList<>()).add(row);
            totalOverdue += row.overdueCnt();
            totalOpen += row.openCnt();
            countByType.merge(row.type(), row.overdueCnt(), Long::sum);
            if (row.overdueCnt() > 0 && row.avgDays() != null) {
                weightedDays = weightedDays.add(
                        row.avgDays().multiply(BigDecimal.valueOf(row.overdueCnt())));
            }
        }

        List<OverdueType> byType = new ArrayList<>();
        for (String type : TYPES) {
            long count = countByType.getOrDefault(type, 0L);
            if (count > 0) {
                byType.add(new OverdueType(type, count));
            }
        }

        List<OverdueProject> byProject = new ArrayList<>();
        for (ProjectRef project : scope.projects()) {
            List<OverdueRow> projectRows = rowsByProject.getOrDefault(project.id(), List.of());
            long projectOverdue = projectRows.stream().mapToLong(OverdueRow::overdueCnt).sum();
            long projectOpen = projectRows.stream().mapToLong(OverdueRow::openCnt).sum();
            byProject.add(new OverdueProject(project.key(), project.name(), projectOverdue,
                    projectOpen, StatsMetrics.rate(projectOverdue, projectOpen)));
        }

        BigDecimal avgDays = totalOverdue == 0 ? null
                : weightedDays.divide(BigDecimal.valueOf(totalOverdue), 1, RoundingMode.HALF_UP);
        return new OverdueStatsResponse(scope.projectKey(), calcVersion, totalOverdue, totalOpen,
                StatsMetrics.rate(totalOverdue, totalOpen), avgDays, List.copyOf(byType),
                List.copyOf(byProject));
    }

    // ------------------------------------------------------------------
    // 工时统计（STEADTRACK-25，实时读取 worklog）
    // ------------------------------------------------------------------

    /**
     * 年度工时统计：总览、月度分布（补 0）、成员排行、项目分布与预估对比。
     *
     * <p>工时明细实时读取 {@code worklog}（按 {@code work_date} 归属自然年），
     * 不依赖 {@code stat_daily} 快照；已软删工作项上的历史工时仍计入。</p>
     */
    public WorklogStatsResponse worklogs(String projectKey, String yearRaw,
            SteadTrackPrincipal principal) {
        int year = StatsPeriodParser.requireYear(yearRaw);
        StatsScope scope = accessService.resolve(projectKey, principal);
        List<Long> ids = scope.projectIds();
        int calcVersion = repository.currentCalcVersion();
        LocalDate fromDate = LocalDate.of(year, 1, 1);
        LocalDate toDateExclusive = LocalDate.of(year + 1, 1, 1);

        WorklogTotalsRow totalsRow = repository.worklogTotals(ids, fromDate, toDateExclusive);
        BigDecimal totalHours = scaleHours(totalsRow.totalHours());
        BigDecimal estimateHours = scaleHours(totalsRow.estimateHours());
        boolean hasEstimate = totalsRow.estimatedItemCount() > 0;
        BigDecimal varianceHours = hasEstimate ? scaleHours(totalHours.subtract(estimateHours))
                : null;
        BigDecimal varianceRate = hasEstimate && estimateHours.signum() > 0
                ? varianceHours.divide(estimateHours, 4, RoundingMode.HALF_UP)
                : null;
        WorklogTotals totals = new WorklogTotals(totalHours, totalsRow.worklogCount(),
                totalsRow.itemCount(), totalsRow.userCount(), totalsRow.estimatedItemCount(),
                estimateHours, varianceHours, varianceRate);

        Map<String, WorklogMonthRow> monthRows = new HashMap<>();
        for (WorklogMonthRow row : repository.worklogByMonth(ids, fromDate, toDateExclusive)) {
            monthRows.put(row.ym(), row);
        }
        List<WorklogMonthStats> months = new ArrayList<>(MONTHS_PER_YEAR);
        for (int month = 1; month <= MONTHS_PER_YEAR; month++) {
            String ym = YearMonth.of(year, month).toString();
            WorklogMonthRow row = monthRows.get(ym);
            months.add(row == null
                    ? new WorklogMonthStats(ym, scaleHours(BigDecimal.ZERO), 0L, 0L, 0L)
                    : new WorklogMonthStats(ym, scaleHours(row.hours()), row.worklogCount(),
                            row.itemCount(), row.userCount()));
        }

        List<WorklogUserStats> byUser = new ArrayList<>();
        for (WorklogUserRow row : repository.worklogByUser(ids, fromDate, toDateExclusive)) {
            BigDecimal hours = scaleHours(row.hours());
            byUser.add(new WorklogUserStats(row.userId(), row.userName(), hours,
                    row.worklogCount(), row.itemCount(), share(hours, totalHours)));
        }
        byUser.sort(Comparator.comparing(WorklogUserStats::hours).reversed()
                .thenComparingLong(WorklogUserStats::userId));

        Map<Long, WorklogProjectRow> projectRows = new HashMap<>();
        for (WorklogProjectRow row : repository.worklogByProject(ids, fromDate,
                toDateExclusive)) {
            projectRows.put(row.projectId(), row);
        }
        List<WorklogProjectStats> byProject = new ArrayList<>(scope.projects().size());
        for (ProjectRef project : scope.projects()) {
            WorklogProjectRow row = projectRows.get(project.id());
            BigDecimal hours = row == null ? scaleHours(BigDecimal.ZERO)
                    : scaleHours(row.hours());
            byProject.add(row == null
                    ? new WorklogProjectStats(project.key(), project.name(), hours, 0L, 0L, 0L,
                            share(hours, totalHours))
                    : new WorklogProjectStats(project.key(), project.name(), hours,
                            row.worklogCount(), row.itemCount(), row.userCount(),
                            share(hours, totalHours)));
        }
        byProject.sort(Comparator.comparing(WorklogProjectStats::hours).reversed()
                .thenComparing(WorklogProjectStats::projectKey));

        return new WorklogStatsResponse(scope.projectKey(), year, calcVersion, totals,
                List.copyOf(months), List.copyOf(byUser), List.copyOf(byProject));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static BigDecimal scaleHours(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal share(BigDecimal hours, BigDecimal totalHours) {
        if (totalHours.signum() <= 0) {
            return null;
        }
        return hours.divide(totalHours, 4, RoundingMode.HALF_UP);
    }

    private static OffsetDateTime monthStart(YearMonth month) {
        return month.atDay(1).atStartOfDay(StatsAccessService.SHANGHAI).toOffsetDateTime();
    }

    private static BigDecimal nullToZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static Map<String, Long> emptyTypeCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String type : TYPES) {
            counts.put(type, 0L);
        }
        return counts;
    }

    private static Map<String, Integer> toTypeMap(Map<String, Long> counts) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (String type : TYPES) {
            result.put(type, (int) (long) counts.getOrDefault(type, 0L));
        }
        return result;
    }

    /**
     * 年度导出行：在 {@link YearStats} 基础上补充去重完成数与完成率。
     */
    public record AnnualExportRow(int year, int newCnt, int doneCnt,
            Map<String, Integer> doneByType, long doneItemCnt, BigDecimal doneRate) {
    }

    /**
     * 年度导出数据（最近 5 年）。
     */
    public record AnnualExport(String projectKey, int year, int calcVersion,
            List<AnnualExportRow> years) {
    }
}