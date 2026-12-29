package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-34 集成测试：跨项目任务池列表/概览、8 种状态到 4 个视图映射、筛选/分页、
 * 管理员与普通成员可见范围、扩展展示字段与触发方式/配置来源。
 */
class AiJobPoolIT extends AiTestSupport {

    @Test
    void poolMapsEightStatusesFiltersPaginatesAndEnforcesMembership() {
        String admin = adminToken();
        String key = nextKey();
        String otherKey = nextKey();
        createProject(admin, key);
        createProject(admin, otherKey);
        configureProject(admin, key, true, allStages(), true, true, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        // 8 个工作项各创建一个任务，覆盖 8 种状态
        Map<String, Long> itemIds = new LinkedHashMap<>();
        Map<String, Long> jobIds = new LinkedHashMap<>();
        String[] jobKeys = {"PRECHECKING", "QUEUED", "RUNNING", "WAITING_APPROVAL",
                "WAITING_HUMAN", "SUCCEEDED", "FAILED", "CANCELED"};
        List<String> requirementTitles = List.of(
                "预检中的需求",
                "排队中的需求",
                "运行中的需求",
                "待发布审批的需求",
                "待人工接管的需求",
                "已完成的需求",
                "失败的需求",
                "唯一标识 KwAbc123 取消的需求");
        for (int i = 0; i < 8; i++) {
            JsonNode item;
            if (i == 4) {
                item = createBug(admin, key, "待人工接管 Bug");
            } else {
                item = createRequirement(admin, key, requirementTitles.get(i));
            }
            String itemKey = item.path("itemKey").asText();
            Map<String, Object> payload = new LinkedHashMap<>();
            if (i == 0) {
                // 唯一 TESTING 阶段任务，用于阶段筛选
                payload.put("stage", "TESTING");
                payload.put("changeCategory", "ADD_FIELD");
                payload.put("skipPrerequisites", true);
            } else if (i == 4) {
                payload.put("stage", "CODING");
                payload.put("bugSafeConfirmed", true);
            } else {
                payload.put("stage", "CODING");
                payload.put("changeCategory", "ADD_FIELD");
            }
            ResponseEntity<String> triggered = trigger(admin, itemKey, payload);
            assertThat(triggered.getStatusCode()).as(triggered.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            long jobId = body(triggered).path("data").path("id").asLong();
            itemIds.put(jobKeys[i], item.path("id").asLong());
            jobIds.put(jobKeys[i], jobId);
            jdbcTemplate.update("UPDATE ai_job SET status = ? WHERE id = ?",
                    jobKeys[i], jobId);
        }

        // 管理端项目筛选：8 条、字段扩展、原始数字 total
        ResponseEntity<String> all = pool(admin, "projectKey=" + key + "&size=50");
        assertThat(all.getStatusCode()).as(all.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode allData = body(all).path("data");
        assertThat(allData.path("total").isNumber()).isTrue();
        assertThat(allData.path("total").asLong()).isEqualTo(8L);
        assertThat(allData.path("page").asInt()).isEqualTo(1);
        assertThat(allData.path("size").asInt()).isEqualTo(50);
        JsonNode list = allData.path("list");
        assertThat(list).hasSize(8);

        JsonNode bugJob = null;
        for (JsonNode job : list) {
            assertThat(job.path("projectKey").asText()).isEqualTo(key);
            assertThat(job.path("projectName").asText()).isEqualTo("AI 项目 " + key);
            assertThat(job.path("itemType").asText()).isNotBlank();
            assertThat(job.path("itemTitle").asText()).isNotBlank();
            assertThat(job.path("triggerMode").asText()).isEqualTo("MANUAL");
            assertThat(job.path("configSource").isNull()
                    || job.path("configSource").isMissingNode()).isTrue();
            if (job.path("id").asLong() == jobIds.get("WAITING_HUMAN")) {
                bugJob = job;
            }
        }
        assertThat(bugJob).isNotNull();
        assertThat(bugJob.path("itemType").asText()).isEqualTo("BUG");
        assertThat(bugJob.path("itemTitle").asText()).isEqualTo("待人工接管 Bug");
        assertThat(bugJob.path("status").asText()).isEqualTo("WAITING_HUMAN");

        // 统一定义 view 映射（ACTIVE 仅包含 PRECHECKING / QUEUED / RUNNING / WAITING_APPROVAL / WAITING_HUMAN）
        assertTotal(admin, "projectKey=" + key + "&view=ALL", 8L);
        assertTotal(admin, "projectKey=" + key + "&view=ACTIVE", 5L);
        assertTotal(admin, "projectKey=" + key + "&view=active", 5L);
        assertTotal(admin, "projectKey=" + key + "&view=PENDING", 2L);
        assertTotal(admin, "projectKey=" + key + "&view=PROCESSING", 3L);
        assertTotal(admin, "projectKey=" + key + "&view=COMPLETED", 2L);
        assertTotal(admin, "projectKey=" + key + "&view=EXCEPTION", 1L);
        assertTotal(admin, "projectKey=" + key + "&view=pending", 2L);

        ResponseEntity<String> active = pool(admin, "projectKey=" + key + "&view=ACTIVE&size=50");
        assertThat(statuses(body(active).path("data").path("list")))
                .containsExactlyInAnyOrder("PRECHECKING", "QUEUED", "RUNNING", "WAITING_APPROVAL",
                        "WAITING_HUMAN")
                .doesNotContain("SUCCEEDED", "FAILED", "CANCELED");
        ResponseEntity<String> pending = pool(admin, "projectKey=" + key + "&view=PENDING&size=50");
        List<String> pendingStatuses = statuses(body(pending).path("data").path("list"));
        assertThat(pendingStatuses).containsExactlyInAnyOrder("PRECHECKING", "QUEUED");
        ResponseEntity<String> processing = pool(admin,
                "projectKey=" + key + "&view=PROCESSING&size=50");
        assertThat(statuses(body(processing).path("data").path("list")))
                .containsExactlyInAnyOrder("RUNNING", "WAITING_APPROVAL", "WAITING_HUMAN");
        ResponseEntity<String> completed = pool(admin,
                "projectKey=" + key + "&view=COMPLETED&size=50");
        assertThat(statuses(body(completed).path("data").path("list")))
                .containsExactlyInAnyOrder("SUCCEEDED", "CANCELED");
        ResponseEntity<String> exception = pool(admin,
                "projectKey=" + key + "&view=EXCEPTION&size=50");
        assertThat(statuses(body(exception).path("data").path("list")))
                .containsExactly("FAILED");

        // 显式状态与 view 交集；空交集快速返回空页
        ResponseEntity<String> explicit = pool(admin,
                "projectKey=" + key + "&status=FAILED,CANCELED&size=50");
        assertThat(statuses(body(explicit).path("data").path("list")))
                .containsExactlyInAnyOrder("FAILED", "CANCELED");
        assertTotal(admin, "projectKey=" + key + "&status=queued", 1L);
        ResponseEntity<String> emptyIntersection = pool(admin,
                "projectKey=" + key + "&view=PENDING&status=RUNNING");
        assertThat(emptyIntersection.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(emptyIntersection).path("data").path("total").asLong()).isZero();
        assertThat(body(emptyIntersection).path("data").path("list")).isEmpty();

        // 筛选：类型 / 阶段 / 关键字（大小写不敏感）/ 项目 key 小写
        assertTotal(admin, "projectKey=" + key + "&itemType=BUG", 1L);
        assertTotal(admin, "projectKey=" + key + "&itemType=bug", 1L);
        assertTotal(admin, "projectKey=" + key + "&itemType=TASK", 0L);
        assertTotal(admin, "projectKey=" + key + "&stage=TESTING", 1L);
        assertTotal(admin, "projectKey=" + key + "&stage=coding", 7L);
        assertTotal(admin, "projectKey=" + key + "&q=KwAbc123", 1L);
        assertTotal(admin, "projectKey=" + key + "&q=kwabc123", 1L);
        assertTotal(admin, "projectKey=" + key.toLowerCase(), 8L);
        assertTotal(admin, "projectKey=ALL&q=" + key, 8L);

        // 分页：跨页无重叠、覆盖全部 8 条
        ResponseEntity<String> page1 = pool(admin, "projectKey=" + key + "&page=1&size=3");
        ResponseEntity<String> page3 = pool(admin, "projectKey=" + key + "&page=3&size=3");
        assertThat(body(page1).path("data").path("list")).hasSize(3);
        assertThat(body(page1).path("data").path("total").asLong()).isEqualTo(8L);
        assertThat(body(page3).path("data").path("list")).hasSize(2);
        List<Long> seen = new ArrayList<>();
        for (int p = 1; p <= 3; p++) {
            JsonNode pg = body(pool(admin,
                    "projectKey=" + key + "&page=" + p + "&size=3")).path("data");
            for (JsonNode job : pg.path("list")) {
                seen.add(job.path("id").asLong());
            }
        }
        assertThat(seen).hasSize(8).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(jobIds.values());

        // 定时触发显示：triggerMode= SCHEDULED + configSource
        jdbcTemplate.update("UPDATE ai_job SET trigger_mode = 'SCHEDULED', "
                + "config_source = 'CUSTOM', scheduled_start = true WHERE id = ?",
                jobIds.get("QUEUED"));
        ResponseEntity<String> scheduled = pool(admin,
                "projectKey=" + key + "&status=QUEUED&size=50");
        JsonNode scheduledJob = body(scheduled).path("data").path("list").get(0);
        assertThat(scheduledJob.path("triggerMode").asText()).isEqualTo("SCHEDULED");
        assertThat(scheduledJob.path("configSource").asText()).isEqualTo("CUSTOM");
        assertThat(scheduledJob.path("itemTitle").asText()).isEqualTo("排队中的需求");
        assertThat(scheduledJob.path("projectName").asText()).isEqualTo("AI 项目 " + key);

        // 概览：各视图计数为原始 JSON 数字，并遵守筛选
        ResponseEntity<String> summary = summary(admin, "projectKey=" + key);
        assertThat(summary.getStatusCode()).as(summary.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode counts = body(summary).path("data");
        for (String field : List.of("pending", "processing", "completed", "exception", "total",
                "active", "waitingApproval")) {
            assertThat(counts.path(field).isNumber()).as(field).isTrue();
        }
        assertThat(counts.path("pending").asLong()).isEqualTo(2L);
        assertThat(counts.path("processing").asLong()).isEqualTo(3L);
        assertThat(counts.path("completed").asLong()).isEqualTo(2L);
        assertThat(counts.path("exception").asLong()).isEqualTo(1L);
        assertThat(counts.path("total").asLong()).isEqualTo(8L);
        assertThat(counts.path("active").asLong()).isEqualTo(5L);
        assertThat(counts.path("waitingApproval").asLong()).isEqualTo(1L);

        JsonNode bugCounts = body(summary(admin, "projectKey=" + key + "&itemType=BUG"))
                .path("data");
        assertThat(bugCounts.path("processing").asLong()).isEqualTo(1L);
        assertThat(bugCounts.path("total").asLong()).isEqualTo(1L);
        JsonNode testingCounts = body(summary(admin, "projectKey=" + key + "&stage=TESTING"))
                .path("data");
        assertThat(testingCounts.path("pending").asLong()).isEqualTo(1L);
        assertThat(testingCounts.path("total").asLong()).isEqualTo(1L);
        JsonNode keywordCounts = body(summary(admin, "projectKey=" + key + "&q=KwAbc123"))
                .path("data");
        assertThat(keywordCounts.path("completed").asLong()).isEqualTo(1L);
        assertThat(keywordCounts.path("exception").asLong()).isZero();
        assertThat(keywordCounts.path("total").asLong()).isEqualTo(1L);

        // 非法筛选参数
        assertBadPool(admin, "view=UNKNOWN");
        assertBadPool(admin, "status=NOT_A_STATUS");
        assertBadPool(admin, "itemType=EPIC");
        assertBadPool(admin, "stage=UNKNOWN");
        assertBadPool(admin, "view=PENDING&status=NOT_A_STATUS");

        // 普通成员：仅可见所属项目；不可见项目的列表/概览均为 0
        String username = memberUsername();
        long memberId = createUser(username);
        invite(admin, otherKey, memberId, "MEMBER");
        String member = loginAccessToken(username, MEMBER_PASSWORD);
        assertThat(body(pool(member, "projectKey=" + key)).path("data").path("total").asLong())
                .isZero();
        assertThat(body(pool(member, "projectKey=" + key)).path("data").path("list")).isEmpty();
        assertThat(body(pool(member, "projectKey=" + otherKey)).path("data").path("total").asLong())
                .isZero();
        JsonNode memberCounts = body(summary(member, "projectKey=" + key)).path("data");
        assertThat(memberCounts.path("total").asLong()).isZero();
        assertThat(memberCounts.path("pending").asLong()).isZero();
        assertThat(memberCounts.path("processing").asLong()).isZero();
        assertThat(memberCounts.path("completed").asLong()).isZero();
        assertThat(memberCounts.path("exception").asLong()).isZero();
        assertThat(memberCounts.path("active").asLong()).isZero();
        assertThat(memberCounts.path("waitingApproval").asLong()).isZero();
        // 管理员不受项目成员限制
        assertThat(body(pool(admin, "projectKey=" + key)).path("data").path("total").asLong())
                .isEqualTo(8L);
        cleanupStaleAiJobs();
    }

    // ------------------------------------------------------------------

    private ResponseEntity<String> pool(String token, String query) {
        return exchange("/api/v1/ai-jobs?" + query, HttpMethod.GET, emptyEntity(token));
    }

    private ResponseEntity<String> summary(String token, String query) {
        return exchange("/api/v1/ai-jobs/summary?" + query, HttpMethod.GET, emptyEntity(token));
    }

    private void assertTotal(String token, String query, long expected) {
        ResponseEntity<String> response = pool(token, query);
        assertThat(response.getStatusCode()).as("query=%s body=%s", query, response.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(response).path("data").path("total").asLong())
                .as("query=%s", query).isEqualTo(expected);
    }

    private void assertBadPool(String token, String query) {
        ResponseEntity<String> response = pool(token, query);
        assertThat(response.getStatusCode()).as("query=%s body=%s", query, response.getBody())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private static List<String> statuses(JsonNode list) {
        List<String> values = new ArrayList<>();
        for (JsonNode job : list) {
            values.add(job.path("status").asText());
        }
        return values;
    }
}
