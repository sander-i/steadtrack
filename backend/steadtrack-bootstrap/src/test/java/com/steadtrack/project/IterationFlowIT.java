package com.steadtrack.project;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * M3-2 第一批集成测试：迭代（设计 §6.2）。
 *
 * <p>用例 ④（被引用删除 3016）与 ⑥（进度计数）需要工作项能设置 {@code iteration_id}，
 * 而工作项归属属于第二批（设计 §4.5）。第二批落地后解除 {@code @Disabled}。</p>
 */
class IterationFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";

    /** key 只能大写字母；用 I 前缀避免与其它 IT 的 key 冲突。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // ① 增删改查
    // ------------------------------------------------------------------

    @Test
    void createListUpdateAndDeleteIteration() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        // 空列表
        assertThat(listIterations(token, key)).isEmpty();

        // 新建：缺省 PLANNED、sort 0、计数 0
        JsonNode created = createIteration(token, key, Map.of(
                "name", "2026-12 迭代",
                "goal", "完成通知模块",
                "startDate", "2026-12-01",
                "endDate", "2026-12-15",
                "sort", 10));
        long id = created.path("id").asLong();
        assertThat(created.path("id").isTextual()).isTrue();
        assertThat(created.path("name").asText()).isEqualTo("2026-12 迭代");
        assertThat(created.path("goal").asText()).isEqualTo("完成通知模块");
        assertThat(created.path("status").asText()).isEqualTo("PLANNED");
        assertThat(created.path("startDate").asText()).isEqualTo("2026-12-01");
        assertThat(created.path("endDate").asText()).isEqualTo("2026-12-15");
        assertThat(created.path("sort").isNumber()).isTrue();
        assertThat(created.path("sort").asInt()).isEqualTo(10);
        assertThat(created.path("itemTotal").isNumber()).isTrue();
        assertThat(created.path("itemTotal").asInt()).isZero();
        assertThat(created.path("itemDone").asInt()).isZero();
        assertThat(created.path("createdAt").asText()).isNotBlank();
        assertThat(created.path("updatedAt").asText()).isNotBlank();

        // 列表
        JsonNode list = listIterations(token, key);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("id").asLong()).isEqualTo(id);

        // 更新：名称 / 目标 / 日期 / 排序
        Map<String, Object> patch = new HashMap<>();
        patch.put("name", "2026-12 迭代（修订）");
        patch.put("goal", "完成通知与工时");
        patch.put("endDate", "2026-12-20");
        patch.put("sort", 5);
        ResponseEntity<String> updated = exchange(iterationUrl(key, id), HttpMethod.PATCH,
                jsonEntity(patch, token));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode updatedData = body(updated).path("data");
        assertThat(updatedData.path("name").asText()).isEqualTo("2026-12 迭代（修订）");
        assertThat(updatedData.path("goal").asText()).isEqualTo("完成通知与工时");
        assertThat(updatedData.path("endDate").asText()).isEqualTo("2026-12-20");
        assertThat(updatedData.path("sort").asInt()).isEqualTo(5);
        assertThat(updatedData.path("status").asText()).isEqualTo("PLANNED");

        // 清空 goal（空字符串 → null）
        ResponseEntity<String> cleared = exchange(iterationUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("goal", ""), token));
        assertThat(cleared.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(cleared).path("data").path("goal").isNull()).isTrue();

        // 状态切 ACTIVE → COMPLETED
        ResponseEntity<String> active = exchange(iterationUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("status", "ACTIVE"), token));
        assertThat(active.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(active).path("data").path("status").asText()).isEqualTo("ACTIVE");
        ResponseEntity<String> completed = exchange(iterationUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("status", "COMPLETED"), token));
        assertThat(completed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(completed).path("data").path("status").asText()).isEqualTo("COMPLETED");

        // 非法状态 → 400 1001
        ResponseEntity<String> badStatus = exchange(iterationUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("status", "DONE"), token));
        assertThat(badStatus.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badStatus).path("code").asInt()).isEqualTo(1001);

        // 日期倒挂 → 400 1001
        ResponseEntity<String> badDates = exchange(iterationUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("endDate", "2026-11-01"), token));
        assertThat(badDates.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badDates).path("code").asInt()).isEqualTo(1001);

        // 删除
        ResponseEntity<String> deleted = exchange(iterationUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(listIterations(token, key)).isEmpty();

        // 删除不存在的迭代 → 404
        ResponseEntity<String> missing = exchange(iterationUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ------------------------------------------------------------------
    // ② 名称重复 3014
    // ------------------------------------------------------------------

    @Test
    void duplicateNameReturns3014() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long firstId = createIteration(token, key, Map.of("name", "Sprint 1")).path("id").asLong();

        ResponseEntity<String> duplicate = postIteration(token, key, Map.of("name", "Sprint 1"));
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(duplicate).path("code").asInt()).isEqualTo(3014);

        // 前后空白按 trim 后比较
        ResponseEntity<String> padded = postIteration(token, key, Map.of("name", "  Sprint 1  "));
        assertThat(padded.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(padded).path("code").asInt()).isEqualTo(3014);

        // 改名撞已有名称 → 3014
        long secondId = createIteration(token, key, Map.of("name", "Sprint 2")).path("id").asLong();
        ResponseEntity<String> rename = exchange(iterationUrl(key, secondId), HttpMethod.PATCH,
                jsonEntity(Map.of("name", "Sprint 1"), token));
        assertThat(rename.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(rename).path("code").asInt()).isEqualTo(3014);

        // 改成自己原名不算冲突
        ResponseEntity<String> selfRename = exchange(iterationUrl(key, firstId), HttpMethod.PATCH,
                jsonEntity(Map.of("name", "Sprint 1"), token));
        assertThat(selfRename.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ------------------------------------------------------------------
    // ③ 第二个 ACTIVE 3015
    // ------------------------------------------------------------------

    @Test
    void secondActiveIterationReturns3015() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long firstId = createIteration(token, key, Map.of("name", "Sprint 1")).path("id").asLong();
        long secondId = createIteration(token, key, Map.of("name", "Sprint 2")).path("id").asLong();

        // 第一个切 ACTIVE
        ResponseEntity<String> firstActive = exchange(iterationUrl(key, firstId), HttpMethod.PATCH,
                jsonEntity(Map.of("status", "ACTIVE"), token));
        assertThat(firstActive.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 第二个切 ACTIVE → 409 3015
        ResponseEntity<String> conflict = exchange(iterationUrl(key, secondId), HttpMethod.PATCH,
                jsonEntity(Map.of("status", "ACTIVE"), token));
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(conflict).path("code").asInt()).isEqualTo(3015);

        // 直接以 ACTIVE 新建 → 3015
        ResponseEntity<String> createActive = postIteration(token, key,
                Map.of("name", "Sprint 3", "status", "ACTIVE"));
        assertThat(createActive.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(createActive).path("code").asInt()).isEqualTo(3015);

        // 第一个完成后，第二个可以切 ACTIVE（COMPLETED → ACTIVE 允许）
        exchange(iterationUrl(key, firstId), HttpMethod.PATCH,
                jsonEntity(Map.of("status", "COMPLETED"), token));
        ResponseEntity<String> secondActive = exchange(iterationUrl(key, secondId), HttpMethod.PATCH,
                jsonEntity(Map.of("status", "ACTIVE"), token));
        assertThat(secondActive.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(secondActive).path("data").path("status").asText()).isEqualTo("ACTIVE");
    }

    // ------------------------------------------------------------------
    // ④ 被引用删除 3016
    // ------------------------------------------------------------------

    @Test
    void deleteReferencedIterationReturns3016() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long id = createIteration(token, key, Map.of("name", "Sprint 1")).path("id").asLong();
        String itemKey = createItem(token, key, Map.of(
                "type", "TASK", "title", "归属迭代", "iterationId", id)).path("itemKey").asText();
        assertThat(itemKey).isNotBlank();

        // 被未删除工作项引用 → 409 3016
        ResponseEntity<String> referenced = exchange(iterationUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(referenced.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(referenced).path("code").asInt()).isEqualTo(3016);

        // 解除引用后可以删除
        Map<String, Object> clearPayload = new HashMap<>();
        clearPayload.put("iterationId", null);
        ResponseEntity<String> cleared = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.PATCH, itemPatchEntity(clearPayload, token, "\"0\""));
        assertThat(cleared.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(cleared).path("data").path("iterationId").isNull()).isTrue();

        ResponseEntity<String> deleted = exchange(iterationUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    // ------------------------------------------------------------------
    // ⑤ 归档项目只读 3003
    // ------------------------------------------------------------------

    @Test
    void archivedProjectIsReadOnly() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long id = createIteration(token, key, Map.of("name", "Sprint 1")).path("id").asLong();

        ResponseEntity<String> archived = exchange("/api/v1/projects/" + key + "/archive",
                HttpMethod.POST, emptyEntity(token));
        assertThat(archived.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // 读仍可用
        assertThat(listIterations(token, key)).hasSize(1);

        // 写全部 3003
        ResponseEntity<String> create = postIteration(token, key, Map.of("name", "Sprint 2"));
        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(create).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> patch = exchange(iterationUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("name", "改名"), token));
        assertThat(patch.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(patch).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> delete = exchange(iterationUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(delete).path("code").asInt()).isEqualTo(3003);
    }

    // ------------------------------------------------------------------
    // ⑥ 进度计数
    // ------------------------------------------------------------------

    @Test
    void itemTotalAndItemDoneReflectWorkItems() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long id = createIteration(token, key, Map.of("name", "Sprint 1")).path("id").asLong();
        long doneStateId = stateId(states(token, key), "done");

        String first = createItem(token, key, Map.of(
                "type", "TASK", "title", "迭代任务一", "iterationId", id))
                .path("itemKey").asText();
        createItem(token, key, Map.of(
                "type", "TASK", "title", "迭代任务二", "iterationId", id));
        // 不归属该迭代的项不计入
        createItem(token, key, Map.of("type", "TASK", "title", "无迭代"));

        JsonNode before = findIteration(listIterations(token, key), id);
        assertThat(before.path("itemTotal").asInt()).isEqualTo(2);
        assertThat(before.path("itemDone").asInt()).isZero();

        // 一个移到 done → itemDone=1
        ResponseEntity<String> done = exchange("/api/v1/work-items/" + first,
                HttpMethod.PATCH, itemPatchEntity(Map.of("stateId", doneStateId), token, "\"0\""));
        assertThat(done.getStatusCode()).as(done.getBody()).isEqualTo(HttpStatus.OK);

        JsonNode after = findIteration(listIterations(token, key), id);
        assertThat(after.path("itemTotal").asInt()).isEqualTo(2);
        assertThat(after.path("itemDone").asInt()).isEqualTo(1);

        // 软删一个后不再计入（口径为未删除）
        ResponseEntity<String> deleted = exchange("/api/v1/work-items/" + first,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        JsonNode afterDelete = findIteration(listIterations(token, key), id);
        assertThat(afterDelete.path("itemTotal").asInt()).isEqualTo(1);
        assertThat(afterDelete.path("itemDone").asInt()).isZero();
    }

    // ------------------------------------------------------------------
    // 补充：权限与跨项目隔离
    // ------------------------------------------------------------------

    @Test
    void memberCannotManageButCanViewAndCrossProjectIdIsNotFound() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");
        String memberToken = loginAccessToken(memberName, PASSWORD);

        // MEMBER 可读
        assertThat(listIterations(memberToken, key)).isEmpty();

        // MEMBER 无 MANAGE_ITERATION → 3011
        ResponseEntity<String> forbidden = postIteration(memberToken, key,
                Map.of("name", "Sprint 1"));
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(forbidden).path("code").asInt()).isEqualTo(3011);

        // 用别的项目的迭代 ID 访问 → 404（按 project_id 过滤，防越权）
        String otherKey = nextKey();
        createProject(otherKey, token);
        long otherId = createIteration(token, otherKey, Map.of("name", "Other Sprint"))
                .path("id").asLong();
        ResponseEntity<String> cross = exchange(iterationUrl(key, otherId), HttpMethod.PATCH,
                jsonEntity(Map.of("name", "hijack"), token));
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // 非成员读 → 403 3010
        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        ResponseEntity<String> outsider = exchange("/api/v1/projects/" + key + "/iterations",
                HttpMethod.GET, emptyEntity(loginAccessToken(outsiderName, PASSWORD)));
        assertThat(outsider.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsider).path("code").asInt()).isEqualTo(3010);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private String iterationUrl(String key, long id) {
        return "/api/v1/projects/" + key + "/iterations/" + id;
    }

    private JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.POST, jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    /**
     * PATCH 需要 If-Match；这里单独拼装请求头，避免与 ApiTestSupport 的 jsonEntity 冲突。
     */
    private org.springframework.http.HttpEntity<String> itemPatchEntity(Object payload,
            String token, String ifMatch) {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        try {
            return new org.springframework.http.HttpEntity<>(
                    objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private JsonNode states(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/states",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private static long stateId(JsonNode states, String category) {
        for (JsonNode state : states) {
            if (category.equals(state.path("category").asText())) {
                return state.path("id").asLong();
            }
        }
        throw new AssertionError("未找到 category=" + category + " 的状态: " + states);
    }

    private static JsonNode findIteration(JsonNode iterations, long id) {
        for (JsonNode iteration : iterations) {
            if (iteration.path("id").asLong() == id) {
                return iteration;
            }
        }
        throw new AssertionError("未找到迭代 " + id + ": " + iterations);
    }

    private JsonNode listIterations(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/iterations",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode())
                .as("list iterations %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> postIteration(String token, String key, Map<String, ?> payload) {
        return exchange("/api/v1/projects/" + key + "/iterations", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    private JsonNode createIteration(String token, String key, Map<String, ?> payload) {
        ResponseEntity<String> response = postIteration(token, key, payload);
        assertThat(response.getStatusCode())
                .as("create iteration %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private void createProject(String key, String token) {
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(Map.of("key", key, "name", "项目 " + key), token));
        assertThat(response.getStatusCode())
                .as("create project %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode())
                .as("invite %s to %s: %s", userId, key, response.getBody())
                .isEqualTo(HttpStatus.OK);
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

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "ITER" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "i" + nextKey().toLowerCase(Locale.ROOT);
    }
}
