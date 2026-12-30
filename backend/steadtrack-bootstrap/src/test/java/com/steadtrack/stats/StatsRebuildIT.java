package com.steadtrack.stats;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.stats.service.RebuildOutcome;
import com.steadtrack.stats.service.StatsJobScheduler;
import com.steadtrack.stats.service.StatsRebuildFailure;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * P5 集成测试：区间重建、日快照、软删/时区口径、幂等、审计、归档钩子、
 * 手动重建与 advisory lock、定时任务。
 */
class StatsRebuildIT extends StatsTestSupport {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private StatsJobScheduler scheduler;

    // ------------------------------------------------------------------
    // a. 区间：同类别合并 + 重开产生两个 done 区间
    // ------------------------------------------------------------------

    @Test
    void rebuildsIntervalsForReopenAndMergesSameCategory() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");
        long todo2 = insertState(projectId, "待排期", "todo", 15);

        String created = "2026-11-01T09:00:00+08:00";
        long itemId = insertItem(projectId, key, "TASK", done, adminId(), created, null, null);
        insertStateEvent(itemId, null, todo, created);
        insertStateEvent(itemId, todo, todo2, "2026-11-01T12:00:00+08:00");
        insertStateEvent(itemId, todo2, doing, "2026-11-02T10:00:00+08:00");
        insertStateEvent(itemId, doing, done, "2026-11-03T11:00:00+08:00");
        insertStateEvent(itemId, done, doing, "2026-11-04T12:00:00+08:00");
        insertStateEvent(itemId, doing, done, "2026-11-05T13:00:00+08:00");

