package com.steadtrack.stats;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * 工时统计接口（STEADTRACK-25）：聚合、年份过滤、项目范围、预估对比与权限校验。
 */
class StatsWorklogApiIT extends StatsTestSupport {

    @Test
    void aggregatesWorklogsByMonthUserProjectAndEstimate() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long itemA = insertItem(projectId, key, "TASK", todo, adminId(),
                "2026-01-01T09:00:00+08:00", null, null);
        long itemB = insertItem(projectId, key, "TASK", todo, adminId(),
                "2026-01-01T09:00:00+08:00", null, null);
        long itemDeleted = insertItem(projectId, key, "TASK", todo, adminId(),
                "2026-01-01T09:00:00+08:00", "2026-12-01T09:00:00+08:00", null);
        setEstimate(itemA, "10.00");
        setEstimate(itemDeleted, "5.00");

        String memberName = uniqueUsername();
        long memberId = createUser(memberName);

        insertWorklog(itemA, adminId(), LocalDate.of(2026, 1, 15), "2.00");
        insertWorklog(itemA, memberId, LocalDate.of(2026, 3, 2), "1.50");
        insertWorklog(itemB, memberId, LocalDate.of(2026, 3, 3), "4.00");
        insertWorklog(itemDeleted, adminId(), LocalDate.of(2026, 6, 1), "1.25");
        // 上年记录不参与 2026 年统计
        insertWorklog(itemA, adminId(), LocalDate.of(2025, 12, 31), "9.00");

        JsonNode data = getData(adminToken(),
                "/api/v1/stats/worklogs?project=" + key + "&year=2026");
        assertThat(data.path("projectKey").asText()).isEqualTo(key);
        assertThat(data.path("year").asInt()).isEqualTo(2026);

        JsonNode totals = data.path("totals");
        assertThat(totals.path("totalHours").decimalValue()).isEqualByComparingTo("8.75");
        assertThat(totals.path("worklogCount").asLong()).isEqualTo(4L);
        assertThat(totals.path("itemCount").asLong()).isEqualTo(3L);
        assertThat(totals.path("userCount").asLong()).isEqualTo(2L);
        assertThat(totals.path("estimatedItemCount").asLong()).isEqualTo(2L);
        assertThat(totals.path("estimateHours").decimalValue()).isEqualByComparingTo("15.00");
        assertThat(totals.path("estimateVarianceHours").decimalValue())
                .isEqualByComparingTo("-6.25");
        assertThat(totals.path("estimateVarianceRate").decimalValue())
                .isEqualByComparingTo("-0.4167");

        JsonNode months = data.path("months");
        assertThat(months).hasSize(12);
        assertThat(months.get(0).path("month").asText()).isEqualTo("2026-01");
        assertThat(months.get(0).path("hours").decimalValue()).isEqualByComparingTo("2.00");
        assertThat(months.get(1).path("hours").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(months.get(2).path("hours").decimalValue()).isEqualByComparingTo("5.50");
        assertThat(months.get(2).path("worklogCount").asLong()).isEqualTo(2L);
        assertThat(months.get(5).path("hours").decimalValue()).isEqualByComparingTo("1.25");

        JsonNode byUser = data.path("byUser");
        assertThat(byUser).hasSize(2);
        assertThat(byUser.get(0).path("userId").asLong()).isEqualTo(memberId);
        assertThat(byUser.get(0).path("userName").asText()).isEqualTo(memberName);
        assertThat(byUser.get(0).path("hours").decimalValue()).isEqualByComparingTo("5.50");
        assertThat(byUser.get(0).path("worklogCount").asLong()).isEqualTo(2L);
        assertThat(byUser.get(0).path("itemCount").asLong()).isEqualTo(2L);
        assertThat(byUser.get(0).path("share").decimalValue()).isEqualByComparingTo("0.6286");
        assertThat(byUser.get(1).path("userId").asLong()).isEqualTo(adminId());
        assertThat(byUser.get(1).path("hours").decimalValue()).isEqualByComparingTo("3.25");

        JsonNode byProject = data.path("byProject");
        assertThat(byProject).hasSize(1);
        assertThat(byProject.get(0).path("projectKey").asText()).isEqualTo(key);
        assertThat(byProject.get(0).path("hours").decimalValue())
                .isEqualByComparingTo("8.75");
        assertThat(byProject.get(0).path("share").decimalValue()).isEqualByComparingTo("1.0000");

        // 空年份：12 个月仍返回，全部为 0，且无预估时偏差为 null
        JsonNode empty = getData(adminToken(),
                "/api/v1/stats/worklogs?project=" + key + "&year=2030");
        assertThat(empty.path("months")).hasSize(12);
        assertThat(empty.path("totals").path("totalHours").decimalValue())
                .isEqualByComparingTo("0.00");
        assertThat(empty.path("totals").path("estimateVarianceHours").isNull()).isTrue();
        assertThat(empty.path("byUser")).isEmpty();
    }

