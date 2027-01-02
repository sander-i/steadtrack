// SPDX-License-Identifier: MIT
package com.steadtrack.stats.repository;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 统计派生表的数据访问：区间重建、日快照 upsert、重建审计与口径版本。
 *
 * <p>所有写操作都是集合式 SQL；事务边界由上层 {@code IntervalRebuildService} /
 * {@code DailySnapshotService} 控制。</p>
 */
@Repository
public class StatsRebuildRepository {

    /** error_summary 只保留摘要，避免异常堆栈撑爆审计行。 */
    private static final int ERROR_SUMMARY_MAX = 1000;

    private final NamedParameterJdbcTemplate jdbc;

    public StatsRebuildRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 删除单项目全部区间（重建第一步，必须与 {@link #rebuildIntervals} 同事务）。
     */
    public int deleteIntervals(long projectId) {
        return jdbc.update("DELETE FROM fact_state_interval WHERE project_id = :projectId",
                Map.of("projectId", projectId));
    }

    /**
     * 单项目区间全量重建（gaps-and-islands），返回写入行数。
     */
    public int rebuildIntervals(long projectId, int calcVersion) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        params.put("calcVersion", calcVersion);
        return jdbc.update(StatsSql.REBUILD_INTERVALS, params);
    }

    /**
     * 按日桶 upsert 某项目 {@code [fromDate, toDate]}（含）的日快照。
     */
    public int upsertDaily(long projectId, LocalDate fromDate, LocalDate toDate,
            int calcVersion) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        params.put("fromDate", fromDate);
        params.put("toDate", toDate);
        params.put("calcVersion", calcVersion);
        return jdbc.update(StatsSql.UPSERT_DAILY, params);
    }

    /**
     * 当前口径版本：{@code stat_meta} 最大版本；无数据时按 1。
     */
    public int currentCalcVersion() {
        Integer version = jdbc.queryForObject(
                "SELECT COALESCE(max(calc_version), 1) FROM stat_meta", Map.of(), Integer.class);
        return version == null ? 1 : version;
    }

    /**
     * 写 RUNNING 审计行，返回日志 ID。
     */
    public long startRebuildLog(long projectId, int calcVersion) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        params.put("calcVersion", calcVersion);
        Long id = jdbc.queryForObject("""
                INSERT INTO stat_rebuild_log (project_id, status, calc_version)
                VALUES (:projectId, 'RUNNING', :calcVersion)
                RETURNING id
                """, params, Long.class);
        if (id == null) {
            throw new IllegalStateException("stat_rebuild_log insert returned no id");
        }
        return id;
    }

    /**
     * 标记重建成功，记录区间行数与结束时间。
     */
    public void finishRebuildOk(long logId, int intervalRows) {
        jdbc.update("""
                UPDATE stat_rebuild_log
                   SET status = 'OK', finished_at = now(), interval_rows = :rows
                 WHERE id = :id
                """, Map.of("id", logId, "rows", intervalRows));
    }

    /**
     * 标记重建失败，保留异常摘要。
     */
    public void finishRebuildFailed(long logId, int intervalRows, String errorSummary) {
        String summary = errorSummary == null ? null : errorSummary.substring(0,
                Math.min(errorSummary.length(), ERROR_SUMMARY_MAX));
        Map<String, Object> params = new HashMap<>();
        params.put("id", logId);
        params.put("rows", intervalRows);
        params.put("error", summary);
        jdbc.update("""
                UPDATE stat_rebuild_log
                   SET status = 'FAILED', finished_at = now(), interval_rows = :rows,
                       error_summary = :error
                 WHERE id = :id
                """, params);
    }

    /**
     * 项目最早工作项创建月（归档前全量重建的起点）；无工作项返回空。
     */
    public Optional<YearMonth> earliestItemMonth(long projectId) {
        String ym = jdbc.queryForObject("""
                SELECT to_char(min(created_at) AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM')
                  FROM work_item
                 WHERE project_id = :projectId
                """, Map.of("projectId", projectId), String.class);
        return ym == null ? Optional.empty() : Optional.of(YearMonth.parse(ym));
    }
}