        RebuildOutcome outcome = rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 12));
        assertThat(outcome.success()).isTrue();
        assertThat(outcome.intervalRows()).isEqualTo(5);

        List<IntervalRow> rows = intervals(projectId);
        assertThat(rows).hasSize(5);
        assertThat(rows).extracting(IntervalRow::category)
                .containsExactly("todo", "doing", "done", "doing", "done");
        // 同类别换状态合并：todo 区间从初始事件开始（11-01 09:00），而不是第二个 todo 事件
        assertThat(rows.get(0).enteredAt().toInstant()).isEqualTo(at(created));
        assertThat(rows.get(0).leftAt().toInstant())
                .isEqualTo(at("2026-11-02T10:00:00+08:00"));
        assertThat(rows.get(0).durationSeconds()).isEqualTo(25 * 3600L);
        // 每个区间在下一区间起点闭合；最后一个进行中
        assertThat(rows.get(1).leftAt().toInstant())
                .isEqualTo(at("2026-11-03T11:00:00+08:00"));
        assertThat(rows.get(2).leftAt().toInstant())
                .isEqualTo(at("2026-11-04T12:00:00+08:00"));
        assertThat(rows.get(3).leftAt().toInstant())
                .isEqualTo(at("2026-11-05T13:00:00+08:00"));
        assertThat(rows.get(4).leftAt()).isNull();
        // done → doing 的重开区间标记；其余为 false
        assertThat(rows).extracting(IntervalRow::reopen)
                .containsExactly(false, false, false, true, false);
    }

    // ------------------------------------------------------------------
    // a2. 初始状态事件缺失：seed 用最早状态事件的 old_value 回推
    // ------------------------------------------------------------------

    @Test
    void seedFallsBackToEarliestEventOldValueWhenInitialEventMissing() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");

        String created = "2026-11-01T09:00:00+08:00";
        long itemId = insertItem(projectId, key, "BUG", doing, adminId(), created, null, null);
        // 没有 old_value IS NULL 的初始事件
        insertStateEvent(itemId, todo, doing, "2026-11-02T10:00:00+08:00");
        insertStateEvent(itemId, doing, done, "2026-11-03T11:00:00+08:00");

        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 11));
        List<IntervalRow> rows = intervals(projectId);
        assertThat(rows).extracting(IntervalRow::category)
                .containsExactly("todo", "doing", "done");
        assertThat(rows.get(0).enteredAt().toInstant()).isEqualTo(at(created));
        assertThat(rows.get(0).leftAt().toInstant())
                .isEqualTo(at("2026-11-02T10:00:00+08:00"));

        // 完全没有状态事件：用 created_at + 当前 state_id 兜底
        long noEvents = insertItem(projectId, key, "REQUIREMENT", todo, adminId(),
                "2026-11-05T09:00:00+08:00", null, null);
        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 11));
        List<IntervalRow> all = intervals(projectId);
        assertThat(all).anySatisfy(row -> {
            assertThat(row.itemId()).isEqualTo(noEvents);
            assertThat(row.category()).isEqualTo("todo");
            assertThat(row.enteredAt().toInstant()).isEqualTo(at("2026-11-05T09:00:00+08:00"));
            assertThat(row.leftAt()).isNull();
        });
    }

    // ------------------------------------------------------------------
    // a3. 同微秒事件：ORDER BY at, ord(=event.id) 稳定排序
    // ------------------------------------------------------------------

    @Test
    void sortsSameMicrosecondEventsById() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");

        String created = "2026-11-01T09:00:00+08:00";
        String sameInstant = "2026-11-02T10:00:00.123456+08:00";
        long item = insertItem(projectId, key, "TASK", done, adminId(), created, null, null);
        insertStateEvent(item, null, todo, created);
        // 两条事件同一微秒；第二条（done）id 更大，必须排在 doing 之后
        insertStateEvent(item, todo, doing, sameInstant);
        insertStateEvent(item, doing, done, sameInstant);

        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 11));
        List<IntervalRow> rows = intervals(projectId);
        assertThat(rows).hasSize(3);
        // 同一微秒的三行 entered_at 相同，顺序不再可辨；用「零长度区间 / 未闭合区间」
        // 证明 id 次序生效：先 doing（零长度），后 done（进行中）。
        IntervalRow doingRow = rows.stream()
                .filter(row -> "doing".equals(row.category())).findFirst().orElseThrow();
        IntervalRow doneRow = rows.stream()
                .filter(row -> "done".equals(row.category())).findFirst().orElseThrow();
        assertThat(doingRow.enteredAt().toInstant()).isEqualTo(at(sameInstant));
        assertThat(doingRow.leftAt().toInstant()).isEqualTo(at(sameInstant));
        assertThat(doingRow.durationSeconds()).isZero();
        assertThat(doneRow.enteredAt().toInstant()).isEqualTo(at(sameInstant));
        assertThat(doneRow.leftAt()).isNull();
    }

    // ------------------------------------------------------------------
    // b. 月度：跨月完成计入完成月；done/doneItem/doneRate/opening
    // ------------------------------------------------------------------

    @Test
    void monthlySnapshotAttributesDoneToDoneMonthAndComputesOpening() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");

        // A：11 月创建、12 月完成
        long a = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-11-20T10:00:00+08:00", null, null);
        insertStateEvent(a, null, todo, "2026-11-20T10:00:00+08:00");
        insertStateEvent(a, todo, doing, "2026-11-21T10:00:00+08:00");
        insertStateEvent(a, doing, done, "2026-12-05T10:00:00+08:00");
        // B：12 月创建、12 月完成
        long b = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-02T10:00:00+08:00", null, null);
        insertStateEvent(b, null, todo, "2026-12-02T10:00:00+08:00");
        insertStateEvent(b, todo, done, "2026-12-03T10:00:00+08:00");

        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 12));

        assertThat(dailyInt(projectId, "2026-11-20", "TASK", "new_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-11-30", "TASK", "open_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-12-03", "TASK", "done_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-12-05", "TASK", "done_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-12-31", "TASK", "open_cnt")).isZero();

        JsonNode data = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-11&to=2026-12");
        assertThat(data.path("projectKey").asText()).isEqualTo(key);
        assertThat(data.path("calcVersion").asInt()).isEqualTo(1);
        JsonNode months = data.path("months");
        assertThat(months).hasSize(2);

        JsonNode nov = months.get(0);
        assertThat(nov.path("month").asText()).isEqualTo("2026-11");
        assertThat(nov.path("newCnt").asInt()).isEqualTo(1);
        assertThat(nov.path("doneCnt").asInt()).isZero();
        assertThat(nov.path("doneItemCnt").asInt()).isZero();
        assertThat(nov.path("openingCnt").asInt()).isZero();
        assertThat(nov.path("doneRate").decimalValue()).isEqualByComparingTo("0.0000");
        assertThat(nov.path("byType").path("REQUIREMENT").asInt()).isZero();
        assertThat(nov.path("byType").path("BUG").asInt()).isZero();
        assertThat(nov.path("byType").path("TASK").asInt()).isZero();

        JsonNode dec = months.get(1);
        assertThat(dec.path("newCnt").asInt()).isEqualTo(1);
        assertThat(dec.path("doneCnt").asInt()).isEqualTo(2);
        assertThat(dec.path("doneItemCnt").asInt()).isEqualTo(2);
        assertThat(dec.path("openingCnt").asInt()).isEqualTo(1);
        assertThat(dec.path("doneRate").decimalValue()).isEqualByComparingTo("1.0000");
        assertThat(dec.path("byType").path("TASK").asInt()).isEqualTo(2);

        assertThat(data.path("totals").path("newCnt").asInt()).isEqualTo(2);
        assertThat(data.path("totals").path("doneCnt").asInt()).isEqualTo(2);
        assertThat(data.path("totals").path("doneItemCnt").asInt()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // c. 重开：done 计两次、doneItem 去重、周期取最终完成
    // ------------------------------------------------------------------

    @Test
    void reopenCountsTwoDoneIntervalsButOneDoneItem() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");

        long item = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-11-01T09:00:00+08:00", null, null);
        insertStateEvent(item, null, todo, "2026-11-01T09:00:00+08:00");
        insertStateEvent(item, todo, done, "2026-11-10T09:00:00+08:00");
        insertStateEvent(item, done, doing, "2026-11-15T09:00:00+08:00");
        insertStateEvent(item, doing, done, "2026-11-20T09:00:00+08:00");

        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 11));

        assertThat(dailyInt(projectId, "2026-11-10", "TASK", "done_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-11-20", "TASK", "done_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-11-15", "TASK", "reopen_cnt")).isEqualTo(1);

        JsonNode nov = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-11&to=2026-11").path("months").get(0);
        assertThat(nov.path("doneCnt").asInt()).isEqualTo(2);
        assertThat(nov.path("doneItemCnt").asInt()).isEqualTo(1);
        assertThat(nov.path("reopenCnt").asInt()).isEqualTo(1);
        assertThat(nov.path("doneRate").decimalValue()).isEqualByComparingTo("1.0000");
        // 周期按最终完成：11-01 09:00 → 11-20 09:00 = 456h
        assertThat(nov.path("medianCycleHours").decimalValue())
                .isEqualByComparingTo("456.0");
        // 平均周期来自日快照：(216h + 456h) / 2 = 336h
        assertThat(nov.path("avgCycleHours").decimalValue()).isEqualByComparingTo("336.00");

        JsonNode cycle = getData(adminToken(), "/api/v1/stats/cycle?project=" + key
                + "&from=2026-11&to=2026-11");
        assertThat(cycle.path("overall").path("count").asLong()).isEqualTo(1);
        assertThat(cycle.path("overall").path("medianHours").decimalValue())
                .isEqualByComparingTo("456.0");
        assertThat(cycle.path("reopens").path("count").asLong()).isEqualTo(1);
        assertThat(cycle.path("reopens").path("redone").asLong()).isEqualTo(1);
        assertThat(cycle.path("reopens").path("rate").decimalValue())
                .isEqualByComparingTo("0.5000");
    }

    // ------------------------------------------------------------------
    // d. 时区：23:30 与次日 00:10 分别落 12 月 / 1 月
    // ------------------------------------------------------------------

    @Test
    void timezoneBoundaryUsesShanghaiCalendarDays() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");

        // 创建日归属
        long a = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-31T23:30:00+08:00", null, null);
        insertStateEvent(a, null, todo, "2026-12-31T23:30:00+08:00");
        insertStateEvent(a, todo, done, "2027-01-02T10:00:00+08:00");
        long b = insertItem(projectId, key, "TASK", done, adminId(),
                "2027-01-01T00:10:00+08:00", null, null);
        insertStateEvent(b, null, todo, "2027-01-01T00:10:00+08:00");
        insertStateEvent(b, todo, done, "2027-01-02T11:00:00+08:00");

        // 完成日归属
        long c = insertItem(projectId, key, "BUG", done, adminId(),
                "2026-12-01T10:00:00+08:00", null, null);
        insertStateEvent(c, null, todo, "2026-12-01T10:00:00+08:00");
        insertStateEvent(c, todo, done, "2026-12-31T23:30:00+08:00");
        long d = insertItem(projectId, key, "BUG", done, adminId(),
                "2026-12-01T11:00:00+08:00", null, null);
        insertStateEvent(d, null, todo, "2026-12-01T11:00:00+08:00");
        insertStateEvent(d, todo, done, "2027-01-01T00:10:00+08:00");

        rebuild(key, YearMonth.of(2026, 12), YearMonth.of(2027, 1));

        assertThat(dailyInt(projectId, "2026-12-31", "TASK", "new_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2027-01-01", "TASK", "new_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-12-31", "BUG", "done_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2027-01-01", "BUG", "done_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2027-01-02", "TASK", "done_cnt")).isEqualTo(2);

        JsonNode months = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-12&to=2027-01").path("months");
        assertThat(months.get(0).path("newCnt").asInt()).isEqualTo(3);
        assertThat(months.get(0).path("doneCnt").asInt()).isEqualTo(1);
        assertThat(months.get(1).path("newCnt").asInt()).isEqualTo(1);
        assertThat(months.get(1).path("doneCnt").asInt()).isEqualTo(3);
    }

    // ------------------------------------------------------------------
    // e. 软删：保留完成历史；删除后不计未完成/逾期
    // ------------------------------------------------------------------

    @Test
    void softDeleteKeepsHistoryButDropsOpenAndOverdue() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");

        long a = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-11-01T09:00:00+08:00", "2026-11-20T12:00:00+08:00", null);
        insertStateEvent(a, null, todo, "2026-11-01T09:00:00+08:00");
        insertStateEvent(a, todo, done, "2026-11-10T09:00:00+08:00");

        long b = insertItem(projectId, key, "TASK", doing, adminId(),
                "2026-11-01T09:00:00+08:00", "2026-11-20T12:00:00+08:00",
                LocalDate.of(2026, 11, 5));
        insertStateEvent(b, null, doing, "2026-11-01T09:00:00+08:00");

        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 12));

        assertThat(dailyInt(projectId, "2026-11-10", "TASK", "done_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-11-15", "TASK", "open_cnt")).isEqualTo(1);
        assertThat(dailyInt(projectId, "2026-11-19", "TASK", "open_cnt")).isEqualTo(1);
        // 删除发生在 11-20 12:00，早于 11-21 00:00 日终 → 当日日终不再未完成
        assertThat(dailyInt(projectId, "2026-11-20", "TASK", "open_cnt")).isZero();

        JsonNode nov = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-11&to=2026-11").path("months").get(0);
        assertThat(nov.path("newCnt").asInt()).isEqualTo(2);
        assertThat(nov.path("doneCnt").asInt()).isEqualTo(1);
        assertThat(nov.path("doneItemCnt").asInt()).isEqualTo(1);

        JsonNode overdue = getData(adminToken(), "/api/v1/stats/overdue?project=" + key);
        assertThat(overdue.path("count").asLong()).isZero();
        assertThat(overdue.path("openTotal").asLong()).isZero();
        assertThat(overdue.path("rate").isNull()).isTrue();
        assertThat(overdue.path("avgDays").isNull()).isTrue();
    }

    // ------------------------------------------------------------------
    // f. 失败路径：最后区间早于 deleted_at 前进入 → 重建 FAILED 审计
    // ------------------------------------------------------------------

    @Test
    void failedRebuildWritesFailedLogAndManualReturns202() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");

        long item = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-01T10:00:00+08:00", "2026-12-05T10:00:00+08:00", null);
        insertStateEvent(item, null, todo, "2026-12-01T10:00:00+08:00");
        // done 区间 12-10 开始，但 deleted_at=12-05 → left_at < entered_at，触发 ck_fsi_span
        insertStateEvent(item, todo, done, "2026-12-10T10:00:00+08:00");

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> rebuild(key,
                YearMonth.of(2026, 12), YearMonth.of(2026, 12))))
                .isInstanceOf(StatsRebuildFailure.class);

        Map<String, Object> log = jdbcTemplate.queryForMap("""
                SELECT status, interval_rows, error_summary, finished_at
                  FROM stat_rebuild_log
                 WHERE project_id = ?
                 ORDER BY id DESC LIMIT 1
                """, projectId);
        assertThat(log.get("status")).isEqualTo("FAILED");
        assertThat(log.get("error_summary")).isNotNull();
        assertThat(log.get("finished_at")).isNotNull();

        ResponseEntity<String> response = exchange("/api/v1/admin/stats/rebuild",
                org.springframework.http.HttpMethod.POST,
                jsonEntity(Map.of("projectKey", key), adminToken()));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode project = body(response).path("data").path("projects").get(0);
        assertThat(project.path("projectKey").asText()).isEqualTo(key);
        assertThat(project.path("status").asText()).isEqualTo("FAILED");
    }

    // ------------------------------------------------------------------
    // g. 幂等 + 审计
    // ------------------------------------------------------------------

    @Test
    void rebuildIsIdempotentAndWritesAuditLog() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");
        long item = insertItem(projectId, key, "REQUIREMENT", done, adminId(),
                "2026-11-01T09:00:00+08:00", null, null);
        insertStateEvent(item, null, todo, "2026-11-01T09:00:00+08:00");
        insertStateEvent(item, todo, doing, "2026-11-02T09:00:00+08:00");
        insertStateEvent(item, doing, done, "2026-11-03T09:00:00+08:00");

        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 12));
        List<Map<String, Object>> firstIntervals = intervalSnapshot(projectId);
        List<Map<String, Object>> firstDaily = dailySnapshot(projectId);

        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 12));
        assertThat(intervalSnapshot(projectId)).isEqualTo(firstIntervals);
        assertThat(dailySnapshot(projectId)).isEqualTo(firstDaily);

        Long logs = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM stat_rebuild_log
                 WHERE project_id = ? AND status = 'OK'
                   AND finished_at IS NOT NULL AND interval_rows > 0
                """, Long.class, projectId);
        assertThat(logs).isGreaterThanOrEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // h. 年度：跨年快照重建 + 最近 5 年补 0
    // ------------------------------------------------------------------

    @Test
    void annualReturnsFiveYearsZeroFilledAndEqualsMonthSum() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");

        long old = insertItem(projectId, key, "TASK", done, adminId(),
                "2022-06-01T09:00:00+08:00", null, null);
        insertStateEvent(old, null, todo, "2022-06-01T09:00:00+08:00");
        insertStateEvent(old, todo, done, "2022-06-10T09:00:00+08:00");
        long current = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-01T09:00:00+08:00", null, null);
        insertStateEvent(current, null, todo, "2026-12-01T09:00:00+08:00");
        insertStateEvent(current, todo, done, "2026-12-02T09:00:00+08:00");

        rebuild(key, YearMonth.of(2022, 1), YearMonth.of(2026, 12));

        JsonNode data = getData(adminToken(), "/api/v1/stats/annual?project=" + key
                + "&year=2026");
        assertThat(data.path("year").asInt()).isEqualTo(2026);
        JsonNode years = data.path("years");
        assertThat(years).hasSize(5);
        assertThat(years.get(0).path("year").asInt()).isEqualTo(2022);
        assertThat(years.get(4).path("year").asInt()).isEqualTo(2026);
        assertThat(years.get(0).path("doneCnt").asInt()).isEqualTo(1);
        assertThat(years.get(1).path("doneCnt").asInt()).isZero();
        assertThat(years.get(2).path("doneCnt").asInt()).isZero();
        assertThat(years.get(3).path("doneCnt").asInt()).isZero();
        assertThat(years.get(4).path("doneCnt").asInt()).isEqualTo(1);
        assertThat(years.get(4).path("doneByType").path("TASK").asInt()).isEqualTo(1);
        assertThat(years.get(4).path("doneByType").path("BUG").asInt()).isZero();

        // 年度 totals = 12 个月之和
        JsonNode monthly = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-01&to=2026-12");
        assertThat(data.path("totals").path("newCnt").asInt())
                .isEqualTo(monthly.path("totals").path("newCnt").asInt());
        assertThat(data.path("totals").path("doneCnt").asInt())
                .isEqualTo(monthly.path("totals").path("doneCnt").asInt());
        assertThat(data.path("totals").path("doneItemCnt").asInt()).isEqualTo(1);
        // 2026 年新增 1、期初 0、去重完成 1 → 1.0
        assertThat(data.path("totals").path("doneRate").decimalValue())
                .isEqualByComparingTo("1.0000");
    }

    // ------------------------------------------------------------------
    // i. 归档钩子：归档前做最终重建
    // ------------------------------------------------------------------

    @Test
    void archiveTriggersFinalStatsRebuild() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");
        long item = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-11-01T09:00:00+08:00", null, null);
        insertStateEvent(item, null, todo, "2026-11-01T09:00:00+08:00");
        insertStateEvent(item, todo, done, "2026-11-10T09:00:00+08:00");

        ResponseEntity<String> archived = exchange("/api/v1/projects/" + key + "/archive",
                org.springframework.http.HttpMethod.POST, emptyEntity(adminToken()));
        assertThat(archived.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM project WHERE id = ?", String.class, projectId))
                .isEqualTo("ARCHIVED");
        assertThat(intervals(projectId)).isNotEmpty();
        Long dailyRows = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM stat_daily WHERE project_id = ?", Long.class, projectId);
        assertThat(dailyRows).isPositive();
        Long okLogs = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM stat_rebuild_log
                 WHERE project_id = ? AND status = 'OK' AND interval_rows > 0
                """, Long.class, projectId);
        assertThat(okLogs).isPositive();

        // 归档项目仍可查询
        JsonNode data = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-11&to=2026-11");
        assertThat(data.path("months").get(0).path("doneCnt").asInt()).isEqualTo(1);

        // 归档项目允许手动重建
        ResponseEntity<String> manual = exchange("/api/v1/admin/stats/rebuild",
                org.springframework.http.HttpMethod.POST,
                jsonEntity(Map.of("projectKey", key), adminToken()));
        assertThat(manual.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(body(manual).path("data").path("projects").get(0).path("status").asText())
                .isEqualTo("OK");
    }

    // ------------------------------------------------------------------
    // j. 手动重建：202 同步完成；锁被占用 409/5020
    // ------------------------------------------------------------------

    @Test
    void manualRebuildReturns202AndConflictsWithHeldLock() throws Exception {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");
        long item = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-01T09:00:00+08:00", null, null);
        insertStateEvent(item, null, todo, "2026-12-01T09:00:00+08:00");
        insertStateEvent(item, todo, done, "2026-12-02T09:00:00+08:00");

        ResponseEntity<String> response = exchange("/api/v1/admin/stats/rebuild",
                org.springframework.http.HttpMethod.POST,
                jsonEntity(Map.of("projectKey", key), adminToken()));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode data = body(response).path("data");
        assertThat(data.path("calcVersion").asInt()).isEqualTo(1);
        JsonNode projects = data.path("projects");
        assertThat(projects).hasSize(1);
        assertThat(projects.get(0).path("projectKey").asText()).isEqualTo(key);
        assertThat(projects.get(0).path("projectName").asText()).isNotBlank();
        assertThat(projects.get(0).path("status").asText()).isEqualTo("OK");
        assertThat(projects.get(0).path("intervalRows").isNumber()).isTrue();
        assertThat(projects.get(0).path("durationMs").isNumber()).isTrue();

        // 未指定 projectKey → 全部 ACTIVE 项目；本项目仍为 OK
        ResponseEntity<String> all = exchange("/api/v1/admin/stats/rebuild",
                org.springframework.http.HttpMethod.POST, jsonEntity(Map.of(), adminToken()));
        assertThat(all.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode allProjects = body(all).path("data").path("projects");
        assertThat(allProjects).isNotEmpty();
        JsonNode own = null;
        for (JsonNode project : allProjects) {
            if (key.equals(project.path("projectKey").asText())) {
                own = project;
            }
        }
        assertThat(own).as("all-project rebuild contains %s", key).isNotNull();
        assertThat(own.path("status").asText()).isEqualTo("OK");

        try (Connection connection = dataSource.getConnection()) {
            boolean locked;
            try (PreparedStatement lock = connection.prepareStatement(
                    "SELECT pg_try_advisory_lock(hashtext('steadtrack:stats:rebuild'))");
                    ResultSet rs = lock.executeQuery()) {
                locked = rs.next() && rs.getBoolean(1);
            }
            assertThat(locked).isTrue();
            try {
                ResponseEntity<String> conflict = exchange("/api/v1/admin/stats/rebuild",
                        org.springframework.http.HttpMethod.POST,
                        jsonEntity(Map.of("projectKey", key), adminToken()));
                assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                assertThat(body(conflict).path("code").asInt()).isEqualTo(5020);
            } finally {
                // 会话级锁必须与加锁在同一连接上释放
                try (PreparedStatement unlock = connection.prepareStatement(
                        "SELECT pg_advisory_unlock(hashtext('steadtrack:stats:rebuild'))");
                        ResultSet rs = unlock.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean(1)).isTrue();
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // k. 定时任务：夜间全量 + 每小时刷新（同一把锁）
    // ------------------------------------------------------------------

    @Test
    void scheduledJobsRebuildActiveProjects() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");
        long item = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-01T09:00:00+08:00", null, null);
        insertStateEvent(item, null, todo, "2026-12-01T09:00:00+08:00");
        insertStateEvent(item, todo, done, "2026-12-02T09:00:00+08:00");

        scheduler.nightlyFullRebuild();
        scheduler.hourlyRefresh();

        Long rows = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM stat_daily WHERE project_id = ?", Long.class, projectId);
        assertThat(rows).isPositive();
        Long okLogs = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM stat_rebuild_log
                 WHERE project_id = ? AND status = 'OK'
                """, Long.class, projectId);
        assertThat(okLogs).isGreaterThanOrEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Instant at(String value) {
        return OffsetDateTime.parse(value).toInstant();
    }

    private int dailyInt(long projectId, String date, String type, String column) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM stat_daily"
                        + " WHERE project_id = ? AND stat_date = ?::date AND item_type = ?",
                Integer.class, projectId, date, type);
        assertThat(value).as("stat_daily %s %s %s", date, type, column).isNotNull();
        return value;
    }

    private List<Map<String, Object>> intervalSnapshot(long projectId) {
        // 开放区间终点为本次重建的事务时间，跨秒重建时原始秒数会增长。
        // 每次都精确校验时长，再按稳定的区间边界和闭合区间时长比较两次快照。
        var rows = jdbcTemplate.queryForList("""
                SELECT item_id, item_type, category, entered_at, left_at,
                       CASE WHEN left_at IS NOT NULL THEN duration_seconds END AS closed_duration,
                       duration_seconds = EXTRACT(EPOCH FROM
                           (COALESCE(left_at, created_at) - entered_at))::bigint AS duration_correct,
                       is_reopen, calc_version
                  FROM fact_state_interval
                 WHERE project_id = ?
                 ORDER BY item_id, entered_at, category, left_at
                """, projectId);
        assertThat(rows).hasSize(3).allSatisfy(row -> assertThat(row.get("duration_correct")).isEqualTo(true));
        return rows;
    }

    private List<Map<String, Object>> dailySnapshot(long projectId) {
        return jdbcTemplate.queryForList("""
                SELECT stat_date, item_type, open_cnt, new_cnt, done_cnt, done_item_cnt,
                       reopen_cnt, canceled_cnt, avg_cycle_hours, cycle_sum_hours, cycle_cnt,
                       median_cycle_hours, overdue_cnt, calc_version
                  FROM stat_daily
                 WHERE project_id = ?
                 ORDER BY stat_date, item_type
                """, projectId);
    }
}