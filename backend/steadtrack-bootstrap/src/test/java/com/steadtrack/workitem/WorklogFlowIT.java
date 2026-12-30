package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * M3-2 第二批集成测试：工时登记（设计 §6.2 的 6 个用例）。
 *
 * <p>覆盖：① 登记/编辑/删除；② 他人工时 3031；③ 小时 0 或 25 拒绝；
 * ④ 未来日期 3032；⑤ 合计正确；⑥ 工作项响应含 {@code worklogHours}。</p>
 */
class WorklogFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** key 只能大写字母；用 L 前缀避免与其它 IT 的 key 冲突。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // ① 登记 / 编辑 / 删除（幂等）
    // ------------------------------------------------------------------

    @Test
    void createUpdateAndDeleteWorklog() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "工时对象")).path("itemKey").asText();

        LocalDate today = LocalDate.now(ZONE);

        ResponseEntity<String> created = postWorklog(token, itemKey,
                Map.of("workDate", today.toString(), "hours", 2.5, "note", "  联调接口  "));
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(created).path("data");
        long id = data.path("id").asLong();
        assertThat(data.path("id").isTextual()).isTrue();
        assertThat(data.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(data.path("userId").isTextual()).isTrue();
        assertThat(data.path("userName").asText()).isEqualTo("系统管理员");
        assertThat(data.path("workDate").asText()).isEqualTo(today.toString());
        assertThat(data.path("hours").decimalValue()).isEqualByComparingTo("2.50");
        assertThat(data.path("note").asText()).isEqualTo("联调接口");
        assertThat(data.path("editable").asBoolean()).isTrue();
        assertThat(data.path("createdAt").asText()).isNotBlank();

        // 编辑：日期/小时/备注整体覆盖
        ResponseEntity<String> updated = exchange("/api/v1/worklogs/" + id, HttpMethod.PATCH,
                jsonEntity(Map.of("workDate", today.minusDays(1).toString(),
                        "hours", 4, "note", "补充说明"), token));
        assertThat(updated.getStatusCode()).as(updated.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode updatedData = body(updated).path("data");
        assertThat(updatedData.path("workDate").asText())
                .isEqualTo(today.minusDays(1).toString());
        assertThat(updatedData.path("hours").decimalValue()).isEqualByComparingTo("4");
        assertThat(updatedData.path("note").asText()).isEqualTo("补充说明");

        // 备注清空（空串 → null）
        ResponseEntity<String> cleared = exchange("/api/v1/worklogs/" + id, HttpMethod.PATCH,
                jsonEntity(Map.of("workDate", today.toString(), "hours", 1, "note", " "), token));
        assertThat(cleared.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(cleared).path("data").path("note").isNull()).isTrue();

        // 删除 → 204；重复删除幂等 204
        ResponseEntity<String> deleted = exchange("/api/v1/worklogs/" + id, HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(worklogs(token, itemKey).path("list")).isEmpty();
        assertThat(exchange("/api/v1/worklogs/" + id, HttpMethod.DELETE, emptyEntity(token))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // 编辑不存在的工时 → 404 3030
        ResponseEntity<String> missing = exchange("/api/v1/worklogs/" + id, HttpMethod.PATCH,
                jsonEntity(Map.of("workDate", today.toString(), "hours", 1), token));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(missing).path("code").asInt()).isEqualTo(3030);
    }

    // ------------------------------------------------------------------
    // ② 他人工时 3031
    // ------------------------------------------------------------------

    @Test
    void otherUsersWorklogReturns3031() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");
        String memberToken = loginAccessToken(memberName, PASSWORD);

        // 无 EDIT_ANY 的同项目成员（peer），用于验证 3031
        String peerName = uniqueUsername();
        long peerId = createUser(peerName);
        invite(token, key, peerId, "MEMBER");
        String peerToken = loginAccessToken(peerName, PASSWORD);

        String itemKey = createItem(ownerToken, key,
                Map.of("type", "TASK", "title", "他人工时")).path("itemKey").asText();
        LocalDate today = LocalDate.now(ZONE);

        // 成员登记自己的工时
        JsonNode mine = body(postWorklog(memberToken, itemKey,
                Map.of("workDate", today.toString(), "hours", 2))).path("data");
        long myId = mine.path("id").asLong();
        assertThat(mine.path("editable").asBoolean()).isTrue();

        // 同项目另一名 MEMBER 看列表：他人记录 editable=false
        JsonNode list = worklogs(peerToken, itemKey);
        assertThat(list.path("list").get(0).path("editable").asBoolean()).isFalse();

        // 无 EDIT_ANY 的同项目成员编辑/删除他人记录 → 3031
        ResponseEntity<String> denied = exchange("/api/v1/worklogs/" + myId, HttpMethod.PATCH,
                jsonEntity(Map.of("workDate", today.toString(), "hours", 3), peerToken));
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(denied).path("code").asInt()).isEqualTo(3031);

        ResponseEntity<String> deniedDelete = exchange("/api/v1/worklogs/" + myId,
                HttpMethod.DELETE, emptyEntity(peerToken));
        assertThat(deniedDelete.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(deniedDelete).path("code").asInt()).isEqualTo(3031);

        // EDIT_ANY（负责人）可以编辑与删除他人记录
        ResponseEntity<String> adminEdit = exchange("/api/v1/worklogs/" + myId,
                HttpMethod.PATCH, jsonEntity(
                        Map.of("workDate", today.toString(), "hours", 3), ownerToken));
        assertThat(adminEdit.getStatusCode()).as(adminEdit.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(adminEdit).path("data").path("hours").decimalValue())
                .isEqualByComparingTo("3");
        assertThat(exchange("/api/v1/worklogs/" + myId, HttpMethod.DELETE,
                emptyEntity(ownerToken)).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // VIEWER 不能登记 → 3011
        String viewerName = uniqueUsername();
        long viewerId = createUser(viewerName);
        invite(token, key, viewerId, "VIEWER");
        String viewerToken = loginAccessToken(viewerName, PASSWORD);
        ResponseEntity<String> viewerPost = postWorklog(viewerToken, itemKey,
                Map.of("workDate", today.toString(), "hours", 1));
        assertThat(viewerPost.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(viewerPost).path("code").asInt()).isEqualTo(3011);

        // 非成员读 → 3010
        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);
        ResponseEntity<String> outsider = exchange("/api/v1/work-items/" + itemKey + "/worklogs",
                HttpMethod.GET, emptyEntity(outsiderToken));
        assertThat(outsider.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsider).path("code").asInt()).isEqualTo(3010);
    }

    // ------------------------------------------------------------------
    // ③ 小时 0 或 25 拒绝
    // ------------------------------------------------------------------

    @Test
    void hoursMustBeGreaterThanZeroAndAtMostTwentyFour() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "小时校验")).path("itemKey").asText();
        String today = LocalDate.now(ZONE).toString();

        for (Object hours : new Object[] {0, 0.0, 25, 24.01, -1}) {
            ResponseEntity<String> response = postWorklog(token, itemKey,
                    Map.of("workDate", today, "hours", hours));
            assertThat(response.getStatusCode()).as("hours=%s: %s", hours, response.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(body(response).path("code").asInt()).isEqualTo(1001);
        }

        // 边界值 24 允许；0.01 允许
        assertThat(postWorklog(token, itemKey, Map.of("workDate", today, "hours", 24))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postWorklog(token, itemKey, Map.of("workDate", today, "hours", 0.01))
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        // 3 位小数 → 1001
        ResponseEntity<String> scale = postWorklog(token, itemKey,
                Map.of("workDate", today, "hours", new BigDecimal("1.234")));
        assertThat(scale.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(scale).path("code").asInt()).isEqualTo(1001);

        // 缺 hours / workDate → 1001
        assertThat(body(postWorklog(token, itemKey, Map.of("workDate", today)))
                .path("code").asInt()).isEqualTo(1001);
        assertThat(body(postWorklog(token, itemKey, Map.of("hours", 1)))
                .path("code").asInt()).isEqualTo(1001);

        // 备注超过 512 → 1001
        ResponseEntity<String> longNote = postWorklog(token, itemKey,
                Map.of("workDate", today, "hours", 1, "note", "x".repeat(513)));
        assertThat(longNote.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(longNote).path("code").asInt()).isEqualTo(1001);
    }

    // ------------------------------------------------------------------
    // ④ 未来日期 3032
    // ------------------------------------------------------------------

    @Test
    void futureWorkDateReturns3032() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "未来日期")).path("itemKey").asText();

        String tomorrow = LocalDate.now(ZONE).plusDays(1).toString();
        ResponseEntity<String> response = postWorklog(token, itemKey,
                Map.of("workDate", tomorrow, "hours", 1));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(response).path("code").asInt()).isEqualTo(3032);

        // 今天允许
        assertThat(postWorklog(token, itemKey,
                Map.of("workDate", LocalDate.now(ZONE).toString(), "hours", 1))
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        // PATCH 同样拒绝未来日期
        long id = body(postWorklog(token, itemKey,
                Map.of("workDate", LocalDate.now(ZONE).toString(), "hours", 1)))
                .path("data").path("id").asLong();
        ResponseEntity<String> patched = exchange("/api/v1/worklogs/" + id, HttpMethod.PATCH,
                jsonEntity(Map.of("workDate", tomorrow, "hours", 1), token));
        assertThat(patched.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(patched).path("code").asInt()).isEqualTo(3032);
    }

    // ------------------------------------------------------------------
    // ⑤ 合计正确 + 排序
    // ------------------------------------------------------------------

    @Test
    void totalHoursSumsAllEntriesAndListSortsByDateDesc() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "合计", "estimateHours", 20))
                .path("itemKey").asText();

        LocalDate today = LocalDate.now(ZONE);
        postWorklog(token, itemKey,
                Map.of("workDate", today.minusDays(2).toString(), "hours", 1.25));
        postWorklog(token, itemKey,
                Map.of("workDate", today.toString(), "hours", 2.5));
        postWorklog(token, itemKey,
                Map.of("workDate", today.minusDays(1).toString(), "hours", 8));

        JsonNode data = worklogs(token, itemKey);
        assertThat(data.path("list")).hasSize(3);
        assertThat(data.path("totalHours").decimalValue()).isEqualByComparingTo("11.75");
        assertThat(data.path("estimateHours").decimalValue()).isEqualByComparingTo("20");
        // work_date DESC
        assertThat(data.path("list").get(0).path("workDate").asText())
                .isEqualTo(today.toString());
        assertThat(data.path("list").get(1).path("workDate").asText())
                .isEqualTo(today.minusDays(1).toString());
        assertThat(data.path("list").get(2).path("workDate").asText())
                .isEqualTo(today.minusDays(2).toString());

        // 无工时时合计为 0（不是 null），estimateHours 可空
        String emptyItem = createItem(token, key,
                Map.of("type", "TASK", "title", "无工时")).path("itemKey").asText();
        JsonNode empty = worklogs(token, emptyItem);
        assertThat(empty.path("list")).isEmpty();
        assertThat(empty.path("totalHours").decimalValue()).isEqualByComparingTo("0");
        assertThat(empty.path("estimateHours").isNull()).isTrue();
    }

    // ------------------------------------------------------------------
    // ⑥ 工作项响应含 worklogHours
    // ------------------------------------------------------------------

    @Test
    void workItemResponseIncludesWorklogHours() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "详情工时")).path("itemKey").asText();

        // 初始为 0
        assertThat(getItem(token, itemKey).path("worklogHours").decimalValue())
                .isEqualByComparingTo("0");

        LocalDate today = LocalDate.now(ZONE);
        postWorklog(token, itemKey, Map.of("workDate", today.toString(), "hours", 2.5));
        postWorklog(token, itemKey,
                Map.of("workDate", today.minusDays(1).toString(), "hours", 1.5));

        JsonNode detail = getItem(token, itemKey);
        assertThat(detail.path("worklogHours").decimalValue()).isEqualByComparingTo("4");

        // 列表也带同一字段（共用 VIEW_COLUMNS）
        JsonNode list = body(exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.GET, emptyEntity(token))).path("data");
        assertThat(list.path("list").get(0).path("worklogHours").decimalValue())
                .isEqualByComparingTo("4");
    }

    // ------------------------------------------------------------------
    // 补充：已删工作项 / 归档项目拒绝写入
    // ------------------------------------------------------------------

    @Test
    void deletedItemAndArchivedProjectRejectWrites() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "已删项")).path("itemKey").asText();
        String today = LocalDate.now(ZONE).toString();

        long id = body(postWorklog(token, itemKey, Map.of("workDate", today, "hours", 1)))
                .path("data").path("id").asLong();
        assertThat(exchange("/api/v1/work-items/" + itemKey, HttpMethod.DELETE,
                emptyEntity(token)).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // 工作项已软删：登记 4002，编辑 4002；列表仍可读
        ResponseEntity<String> createDeleted = postWorklog(token, itemKey,
                Map.of("workDate", today, "hours", 1));
        assertThat(createDeleted.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(createDeleted).path("code").asInt()).isEqualTo(4002);
        ResponseEntity<String> patchDeleted = exchange("/api/v1/worklogs/" + id,
                HttpMethod.PATCH, jsonEntity(Map.of("workDate", today, "hours", 2), token));
        assertThat(patchDeleted.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(patchDeleted).path("code").asInt()).isEqualTo(4002);
        assertThat(worklogs(token, itemKey).path("list")).hasSize(1);

        // 归档项目：登记 3003
        String archivedKey = nextKey();
        createProject(archivedKey, null, token);
        String archivedItem = createItem(token, archivedKey,
                Map.of("type", "TASK", "title", "归档项")).path("itemKey").asText();
        exchange("/api/v1/projects/" + archivedKey + "/archive", HttpMethod.POST,
                emptyEntity(token));
        ResponseEntity<String> archived = postWorklog(token, archivedItem,
                Map.of("workDate", today, "hours", 1));
        assertThat(archived.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(archived).path("code").asInt()).isEqualTo(3003);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private ResponseEntity<String> postWorklog(String token, String itemKey,
            Map<String, Object> payload) {
        return exchange("/api/v1/work-items/" + itemKey + "/worklogs", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    private JsonNode worklogs(String token, String itemKey) {
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey + "/worklogs",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode getItem(String token, String itemKey) {
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "L" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "l" + nextKey().toLowerCase(Locale.ROOT);
    }

    private long createUser(String username) {
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "password", PASSWORD,
                        "systemAdmin", false), adminToken()));
        assertThat(response.getStatusCode())
                .as("create user %s: %s", username, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private JsonNode createProject(String key, Long ownerId, String token) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "项目 " + key);
        if (ownerId != null) {
            payload.put("ownerId", ownerId);
        }
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, token));
        assertThat(response.getStatusCode())
                .as("create project %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode())
                .as("invite %s: %s", userId, response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.POST, jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }
}
