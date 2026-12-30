package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.util.HashMap;
import java.util.Locale;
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
 * STEADTRACK-20 集成测试：BUG 修复验收流程。
 *
 * <p>覆盖：待验证流转、通过关闭、不通过打回、四眼原则、权限、普通 PATCH 防绕过、
 * 待验证筛选、验证记录与活动流、修复人通知、项目级统计。</p>
 */
class BugVerificationIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";
    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // a. 通过：待验证 → 已完成，记录 + 事件 + 通知 + 统计
    // ------------------------------------------------------------------

    @Test
    void passClosesBugAndRecordsVerification() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long verificationStateId = createVerificationState(token, key);

        String fixerName = uniqueUsername();
        long fixerId = createUser(fixerName);
        invite(token, key, fixerId, "MEMBER");
        String fixerToken = loginAccessToken(fixerName, PASSWORD);

        String verifierName = uniqueUsername();
        long verifierId = createUser(verifierName);
        invite(token, key, verifierId, "MEMBER");
        String verifierToken = loginAccessToken(verifierName, PASSWORD);

        String bugKey = createBug(token, key, "登录失败", fixerId);
        JsonNode pending = patchState(fixerToken, bugKey, "0", verificationStateId);
        assertThat(pending.path("stateName").asText()).isEqualTo("待验证");
        assertThat(pending.path("stateVerification").asBoolean()).isTrue();

        Map<String, Object> request = new HashMap<>();
        request.put("conclusion", "PASS");
        request.put("environment", "staging");
        request.put("version", "1.2.3");
        request.put("note", "回归通过");
        request.put("evidenceUrl", "https://ci.example.com/build/123");
        ResponseEntity<String> response = submit(verifierToken, bugKey, "1", request);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);

        JsonNode data = body(response).path("data");
        JsonNode item = data.path("item");
        assertThat(item.path("stateCategory").asText()).isEqualTo("done");
        assertThat(item.path("stateName").asText()).isEqualTo("已完成");
        assertThat(item.path("stateVerification").asBoolean()).isFalse();
        assertThat(item.path("closedAt").isNull()).isFalse();
        assertThat(item.path("version").asLong()).isEqualTo(2L);

        JsonNode record = data.path("verification");
        assertThat(record.path("conclusion").asText()).isEqualTo("PASS");
        assertThat(record.path("environment").asText()).isEqualTo("staging");
        assertThat(record.path("version").asText()).isEqualTo("1.2.3");
        assertThat(record.path("note").asText()).isEqualTo("回归通过");
        assertThat(record.path("verifierId").asText())
                .isEqualTo(String.valueOf(verifierId));
        assertThat(record.path("durationSeconds").asLong()).isGreaterThanOrEqualTo(0);

        JsonNode records = verifications(verifierToken, bugKey, 1, 20);
        assertThat(records.path("total").asLong()).isEqualTo(1L);
        assertThat(records.path("list").get(0).path("conclusion").asText()).isEqualTo("PASS");

        JsonNode events = events(token, bugKey);
        boolean verificationEvent = false;
        for (JsonNode event : events.path("list")) {
            if ("verification".equals(event.path("field").asText())) {
                verificationEvent = true;
                assertThat(event.path("newValue").asText()).isEqualTo("PASS");
                assertThat(event.path("actorId").asText())
                        .isEqualTo(String.valueOf(verifierId));
            }
        }
        assertThat(verificationEvent).as("活动流应包含 verification 事件").isTrue();

        // 修复人收到验收结果通知
        JsonNode notifications = notifications(fixerToken);
        boolean notified = false;
        for (JsonNode notification : notifications.path("list")) {
            if ("VERIFICATION".equals(notification.path("type").asText())
                    && notification.path("itemKey").asText().equals(bugKey)) {
                notified = true;
                assertThat(notification.path("title").asText()).contains("验证通过");
            }
        }
        assertThat(notified).as("修复人应收到 VERIFICATION 通知").isTrue();

        JsonNode stats = stats(token, key);
        assertThat(stats.path("total").asLong()).isEqualTo(1L);
        assertThat(stats.path("passed").asLong()).isEqualTo(1L);
        assertThat(stats.path("failed").asLong()).isZero();
        assertThat(stats.path("passRate").decimalValue()).isEqualByComparingTo("100.00");
        assertThat(stats.path("avgDurationHours").isNumber()).isTrue();
    }

    // ------------------------------------------------------------------
    // b. 不通过：打回进行中，记录原因
    // ------------------------------------------------------------------

    @Test
    void failReopensBugIntoDoingState() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long verificationStateId = createVerificationState(token, key);

        String fixerName = uniqueUsername();
        long fixerId = createUser(fixerName);
        invite(token, key, fixerId, "MEMBER");
        String fixerToken = loginAccessToken(fixerName, PASSWORD);

        String verifierName = uniqueUsername();
        long verifierId = createUser(verifierName);
        invite(token, key, verifierId, "MEMBER");
        String verifierToken = loginAccessToken(verifierName, PASSWORD);

        String bugKey = createBug(token, key, "上传超时", fixerId);
        patchState(fixerToken, bugKey, "0", verificationStateId);

        Map<String, Object> request = Map.of(
                "conclusion", "FAIL",
                "note", "预发环境仍复现");
        ResponseEntity<String> response = submit(verifierToken, bugKey, "1", request);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);

        JsonNode item = body(response).path("data").path("item");
        assertThat(item.path("stateCategory").asText()).isEqualTo("doing");
        assertThat(item.path("stateName").asText()).isEqualTo("进行中");
        assertThat(item.path("stateVerification").asBoolean()).isFalse();
        assertThat(item.path("closedAt").isNull()).isTrue();
        assertThat(body(response).path("data").path("verification").path("note").asText())
                .isEqualTo("预发环境仍复现");

        JsonNode notifications = notifications(fixerToken);
        boolean notified = false;
        for (JsonNode notification : notifications.path("list")) {
            if ("VERIFICATION".equals(notification.path("type").asText())) {
                notified = notification.path("title").asText().contains("验证不通过");
            }
        }
        assertThat(notified).isTrue();

        JsonNode stats = stats(token, key);
        assertThat(stats.path("total").asLong()).isEqualTo(1L);
        assertThat(stats.path("passed").asLong()).isZero();
        assertThat(stats.path("failed").asLong()).isEqualTo(1L);
        assertThat(stats.path("passRate").decimalValue()).isEqualByComparingTo("0.00");
    }

    // ------------------------------------------------------------------
    // c. 四眼原则与权限
    // ------------------------------------------------------------------

    @Test
    void selfVerificationBlockedByDefaultAndConfigurable() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long verificationStateId = createVerificationState(token, key);

        String fixerName = uniqueUsername();
        long fixerId = createUser(fixerName);
        invite(token, key, fixerId, "MEMBER");
        String fixerToken = loginAccessToken(fixerName, PASSWORD);

        String bugKey = createBug(token, key, "自验测试", fixerId);
        patchState(fixerToken, bugKey, "0", verificationStateId);

        ResponseEntity<String> denied = submit(fixerToken, bugKey, "1",
                Map.of("conclusion", "PASS"));
        assertCode(denied, HttpStatus.FORBIDDEN, 4011);

        // 关闭四眼原则后允许自验
        ResponseEntity<String> updated = exchange("/api/v1/projects/" + key,
                HttpMethod.PATCH,
                jsonEntity(Map.of("bugVerificationFourEyes", false), token));
        assertThat(updated.getStatusCode()).as(updated.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(updated).path("data").path("bugVerificationFourEyes").asBoolean())
                .isFalse();

        ResponseEntity<String> allowed = submit(fixerToken, bugKey, "1",
                Map.of("conclusion", "PASS"));
        assertThat(allowed.getStatusCode()).as(allowed.getBody()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void nonMemberAndViewerCannotVerify() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long verificationStateId = createVerificationState(token, key);

        String fixerName = uniqueUsername();
        long fixerId = createUser(fixerName);
        invite(token, key, fixerId, "MEMBER");
        String fixerToken = loginAccessToken(fixerName, PASSWORD);
        String bugKey = createBug(token, key, "权限测试", fixerId);
        patchState(fixerToken, bugKey, "0", verificationStateId);

        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);
        assertCode(submit(outsiderToken, bugKey, "1", Map.of("conclusion", "PASS")),
                HttpStatus.FORBIDDEN, 3010);

        String viewerName = uniqueUsername();
        long viewerId = createUser(viewerName);
        invite(token, key, viewerId, "VIEWER");
        String viewerToken = loginAccessToken(viewerName, PASSWORD);
        assertCode(submit(viewerToken, bugKey, "1", Map.of("conclusion", "PASS")),
                HttpStatus.FORBIDDEN, 3011);
    }

    // ------------------------------------------------------------------
    // d. 普通 PATCH / 批量操作不能绕过验收
    // ------------------------------------------------------------------

    @Test
    void normalPatchCannotBypassVerification() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long verificationStateId = createVerificationState(token, key);
        long doneStateId = stateId(states(token, key), "done");

        String bugKey = createBug(token, key, "绕过测试", null);
        assertCode(patchStateRaw(token, bugKey, "0", doneStateId),
                HttpStatus.CONFLICT, 4006);

        patchState(token, bugKey, "0", verificationStateId);
        assertCode(patchStateRaw(token, bugKey, "1", doneStateId),
                HttpStatus.CONFLICT, 4006);

        // 待验证状态下其他字段仍可编辑
        ResponseEntity<String> edited = exchange("/api/v1/work-items/" + bugKey,
                HttpMethod.PATCH, itemEntity(Map.of("title", "改名不改状态"), token, "1"));
        assertThat(edited.getStatusCode()).as(edited.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(edited).path("data").path("title").asText()).isEqualTo("改名不改状态");

        // 非 BUG 不能进入验收状态
        String taskKey = createItem(token, key, payload("TASK", "普通任务")).path("itemKey")
                .asText();
        assertCode(patchStateRaw(token, taskKey, "0", verificationStateId),
                HttpStatus.BAD_REQUEST, 4013);
    }

    // ------------------------------------------------------------------
    // e. 待验证筛选 + 版本冲突 + 非待验证提交
    // ------------------------------------------------------------------

    @Test
    void pendingFilterAndStateGuards() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long verificationStateId = createVerificationState(token, key);

        String pendingKey = createBug(token, key, "待验证单", null);
        String otherKey = createBug(token, key, "进行中单", null);
        patchState(token, pendingKey, "0", verificationStateId);

        JsonNode onlyPending = list(token, key, "pendingVerification=true");
        assertThat(onlyPending.path("total").asLong()).isEqualTo(1L);
        assertThat(onlyPending.path("list").get(0).path("itemKey").asText())
                .isEqualTo(pendingKey);

        JsonNode notPending = list(token, key, "pendingVerification=false");
        assertThat(notPending.path("total").asLong()).isEqualTo(1L);
        assertThat(notPending.path("list").get(0).path("itemKey").asText()).isEqualTo(otherKey);

        // 非待验证状态提交验收 → 4012
        assertCode(submit(token, otherKey, "0", Map.of("conclusion", "PASS")),
                HttpStatus.CONFLICT, 4012);

        // 版本不匹配 → 4003
        assertCode(submit(token, pendingKey, "9", Map.of("conclusion", "PASS")),
                HttpStatus.CONFLICT, 4003);

        // 缺少 If-Match → 4004
        ResponseEntity<String> missing = exchange(
                "/api/v1/work-items/" + pendingKey + "/verification", HttpMethod.POST,
                jsonEntity(Map.of("conclusion", "PASS"), token));
        assertCode(missing, HttpStatus.PRECONDITION_REQUIRED, 4004);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private long createVerificationState(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/states",
                HttpMethod.POST, jsonEntity(Map.of(
                        "name", "待验证",
                        "category", "doing",
                        "sort", 25,
                        "verification", true), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(response).path("data");
        assertThat(data.path("verification").asBoolean()).isTrue();
        return data.path("id").asLong();
    }

    private String createBug(String token, String key, String title, Long assigneeId) {
        Map<String, Object> payload = payload("BUG", title);
        payload.put("severity", "major");
        if (assigneeId != null) {
            payload.put("assigneeId", assigneeId);
        }
        return createItem(token, key, payload).path("itemKey").asText();
    }

    private static Map<String, Object> payload(String type, String title) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", type);
        payload.put("title", title);
        return payload;
    }

    private ResponseEntity<String> patchStateRaw(String token, String itemKey, String version,
            long stateId) {
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.PATCH,
                itemEntity(Map.of("stateId", stateId), token, version));
    }

    private JsonNode patchState(String token, String itemKey, String version, long stateId) {
        ResponseEntity<String> response = patchStateRaw(token, itemKey, version, stateId);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> submit(String token, String itemKey, String version,
            Object request) {
        return exchange("/api/v1/work-items/" + itemKey + "/verification", HttpMethod.POST,
                itemEntity(request, token, version));
    }

    private JsonNode verifications(String token, String itemKey, int page, int size) {
        ResponseEntity<String> response = exchange(
                "/api/v1/work-items/" + itemKey + "/verifications?page=" + page + "&size=" + size,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode events(String token, String itemKey) {
        ResponseEntity<String> response = exchange(
                "/api/v1/work-items/" + itemKey + "/events?page=1&size=50",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode notifications(String token) {
        ResponseEntity<String> response = exchange("/api/v1/notifications?status=all&size=50",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode stats(String token, String key) {
        ResponseEntity<String> response = exchange(
                "/api/v1/projects/" + key + "/verification-stats", HttpMethod.GET,
                emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode list(String token, String key, String query) {
        ResponseEntity<String> response = exchange(
                "/api/v1/projects/" + key + "/work-items?" + query, HttpMethod.GET,
                emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.POST, jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private long createUser(String username) {
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "password", PASSWORD,
                        "systemAdmin", false), adminToken()));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private void createProject(String key, Long ownerId, String token) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "验收项目 " + key);
        if (ownerId != null) {
            payload.put("ownerId", ownerId);
        }
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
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
        throw new AssertionError("未找到 category=" + category + " 的状态");
    }

    private HttpEntity<String> itemEntity(Object payload, String token, String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "V" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "v" + nextKey().toLowerCase(Locale.ROOT);
    }

    private static void assertCode(ResponseEntity<String> response, HttpStatus status, int code) {
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(status);
        assertThat(bodyCode(response)).as(response.getBody()).isEqualTo(code);
    }

    private static int bodyCode(ResponseEntity<String> response) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(response.getBody()).path("code").asInt();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
