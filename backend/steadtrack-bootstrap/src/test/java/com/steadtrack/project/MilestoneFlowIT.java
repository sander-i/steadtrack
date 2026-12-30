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
 * M3-2 第一批集成测试：里程碑（设计 §6.2）。
 *
 * <p>里程碑无状态枚举，只有 {@code reached}；本类重点验证 {@code reached} 切换时
 * 服务端自动写/清 {@code reached_at}（数据库 {@code ck_milestone_reached} 兜底）。</p>
 */
class MilestoneFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";

    /** key 只能大写字母；用 M 前缀避免与其它 IT 的 key 冲突。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // ① 增删改查
    // ------------------------------------------------------------------

    @Test
    void createListUpdateAndDeleteMilestone() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        assertThat(listMilestones(token, key)).isEmpty();

        // 新建：缺省未达成，reachedAt 为 null
        JsonNode created = createMilestone(token, key, Map.of(
                "name", "v1.0 发布",
                "description", "首个可交付版本",
                "dueDate", "2026-12-31",
                "sort", 10));
        long id = created.path("id").asLong();
        assertThat(created.path("id").isTextual()).isTrue();
        assertThat(created.path("name").asText()).isEqualTo("v1.0 发布");
        assertThat(created.path("description").asText()).isEqualTo("首个可交付版本");
        assertThat(created.path("dueDate").asText()).isEqualTo("2026-12-31");
        assertThat(created.path("reached").asBoolean()).isFalse();
        assertThat(created.path("reachedAt").isNull()).isTrue();
        assertThat(created.path("sort").isNumber()).isTrue();
        assertThat(created.path("sort").asInt()).isEqualTo(10);
        assertThat(created.path("itemTotal").isNumber()).isTrue();
        assertThat(created.path("itemTotal").asInt()).isZero();
        assertThat(created.path("itemDone").asInt()).isZero();
        assertThat(created.path("createdAt").asText()).isNotBlank();
        assertThat(created.path("updatedAt").asText()).isNotBlank();

        // 列表
        JsonNode list = listMilestones(token, key);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("id").asLong()).isEqualTo(id);

        // 更新名称 / 描述 / 日期 / 排序
        Map<String, Object> patch = new HashMap<>();
        patch.put("name", "v1.1 发布");
        patch.put("description", "修订版");
        patch.put("dueDate", "2027-01-15");
        patch.put("sort", 3);
        ResponseEntity<String> updated = exchange(milestoneUrl(key, id), HttpMethod.PATCH,
                jsonEntity(patch, token));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode updatedData = body(updated).path("data");
        assertThat(updatedData.path("name").asText()).isEqualTo("v1.1 发布");
        assertThat(updatedData.path("description").asText()).isEqualTo("修订版");
        assertThat(updatedData.path("dueDate").asText()).isEqualTo("2027-01-15");
        assertThat(updatedData.path("sort").asInt()).isEqualTo(3);
        assertThat(updatedData.path("reached").asBoolean()).isFalse();

        // 清空描述（空字符串 → null）
        ResponseEntity<String> cleared = exchange(milestoneUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("description", ""), token));
        assertThat(cleared.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(cleared).path("data").path("description").isNull()).isTrue();

        // 删除
        ResponseEntity<String> deleted = exchange(milestoneUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(listMilestones(token, key)).isEmpty();

        // 删除不存在的里程碑 → 404
        ResponseEntity<String> missing = exchange(milestoneUrl(key, id), HttpMethod.DELETE,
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

        long firstId = createMilestone(token, key, Map.of("name", "Alpha"))
                .path("id").asLong();
        long secondId = createMilestone(token, key, Map.of("name", "Beta"))
                .path("id").asLong();

        ResponseEntity<String> duplicate = postMilestone(token, key, Map.of("name", "Alpha"));
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(duplicate).path("code").asInt()).isEqualTo(3014);

        // trim 后比较
        ResponseEntity<String> padded = postMilestone(token, key, Map.of("name", " Alpha "));
        assertThat(padded.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(padded).path("code").asInt()).isEqualTo(3014);

        // 改名撞已有名称 → 3014
        ResponseEntity<String> rename = exchange(milestoneUrl(key, secondId), HttpMethod.PATCH,
                jsonEntity(Map.of("name", "Alpha"), token));
        assertThat(rename.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(rename).path("code").asInt()).isEqualTo(3014);

        // 改成自己原名不算冲突
        ResponseEntity<String> selfRename = exchange(milestoneUrl(key, firstId), HttpMethod.PATCH,
                jsonEntity(Map.of("name", "Alpha"), token));
        assertThat(selfRename.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ------------------------------------------------------------------
    // ③ reached 切换写/清 reached_at
    // ------------------------------------------------------------------

    @Test
    void reachedToggleWritesAndClearsReachedAt() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long id = createMilestone(token, key, Map.of("name", "Beta 发布")).path("id").asLong();

        // false → true：写 reached_at
        ResponseEntity<String> reached = exchange(milestoneUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("reached", true), token));
        assertThat(reached.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode reachedData = body(reached).path("data");
        assertThat(reachedData.path("reached").asBoolean()).isTrue();
        assertThat(reachedData.path("reachedAt").asText()).isNotBlank();
        String firstReachedAt = reachedData.path("reachedAt").asText();

        // 再次提交 true：保留原达成时间（幂等）
        ResponseEntity<String> again = exchange(milestoneUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("reached", true), token));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(again).path("data").path("reachedAt").asText()).isEqualTo(firstReachedAt);

        // 列表也能看到达成时间
        JsonNode list = listMilestones(token, key);
        assertThat(list.get(0).path("reached").asBoolean()).isTrue();
        assertThat(list.get(0).path("reachedAt").asText()).isEqualTo(firstReachedAt);

        // true → false：清空 reached_at
        ResponseEntity<String> unreached = exchange(milestoneUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("reached", false), token));
        assertThat(unreached.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(unreached).path("data").path("reached").asBoolean()).isFalse();
        assertThat(body(unreached).path("data").path("reachedAt").isNull()).isTrue();

        // 数据库层一致：reached=false 时 reached_at 必须为空（ck_milestone_reached）
        Boolean consistent = jdbcTemplate.queryForObject("""
                SELECT (reached AND reached_at IS NOT NULL)
                    OR (NOT reached AND reached_at IS NULL)
                  FROM milestone WHERE id = ?
                """, Boolean.class, id);
        assertThat(consistent).isTrue();

        // 重新达成：写新的达成时间
        ResponseEntity<String> reReached = exchange(milestoneUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("reached", true), token));
        assertThat(reReached.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(reReached).path("data").path("reachedAt").asText()).isNotBlank();
    }

    // ------------------------------------------------------------------
    // ④ 归档只读 3003
    // ------------------------------------------------------------------

    @Test
    void archivedProjectIsReadOnly() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long id = createMilestone(token, key, Map.of("name", "Alpha")).path("id").asLong();

        ResponseEntity<String> archived = exchange("/api/v1/projects/" + key + "/archive",
                HttpMethod.POST, emptyEntity(token));
        assertThat(archived.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // 读仍可用
        assertThat(listMilestones(token, key)).hasSize(1);

        // 写全部 3003
        ResponseEntity<String> create = postMilestone(token, key, Map.of("name", "Beta"));
        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(create).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> patch = exchange(milestoneUrl(key, id), HttpMethod.PATCH,
                jsonEntity(Map.of("reached", true), token));
        assertThat(patch.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(patch).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> delete = exchange(milestoneUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(delete).path("code").asInt()).isEqualTo(3003);
    }

    // ------------------------------------------------------------------
    // ⑤ 删除（无引用）
    // ------------------------------------------------------------------

    @Test
    void deleteWithoutReferencesSucceeds() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, token);

        long id = createMilestone(token, key, Map.of("name", "Alpha")).path("id").asLong();
        assertThat(listMilestones(token, key)).hasSize(1);

        ResponseEntity<String> deleted = exchange(milestoneUrl(key, id), HttpMethod.DELETE,
                emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(listMilestones(token, key)).isEmpty();

        // 删除后同名可以重新创建（唯一索引不残留）
        long recreated = createMilestone(token, key, Map.of("name", "Alpha")).path("id").asLong();
        assertThat(recreated).isNotEqualTo(id);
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

        assertThat(listMilestones(memberToken, key)).isEmpty();

        ResponseEntity<String> forbidden = postMilestone(memberToken, key, Map.of("name", "Alpha"));
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(forbidden).path("code").asInt()).isEqualTo(3011);

        // 用别的项目的里程碑 ID 访问 → 404（按 project_id 过滤）
        String otherKey = nextKey();
        createProject(otherKey, token);
        long otherId = createMilestone(token, otherKey, Map.of("name", "Other"))
                .path("id").asLong();
        ResponseEntity<String> cross = exchange(milestoneUrl(key, otherId), HttpMethod.PATCH,
                jsonEntity(Map.of("name", "hijack"), token));
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // 非成员读 → 403 3010
        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        ResponseEntity<String> outsider = exchange("/api/v1/projects/" + key + "/milestones",
                HttpMethod.GET, emptyEntity(loginAccessToken(outsiderName, PASSWORD)));
        assertThat(outsider.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsider).path("code").asInt()).isEqualTo(3010);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private String milestoneUrl(String key, long id) {
        return "/api/v1/projects/" + key + "/milestones/" + id;
    }

    private JsonNode listMilestones(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/milestones",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode())
                .as("list milestones %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> postMilestone(String token, String key, Map<String, ?> payload) {
        return exchange("/api/v1/projects/" + key + "/milestones", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    private JsonNode createMilestone(String token, String key, Map<String, ?> payload) {
        ResponseEntity<String> response = postMilestone(token, key, payload);
        assertThat(response.getStatusCode())
                .as("create milestone %s: %s", key, response.getBody())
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
        return "MILE" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "m" + nextKey().toLowerCase(Locale.ROOT);
    }
}
