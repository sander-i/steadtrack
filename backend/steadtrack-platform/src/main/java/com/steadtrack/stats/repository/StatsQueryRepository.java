// SPDX-License-Identifier: MIT
package com.steadtrack.stats.repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 统计报表查询（只读）：月/年汇总、周期、重开、逾期。
 *
 * <p>月度完成率分子、周期中位数等必须从 {@code fact_state_interval} 现算
 * （ADR-14 / D-03 / D-04），不得对 {@code stat_daily.done_item_cnt} 求和。</p>
 */
@Repository
public class StatsQueryRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public StatsQueryRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 当前口径版本：{@code stat_meta} 最大版本；无数据时按 1。
     */
    public int currentCalcVersion() {
        Integer version = jdbc.queryForObject(
                "SELECT COALESCE(max(calc_version), 1) FROM stat_meta", Map.of(), Integer.class);
        return version == null ? 1 : version;
    }

    // ------------------------------------------------------------------
    // 月度
    // ------------------------------------------------------------------

    /**
     * 按月 + 类型的日快照汇总（完成次数、新增、重开、取消、逾期、周期合计）。
     */
    public List<MonthlyTypeRow> monthlyTypeTotals(Collection<Long> projectIds, LocalDate fromDate,
            LocalDate toDateExclusive) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromDate", fromDate);
        params.put("toDate", toDateExclusive);
        return jdbc.query("""
                SELECT to_char(stat_date, 'YYYY-MM') AS ym,
                       item_type,
                       COALESCE(sum(new_cnt), 0)      AS new_cnt,
                       COALESCE(sum(done_cnt), 0)     AS done_cnt,
                       COALESCE(sum(reopen_cnt), 0)   AS reopen_cnt,
                       COALESCE(sum(canceled_cnt), 0) AS canceled_cnt,
                       COALESCE(sum(overdue_cnt), 0)  AS overdue_cnt,
                       COALESCE(sum(cycle_sum_hours), 0) AS cycle_sum_hours,
                       COALESCE(sum(cycle_cnt), 0)    AS cycle_cnt
                  FROM stat_daily
                 WHERE project_id IN (:projectIds)
                   AND stat_date >= CAST(:fromDate AS date)
                   AND stat_date <  CAST(:toDate AS date)
                 GROUP BY 1, 2
                 ORDER BY 1, 2
                """, params, (rs, i) -> new MonthlyTypeRow(
                rs.getString("ym"),
                rs.getString("item_type"),
                rs.getLong("new_cnt"),
                rs.getLong("done_cnt"),
                rs.getLong("reopen_cnt"),
                rs.getLong("canceled_cnt"),
                rs.getLong("overdue_cnt"),
                rs.getBigDecimal("cycle_sum_hours"),
                rs.getLong("cycle_cnt")));
    }

    /**
     * 每个自然月内去重完成的工作项数（FR-STAT-03 分子，从区间表现算）。
     */
    public List<MonthCountRow> monthlyDoneItems(Collection<Long> projectIds,
            OffsetDateTime fromTs, OffsetDateTime toTs) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromTs", fromTs);
        params.put("toTs", toTs);
        return jdbc.query("""
                SELECT to_char(fsi.entered_at AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM') AS ym,
                       count(DISTINCT fsi.item_id) AS cnt
                  FROM fact_state_interval fsi
                  JOIN work_item wi ON wi.id = fsi.item_id
                 WHERE fsi.project_id IN (:projectIds)
                   AND fsi.category = 'done'
                   AND fsi.entered_at >= :fromTs
                   AND fsi.entered_at <  :toTs
                   AND (wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at)
                 GROUP BY 1
                """, params, (rs, i) -> new MonthCountRow(rs.getString("ym"), rs.getLong("cnt")));
    }

    /**
     * 每个自然月的周期中位数：按工作项最终完成（D-04），月度中位数现算。
     */
    public List<MonthMedianRow> monthlyMedianCycle(Collection<Long> projectIds,
            OffsetDateTime fromTs, OffsetDateTime toTs) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromTs", fromTs);
        params.put("toTs", toTs);
        return jdbc.query("""
                WITH last_done AS (
                    SELECT DISTINCT ON (fsi.item_id)
                           fsi.item_id, fsi.entered_at AS done_at
                      FROM fact_state_interval fsi
                      JOIN work_item wi ON wi.id = fsi.item_id
                     WHERE fsi.project_id IN (:projectIds)
                       AND fsi.category = 'done'
                       AND (wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at)
                     ORDER BY fsi.item_id, fsi.entered_at DESC, fsi.id DESC
                )
                SELECT to_char(d.done_at AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM') AS ym,
                       round((percentile_cont(0.5) WITHIN GROUP (
                           ORDER BY EXTRACT(EPOCH FROM (d.done_at - wi.created_at)) / 3600.0
                       ))::numeric, 2) AS median_hours
                  FROM last_done d
                  JOIN work_item wi ON wi.id = d.item_id
                 WHERE d.done_at >= :fromTs AND d.done_at < :toTs
                 GROUP BY 1
                """, params, (rs, i) -> new MonthMedianRow(
                rs.getString("ym"), rs.getBigDecimal("median_hours")));
    }

    /**
     * 指定日期的跨类型 {@code open_cnt} 合计（期初未完成）。
     */
    public Map<LocalDate, Long> openingCounts(Collection<Long> projectIds,
            Collection<LocalDate> dates) {
        if (projectIds.isEmpty() || dates.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("dates", dates);
        Map<LocalDate, Long> result = new HashMap<>();
        jdbc.query("""
                SELECT stat_date, sum(open_cnt) AS cnt
                  FROM stat_daily
                 WHERE project_id IN (:projectIds)
                   AND stat_date IN (:dates)
                 GROUP BY stat_date
                """, params, rs -> {
            result.put(rs.getObject("stat_date", LocalDate.class), rs.getLong("cnt"));
        });
        return result;
    }

    /**
     * 窗口内去重完成工作项数（完成率分子 / 年度 totals）。
     */
    public long countDoneItems(Collection<Long> projectIds, OffsetDateTime fromTs,
            OffsetDateTime toTs) {
        if (projectIds.isEmpty()) {
            return 0L;
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromTs", fromTs);
        params.put("toTs", toTs);
        Long count = jdbc.queryForObject("""
                SELECT count(DISTINCT fsi.item_id)
                  FROM fact_state_interval fsi
                  JOIN work_item wi ON wi.id = fsi.item_id
                 WHERE fsi.project_id IN (:projectIds)
                   AND fsi.category = 'done'
                   AND fsi.entered_at >= :fromTs
                   AND fsi.entered_at <  :toTs
                   AND (wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at)
                """, params, Long.class);
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------------
    // 年度
    // ------------------------------------------------------------------

    /**
     * 按年 + 类型的日快照汇总；年度 = 12 个月之和（FR-STAT-02）。
     */
    public List<YearTypeRow> annualTypeTotals(Collection<Long> projectIds, LocalDate fromDate,
            LocalDate toDateExclusive) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromDate", fromDate);
        params.put("toDate", toDateExclusive);
        return jdbc.query("""
                SELECT EXTRACT(YEAR FROM stat_date)::int AS yr,
                       item_type,
                       COALESCE(sum(new_cnt), 0)  AS new_cnt,
                       COALESCE(sum(done_cnt), 0) AS done_cnt
                  FROM stat_daily
                 WHERE project_id IN (:projectIds)
                   AND stat_date >= CAST(:fromDate AS date)
                   AND stat_date <  CAST(:toDate AS date)
                 GROUP BY 1, 2
                 ORDER BY 1, 2
                """, params, (rs, i) -> new YearTypeRow(
                rs.getInt("yr"),
                rs.getString("item_type"),
                rs.getLong("new_cnt"),
                rs.getLong("done_cnt")));
    }

    // ------------------------------------------------------------------
    // 周期 / 重开
    // ------------------------------------------------------------------

    /**
     * 周期统计：每个工作项取最后一次 done，仅最终完成落在窗口内；按类型 + 总体。
     */
    public List<CycleRow> cycleStats(Collection<Long> projectIds, OffsetDateTime fromTs,
            OffsetDateTime toTs) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromTs", fromTs);
        params.put("toTs", toTs);
        return jdbc.query("""
                WITH last_done AS (
                    SELECT DISTINCT ON (fsi.item_id)
                           fsi.item_id, fsi.item_type, fsi.entered_at AS done_at
                      FROM fact_state_interval fsi
                      JOIN work_item wi ON wi.id = fsi.item_id
                     WHERE fsi.project_id IN (:projectIds)
                       AND fsi.category = 'done'
                       AND (wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at)
                     ORDER BY fsi.item_id, fsi.entered_at DESC, fsi.id DESC
                ),
                samples AS (
                    SELECT d.item_type,
                           EXTRACT(EPOCH FROM (d.done_at - wi.created_at)) / 3600.0 AS hours
                      FROM last_done d
                      JOIN work_item wi ON wi.id = d.item_id
                     WHERE d.done_at >= :fromTs AND d.done_at < :toTs
                )
                SELECT item_type,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY hours))::numeric, 1)
                           AS median_hours,
                       round((percentile_cont(0.9) WITHIN GROUP (ORDER BY hours))::numeric, 1)
                           AS p90_hours,
                       count(*) AS cnt
                  FROM samples
                 GROUP BY GROUPING SETS ((item_type), ())
                """, params, (rs, i) -> new CycleRow(
                rs.getString("item_type"),
                rs.getBigDecimal("median_hours"),
                rs.getBigDecimal("p90_hours"),
                rs.getLong("cnt")));
    }

    /**
     * 窗口内重开次数：done 区间在窗口内闭合且下一区间类别为 todo/doing。
     */
    public long reopenCount(Collection<Long> projectIds, OffsetDateTime fromTs,
            OffsetDateTime toTs) {
        if (projectIds.isEmpty()) {
            return 0L;
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromTs", fromTs);
        params.put("toTs", toTs);
        Long count = jdbc.queryForObject("""
                SELECT count(*)
                  FROM fact_state_interval fsi
                  JOIN work_item wi ON wi.id = fsi.item_id
                 WHERE fsi.project_id IN (:projectIds)
                   AND fsi.category = 'done'
                   AND fsi.left_at >= :fromTs
                   AND fsi.left_at <  :toTs
                   AND (wi.deleted_at IS NULL OR fsi.left_at < wi.deleted_at)
                   AND EXISTS (
                       SELECT 1 FROM fact_state_interval nxt
                        WHERE nxt.item_id = fsi.item_id
                          AND nxt.entered_at = fsi.left_at
                          AND nxt.category IN ('todo','doing'))
                """, params, Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 窗口内「被再次完成」的工作项数：最终完成落在窗口，且历史上有 ≥2 个 done 区间。
     */
    public long redoneItemCount(Collection<Long> projectIds, OffsetDateTime fromTs,
            OffsetDateTime toTs) {
        if (projectIds.isEmpty()) {
            return 0L;
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromTs", fromTs);
        params.put("toTs", toTs);
        Long count = jdbc.queryForObject("""
                WITH last_done AS (
                    SELECT DISTINCT ON (fsi.item_id)
                           fsi.item_id, fsi.entered_at AS done_at
                      FROM fact_state_interval fsi
                      JOIN work_item wi ON wi.id = fsi.item_id
                     WHERE fsi.project_id IN (:projectIds)
                       AND fsi.category = 'done'
                       AND (wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at)
                     ORDER BY fsi.item_id, fsi.entered_at DESC, fsi.id DESC
                )
                SELECT count(*) FROM (
                    SELECT fsi.item_id
                      FROM fact_state_interval fsi
                      JOIN work_item wi ON wi.id = fsi.item_id
                     WHERE fsi.project_id IN (:projectIds)
                       AND fsi.category = 'done'
                       AND (wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at)
                       AND fsi.item_id IN (
                           SELECT item_id FROM last_done
                            WHERE done_at >= :fromTs AND done_at < :toTs)
                     GROUP BY fsi.item_id
                    HAVING count(*) >= 2
                ) redone
                """, params, Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 窗口内完成次数（stat_daily.done_cnt 合计），用于重开率分母。
     */
    public long doneCount(Collection<Long> projectIds, LocalDate fromDate,
            LocalDate toDateExclusive) {
        if (projectIds.isEmpty()) {
            return 0L;
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromDate", fromDate);
        params.put("toDate", toDateExclusive);
        Long count = jdbc.queryForObject("""
                SELECT COALESCE(sum(done_cnt), 0)
                  FROM stat_daily
                 WHERE project_id IN (:projectIds)
                   AND stat_date >= CAST(:fromDate AS date)
                   AND stat_date <  CAST(:toDate AS date)
                """, params, Long.class);
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------------
    // 逾期（当前时点快照）
    // ------------------------------------------------------------------

    /**
     * 按项目 + 类型的当前逾期/未完成计数与平均逾期天数。
     */
    public List<OverdueRow> overdueByProjectAndType(Collection<Long> projectIds,
            LocalDate today) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("today", today);
        return jdbc.query("""
                SELECT wi.project_id,
                       wi.type,
                       count(*) FILTER (
                           WHERE cat.category NOT IN ('done','canceled')
                             AND wi.due_date IS NOT NULL
                             AND wi.due_date < CAST(:today AS date)) AS overdue_cnt,
                       count(*) FILTER (
                           WHERE cat.category IN ('todo','doing')) AS open_cnt,
                       avg(CAST(:today AS date) - wi.due_date) FILTER (
                           WHERE cat.category NOT IN ('done','canceled')
                             AND wi.due_date IS NOT NULL
                             AND wi.due_date < CAST(:today AS date)) AS avg_days
                  FROM work_item wi
                  JOIN v_state_category cat ON cat.state_id = wi.state_id
                 WHERE wi.project_id IN (:projectIds)
                   AND wi.deleted_at IS NULL
                 GROUP BY wi.project_id, wi.type
                """, params, (rs, i) -> new OverdueRow(
                rs.getLong("project_id"),
                rs.getString("type"),
                rs.getLong("overdue_cnt"),
                rs.getLong("open_cnt"),
                rs.getBigDecimal("avg_days")));
    }

    // ------------------------------------------------------------------
    // 工时统计（STEADTRACK-25，实时读取 worklog）
    // ------------------------------------------------------------------

    /**
     * 工时总览：总工时、登记条数、去重工作项数/成员数，以及有工时工作项的预估合计。
     */
    public WorklogTotalsRow worklogTotals(Collection<Long> projectIds, LocalDate fromDate,
            LocalDate toDateExclusive) {
        if (projectIds.isEmpty()) {
            return new WorklogTotalsRow(BigDecimal.ZERO, 0L, 0L, 0L, BigDecimal.ZERO, 0L);
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromDate", fromDate);
        params.put("toDate", toDateExclusive);
        return jdbc.queryForObject("""
                WITH filtered AS (
                    SELECT wl.item_id, wl.user_id, wl.hours
                      FROM worklog wl
                      JOIN work_item wi ON wi.id = wl.item_id
                     WHERE wi.project_id IN (:projectIds)
                       AND wl.work_date >= CAST(:fromDate AS date)
                       AND wl.work_date <  CAST(:toDate AS date)
                ),
                logged_items AS (
                    SELECT DISTINCT item_id FROM filtered
                )
                SELECT (SELECT COALESCE(sum(hours), 0) FROM filtered) AS total_hours,
                       (SELECT count(*) FROM filtered) AS worklog_count,
                       (SELECT count(*) FROM logged_items) AS item_count,
                       (SELECT count(DISTINCT user_id) FROM filtered) AS user_count,
                       (SELECT COALESCE(sum(wi.estimate_hours), 0)
                          FROM logged_items li
                          JOIN work_item wi ON wi.id = li.item_id) AS estimate_hours,
                       (SELECT count(*)
                          FROM logged_items li
                          JOIN work_item wi ON wi.id = li.item_id
                         WHERE wi.estimate_hours IS NOT NULL) AS estimated_item_count
                """, params, (rs, i) -> new WorklogTotalsRow(
                rs.getBigDecimal("total_hours"),
                rs.getLong("worklog_count"),
                rs.getLong("item_count"),
                rs.getLong("user_count"),
                rs.getBigDecimal("estimate_hours"),
                rs.getLong("estimated_item_count")));
    }

    /**
     * 按月汇总工时（无记录的月份由服务层补 0）。
     */
    public List<WorklogMonthRow> worklogByMonth(Collection<Long> projectIds,
            LocalDate fromDate, LocalDate toDateExclusive) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromDate", fromDate);
        params.put("toDate", toDateExclusive);
        return jdbc.query("""
                SELECT to_char(wl.work_date, 'YYYY-MM') AS ym,
                       COALESCE(sum(wl.hours), 0) AS hours,
                       count(*) AS worklog_count,
                       count(DISTINCT wl.item_id) AS item_count,
                       count(DISTINCT wl.user_id) AS user_count
                  FROM worklog wl
                  JOIN work_item wi ON wi.id = wl.item_id
                 WHERE wi.project_id IN (:projectIds)
                   AND wl.work_date >= CAST(:fromDate AS date)
                   AND wl.work_date <  CAST(:toDate AS date)
                 GROUP BY 1
                 ORDER BY 1
                """, params, (rs, i) -> new WorklogMonthRow(
                rs.getString("ym"),
                rs.getBigDecimal("hours"),
                rs.getLong("worklog_count"),
                rs.getLong("item_count"),
                rs.getLong("user_count")));
    }

    /**
     * 按成员汇总工时（仅返回有工时记录的成员）。
     */
    public List<WorklogUserRow> worklogByUser(Collection<Long> projectIds, LocalDate fromDate,
            LocalDate toDateExclusive) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromDate", fromDate);
        params.put("toDate", toDateExclusive);
        return jdbc.query("""
                SELECT wl.user_id,
                       COALESCE(u.display_name, '') AS user_name,
                       COALESCE(sum(wl.hours), 0) AS hours,
                       count(*) AS worklog_count,
                       count(DISTINCT wl.item_id) AS item_count
                  FROM worklog wl
                  JOIN work_item wi ON wi.id = wl.item_id
                  LEFT JOIN app_user u ON u.id = wl.user_id
                 WHERE wi.project_id IN (:projectIds)
                   AND wl.work_date >= CAST(:fromDate AS date)
                   AND wl.work_date <  CAST(:toDate AS date)
                 GROUP BY wl.user_id, u.display_name
                """, params, (rs, i) -> new WorklogUserRow(
                rs.getLong("user_id"),
                rs.getString("user_name"),
                rs.getBigDecimal("hours"),
                rs.getLong("worklog_count"),
                rs.getLong("item_count")));
    }

    /**
     * 按项目汇总工时。
     */
    public List<WorklogProjectRow> worklogByProject(Collection<Long> projectIds,
            LocalDate fromDate, LocalDate toDateExclusive) {
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = ids(projectIds);
        params.put("fromDate", fromDate);
        params.put("toDate", toDateExclusive);
        return jdbc.query("""
                SELECT wi.project_id,
                       COALESCE(sum(wl.hours), 0) AS hours,
                       count(*) AS worklog_count,
                       count(DISTINCT wl.item_id) AS item_count,
                       count(DISTINCT wl.user_id) AS user_count
                  FROM worklog wl
                  JOIN work_item wi ON wi.id = wl.item_id
                 WHERE wi.project_id IN (:projectIds)
                   AND wl.work_date >= CAST(:fromDate AS date)
                   AND wl.work_date <  CAST(:toDate AS date)
                 GROUP BY wi.project_id
                """, params, (rs, i) -> new WorklogProjectRow(
                rs.getLong("project_id"),
                rs.getBigDecimal("hours"),
                rs.getLong("worklog_count"),
                rs.getLong("item_count"),
                rs.getLong("user_count")));
    }

    private static Map<String, Object> ids(Collection<Long> projectIds) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectIds", projectIds);
        return params;
    }

    // ------------------------------------------------------------------
    // 查询行
    // ------------------------------------------------------------------

    public record MonthlyTypeRow(String ym, String itemType, long newCnt, long doneCnt,
            long reopenCnt, long canceledCnt, long overdueCnt, BigDecimal cycleSumHours,
            long cycleCnt) {
    }

    public record MonthCountRow(String ym, long cnt) {
    }

    public record MonthMedianRow(String ym, BigDecimal medianHours) {
    }

    public record YearTypeRow(int year, String itemType, long newCnt, long doneCnt) {
    }

    public record CycleRow(String itemType, BigDecimal medianHours, BigDecimal p90Hours,
            long cnt) {
    }

    public record OverdueRow(long projectId, String type, long overdueCnt, long openCnt,
            BigDecimal avgDays) {
    }

    public record WorklogTotalsRow(BigDecimal totalHours, long worklogCount, long itemCount,
            long userCount, BigDecimal estimateHours, long estimatedItemCount) {
    }

    public record WorklogMonthRow(String ym, BigDecimal hours, long worklogCount,
            long itemCount, long userCount) {
    }

    public record WorklogUserRow(long userId, String userName, BigDecimal hours,
            long worklogCount, long itemCount) {
    }

    public record WorklogProjectRow(long projectId, BigDecimal hours, long worklogCount,
            long itemCount, long userCount) {
    }
}