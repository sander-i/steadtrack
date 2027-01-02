package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * REGENT 协议契约级集成测试（T-28 核心路径）：enroll 可复用/幂等/冲突、heartbeat desiredConfig
 * 超集与 capabilities 白名单、401 NODE_UNKNOWN 文案、claim 204/429、对账 404。
 *
 * <p>本机无 Docker 时由 {@code @Testcontainers(disabledWithoutDocker = true)} 整类跳过。</p>
 */
class AiExecutorRegentProtocolIT extends AiTestSupport {

    private ResponseEntity<String> rawExchange(String url, HttpMethod method, String body,
            String bearer, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return restTemplate.exchange(url, method, new HttpEntity<>(body, headers), String.class);
    }

    private String createEnrollCode(String admin, Integer maxUses) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nodeName", "regent-node-" + nextKey().toLowerCase());
        if (maxUses != null) {
            body.put("maxUses", maxUses);
        }
        ResponseEntity<String> resp = exchange("/api/v1/ai-config/executor-enroll-codes",
                HttpMethod.POST, jsonEntity(body, admin));
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        return body(resp).path("data").path("code").asText();
    }

    @Test
    void enrollIsReusableIdempotentAndRejectsCrossCodeNameConflict() {
        String admin = adminToken();
        String code = createEnrollCode(admin, null);
        String nodeName = "regent-it-" + nextKey().toLowerCase();
        String secondName = nodeName + "-b";
        List<Long> createdNodes = new ArrayList<>();
        try {
            ResponseEntity<String> first = rawExchange("/api/v1/ai/executor/enroll",
                    HttpMethod.POST,
                    "{\"code\":\"" + code + "\",\"nodeName\":\"" + nodeName + "\"}",
                    null, "it-enroll-1");
            assertThat(first.getStatusCode()).as(first.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode firstBody = body(first);
            assertThat(firstBody.path("nodeId").isTextual()).isTrue();
            String firstToken = firstBody.path("token").asText();
            long nodeId = Long.parseLong(firstBody.path("nodeId").asText());
            createdNodes.add(nodeId);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT api_protocol FROM ai_executor_node WHERE id = ?", String.class,
                    nodeId)).isEqualTo("REGENT");

            // 同码同名重复 enroll：复用 nodeId 并签发新 token，不消耗新增绑定
            ResponseEntity<String> second = rawExchange("/api/v1/ai/executor/enroll",
                    HttpMethod.POST,
                    "{\"code\":\"" + code + "\",\"nodeName\":\"" + nodeName + "\"}",
                    null, null);
            assertThat(second.getStatusCode()).as(second.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(second).path("nodeId").asText()).isEqualTo(String.valueOf(nodeId));
            assertThat(body(second).path("token").asText()).isNotBlank().isNotEqualTo(firstToken);

            // 同码新节点名：新建第二个节点（接入码可复用）
            ResponseEntity<String> third = rawExchange("/api/v1/ai/executor/enroll",
                    HttpMethod.POST,
                    "{\"code\":\"" + code + "\",\"nodeName\":\"" + secondName + "\"}",
                    null, null);
            assertThat(third.getStatusCode()).as(third.getBody()).isEqualTo(HttpStatus.OK);
            long secondNodeId = Long.parseLong(body(third).path("nodeId").asText());
            createdNodes.add(secondNodeId);
            assertThat(secondNodeId).isNotEqualTo(nodeId);

            // 不同接入码同名 → 409 NODE_NAME_CONFLICT
            String otherCode = createEnrollCode(admin, 2);
            ResponseEntity<String> conflict = rawExchange("/api/v1/ai/executor/enroll",
                    HttpMethod.POST,
                    "{\"code\":\"" + otherCode + "\",\"nodeName\":\"" + nodeName + "\"}",
                    null, null);
            assertThat(conflict.getStatusCode()).as(conflict.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(conflict).path("error").path("code").asText())
                    .isEqualTo("NODE_NAME_CONFLICT");
        } finally {
            for (Long id : createdNodes) {
                jdbcTemplate.update("DELETE FROM ai_executor_node WHERE id = ?", id);
            }
        }
    }

    @Test
    void heartbeatReturnsDesiredConfigSupersetAndFiltersCapabilitiesWhitelist() throws Exception {
        String admin = adminToken();
        String code = createEnrollCode(admin, 2);
        String nodeName = "regent-hb-" + nextKey().toLowerCase();
        ResponseEntity<String> enroll = rawExchange("/api/v1/ai/executor/enroll",
                HttpMethod.POST,
                "{\"code\":\"" + code + "\",\"nodeName\":\"" + nodeName + "\"}", null, null);
        assertThat(enroll.getStatusCode()).as(enroll.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode enrollBody = body(enroll);
        String token = enrollBody.path("token").asText();
        String nodeId = enrollBody.path("nodeId").asText();
        try {
            String heartbeatBody = "{\"nodeId\":\"" + nodeId + "\",\"status\":\"ONLINE\","
                    + "\"capabilities\":{\"agentId\":\"coding-agent\",\"model\":\"deepseek-v4\","
                    + "\"hostname\":\" ws-dev-01 \","
                    + "\"contextWindow\":128000,\"thinkingLevels\":[\"off\",\"low\"],"
                    + "\"defaultThinkingLevel\":\"low\",\"class\":\"main\",\"stages\":[\"CODING\"],"
                    + "\"maxConcurrency\":2,\"bin\":\"C:/secret/regent.exe\","
                    + "\"env\":{\"API_KEY\":\"sk-should-not-store\"}}}";
            ResponseEntity<String> hb = rawExchange("/api/v1/ai/executor/heartbeat",
                    HttpMethod.POST, heartbeatBody, token, "it-hb-1");
            assertThat(hb.getStatusCode()).as(hb.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode hbBody = body(hb);
            assertThat(hbBody.path("ok").asBoolean()).isTrue();
            assertThat(hbBody.path("leaseSeconds").asInt()).isGreaterThan(0);
            assertThat(hbBody.has("cancelJobIds")).isTrue();
            assertThat(hbBody.path("cancelJobIds").isArray()).isTrue();
            JsonNode desired = hbBody.path("desiredConfig");
            assertThat(desired.path("configVersion").asLong()).isGreaterThanOrEqualTo(1);
            assertThat(desired.path("allowedStages").isArray()).isTrue();
            assertThat(desired.has("drainMode")).isTrue();
            assertThat(desired.has("claimEnabled")).isTrue();
            assertThat(desired.has("status")).isTrue();

            String storedCaps = jdbcTemplate.queryForObject(
                    "SELECT capabilities::text FROM ai_executor_node WHERE id = ?", String.class,
                    Long.parseLong(nodeId));
            assertThat(storedCaps).contains("coding-agent").doesNotContain("bin")
                    .doesNotContain("env").doesNotContain("sk-should-not-store");
            JsonNode capabilities = objectMapper.readTree(storedCaps);
            assertThat(capabilities.path("hostname").asText()).isEqualTo("ws-dev-01");
            ResponseEntity<String> config = exchange("/api/v1/ai-config/global", HttpMethod.GET, emptyEntity(admin));
            assertThat(config.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(body(config).path("data").path("executorNodes")).anySatisfy(node -> {
                assertThat(node.path("id").asText()).isEqualTo(nodeId);
                assertThat(node.path("capabilities")).isEqualTo(capabilities);
            });

            Integer agentRows = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_executor_node_agent WHERE node_id = ? AND "
                            + "agent_id = 'coding-agent' AND status = 'ACTIVE'",
                    Integer.class, Long.parseLong(nodeId));
            assertThat(agentRows).isEqualTo(1);

            // status=OFFLINE 心跳：节点离线但保留节点与 token
            ResponseEntity<String> offline = rawExchange("/api/v1/ai/executor/heartbeat",
                    HttpMethod.POST,
                    "{\"nodeId\":\"" + nodeId + "\",\"status\":\"OFFLINE\"}", token, null);
            assertThat(offline.getStatusCode()).as(offline.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(offline).path("desiredConfig").path("claimEnabled").asBoolean())
                    .isFalse();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM ai_executor_node WHERE id = ?", String.class,
                    Long.parseLong(nodeId))).isEqualTo("OFFLINE");
        } finally {
            jdbcTemplate.update("DELETE FROM ai_executor_node WHERE id = ?",
                    Long.parseLong(nodeId));
        }
    }

    @Test
    void authFailureUsesRegentErrorBodyOnlyForRegentRequests() {
        ResponseEntity<String> missing = rawExchange("/api/v1/ai/executor/heartbeat",
                HttpMethod.POST, "{}", null, "it-missing-auth");
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        JsonNode err = body(missing).path("error");
        assertThat(err.path("code").asText()).isEqualTo("NODE_UNKNOWN");
        assertThat(err.path("message").asText())
                .isEqualTo("缺少 Authorization Bearer 令牌：请在请求头携带 Authorization: Bearer <节点令牌>");

        ResponseEntity<String> unknown = rawExchange("/api/v1/ai/executor/events",
                HttpMethod.POST, "{}", "definitely-not-a-valid-token", "it-invalid-auth");
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(unknown).path("error").path("message").asText())
                .isEqualTo("令牌无效或已被吊销：未匹配到任何有效执行节点，请使用管理员重新签发的接入码或凭据重新 enroll");

        // 不携带 Idempotency-Key 且非 REGENT 独占路由 → 保持旧 ApiResponse 信封
        ResponseEntity<String> legacy = exchange("/api/v1/ai/executor/heartbeat", HttpMethod.POST,
                jsonEntity(Map.of(), null));
        assertThat(legacy.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(legacy).has("code")).isTrue();
        assertThat(body(legacy).has("error")).isFalse();
    }

    @Test
    void claimReturns204Then429AndReconcileUnknownJobReturns404() {
        String admin = adminToken();
        String code = createEnrollCode(admin, 2);
        String nodeName = "regent-claim-" + nextKey().toLowerCase();
        ResponseEntity<String> enroll = rawExchange("/api/v1/ai/executor/enroll",
                HttpMethod.POST,
                "{\"code\":\"" + code + "\",\"nodeName\":\"" + nodeName + "\"}", null, null);
        assertThat(enroll.getStatusCode()).as(enroll.getBody()).isEqualTo(HttpStatus.OK);
        String token = body(enroll).path("token").asText();
        String nodeId = body(enroll).path("nodeId").asText();
        try {
            // 清理共享 Postgres 容器中其他测试类遗留的 QUEUED/RUNNING 任务，
            // 避免其 target_agent 与本节点名的 agentId 后缀回退匹配导致误领。
            cleanupStaleAiJobs();
            rawExchange("/api/v1/ai/executor/heartbeat", HttpMethod.POST,
                    "{\"nodeId\":\"" + nodeId + "\",\"status\":\"ONLINE\"}", token, null);
            // 清空 last_claim_at 避免受前序测试影响
            jdbcTemplate.update("UPDATE ai_executor_node SET last_claim_at = NULL WHERE id = ?",
                    Long.parseLong(nodeId));
            ResponseEntity<String> claim = rawExchange("/api/v1/ai/executor/claim",
                    HttpMethod.POST, "{\"nodeId\":\"" + nodeId + "\"}", token, "it-claim-1");
            assertThat(claim.getStatusCode()).as(claim.getBody())
                    .isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(claim.getBody()).isNullOrEmpty();

            ResponseEntity<String> second = rawExchange("/api/v1/ai/executor/claim",
                    HttpMethod.POST, "{\"nodeId\":\"" + nodeId + "\"}", token, "it-claim-2");
            assertThat(second.getStatusCode()).as(second.getBody())
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(second.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
            assertThat(body(second).path("error").path("code").asText())
                    .isEqualTo("RATE_LIMITED");

            ResponseEntity<String> reconcile = rawExchange("/api/v1/ai/executor/jobs/99999999",
                    HttpMethod.GET, null, token, null);
            assertThat(reconcile.getStatusCode()).as(reconcile.getBody())
                    .isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(body(reconcile).path("error").path("code").asText())
                    .isEqualTo("JOB_NOT_FOUND");
        } finally {
            jdbcTemplate.update("DELETE FROM ai_executor_node WHERE id = ?",
                    Long.parseLong(nodeId));
        }
    }
}
