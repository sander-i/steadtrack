package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.ai.service.AiExecutorRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-38 集成测试：全局执行模式持久化/运行时生效/审计与执行器节点 CRUD
 * （权限、校验、唯一冲突、Token 轮换、禁用、运行中任务删除保护、无 Token 泄露）。
 */
class AiExecutorModeAndNodeCrudIT extends AiTestSupport {

    @Test
    void executorModePersistsOverridesEnvironmentAndAppearsInAuditSnapshot() {
        String admin = adminToken();
        String originalMode = jdbcTemplate.queryForObject(
                "SELECT executor_mode FROM ai_global_config WHERE id = 1", String.class);
        try {
            ResponseEntity<String> initial = getGlobal(admin);
            assertThat(initial.getStatusCode()).as(initial.getBody()).isEqualTo(HttpStatus.OK);
            long initialVersion = body(initial).path("data").path("version").asLong();
            String initialEtag = initial.getHeaders().getETag();
            assertThat(body(initial).path("data").path("executorConfig").path("mode").asText())
                    .isEqualTo("REMOTE_AGENT");
            assertThat(body(initial).path("data").path("executorConfig").path("localMock")
                    .asBoolean()).isFalse();

            // 非法执行模式 → 400，不落库、不递增版本
            ResponseEntity<String> invalid = putGlobal(
                    Map.of("executorMode", "BOGUS"), admin, initialEtag);
            assertThat(invalid.getStatusCode()).as(invalid.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(body(invalid).path("message").asText())
                    .contains("REMOTE_AGENT").contains("LOCAL_MOCK");
            ResponseEntity<String> blank = putGlobal(
                    Map.of("executorMode", "   "), admin, initialEtag);
            assertThat(blank.getStatusCode()).as(blank.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(body(getGlobal(admin)).path("data").path("version").asLong())
                    .isEqualTo(initialVersion);

            // 保存 LOCAL_MOCK（小写+空白归一化），响应与运行时生效
            ResponseEntity<String> saved = putGlobal(
                    Map.of("executorMode", " local_mock "), admin, initialEtag);
            assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode savedData = body(saved).path("data");
            assertThat(savedData.path("version").asLong()).isEqualTo(initialVersion + 1);
            assertThat(savedData.path("executorConfig").path("mode").asText())
                    .isEqualTo("LOCAL_MOCK");
            assertThat(savedData.path("executorConfig").path("localMock").asBoolean()).isTrue();
            assertThat(savedData.path("executorConfig").path("editable").asBoolean()).isTrue();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT executor_mode FROM ai_global_config WHERE id = 1", String.class))
                    .isEqualTo("LOCAL_MOCK");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT data->'config'->'runtimeConfig'->>'executorMode' FROM ai_job_event "
                            + "WHERE event_type = 'GLOBAL_CONFIG_UPDATED' "
                            + "ORDER BY id DESC LIMIT 1", String.class))
                    .isEqualTo("LOCAL_MOCK");

            // 再次改为 REMOTE_AGENT：响应 localMock 随生效模式变化
            ResponseEntity<String> remote = putGlobal(
                    Map.of("executorMode", "REMOTE_AGENT"), admin, saved.getHeaders().getETag());
            assertThat(remote.getStatusCode()).as(remote.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode remoteData = body(remote).path("data");
            assertThat(remoteData.path("executorConfig").path("mode").asText())
                    .isEqualTo("REMOTE_AGENT");
            assertThat(remoteData.path("executorConfig").path("localMock").asBoolean()).isFalse();
            assertThat(remoteData.path("executorConfig").path("editable").asBoolean()).isTrue();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT executor_mode FROM ai_global_config WHERE id = 1", String.class))
                    .isEqualTo("REMOTE_AGENT");

            // executorMode 为 null 保留当前值
            ResponseEntity<String> nullMode = putGlobal(Map.of(), admin,
                    remote.getHeaders().getETag());
            assertThat(nullMode.getStatusCode()).as(nullMode.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(nullMode).path("data").path("executorConfig").path("mode").asText())
                    .isEqualTo("REMOTE_AGENT");
            assertThat(body(nullMode).path("data").path("version").asLong())
                    .isEqualTo(initialVersion + 3);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT executor_mode FROM ai_global_config WHERE id = 1", String.class))
                    .isEqualTo("REMOTE_AGENT");
        } finally {
            if (originalMode == null) {
                jdbcTemplate.update("UPDATE ai_global_config SET executor_mode = NULL WHERE id = 1");
            } else {
                jdbcTemplate.update(
                        "UPDATE ai_global_config SET executor_mode = ? WHERE id = 1", originalMode);
            }
        }
    }

    @Test
    void executorNodeCrudEnforcesAuthValidationTokenRotationDisableAndRunningJobGuard() {
        String admin = adminToken();
        String key = nextKey();
        String suffix = key.toLowerCase();
        String nodeName = "itnode-" + suffix;
        String renamedName = "itnode-renamed-" + suffix;
        String secondName = "itnode-second-" + suffix;
        String token1 = "it-node-token-one-0123456789abcdef";
        String token2 = "it-node-token-two-0123456789abcdef";
        String token3 = "it-node-token-three-0123456789abcdef";
        String username = memberUsername();
        createUser(username);
        String member = loginAccessToken(username, MEMBER_PASSWORD);
        long nodeId = 0L;
        long secondNodeId = 0L;
        long projectId = 0L;
        long jobId = 0L;
        try {
            // 普通用户无节点管理权限
            ResponseEntity<String> deniedCreate = createNode(member, nodeName, token1, Map.of());
            assertThat(deniedCreate.getStatusCode()).as(deniedCreate.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(deniedCreate).path("code").asInt()).isEqualTo(7005);

            // 管理员创建节点：状态 OFFLINE，响应/审计不泄露 Token 与哈希
            ResponseEntity<String> created = createNode(admin, nodeName, token1,
                    Map.of("os", "linux", "arch", "x64"));
            assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode createdData = body(created).path("data");
            nodeId = createdData.path("id").asLong();
            assertThat(nodeId).isPositive();
            assertThat(createdData.path("name").asText()).isEqualTo(nodeName);
            assertThat(createdData.path("status").asText()).isEqualTo("OFFLINE");
            assertThat(createdData.path("tokenConfigured").asBoolean()).isTrue();
            assertThat(createdData.path("canDelete").asBoolean()).isTrue();
            assertThat(createdData.path("capabilities").path("os").asText()).isEqualTo("linux");
            assertThat(created.getBody()).doesNotContain(token1)
                    .doesNotContain("tokenHash").doesNotContain("token_hash");
            String expectedHash1 = AiExecutorRegistry.hashToken(token1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT token_hash FROM ai_executor_node WHERE id = ?", String.class, nodeId))
                    .isEqualTo(expectedHash1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE event_type = "
                            + "'AI_EXECUTOR_NODE_CREATED' AND data->>'nodeId' = ?",
                    Integer.class, String.valueOf(nodeId))).isGreaterThanOrEqualTo(1);
            String createdAudit = jdbcTemplate.queryForObject(
                    "SELECT data::text FROM ai_job_event WHERE event_type = "
                            + "'AI_EXECUTOR_NODE_CREATED' AND data->>'nodeId' = ? "
                            + "ORDER BY id DESC LIMIT 1", String.class, String.valueOf(nodeId));
            assertThat(createdAudit).doesNotContain(token1).doesNotContain(expectedHash1);

            // 名称唯一冲突 / Token 哈希唯一冲突均为明确 4xx 业务错误
            ResponseEntity<String> dupName = createNode(admin, nodeName, token3, null);
            assertThat(dupName.getStatusCode()).as(dupName.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(dupName).path("code").asInt()).isEqualTo(1010);
            ResponseEntity<String> dupToken = createNode(admin, secondName, token1, null);
            assertThat(dupToken.getStatusCode()).as(dupToken.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(dupToken).path("code").asInt()).isEqualTo(1010);

            // 新 Token 可认证心跳；旧 Token 在轮换后失效
            assertThat(heartbeatWithToken(token1).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM ai_executor_node WHERE id = ?", String.class, nodeId))
                    .isEqualTo("ONLINE");

            ResponseEntity<String> memberUpdate = updateNode(member, nodeId,
                    Map.of("name", renamedName));
            assertThat(memberUpdate.getStatusCode()).as(memberUpdate.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(memberUpdate).path("code").asInt()).isEqualTo(7005);

            Map<String, Object> rotate = new LinkedHashMap<>();
            rotate.put("name", renamedName);
            rotate.put("token", token2);
            rotate.put("capabilities", Map.of("os", "linux", "gpu", true));
            rotate.put("enabled", true);
            ResponseEntity<String> updated = updateNode(admin, nodeId, rotate);
            assertThat(updated.getStatusCode()).as(updated.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode updatedData = body(updated).path("data");
            assertThat(updatedData.path("name").asText()).isEqualTo(renamedName);
            assertThat(updatedData.path("capabilities").path("gpu").asBoolean()).isTrue();
            assertThat(updatedData.path("tokenConfigured").asBoolean()).isTrue();
            assertThat(updated.getBody()).doesNotContain(token1).doesNotContain(token2)
                    .doesNotContain("tokenHash").doesNotContain("token_hash");
            String expectedHash2 = AiExecutorRegistry.hashToken(token2);
            Map<String, Object> storedNode = jdbcTemplate.queryForMap(
                    "SELECT name, token_hash FROM ai_executor_node WHERE id = ?", nodeId);
            assertThat(storedNode.get("name")).isEqualTo(renamedName);
            assertThat(storedNode.get("token_hash")).isEqualTo(expectedHash2);
            String updatedAudit = jdbcTemplate.queryForObject(
                    "SELECT data::text FROM ai_job_event WHERE event_type = "
                            + "'AI_EXECUTOR_NODE_UPDATED' AND data->>'nodeId' = ? "
                            + "ORDER BY id DESC LIMIT 1", String.class, String.valueOf(nodeId));
            assertThat(updatedAudit).doesNotContain(token1).doesNotContain(token2)
                    .doesNotContain(expectedHash1).doesNotContain(expectedHash2);

            ResponseEntity<String> oldTokenHeartbeat = heartbeatWithToken(token1);
            assertThat(oldTokenHeartbeat.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(body(oldTokenHeartbeat).path("code").asInt()).isEqualTo(2005);
            assertThat(heartbeatWithToken(token2).getStatusCode()).isEqualTo(HttpStatus.OK);

            // 改名唯一冲突
            ResponseEntity<String> secondCreated = createNode(admin, secondName, token3, null);
            assertThat(secondCreated.getStatusCode()).as(secondCreated.getBody())
                    .isEqualTo(HttpStatus.OK);
            secondNodeId = body(secondCreated).path("data").path("id").asLong();
            ResponseEntity<String> renameConflict = updateNode(admin, secondNodeId,
                    Map.of("name", renamedName));
            assertThat(renameConflict.getStatusCode()).as(renameConflict.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(renameConflict).path("code").asInt()).isEqualTo(1010);
            ResponseEntity<String> memberDelete = exchange(
                    "/api/v1/ai-config/executor-nodes/" + secondNodeId, HttpMethod.DELETE,
                    emptyEntity(member));
            assertThat(memberDelete.getStatusCode()).as(memberDelete.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(memberDelete).path("code").asInt()).isEqualTo(7005);
            ResponseEntity<String> deletedSecond = exchange(
                    "/api/v1/ai-config/executor-nodes/" + secondNodeId, HttpMethod.DELETE,
                    emptyEntity(admin));
            assertThat(deletedSecond.getStatusCode()).as(deletedSecond.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(body(deletedSecond).path("data").path("name").asText())
                    .isEqualTo(secondName);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_executor_node WHERE id = ?", Integer.class,
                    secondNodeId)).isZero();
            secondNodeId = 0L;
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE event_type = "
                            + "'AI_EXECUTOR_NODE_DELETED' AND data->>'nodeId' = ?",
                    Integer.class, String.valueOf(body(deletedSecond).path("data").path("id")
                            .asLong()))).isGreaterThanOrEqualTo(1);

            // 禁用：清空手动覆盖、状态 DISABLED、Token 无法认证
            ResponseEntity<String> override = exchange(
                    "/api/v1/ai-config/executor-nodes/" + nodeId + "/manual-override",
                    HttpMethod.PUT, jsonEntity(
                            Map.of("status", "OFFLINE", "reason", "禁用前覆盖"), admin));
            assertThat(override.getStatusCode()).as(override.getBody()).isEqualTo(HttpStatus.OK);
            ResponseEntity<String> disabled = updateNode(admin, nodeId,
                    Map.of("enabled", false));
            assertThat(disabled.getStatusCode()).as(disabled.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(disabled).path("data").path("status").asText())
                    .isEqualTo("DISABLED");
            assertThat(body(disabled).path("data").path("online").asBoolean()).isFalse();
            Map<String, Object> disabledRow = jdbcTemplate.queryForMap(
                    "SELECT status, manual_override, manual_override_by FROM ai_executor_node "
                            + "WHERE id = ?", nodeId);
            assertThat(disabledRow.get("status")).isEqualTo("DISABLED");
            assertThat(disabledRow.get("manual_override")).isNull();
            assertThat(disabledRow.get("manual_override_by")).isNull();
            ResponseEntity<String> disabledHeartbeat = heartbeatWithToken(token2);
            assertThat(disabledHeartbeat.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(body(disabledHeartbeat).path("code").asInt()).isEqualTo(2005);

            // 重新启用：DISABLED → OFFLINE，心跳恢复认证
            ResponseEntity<String> enabled = updateNode(admin, nodeId, Map.of("enabled", true));
            assertThat(enabled.getStatusCode()).as(enabled.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(enabled).path("data").path("status").asText())
                    .isEqualTo("OFFLINE");
            assertThat(heartbeatWithToken(token2).getStatusCode()).isEqualTo(HttpStatus.OK);

            // 存在 RUNNING 任务时拒绝删除
            String projectKey = nextKey();
            projectId = createProject(admin, projectKey).path("id").asLong();
            configureProject(admin, projectKey, true, allStages(), true, true, 2);
            String itemKey = createRequirement(admin, projectKey, "节点删除保护验证")
                    .path("itemKey").asText();
            ResponseEntity<String> triggered = trigger(admin, itemKey,
                    Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
            assertThat(triggered.getStatusCode()).as(triggered.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            jobId = body(triggered).path("data").path("id").asLong();
            jdbcTemplate.update(
                    "UPDATE ai_job SET status = 'RUNNING', lease_owner = ?, "
                            + "lease_expires_at = now() + interval '5 minutes', "
                            + "started_at = now() WHERE id = ?", renamedName, jobId);
            ResponseEntity<String> blockedDelete = exchange(
                    "/api/v1/ai-config/executor-nodes/" + nodeId, HttpMethod.DELETE,
                    emptyEntity(admin));
            assertThat(blockedDelete.getStatusCode()).as(blockedDelete.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(blockedDelete).path("code").asInt()).isEqualTo(7008);
            assertThat(body(blockedDelete).path("message").asText()).contains("运行中");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_executor_node WHERE id = ?", Integer.class, nodeId))
                    .isEqualTo(1);

            // 清理运行中任务后可删除节点
            jdbcTemplate.update("DELETE FROM ai_job_event WHERE job_id = ?", jobId);
            jdbcTemplate.update("DELETE FROM ai_job WHERE id = ?", jobId);
            jobId = 0L;
            ResponseEntity<String> deleted = exchange(
                    "/api/v1/ai-config/executor-nodes/" + nodeId, HttpMethod.DELETE,
                    emptyEntity(admin));
            assertThat(deleted.getStatusCode()).as(deleted.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(deleted).path("data").path("id").asLong()).isEqualTo(nodeId);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_executor_node WHERE id = ?", Integer.class, nodeId))
                    .isZero();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE event_type = "
                            + "'AI_EXECUTOR_NODE_DELETED' AND data->>'nodeId' = ?",
                    Integer.class, String.valueOf(nodeId))).isGreaterThanOrEqualTo(1);
            nodeId = 0L;
        } finally {
            if (projectId > 0) {
                jdbcTemplate.update("DELETE FROM ai_job_event WHERE job_id IN "
                        + "(SELECT id FROM ai_job WHERE project_id = ?)", projectId);
                jdbcTemplate.update("DELETE FROM ai_job_event WHERE project_id = ?", projectId);
                jdbcTemplate.update("DELETE FROM ai_job WHERE project_id = ?", projectId);
            } else if (jobId > 0) {
                jdbcTemplate.update("DELETE FROM ai_job_event WHERE job_id = ?", jobId);
                jdbcTemplate.update("DELETE FROM ai_job WHERE id = ?", jobId);
            }
            if (nodeId > 0) {
                jdbcTemplate.update("DELETE FROM ai_executor_node WHERE id = ?", nodeId);
            }
            if (secondNodeId > 0) {
                jdbcTemplate.update("DELETE FROM ai_executor_node WHERE id = ?", secondNodeId);
            }
            jdbcTemplate.update(
                    "DELETE FROM ai_executor_node WHERE name IN (?, ?)", nodeName, renamedName);
            jdbcTemplate.update(
                    "DELETE FROM ai_executor_node WHERE name = ?", secondName);
        }
    }

    private ResponseEntity<String> getGlobal(String token) {
        return exchange("/api/v1/ai-config/global", HttpMethod.GET, emptyEntity(token));
    }

    private ResponseEntity<String> putGlobal(Object payload, String token, String etag) {
        return putWithIfMatch("/api/v1/ai-config/global", payload, token, etag);
    }

    private ResponseEntity<String> createNode(String token, String name, String rawToken,
            Map<String, Object> capabilities) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("token", rawToken);
        if (capabilities != null) {
            payload.put("capabilities", capabilities);
        }
        return exchange("/api/v1/ai-config/executor-nodes", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    private ResponseEntity<String> updateNode(String token, long nodeId, Object payload) {
        return exchange("/api/v1/ai-config/executor-nodes/" + nodeId, HttpMethod.PUT,
                jsonEntity(payload, token));
    }

    private ResponseEntity<String> heartbeatWithToken(String rawToken) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("capabilities", Map.of("os", "linux"));
        payload.put("status", "ONLINE");
        return exchange("/api/v1/ai/executor/heartbeat", HttpMethod.POST,
                jsonEntity(payload, rawToken));
    }
}
