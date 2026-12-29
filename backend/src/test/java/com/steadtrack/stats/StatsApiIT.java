package com.steadtrack.stats;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.stats.service.StatsAccessService;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * P5 接口契约测试：月度/年度/周期/逾期、补 0、完成率上限、权限与参数校验。
 */
class StatsApiIT extends StatsTestSupport {

    // ------------------------------------------------------------------
    // 月度：区间内每个月都返回 + byType 三键恒存在
    // ------------------------------------------------------------------

    @Test
    void monthlyFillsEveryMonthIncludingEmptyOnes() {
        String key = nextKey();
        createProject(key);

        JsonNode data = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-10&to=2026-12");
        assertThat(data.path("projectKey").asText()).isEqualTo(key);
        assertThat(data.path("from").asText()).isEqualTo("2026-10");
        assertThat(data.path("to").asText()).isEqualTo("2026-12");
        JsonNode months = data.path("months");
        assertThat(months).hasSize(3);
        assertThat(months.get(0).path("month").asText()).isEqualTo("2026-10");
        assertThat(months.get(1).path("month").asText()).isEqualTo("2026-11");
        assertThat(months.get(2).path("month").asText()).isEqualTo("2026-12");
        for (JsonNode month : months) {
            assertThat(month.path("newCnt").asInt()).isZero();
            assertThat(month.path("doneCnt").asInt()).isZero();
            assertThat(month.path("doneItemCnt").asInt()).isZero();
            assertThat(month.path("openingCnt").asInt()).isZero();
            assertThat(month.path("doneRate").isNull()).isTrue();
            assertThat(month.path("byType").size()).isEqualTo(3);
            assertThat(month.path("byType").path("REQUIREMENT").asInt()).isZero();
            assertThat(month.path("byType").path("BUG").asInt()).isZero();
            assertThat(month.path("byType").path("TASK").asInt()).isZero();
        }
        assertThat(data.path("totals").path("newCnt").asInt()).isZero();
        assertThat(data.path("totals").path("doneCnt").asInt()).isZero();
        assertThat(data.path("totals").path("doneItemCnt").asInt()).isZero();
    }

    // ------------------------------------------------------------------
    // 完成率上限：分母不足时截断为 1.0
    // ------------------------------------------------------------------

    @Test
    void doneRateIsCappedAtOneWhenDenominatorIsIncomplete() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");

        // A：12 月创建、12 月完成（new_cnt=1）
        long a = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-01T09:00:00+08:00", null, null);
        insertStateEvent(a, null, todo, "2026-12-01T09:00:00+08:00");
        insertStateEvent(a, todo, done, "2026-12-02T09:00:00+08:00");
        // B：11 月创建、12 月完成；只重建 12 月 → 11-30 无快照，期初为 0
        long b = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-11-01T09:00:00+08:00", null, null);
        insertStateEvent(b, null, todo, "2026-11-01T09:00:00+08:00");
        insertStateEvent(b, todo, done, "2026-12-03T09:00:00+08:00");

        rebuild(key, YearMonth.of(2026, 12), YearMonth.of(2026, 12));