    @Test
    void scopesAggregateToAccessibleProjectsAndChecksPermissions() {
        String userOneName = uniqueUsername();
        long userOneId = createUser(userOneName);
        String userTwoName = uniqueUsername();
        long userTwoId = createUser(userTwoName);
        String userOneToken = loginAccessToken(userOneName, PASSWORD);

        String keyOne = nextKey();
        long p1 = createProject(keyOne, userOneId);
        String keyTwo = nextKey();
        long p2 = createProject(keyTwo, userTwoId);

        long itemOne = insertItem(p1, keyOne, "TASK", stateId(states(adminToken(), keyOne), "todo"),
                adminId(), "2026-02-01T09:00:00+08:00", null, null);
        long itemTwo = insertItem(p2, keyTwo, "TASK", stateId(states(adminToken(), keyTwo), "todo"),
                adminId(), "2026-02-01T09:00:00+08:00", null, null);
        insertWorklog(itemOne, userOneId, LocalDate.of(2026, 2, 10), "3.00");
        insertWorklog(itemTwo, userTwoId, LocalDate.of(2026, 2, 11), "6.00");

        // 普通用户聚合：只包含自己参与的 ACTIVE 项目
        JsonNode own = getData(userOneToken, "/api/v1/stats/worklogs?year=2026");
        assertThat(own.path("projectKey").isNull()).isTrue();
        assertThat(own.path("totals").path("totalHours").decimalValue())
                .isEqualByComparingTo("3.00");
        JsonNode ownProjects = own.path("byProject");
        assertThat(ownProjects).hasSize(1);
        assertThat(ownProjects.get(0).path("projectKey").asText()).isEqualTo(keyOne);

        // 管理员聚合按项目拆分，包含两个项目且按工时倒序
        JsonNode all = getData(adminToken(), "/api/v1/stats/worklogs?year=2026");
        JsonNode projects = all.path("byProject");
        assertThat(findProject(projects, keyOne).path("hours").decimalValue())
                .isEqualByComparingTo("3.00");
        assertThat(findProject(projects, keyTwo).path("hours").decimalValue())
                .isEqualByComparingTo("6.00");
        assertThat(projects.get(0).path("hours").decimalValue())
                .isGreaterThanOrEqualTo(projects.get(1).path("hours").decimalValue());

        // 非成员指定项目 → 403 3010
        ResponseEntity<String> denied = exchange("/api/v1/stats/worklogs?project=" + keyTwo
                + "&year=2026", HttpMethod.GET, emptyEntity(userOneToken));
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(denied).path("code").asInt()).isEqualTo(3010);

        // 项目不存在 → 404 3001
        ResponseEntity<String> missing = exchange("/api/v1/stats/worklogs?project=ZZZZZZ&year=2026",
                HttpMethod.GET, emptyEntity(userOneToken));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(missing).path("code").asInt()).isEqualTo(3001);

        // 参数校验：缺失 / 非法 → 5001，越界 → 5002
        ResponseEntity<String> missingYear = exchange("/api/v1/stats/worklogs?project=" + keyOne,
                HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(missingYear.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(missingYear).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> badYear = exchange("/api/v1/stats/worklogs?project=" + keyOne
                + "&year=abc", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(badYear.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badYear).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> outOfRange = exchange("/api/v1/stats/worklogs?project=" + keyOne
                + "&year=1999", HttpMethod.GET, emptyEntity(adminToken()));
        assertThat(outOfRange.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(outOfRange).path("code").asInt()).isEqualTo(5002);
    }

    private void setEstimate(long itemId, String hours) {
        jdbcTemplate.update("UPDATE work_item SET estimate_hours = ? WHERE id = ?",
                new BigDecimal(hours), itemId);
    }

    private void insertWorklog(long itemId, long userId, LocalDate workDate, String hours) {
        jdbcTemplate.update("""
                INSERT INTO worklog (item_id, user_id, work_date, hours)
                VALUES (?, ?, ?::date, ?)
                """, itemId, userId, workDate, new BigDecimal(hours));
    }

    private static JsonNode findProject(JsonNode projects, String key) {
        for (JsonNode project : projects) {
            if (key.equals(project.path("projectKey").asText())) {
                return project;
            }
        }
        throw new AssertionError("未找到 projectKey=" + key + " in " + projects);
    }
}
