package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * 「我的工作」与全局搜索集成测试（M6 / 设计 §7.1、§7.2、§8.1、§11）。
 *
 * <p>重点验证可见性：普通用户只能看到自己参与项目中的工作项；
 * 系统管理员不受项目成员限制。</p>
 */
class MyWorkApiIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final AtomicInteger SEQ = new AtomicInteger(700);

    @Test
    void myWorkIsScopedToMembershipAndSupportsViews() {
        String admin = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        String username = "mywk" + SEQ.incrementAndGet();
        long userId = createUser(admin, username);

        String memberKey = nextKey();
        String otherKey = nextKey();
        createProject(admin, memberKey);
        createProject(admin, otherKey);
        invite(admin, memberKey, userId, "MEMBER");

        JsonNode todo = stateByCategory(admin, memberKey, "todo");
        long todoId = todo.path("id").asLong();
        long doneId = stateByCategory(admin, memberKey, "done").path("id").asLong();

        // 「今天」必须按业务时区（Asia/Shanghai）取，与 WorkItemQueryService.summary 口径一致；
        // 直接用 LocalDate.now() 会跟随 JVM 默认时区（CI Runner 为 UTC），UTC 16:00 后上海已是次日，
        // 会把「今天到期」误判为逾期。
        LocalDate today = LocalDate.now(ZONE);
        String overdueKey = createItem(admin, memberKey, Map.of(
                "type", "TASK",
                "title", "逾期任务 " + memberKey,
                "assigneeId", String.valueOf(userId),
                "dueDate", today.minusDays(1).toString()));
        String todayKey = createItem(admin, memberKey, Map.of(
                "type", "TASK",
                "title", "今天到期 " + memberKey,
                "assigneeId", String.valueOf(userId),
                "dueDate", today.toString()));
        String doneKey = createItem(admin, memberKey, Map.of(
                "type", "TASK",
                "title", "已完成任务 " + memberKey,
                "assigneeId", String.valueOf(userId)));
        patchState(admin, doneKey, doneId);
        // 非成员项目：普通用户不可见（未指派，也不会进入「我的工作」）
        String foreignKey = createItem(admin, otherKey, Map.of(
                "type", "TASK",
                "title", "非成员项目任务 " + otherKey));
        // 未指派：默认不属于「我的工作」
        createItem(admin, memberKey, Map.of("type", "TASK", "title", "别人的任务"));

        String token = loginAccessToken(username, PASSWORD);
        long adminId = Long.parseLong(body(exchange("/api/v1/me", HttpMethod.GET,
                emptyEntity(admin))).path("data").path("id").asText());
        String adminForeignKey = createItem(admin, otherKey, Map.of(
                "type", "TASK",
                "title", "管理员任务 " + otherKey,
                "assigneeId", String.valueOf(adminId)));

        JsonNode page = myWork(token, "", 1, 50);
        assertThat(page.path("total").asLong()).isEqualTo(3L);
        assertThat(itemKeys(page)).containsExactlyInAnyOrder(overdueKey, todayKey, doneKey);
        assertThat(page.path("list").get(0).path("projectName").asText())
                .isEqualTo("项目 " + memberKey);

        JsonNode summary = body(exchange("/api/v1/me/summary", HttpMethod.GET,
                emptyEntity(token))).path("data");
        assertThat(summary.path("pending").asInt()).isEqualTo(2);
        assertThat(summary.path("overdue").asInt()).isEqualTo(1);
        assertThat(summary.path("dueToday").asInt()).isEqualTo(1);

        JsonNode overdue = myWork(token, "?stateCategory=todo&overdue=true", 1, 50);
        assertThat(itemKeys(overdue)).containsExactly(overdueKey);

        JsonNode due = myWork(token, "?due=true&stateCategory=todo,doing", 1, 50);
        assertThat(itemKeys(due)).containsExactly(todayKey);

        JsonNode mine = myWork(token, "?stateCategory=todo&sort=dueDate,asc", 1, 50);
        assertThat(itemKeys(mine)).containsExactly(overdueKey, todayKey);

        // 管理员不受成员关系限制，能看到非成员项目里指派给自己的任务
        JsonNode adminSummary = body(exchange("/api/v1/me/summary", HttpMethod.GET,
                emptyEntity(admin))).path("data");
        assertThat(adminSummary.path("pending").asInt()).isGreaterThanOrEqualTo(1);
        JsonNode adminForeign = myWork(admin, "?project=" + otherKey, 1, 50);
        assertThat(itemKeys(adminForeign)).contains(adminForeignKey);

        // 已删除 / 已归档项目不参与
        archive(admin, memberKey);
        JsonNode afterArchive = myWork(token, "", 1, 50);
        assertThat(afterArchive.path("total").asLong()).isZero();
        assertThat(foreignKey).isNotBlank();
        assertThat(todoId).isPositive();
    }

    @Test
    void searchReturnsAccessibleWorkItemsAndProjects() {
        String admin = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        String username = "srch" + SEQ.incrementAndGet();
        long userId = createUser(admin, username);
        String key = nextKey();
        createProject(admin, key);
        invite(admin, key, userId, "MEMBER");
        String hiddenKey = nextKey();
        createProject(admin, hiddenKey);

        String itemKey = createItem(admin, key, Map.of(
                "type", "TASK",
                "title", "搜索目标 " + key,
                "assigneeId", String.valueOf(userId)));
        createItem(admin, hiddenKey, Map.of("type", "TASK", "title", "不可见 " + hiddenKey));

        String token = loginAccessToken(username, PASSWORD);
        JsonNode data = body(exchange("/api/v1/search?q=" + key + "&limit=10",
                HttpMethod.GET, emptyEntity(token))).path("data");

        assertThat(data.path("workItems")).hasSize(1);
        JsonNode item = data.path("workItems").get(0);
        assertThat(item.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(item.path("projectName").asText()).isEqualTo("项目 " + key);
        assertThat(data.path("projects")).hasSize(1);
        assertThat(data.path("projects").get(0).path("key").asText()).isEqualTo(key);

        // 非成员项目不出现在项目搜索中
        JsonNode hidden = body(exchange("/api/v1/search?q=" + hiddenKey,
                HttpMethod.GET, emptyEntity(token))).path("data");
        assertThat(hidden.path("projects")).isEmpty();
        assertThat(hidden.path("workItems")).isEmpty();

        // 动态：工作项创建事件出现在跨项目 / 项目动态中
        JsonNode myActivity = body(exchange("/api/v1/me/activity?limit=10", HttpMethod.GET,
                emptyEntity(token))).path("data");
        assertThat(myActivity.toString()).contains(itemKey);
        JsonNode projectActivity = body(exchange(
                "/api/v1/projects/" + key + "/activity?limit=10", HttpMethod.GET,
                emptyEntity(admin))).path("data");
        assertThat(projectActivity.toString()).contains(itemKey);

        // 非法参数
        ResponseEntity<String> blank = exchange("/api/v1/search?q=", HttpMethod.GET,
                emptyEntity(token));
        assertThat(blank.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<String> badSort = exchange(
                "/api/v1/me/work-items?sort=title,asc", HttpMethod.GET, emptyEntity(token));
        assertThat(badSort.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badSort).path("code").asInt()).isEqualTo(1001);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private JsonNode myWork(String token, String query, int page, int size) {
        String suffix = query == null || query.isBlank() ? "?" : query + "&";
        ResponseEntity<String> response = exchange(
                "/api/v1/me/work-items" + suffix + "page=" + page + "&size=" + size,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private void patchState(String token, String itemKey, long stateId) {
        ResponseEntity<String> current = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(token));
        String version = current.getHeaders().getETag();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("If-Match", version);
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.PATCH, new HttpEntity<>(
                        "{\"stateId\":\"" + stateId + "\"}", headers));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private long createUser(String token, String username) {
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "password", PASSWORD,
                        "systemAdmin", false), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return Long.parseLong(body(response).path("data").path("id").asText());
    }

    private void createProject(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(Map.of("key", key, "name", "项目 " + key), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void archive(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/archive",
                HttpMethod.POST, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    private JsonNode stateByCategory(String token, String key, String category) {
        JsonNode states = body(exchange("/api/v1/projects/" + key + "/states",
                HttpMethod.GET, emptyEntity(token))).path("data");
        for (JsonNode state : states) {
            if (category.equals(state.path("category").asText())) {
                return state;
            }
        }
        throw new AssertionError("未找到 category=" + category + " 的状态");
    }

    private String createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.POST, jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("itemKey").asText();
    }

    private static java.util.List<String> itemKeys(JsonNode page) {
        java.util.List<String> keys = new java.util.ArrayList<>();
        page.path("list").forEach(node -> keys.add(node.path("itemKey").asText()));
        return keys;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "MYWORK" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }
}
