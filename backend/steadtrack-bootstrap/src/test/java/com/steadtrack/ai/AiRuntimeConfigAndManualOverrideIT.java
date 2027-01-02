package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-36/37 集成测试：管理员可配置调度与执行运行时参数、Agent 池强制下线
 * 覆盖心跳自检、取消覆盖恢复心跳自检，以及配置/覆盖行为对预检、领取和租约的影响。
 */
class AiRuntimeConfigAndManualOverrideIT extends AiTestSupport {

    @BeforeEach
    void resetJobs() {
        cleanupStaleAiJobs();
    }

    @Test
    void adminConfiguresRuntimeSettingsAndManagesNodeManualOverrideEndToEnd() {
        String admin = adminToken();
        ResponseEntity<String> initial = getGlobal(admin);
        assertThat(initial.getStatusCode()).as(initial.getBody()).isEqualTo(HttpStatus.OK);
        long initialVersion = body(initial).path("data").path("version").asLong();
        String initialEtag = initial.getHeaders().getETag();
        assertThat(body(initial).path("data").path("executorConfig").path("editable").asBoolean())
                .isTrue();

        JsonNode node = findNode(body(initial).path("data").path("executorNodes"), "test-node");
        assertThat(node).as("bootstrap node test-node").isNotNull();
        long nodeId = node.path("id").asLong();
        Map<String, Object> originalNode = jdbcTemplate.queryForMap(
                "SELECT status, last_heartbeat_at, capabilities, active_jobs "
                        + "FROM ai_executor_node WHERE id = ?", nodeId);
        String memberUsername = memberUsername();
        createUser(memberUsername);
        String member = loginAccessToken(memberUsername, MEMBER_PASSWORD);
        ResponseEntity<String> memberGlobal = getGlobal(member);
        assertThat(memberGlobal.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(memberGlobal).path("data").path("editable").asBoolean()).isFalse();
        long jobId = 0L;
        try {
            // 普通成员不可写全局运行时配置
            ResponseEntity<String> denied = putGlobal(Map.of("leaseSeconds", 90), member,
                    initialEtag);
            assertThat(denied.getStatusCode()).as(denied.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(denied).path("code").asInt()).isEqualTo(7005);

            // 越界校验且不落库
            ResponseEntity<String> invalid = putGlobal(Map.of("leaseSeconds", 4), admin,
                    initialEtag);
            assertThat(invalid.getStatusCode()).as(invalid.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(body(invalid).path("message").asText()).contains("租约时长");
            assertThat(body(getGlobal(admin)).path("data").path("version").asLong())
                    .isEqualTo(initialVersion);

            // 管理员保存运行时调度/执行配置
            Map<String, Object> runtime = new LinkedHashMap<>();
            runtime.put("leaseSeconds", 90);
            runtime.put("heartbeatIntervalSeconds", 20);
            runtime.put("executorHeartbeatTimeoutSeconds", 50);
            runtime.put("pollIntervalMs", 2500);
            runtime.put("maxGlobalConcurrency", 2);
            runtime.put("scheduleEnabled", false);
            runtime.put("scheduleTickMs", 3000);
            runtime.put("scheduleMaxSlotsPerProject", 3);
            ResponseEntity<String> saved = putGlobal(runtime, admin, initialEtag);
            assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode savedData = body(saved).path("data");
            assertThat(savedData.path("version").asLong()).isEqualTo(initialVersion + 1);
            JsonNode executorConfig = savedData.path("executorConfig");
            assertThat(executorConfig.path("editable").asBoolean()).isTrue();
            assertThat(executorConfig.path("leaseSeconds").asInt()).isEqualTo(90);
            assertThat(executorConfig.path("heartbeatIntervalSeconds").asInt()).isEqualTo(20);
            assertThat(executorConfig.path("executorHeartbeatTimeoutSeconds").asInt())
                    .isEqualTo(50);
            assertThat(executorConfig.path("pollIntervalMs").asLong()).isEqualTo(2500L);
            assertThat(executorConfig.path("maxGlobalConcurrency").asInt()).isEqualTo(2);
            assertThat(executorConfig.path("scheduleEnabled").asBoolean()).isFalse();
            assertThat(executorConfig.path("scheduleTickMs").asLong()).isEqualTo(3000L);
            assertThat(executorConfig.path("scheduleMaxSlotsPerProject").asInt()).isEqualTo(3);
            assertThat(saved.getBody()).doesNotContain(EXECUTOR_TOKEN).doesNotContain("tokenHash")
                    .doesNotContain("token_hash");

            Map<String, Object> stored = jdbcTemplate.queryForMap(
                    "SELECT runtime_lease_seconds, runtime_heartbeat_interval_seconds, "
                            + "runtime_executor_heartbeat_timeout_seconds, "
                            + "runtime_poll_interval_ms, runtime_max_global_concurrency, "
                            + "runtime_schedule_enabled, runtime_schedule_tick_ms, "
                            + "runtime_schedule_max_slots_per_project "
                            + "FROM ai_global_config WHERE id = 1");
            assertThat(((Number) stored.get("runtime_lease_seconds")).intValue()).isEqualTo(90);
            assertThat(((Number) stored.get("runtime_heartbeat_interval_seconds")).intValue())
                    .isEqualTo(20);
            assertThat(((Number) stored.get("runtime_executor_heartbeat_timeout_seconds"))
                    .intValue()).isEqualTo(50);
            assertThat(((Number) stored.get("runtime_poll_interval_ms")).longValue())
                    .isEqualTo(2500L);
            assertThat(((Number) stored.get("runtime_max_global_concurrency")).intValue())
                    .isEqualTo(2);
            assertThat((Boolean) stored.get("runtime_schedule_enabled")).isFalse();
            assertThat(((Number) stored.get("runtime_schedule_tick_ms")).longValue())
                    .isEqualTo(3000L);
            assertThat(((Number) stored.get("runtime_schedule_max_slots_per_project")).intValue())
                    .isEqualTo(3);
            String auditRuntime = jdbcTemplate.queryForObject(
                    "SELECT data->'config'->'runtimeConfig'->>'leaseSeconds' FROM ai_job_event "
                            + "WHERE event_type = 'GLOBAL_CONFIG_UPDATED' ORDER BY id DESC LIMIT 1",
                    String.class);
            assertThat(auditRuntime).isEqualTo("90");

            // 强制上线已移除：接口明确拒绝，不写入 manual_override，也不影响心跳自检
            ResponseEntity<String> online = overrideNode(nodeId, "ONLINE", "强制上线测试", admin);
            assertThat(online.getStatusCode()).as(online.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(body(online).path("message").asText()).contains("强制上线已移除");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT manual_override FROM ai_executor_node WHERE id = ?", String.class,
                    nodeId)).isNull();

            // 真实心跳上线后可支撑预检并创建任务
            ResponseEntity<String> beat = heartbeat();
            assertThat(beat.getStatusCode()).as(beat.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode onlineGlobal = body(getGlobal(admin)).path("data");
            assertThat(findNode(onlineGlobal.path("executorNodes"), nodeId)
                    .path("online").asBoolean()).isTrue();
            assertThat(onlineGlobal.path("agentPoolSummary").path("online").asInt())
                    .isGreaterThanOrEqualTo(1);

            String key = nextKey();
            createProject(admin, key);
            configureProject(admin, key, true, allStages(), true, true, 2);
            String itemKey = createRequirement(admin, key, "运行时配置与手动下线验证")
                    .path("itemKey").asText();
            ResponseEntity<String> triggered = trigger(admin, itemKey,
                    Map.of("stage", "CODING", "changeCategory", "NEW_FEATURE_LOW_RISK"));
            assertThat(triggered.getStatusCode()).as(triggered.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            jobId = body(triggered).path("data").path("id").asLong();

            // 强制下线：心跳仍被接受但有效状态为离线，不参与领取
            ResponseEntity<String> offline = overrideNode(nodeId, "OFFLINE", "排空节点", admin);
            assertThat(offline.getStatusCode()).as(offline.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(offline).path("data").path("status").asText()).isEqualTo("OFFLINE");
            assertThat(body(offline).path("data").path("online").asBoolean()).isFalse();
            // 已有下线覆盖时，拒绝 ONLINE 也不能清空覆盖或改写操作人、时间和原因。
            String overrideSql = "SELECT manual_override, manual_override_by, manual_override_at, "
                    + "manual_override_reason FROM ai_executor_node WHERE id = ?";
            Map<String, Object> savedOverride = jdbcTemplate.queryForMap(overrideSql, nodeId);
            assertThat(savedOverride).containsEntry("manual_override", "OFFLINE")
                    .containsEntry("manual_override_reason", "排空节点");
            ResponseEntity<String> rejected = overrideNode(nodeId, "ONLINE", "恢复节点", admin);
            assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(body(rejected).path("message").asText()).contains("强制上线已移除");
            assertThat(jdbcTemplate.queryForMap(overrideSql, nodeId)).isEqualTo(savedOverride);

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE event_type = "
                            + "'AI_EXECUTOR_NODE_OVERRIDE_UPDATED' AND data->>'nodeId' = ?",
                    Integer.class, String.valueOf(nodeId))).isGreaterThanOrEqualTo(1);
            ResponseEntity<String> heartbeat = heartbeat();
            assertThat(heartbeat.getStatusCode()).as(heartbeat.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode hbData = body(heartbeat).path("data");
            assertThat(hbData.path("status").asText()).isEqualTo("OFFLINE");
            assertThat(hbData.path("leaseSeconds").asInt()).isEqualTo(90);
            assertThat(hbData.path("heartbeatIntervalSeconds").asInt()).isEqualTo(20);
            Map<String, Object> nodeAfterHeartbeat = jdbcTemplate.queryForMap(
                    "SELECT status, manual_override, last_heartbeat_at FROM ai_executor_node "
                            + "WHERE id = ?", nodeId);
            assertThat(nodeAfterHeartbeat.get("status")).isEqualTo("ONLINE");
            assertThat(nodeAfterHeartbeat.get("manual_override")).isEqualTo("OFFLINE");
            assertThat(nodeAfterHeartbeat.get("last_heartbeat_at")).isNotNull();
            ResponseEntity<String> blockedClaim = executorPostEmpty("/api/v1/ai/executor/claim");
            assertThat(blockedClaim.getStatusCode()).as(blockedClaim.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(body(blockedClaim).path("data").isNull()
                    || body(blockedClaim).path("data").isMissingNode()).isTrue();

            // 取消手动覆盖后按心跳自检恢复在线，可正常领取并使用运行时租约 90 秒
            ResponseEntity<String> cleared = exchange(
                    "/api/v1/ai-config/executor-nodes/" + nodeId + "/manual-override",
                    HttpMethod.DELETE, emptyEntity(admin));
            assertThat(cleared.getStatusCode()).as(cleared.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode clearedData = body(cleared).path("data");
            assertThat(clearedData.path("status").asText()).isEqualTo("ONLINE");
            assertThat(clearedData.path("online").asBoolean()).isTrue();
            assertThat(clearedData.path("heartbeatStatus").asText()).isEqualTo("ONLINE");
            assertThat(clearedData.path("manualOverride").isNull()
                    || clearedData.path("manualOverride").isMissingNode()).isTrue();
            assertThat(clearedData.path("manualOverrideBy").isNull()
                    || clearedData.path("manualOverrideBy").isMissingNode()).isTrue();
            assertThat(clearedData.path("manualOverrideReason").isNull()
                    || clearedData.path("manualOverrideReason").isMissingNode()).isTrue();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE event_type = "
                            + "'AI_EXECUTOR_NODE_OVERRIDE_CLEARED' AND data->>'nodeId' = ?",
                    Integer.class, String.valueOf(nodeId))).isGreaterThanOrEqualTo(1);

            ResponseEntity<String> claimed = executorPostEmpty("/api/v1/ai/executor/claim");
            assertThat(claimed.getStatusCode()).as(claimed.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(claimed).path("data").path("id").asLong()).isEqualTo(jobId);
            Double remaining = jdbcTemplate.queryForObject(
                    "SELECT EXTRACT(EPOCH FROM (lease_expires_at - now())) FROM ai_job "
                            + "WHERE id = ?", Double.class, jobId);
            assertThat(remaining).isNotNull().isBetween(70.0, 95.0);

            // 普通成员不可手动覆盖/取消
            ResponseEntity<String> memberOverride = overrideNode(nodeId, "OFFLINE", null, member);
            assertThat(memberOverride.getStatusCode()).as(memberOverride.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(memberOverride).path("code").asInt()).isEqualTo(7005);
            ResponseEntity<String> memberClear = exchange(
                    "/api/v1/ai-config/executor-nodes/" + nodeId + "/manual-override",
                    HttpMethod.DELETE, emptyEntity(member));
            assertThat(memberClear.getStatusCode()).as(memberClear.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(memberClear).path("code").asInt()).isEqualTo(7005);
        } finally {
            if (jobId > 0) {
                jdbcTemplate.update("DELETE FROM ai_job_event WHERE job_id = ?", jobId);
                jdbcTemplate.update("DELETE FROM ai_job WHERE id = ?", jobId);
            }
            jdbcTemplate.update("UPDATE ai_executor_node SET manual_override = NULL, "
                    + "manual_override_by = NULL, manual_override_at = NULL, "
                    + "manual_override_reason = NULL, status = ?, last_heartbeat_at = ?, "
                    + "capabilities = ?::jsonb, active_jobs = ? WHERE id = ?",
                    originalNode.get("status"), originalNode.get("last_heartbeat_at"),
                    String.valueOf(originalNode.get("capabilities")),
                    originalNode.get("active_jobs"), nodeId);
            jdbcTemplate.update("UPDATE ai_global_config SET runtime_lease_seconds = NULL, "
                    + "runtime_heartbeat_interval_seconds = NULL, "
                    + "runtime_executor_heartbeat_timeout_seconds = NULL, "
                    + "runtime_poll_interval_ms = NULL, runtime_max_global_concurrency = NULL, "
                    + "runtime_schedule_enabled = NULL, runtime_schedule_tick_ms = NULL, "
                    + "runtime_schedule_max_slots_per_project = NULL WHERE id = 1");
        }
    }

    private ResponseEntity<String> getGlobal(String token) {
        return exchange("/api/v1/ai-config/global", HttpMethod.GET, emptyEntity(token));
    }

    private ResponseEntity<String> putGlobal(Object payload, String token, String etag) {
        return putWithIfMatch("/api/v1/ai-config/global", payload, token, etag);
    }

    private ResponseEntity<String> overrideNode(long nodeId, String status, String reason,
            String token) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status);
        if (reason != null) {
            payload.put("reason", reason);
        }
        return exchange("/api/v1/ai-config/executor-nodes/" + nodeId + "/manual-override",
                HttpMethod.PUT, jsonEntity(payload, token));
    }

    private static JsonNode findNode(JsonNode nodes, String name) {
        for (JsonNode node : nodes) {
            if (name.equals(node.path("name").asText())) {
                return node;
            }
        }
        return null;
    }

    private static JsonNode findNode(JsonNode nodes, long id) {
        for (JsonNode node : nodes) {
            if (node.path("id").asLong() == id) {
                return node;
            }
        }
        return null;
    }
}
