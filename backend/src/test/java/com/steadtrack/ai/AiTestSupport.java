package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * AI 自动化集成测试基类：开启功能开关、REMOTE_AGENT 执行器 + 测试 Service Token，
 * 并关闭后台轮询/租约扫描定时任务（测试中手工调用，保证确定性）。
 */
public abstract class AiTestSupport extends ApiTestSupport {

    protected static final String EXECUTOR_TOKEN = "test-executor-token-0123456789abcdef";
    protected static final String MEMBER_PASSWORD = "Secret@12345";

    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    @DynamicPropertySource
    static void registerAiProperties(DynamicPropertyRegistry registry) {
        registry.add("steadtrack.ai.enabled", () -> "true");
        registry.add("steadtrack.ai.executor.mode", () -> "REMOTE_AGENT");
        registry.add("steadtrack.ai.executor.token", () -> EXECUTOR_TOKEN);
        registry.add("steadtrack.ai.executor.node-name", () -> "test-node");
        registry.add("steadtrack.ai.executor.nodes", () -> "");
        // 关闭后台自动轮询/扫描；测试通过显式调用 claim / complete / sweepNow 驱动状态机。
        registry.add("steadtrack.ai.poll-interval-ms", () -> "3600000");
        registry.add("steadtrack.ai.schedule-tick-ms", () -> "3600000");
        registry.add("steadtrack.ai.lease-sweep-interval-ms", () -> "3600000");
        registry.add("steadtrack.ai.purge-cron", () -> "0 0 0 1 1 *");
        registry.add("steadtrack.ai.retry-backoff-seconds", () -> "1");
        registry.add("steadtrack.ai.lease-seconds", () -> "60");
    }