        JsonNode dec = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-12&to=2026-12").path("months").get(0);
        assertThat(dec.path("newCnt").asInt()).isEqualTo(1);
        assertThat(dec.path("openingCnt").asInt()).isZero();
        assertThat(dec.path("doneItemCnt").asInt()).isEqualTo(2);
        assertThat(dec.path("doneRate").decimalValue()).isEqualByComparingTo("1.0000");
    }

    // ------------------------------------------------------------------
    // 年度：固定最近 5 年 + 无数据补 0
    // ------------------------------------------------------------------

    @Test
    void annualReturnsFiveYearsZeroFilled() {
        String key = nextKey();
        createProject(key);

        JsonNode data = getData(adminToken(), "/api/v1/stats/annual?project=" + key
                + "&year=2026");
        assertThat(data.path("projectKey").asText()).isEqualTo(key);
        assertThat(data.path("year").asInt()).isEqualTo(2026);
        JsonNode years = data.path("years");
        assertThat(years).hasSize(5);
        int[] expected = {2022, 2023, 2024, 2025, 2026};
        for (int i = 0; i < expected.length; i++) {
            assertThat(years.get(i).path("year").asInt()).isEqualTo(expected[i]);
            assertThat(years.get(i).path("newCnt").asInt()).isZero();
            assertThat(years.get(i).path("doneCnt").asInt()).isZero();
            assertThat(years.get(i).path("doneByType").size()).isEqualTo(3);
        }
        JsonNode totals = data.path("totals");
        assertThat(totals.path("year").asInt()).isEqualTo(2026);
        assertThat(totals.path("newCnt").asInt()).isZero();
        assertThat(totals.path("doneCnt").asInt()).isZero();
        assertThat(totals.path("doneItemCnt").asInt()).isZero();
        assertThat(totals.path("doneRate").isNull()).isTrue();
    }

    // ------------------------------------------------------------------
    // 周期：按类型 + 总体；无样本 null/0
    // ------------------------------------------------------------------

    @Test
    void cycleComputesMedianAndP90PerTypeAndOverall() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");

        // 两个需求：周期 10h 与 20h → median 15.0，p90 19.0
        long r1 = insertItem(projectId, key, "REQUIREMENT", done, adminId(),
                "2026-12-01T00:00:00+08:00", null, null);
        insertStateEvent(r1, null, todo, "2026-12-01T00:00:00+08:00");
        insertStateEvent(r1, todo, done, "2026-12-01T10:00:00+08:00");
        long r2 = insertItem(projectId, key, "REQUIREMENT", done, adminId(),
                "2026-12-01T00:00:00+08:00", null, null);
        insertStateEvent(r2, null, todo, "2026-12-01T00:00:00+08:00");
        insertStateEvent(r2, todo, done, "2026-12-01T20:00:00+08:00");

        rebuild(key, YearMonth.of(2026, 12), YearMonth.of(2026, 12));

        JsonNode data = getData(adminToken(), "/api/v1/stats/cycle?project=" + key
                + "&from=2026-12&to=2026-12");
        JsonNode types = data.path("types");
        assertThat(types).hasSize(3);
        JsonNode requirement = findType(types, "REQUIREMENT");
        assertThat(requirement.path("medianHours").decimalValue())
                .isEqualByComparingTo("15.0");
        assertThat(requirement.path("p90Hours").decimalValue())
                .isEqualByComparingTo("19.0");
        assertThat(requirement.path("count").asLong()).isEqualTo(2);
        assertThat(findType(types, "BUG").path("medianHours").isNull()).isTrue();
        assertThat(findType(types, "BUG").path("count").asLong()).isZero();
        assertThat(findType(types, "TASK").path("count").asLong()).isZero();

        assertThat(data.path("overall").path("medianHours").decimalValue())
                .isEqualByComparingTo("15.0");
        assertThat(data.path("overall").path("p90Hours").decimalValue())
                .isEqualByComparingTo("19.0");
        assertThat(data.path("overall").path("count").asLong()).isEqualTo(2);
        assertThat(data.path("reopens").path("count").asLong()).isZero();
        assertThat(data.path("reopens").path("redone").asLong()).isZero();
        assertThat(data.path("reopens").path("rate").decimalValue())
                .isEqualByComparingTo("0.0000");

        // 无样本项目：median/p90 null，count 0，重开率 null
        String emptyKey = nextKey();
        createProject(emptyKey);
        JsonNode empty = getData(adminToken(), "/api/v1/stats/cycle?project=" + emptyKey
                + "&from=2026-12&to=2026-12");
        assertThat(empty.path("overall").path("medianHours").isNull()).isTrue();
        assertThat(empty.path("overall").path("count").asLong()).isZero();
        assertThat(empty.path("types")).hasSize(3);
        assertThat(empty.path("reopens").path("rate").isNull()).isTrue();
    }

    // ------------------------------------------------------------------
    // 逾期：当前时点快照、按类型/项目、分母 0 → null
    // ------------------------------------------------------------------

    @Test
    void overdueSnapshotByTypeAndProject() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long doing = stateId(states, "doing");
        long done = stateId(states, "done");
        long canceled = stateId(states, "canceled");
        LocalDate today = LocalDate.now(StatsAccessService.SHANGHAI);

        insertItem(projectId, key, "BUG", doing, adminId(), "2026-11-01T09:00:00+08:00",
                null, today.minusDays(2));
        insertItem(projectId, key, "TASK", todo, adminId(), "2026-11-01T09:00:00+08:00",
                null, today.minusDays(1));
        insertItem(projectId, key, "TASK", done, adminId(), "2026-11-01T09:00:00+08:00",
                null, today.minusDays(3));
        insertItem(projectId, key, "BUG", canceled, adminId(), "2026-11-01T09:00:00+08:00",
                null, today.minusDays(3));
        insertItem(projectId, key, "REQUIREMENT", doing, adminId(), "2026-11-01T09:00:00+08:00",
                null, null);
        insertItem(projectId, key, "BUG", doing, adminId(), "2026-11-01T09:00:00+08:00",
                "2026-11-15T09:00:00+08:00", today.minusDays(2));

        JsonNode data = getData(adminToken(), "/api/v1/stats/overdue?project=" + key);
        assertThat(data.path("count").asLong()).isEqualTo(2);
        assertThat(data.path("openTotal").asLong()).isEqualTo(3);
        assertThat(data.path("rate").decimalValue()).isEqualByComparingTo("0.6667");
        assertThat(data.path("avgDays").decimalValue()).isEqualByComparingTo("1.5");
        JsonNode byType = data.path("byType");
        assertThat(byType).hasSize(2);
        assertThat(findType(byType, "BUG").path("count").asLong()).isEqualTo(1);
        assertThat(findType(byType, "TASK").path("count").asLong()).isEqualTo(1);
        JsonNode byProject = data.path("byProject");
        assertThat(byProject).hasSize(1);
        assertThat(byProject.get(0).path("projectKey").asText()).isEqualTo(key);
        assertThat(byProject.get(0).path("count").asLong()).isEqualTo(2);
        assertThat(byProject.get(0).path("openTotal").asLong()).isEqualTo(3);
        assertThat(byProject.get(0).path("rate").decimalValue())
                .isEqualByComparingTo("0.6667");

        // 分母 0 → rate/avgDays null
        String emptyKey = nextKey();
        createProject(emptyKey);
        JsonNode empty = getData(adminToken(), "/api/v1/stats/overdue?project=" + emptyKey);
        assertThat(empty.path("count").asLong()).isZero();
        assertThat(empty.path("openTotal").asLong()).isZero();
        assertThat(empty.path("rate").isNull()).isTrue();
        assertThat(empty.path("avgDays").isNull()).isTrue();
        assertThat(empty.path("byType")).isEmpty();
        assertThat(empty.path("byProject")).hasSize(1);
        assertThat(empty.path("byProject").get(0).path("count").asLong()).isZero();
    }

    // ------------------------------------------------------------------
    // 权限与聚合范围
    // ------------------------------------------------------------------

    @Test
    void permissionsAndAggregateScope() {
        String userOneName = uniqueUsername();
        long userOneId = createUser(userOneName);
        String userTwoName = uniqueUsername();
        long userTwoId = createUser(userTwoName);
        String userOneToken = loginAccessToken(userOneName, PASSWORD);

        String keyOne = nextKey();
        long p1 = createProject(keyOne, userOneId);
        String keyTwo = nextKey();
        long p2 = createProject(keyTwo, userTwoId);
        String archivedKey = nextKey();
        long p3 = createProject(archivedKey, userOneId);

        for (long projectId : List.of(p1, p2, p3)) {
            JsonNode states = states(adminToken(), projectId == p1 ? keyOne
                    : projectId == p2 ? keyTwo : archivedKey);
            long todo = stateId(states, "todo");
            long done = stateId(states, "done");
            long item = insertItem(projectId, projectId == p1 ? keyOne
                    : projectId == p2 ? keyTwo : archivedKey, "TASK", done, adminId(),
                    "2026-12-01T09:00:00+08:00", null, null);
            insertStateEvent(item, null, todo, "2026-12-01T09:00:00+08:00");
            insertStateEvent(item, todo, done, "2026-12-02T09:00:00+08:00");
        }
        rebuild(keyOne, YearMonth.of(2026, 12), YearMonth.of(2026, 12));
        rebuild(keyTwo, YearMonth.of(2026, 12), YearMonth.of(2026, 12));
        assertThat(exchange("/api/v1/projects/" + archivedKey + "/archive", HttpMethod.POST,
                emptyEntity(adminToken())).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // 普通用户聚合：只含自己参与的 ACTIVE 项目（归档项目不参与）
        JsonNode own = getData(userOneToken, "/api/v1/stats/monthly?from=2026-12&to=2026-12");
        assertThat(own.path("projectKey").isNull()).isTrue();
        assertThat(own.path("months").get(0).path("doneCnt").asInt()).isEqualTo(1);
        assertThat(own.path("totals").path("doneCnt").asInt()).isEqualTo(1);

        // 非成员 → 403 3010
        ResponseEntity<String> denied = exchange("/api/v1/stats/monthly?project=" + keyTwo
                + "&from=2026-12&to=2026-12", HttpMethod.GET, emptyEntity(userOneToken));
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(denied).path("code").asInt()).isEqualTo(3010);

        // 项目不存在 → 404 3001
        ResponseEntity<String> missing = exchange("/api/v1/stats/monthly?project=ZZZZZZ"
                + "&from=2026-12&to=2026-12", HttpMethod.GET, emptyEntity(userOneToken));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(missing).path("code").asInt()).isEqualTo(3001);

        // 归档项目仍可按 key 查询
        JsonNode archived = getData(userOneToken, "/api/v1/stats/monthly?project="
                + archivedKey + "&from=2026-12&to=2026-12");
        assertThat(archived.path("months").get(0).path("doneCnt").asInt()).isEqualTo(1);

        // 非管理员手动重建 → 403 2009
        ResponseEntity<String> forbiddenRebuild = exchange("/api/v1/admin/stats/rebuild",
                HttpMethod.POST, jsonEntity(Map.of(), userOneToken));
        assertThat(forbiddenRebuild.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(forbiddenRebuild).path("code").asInt()).isEqualTo(2009);

        // 管理员聚合包含两个 ACTIVE 项目（可能还有其他测试项目）
        JsonNode all = getData(adminToken(), "/api/v1/stats/monthly?from=2026-12&to=2026-12");
        assertThat(all.path("totals").path("doneCnt").asInt()).isGreaterThanOrEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 参数校验：5001 / 5002
    // ------------------------------------------------------------------

    @Test
    void rejectsInvalidPeriodsAndYears() {
        String key = nextKey();
        createProject(key);

        ResponseEntity<String> missingFrom = exchange("/api/v1/stats/monthly?project=" + key
                + "&to=2026-12", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(missingFrom.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(missingFrom).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> reversed = exchange("/api/v1/stats/monthly?project=" + key
                + "&from=2026-12&to=2026-01", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(reversed.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(reversed).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> tooLong = exchange("/api/v1/stats/monthly?project=" + key
                + "&from=2026-01&to=2029-01", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(tooLong.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(tooLong).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> badMonth = exchange("/api/v1/stats/monthly?project=" + key
                + "&from=2026-13&to=2026-12", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(badMonth.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badMonth).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> badYear = exchange("/api/v1/stats/annual?project=" + key
                + "&year=abc", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(badYear.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badYear).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> outOfRange = exchange("/api/v1/stats/annual?project=" + key
                + "&year=1999", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(outOfRange.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(outOfRange).path("code").asInt()).isEqualTo(5002);

        ResponseEntity<String> cycleMissing = exchange("/api/v1/stats/cycle?project=" + key
                + "&from=2026-01", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(cycleMissing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(cycleMissing).path("code").asInt()).isEqualTo(5001);
    }

    private static JsonNode findType(JsonNode array, String type) {
        for (JsonNode node : array) {
            if (type.equals(node.path("type").asText())) {
                return node;
            }
        }
        throw new AssertionError("未找到 type=" + type + " in " + array);
    }
}