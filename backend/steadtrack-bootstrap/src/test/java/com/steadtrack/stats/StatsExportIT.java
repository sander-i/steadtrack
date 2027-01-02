package com.steadtrack.stats;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.stats.service.CsvUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * P6 FR-EXPORT-01 集成测试：月报/年报/工作项 CSV、权限、筛选、RFC 4180、
 * BOM、口径行、错误码与归档导出。
 */
class StatsExportIT extends StatsTestSupport {

    // ------------------------------------------------------------------
    // a. 月度 CSV
    // ------------------------------------------------------------------

    @Test
    void monthlyCsvHasBomCommentsChineseHeaderAndTwelveRows() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");

        long a = insertItem(projectId, key, "TASK", done, adminId(),
                "2026-11-28T09:00:00+08:00", null, null);
        insertStateEvent(a, null, todo, "2026-11-28T09:00:00+08:00");
        insertStateEvent(a, todo, done, "2026-12-03T10:00:00+08:00");
        long b = insertItem(projectId, key, "BUG", done, adminId(),
                "2026-12-01T09:00:00+08:00", null, null);
        insertStateEvent(b, null, todo, "2026-12-01T09:00:00+08:00");
        insertStateEvent(b, todo, done, "2026-12-05T10:00:00+08:00");
        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 12));

        ResponseEntity<String> response = export(adminToken(),
                "/api/v1/stats/export?type=monthly&project=" + key + "&year=2026");
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        MediaType contentType = response.getHeaders().getContentType();
        assertThat(contentType).isNotNull();
        assertThat(contentType.getType()).isEqualTo("text");
        assertThat(contentType.getSubtype()).isEqualTo("csv");
        assertThat(contentType.getCharset()).isNotNull();
        assertThat(contentType.getCharset().name()).isEqualToIgnoringCase("UTF-8");

        String body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.charAt(0)).isEqualTo(CsvUtils.BOM);
        assertThat(body).contains("# 导出类型：月度报表")
                .contains("# 项目：" + key)
                .contains("# 统计年份：2026")
                .contains("# 统计范围：2026-01 至 2026-12")
                .contains("# calcVersion: ")
                .contains("完成次数口径")
                .contains("完成率口径")
                .contains("周期口径")
                .contains("逾期口径");

        String disposition = response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertThat(disposition).startsWith("attachment; filename=\"steadtrack-monthly-" + key + "-")
                .contains("filename*=UTF-8''steadtrack-monthly-" + key + "-");

        List<List<String>> rows = parseCsv(body);
        List<String> header = rows.get(0);
        assertThat(header).containsExactlyElementsOf(
                com.steadtrack.stats.service.StatsExportService.MONTHLY_HEADER);
        assertThat(header.get(0)).isEqualTo("月份");
        assertThat(rows).hasSize(13); // 表头 + 12 个月

        JsonNode december = getData(adminToken(), "/api/v1/stats/monthly?project=" + key
                + "&from=2026-12&to=2026-12").path("months").get(0);
        List<String> decRow = findRow(rows, "2026-12");
        assertThat(decRow).hasSize(14);
        assertThat(decRow.get(1)).isEqualTo(december.path("newCnt").asText());
        assertThat(decRow.get(2)).isEqualTo(december.path("byType").path("REQUIREMENT").asText());
        assertThat(decRow.get(3)).isEqualTo(december.path("byType").path("BUG").asText());
        assertThat(decRow.get(4)).isEqualTo(december.path("byType").path("TASK").asText());
        assertThat(decRow.get(5)).isEqualTo(december.path("doneCnt").asText());
        assertThat(decRow.get(6)).isEqualTo(december.path("doneItemCnt").asText());
        assertThat(decRow.get(7)).isEqualTo(december.path("openingCnt").asText());
        assertThat(new BigDecimal(decRow.get(8))).isEqualByComparingTo(
                december.path("doneRate").decimalValue());
        assertThat(decRow.get(9)).isEqualTo(december.path("reopenCnt").asText());
        assertThat(decRow.get(10)).isEqualTo(december.path("canceledCnt").asText());
        assertThat(decRow.get(13)).isEqualTo(december.path("overdueCnt").asText());

        // 指定 month 时只导出该月
        ResponseEntity<String> oneMonth = export(adminToken(),
                "/api/v1/stats/export?type=monthly&project=" + key + "&month=2026-12");
        assertThat(parseCsv(oneMonth.getBody())).hasSize(2);
        assertThat(parseCsv(oneMonth.getBody()).get(1).get(0)).isEqualTo("2026-12");
    }

    @Test
    void monthlyWithoutProjectAggregatesAccessibleProjects() {
        ResponseEntity<String> response = export(adminToken(), "/api/v1/stats/export?type=monthly"
                + "&year=2026&month=2026-12");
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        List<List<String>> rows = parseCsv(response.getBody());
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsExactlyElementsOf(
                com.steadtrack.stats.service.StatsExportService.MONTHLY_HEADER);
        assertThat(response.getBody()).contains("# 项目：全部项目");
        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .contains("steadtrack-monthly-ALL-");
    }

    // ------------------------------------------------------------------
    // b. 年度 CSV
    // ------------------------------------------------------------------

    @Test
    void annualCsvHasFiveYearsAndMatchesAnnualStats() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");
        long item = insertItem(projectId, key, "REQUIREMENT", done, adminId(),
                "2026-11-01T09:00:00+08:00", null, null);
        insertStateEvent(item, null, todo, "2026-11-01T09:00:00+08:00");
        insertStateEvent(item, todo, done, "2026-12-02T09:00:00+08:00");
        rebuild(key, YearMonth.of(2026, 11), YearMonth.of(2026, 12));

        ResponseEntity<String> response = export(adminToken(),
                "/api/v1/stats/export?type=annual&project=" + key + "&year=2026");
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().charAt(0)).isEqualTo(CsvUtils.BOM);
        assertThat(response.getBody()).contains("# 导出类型：年度报表")
                .contains("# 统计范围：2022 至 2026")
                .contains("# calcVersion: ");
        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .contains("steadtrack-annual-" + key + "-");

        List<List<String>> rows = parseCsv(response.getBody());
        assertThat(rows.get(0)).containsExactlyElementsOf(
                com.steadtrack.stats.service.StatsExportService.ANNUAL_HEADER);
        assertThat(rows).hasSize(6); // 表头 + 5 年
        assertThat(rows.subList(1, 6)).extracting(row -> row.get(0))
                .containsExactly("2022", "2023", "2024", "2025", "2026");

        JsonNode annual = getData(adminToken(),
                "/api/v1/stats/annual?project=" + key + "&year=2026");
        JsonNode year2026 = annual.path("years").get(4);
        List<String> row2026 = rows.get(5);
        assertThat(row2026.get(1)).isEqualTo(year2026.path("newCnt").asText());
        assertThat(row2026.get(2)).isEqualTo(
                year2026.path("doneByType").path("REQUIREMENT").asText());
        assertThat(row2026.get(5)).isEqualTo(year2026.path("doneCnt").asText());
        assertThat(row2026.get(6)).isEqualTo(annual.path("totals").path("doneItemCnt").asText());
        assertThat(new BigDecimal(row2026.get(7))).isEqualByComparingTo(
                annual.path("totals").path("doneRate").decimalValue());
    }

    // ------------------------------------------------------------------
    // c. 工作项 CSV：项目必填、筛选、RFC 4180、排序、0 行、非法类型
    // ------------------------------------------------------------------

    @Test
    void itemsCsvRequiresProjectAndHonoursFiltersAndRfc4180() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        long done = stateId(states, "done");

        long bug = insertItem(projectId, key, "BUG", todo, adminId(),
                "2026-12-01T09:00:00+08:00", null, LocalDate.of(2026, 12, 20));
        jdbcTemplate.update("""
                UPDATE work_item
                   SET title = ?, labels = ARRAY[?, ?]::text[], module = ?,
                       priority = ?, start_date = DATE '2026-12-01',
                       updated_at = ?::timestamptz
                 WHERE id = ?
                """, "缺陷, \"引号\"\n换行", "a,b", "c", "core", "P1",
                "2026-12-05T10:00:00+08:00", bug);
        insertItem(projectId, key, "TASK", done, adminId(),
                "2026-12-02T09:00:00+08:00", null, null);

        // 项目必填 → 5003
        ResponseEntity<String> missingProject = export(adminToken(),
                "/api/v1/stats/export?type=items");
        assertThat(missingProject.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(missingProject).path("code").asInt()).isEqualTo(5003);
        assertThat(missingProject.getHeaders().getContentType())
                .isEqualTo(MediaType.APPLICATION_JSON);

        // 非法导出类型 → 5012
        ResponseEntity<String> badType = export(adminToken(),
                "/api/v1/stats/export?type=xml&project=" + key);
        assertThat(badType.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badType).path("code").asInt()).isEqualTo(5012);

        // 筛选：额外 type 值作为工作项类型条件，只导出 BUG
        ResponseEntity<String> bugsOnly = export(adminToken(),
                "/api/v1/stats/export?type=items&type=BUG&project=" + key);
        assertThat(bugsOnly.getStatusCode()).as(bugsOnly.getBody()).isEqualTo(HttpStatus.OK);
        List<List<String>> bugRows = parseCsv(bugsOnly.getBody());
        assertThat(bugRows.get(0)).containsExactlyElementsOf(
                com.steadtrack.stats.service.StatsExportService.ITEMS_HEADER);
        assertThat(bugRows).hasSize(2);
        assertThat(bugRows.get(1).get(0)).startsWith(key + "-");
        assertThat(bugRows.get(1).get(2)).isEqualTo("BUG");
        // RFC 4180：逗号/双引号/换行完整还原
        assertThat(bugRows.get(1).get(1)).isEqualTo("缺陷, \"引号\"\n换行");
        assertThat(bugRows.get(1).get(9)).isEqualTo("a,b,c");
        assertThat(bugRows.get(1).get(10)).isEqualTo("2026-12-01");
        assertThat(bugRows.get(1).get(11)).isEqualTo("2026-12-20");
        assertThat(bugRows.get(1).get(13)).isEqualTo("2026-12-01 09:00:00");

        // itemType 别名 + 状态筛选
        ResponseEntity<String> doneOnly = export(adminToken(),
                "/api/v1/stats/export?type=items&itemType=TASK&state=" + done + "&project=" + key);
        List<List<String>> doneRows = parseCsv(doneOnly.getBody());
        assertThat(doneRows).hasSize(2);
        assertThat(doneRows.get(1).get(2)).isEqualTo("TASK");
        assertThat(doneRows.get(1).get(3)).isEqualTo("已完成");

        // 逗号分隔写法：type=items,BUG
        ResponseEntity<String> commaForm = export(adminToken(),
                "/api/v1/stats/export?type=items,BUG&project=" + key);
        assertThat(parseCsv(commaForm.getBody())).hasSize(2);

        // 默认 updatedAt desc：BUG 在上一步被更新（updated_at=now），TASK 保持创建时间
        ResponseEntity<String> all = export(adminToken(),
                "/api/v1/stats/export?type=items&project=" + key);
        List<List<String>> allRows = parseCsv(all.getBody());
        assertThat(allRows).hasSize(3);
        assertThat(allRows.get(1).get(2)).as(all.getBody()).isEqualTo("BUG");

        // 显式排序：sort=createdAt,desc → TASK（12-02）在 BUG（12-01）之前
        ResponseEntity<String> sorted = export(adminToken(),
                "/api/v1/stats/export?type=items&project=" + key + "&sort=createdAt,desc");
        List<List<String>> sortedRows = parseCsv(sorted.getBody());
        assertThat(sortedRows.get(1).get(2)).as(sorted.getBody()).isEqualTo("TASK");

        // 0 行 → 5010
        String emptyKey = nextKey();
        createProject(emptyKey);
        ResponseEntity<String> empty = export(adminToken(),
                "/api/v1/stats/export?type=items&project=" + emptyKey);
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(empty).path("code").asInt()).isEqualTo(5010);
    }

    @Test
    void itemsExportRejectsNonMembersAndAllowsViewersAndArchivedProjects() {
        String key = nextKey();
        long projectId = createProject(key);
        JsonNode states = states(adminToken(), key);
        long todo = stateId(states, "todo");
        insertItem(projectId, key, "TASK", todo, adminId(),
                "2026-12-01T09:00:00+08:00", null, null);

        // 非成员 → 3010
        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);
        ResponseEntity<String> denied = export(outsiderToken,
                "/api/v1/stats/export?type=items&project=" + key);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(denied).path("code").asInt()).isEqualTo(3010);

        // VIEWER 角色具备 EXPORT 能力
        String viewerName = uniqueUsername();
        long viewerId = createUser(viewerName);
        ResponseEntity<String> invite = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", viewerId, "role", "VIEWER"),
                        adminToken()));
        assertThat(invite.getStatusCode()).as(invite.getBody()).isEqualTo(HttpStatus.OK);
        String viewerToken = loginAccessToken(viewerName, PASSWORD);
        ResponseEntity<String> viewerExport = export(viewerToken,
                "/api/v1/stats/export?type=items&project=" + key);
        assertThat(viewerExport.getStatusCode()).as(viewerExport.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(parseCsv(viewerExport.getBody())).hasSize(2);

        // 归档项目仍可导出历史
        ResponseEntity<String> archive = exchange("/api/v1/projects/" + key + "/archive",
                HttpMethod.POST, emptyEntity(adminToken()));
        assertThat(archive.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<String> archivedExport = export(adminToken(),
                "/api/v1/stats/export?type=items&project=" + key);
        assertThat(archivedExport.getStatusCode()).as(archivedExport.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(parseCsv(archivedExport.getBody())).hasSize(2);
        assertThat(archivedExport.getBody()).contains("# 项目：" + key);
    }

    // ------------------------------------------------------------------
    // 参数校验
    // ------------------------------------------------------------------

    @Test
    void rejectsInvalidPeriodParameters() {
        String key = nextKey();
        createProject(key);

        ResponseEntity<String> badMonth = export(adminToken(),
                "/api/v1/stats/export?type=monthly&project=" + key + "&month=2026-13");
        assertThat(badMonth.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badMonth).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> mismatch = export(adminToken(),
                "/api/v1/stats/export?type=monthly&project=" + key
                        + "&year=2025&month=2026-12");
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(mismatch).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> badYear = export(adminToken(),
                "/api/v1/stats/export?type=annual&project=" + key + "&year=abc");
        assertThat(badYear.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badYear).path("code").asInt()).isEqualTo(5001);

        ResponseEntity<String> outOfRange = export(adminToken(),
                "/api/v1/stats/export?type=annual&project=" + key + "&year=1999");
        assertThat(outOfRange.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(outOfRange).path("code").asInt()).isEqualTo(5002);

        ResponseEntity<String> missingType = export(adminToken(), "/api/v1/stats/export");
        assertThat(missingType.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(missingType).path("code").asInt()).isEqualTo(5012);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private ResponseEntity<String> export(String token, String url) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers),
                String.class);
    }

    private static List<String> findRow(List<List<String>> rows, String firstColumn) {
        for (int i = 1; i < rows.size(); i++) {
            if (firstColumn.equals(rows.get(i).get(0))) {
                return rows.get(i);
            }
        }
        throw new AssertionError("未找到 " + firstColumn + " in " + rows);
    }

    /**
     * RFC 4180 解析（支持引号内逗号/换行）；返回表头与数据行，过滤 {@code #} 口径行。
     */
    static List<List<String>> parseCsv(String body) {
        assertThat(body).isNotNull();
        String text = body;
        if (!text.isEmpty() && text.charAt(0) == CsvUtils.BOM) {
            text = text.substring(1);
        }
        List<List<String>> all = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else if (ch == '"') {
                inQuotes = true;
            } else if (ch == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (ch == '\r') {
                // 忽略，行由 \n 结束
            } else if (ch == '\n') {
                row.add(field.toString());
                field.setLength(0);
                all.add(row);
                row = new ArrayList<>();
            } else {
                field.append(ch);
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            all.add(row);
        }
        List<List<String>> rows = new ArrayList<>();
        for (List<String> parsed : all) {
            boolean comment = parsed.size() == 1 && parsed.get(0).startsWith("#");
            if (!comment) {
                rows.add(parsed);
            }
        }
        return rows;
    }
}