    protected String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    protected static synchronized String nextKey() {
        int n = SEQ.incrementAndGet();
        return "I" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    protected static char letter(int index) {
        return (char) ('A' + index);
    }

    protected JsonNode createProject(String token, String key) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "AI 项目 " + key);
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, token));
        assertThat(response.getStatusCode())
                .as("create project %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    protected long createUser(String username) {
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "password", MEMBER_PASSWORD,
                        "systemAdmin", false), adminToken()));
        assertThat(response.getStatusCode())
                .as("create user %s: %s", username, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    protected void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode())
                .as("invite %s: %s", userId, response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    protected static String memberUsername() {
        return "ai" + nextKey().toLowerCase(Locale.ROOT);
    }

    /** 创建一个合法的 REQUIREMENT 工作项（含验收标准，低风险）。 */
    protected JsonNode createRequirement(String token, String key, String title) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "REQUIREMENT");
        payload.put("title", title);
        payload.put("description", "实现列表字段展示。\n验收标准：列表可按创建时间排序。");
        return createItem(token, key, payload);
    }

    protected JsonNode createTask(String token, String key, String title) {
        return createItem(token, key, Map.of("type", "TASK", "title", title));
    }

    protected JsonNode createBug(String token, String key, String title) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "BUG");
        payload.put("title", title);
        payload.put("description", "修复缺陷。\n验收标准：问题不再复现。");
        payload.put("severity", "major");
        payload.put("affectedScope", "列表页");
        return createItem(token, key, payload);
    }

    protected JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.POST, jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    /** 默认预检规则：配置完整仓库映射，阈值/关键词/类别取默认值。 */
    protected static Map<String, Object> defaultPrecheckRules() {
        Map<String, Object> rules = new LinkedHashMap<>();
        rules.put("allowedTypes", List.of("REQUIREMENT", "BUG"));
        rules.put("estimateThresholdHours", 16);
        rules.put("childThreshold", 5);
        rules.put("highRiskKeywords", List.of("登录", "支付", "数据库迁移", "跨项目接口"));
        rules.put("allowedChangeCategories", List.of("ADD_FIELD", "PAGE_ADJUST",
                "NEW_FEATURE_LOW_RISK"));
        rules.put("repositoryUrl", "https://git.example.com/group/app.git");
        rules.put("gitlabProjectId", "42");
        rules.put("previewUrlTemplate", "https://preview.example.com/{projectKey}/{itemKey}");
        return rules;
    }

    protected JsonNode configureProject(String token, String key, boolean enabled,
            List<String> stages, boolean autoAdvance, boolean releaseRequireApproval,
            int maxRetries) {
        ResponseEntity<String> get = exchange("/api/v1/projects/" + key + "/ai-config",
                HttpMethod.GET, emptyEntity(token));
        assertThat(get.getStatusCode()).as(get.getBody()).isEqualTo(HttpStatus.OK);
        String etag = get.getHeaders().getETag();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", enabled);
        payload.put("stages", stages);
        payload.put("autoAdvance", autoAdvance);
        payload.put("releaseRequireApproval", releaseRequireApproval);
        payload.put("maxConcurrency", 1);
        payload.put("stageTimeoutSeconds", 7200);
        payload.put("maxRetries", maxRetries);
        payload.put("precheckRules", defaultPrecheckRules());
        ResponseEntity<String> put = exchange("/api/v1/projects/" + key + "/ai-config",
                HttpMethod.PUT, entityWithIfMatch(payload, token, etag));
        assertThat(put.getStatusCode()).as(put.getBody()).isEqualTo(HttpStatus.OK);
        return body(put).path("data");
    }

    protected ResponseEntity<String> putWithIfMatch(String url, Object payload, String token,
            String etag) {
        return exchange(url, HttpMethod.PUT, entityWithIfMatch(payload, token, etag));
    }

    protected HttpEntity<String> entityWithIfMatch(Object payload, String token, String etag) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (etag != null) {
            headers.set("If-Match", etag);
        }
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    protected ResponseEntity<String> heartbeat() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("capabilities", Map.of("os", "test"));
        payload.put("status", "ONLINE");
        return executorPost("/api/v1/ai/executor/heartbeat", payload);
    }

    protected ResponseEntity<String> executorPost(String path, Object payload) {
        return exchange(path, HttpMethod.POST, jsonEntity(payload, EXECUTOR_TOKEN));
    }

    protected ResponseEntity<String> executorPostEmpty(String path) {
        return exchange(path, HttpMethod.POST, emptyEntity(EXECUTOR_TOKEN));
    }

    protected ResponseEntity<String> precheck(String token, String itemKey, Object payload) {
        return exchange("/api/v1/work-items/" + itemKey + "/ai-precheck", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    protected ResponseEntity<String> trigger(String token, String itemKey, Object payload) {
        return exchange("/api/v1/work-items/" + itemKey + "/ai-jobs", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    protected static List<String> allStages() {
        return new ArrayList<>(List.of("CODING", "TESTING", "ACCEPTANCE"));
    }

    /** 清理共享 Postgres 容器中遗留的活动 AI 任务，避免跨测试类互相抢占并发槽或错领任务。 */
    protected void cleanupStaleAiJobs() {
        jdbcTemplate.update(
                "UPDATE ai_job SET status = 'CANCELED', lease_owner = NULL, "
                        + "lease_expires_at = NULL, next_attempt_at = NULL, finished_at = now(), "
                        + "updated_at = now() "
                        + "WHERE status IN ('PRECHECKING', 'QUEUED', 'RUNNING', 'WAITING_APPROVAL')");
        jdbcTemplate.update(
                "UPDATE ai_executor_node SET active_jobs = 0 WHERE active_jobs <> 0");
    }

    protected static List<String> blockKeys(JsonNode checks) {
        List<String> keys = new ArrayList<>();
        for (JsonNode check : checks) {
            if ("BLOCK".equals(check.path("status").asText())) {
                keys.add(check.path("ruleKey").asText());
            }
        }
        return keys;
    }
}
