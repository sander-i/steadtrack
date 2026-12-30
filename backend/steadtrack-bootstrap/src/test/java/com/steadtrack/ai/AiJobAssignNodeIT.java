package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-44 端到端集成测试：任务池人工指派 Agent 执行节点。
 *
 * <p>基于真实 PostgreSQL 验证：8 种状态的 canAssign 与接口放行/拒绝规则、节点存在性与
 * 非 DISABLED 校验、项目管理员/系统管理员/普通成员权限边界、QUEUED/PRECHECKING 原地更新、
 * FAILED/CANCELED/WAITING_HUMAN 重新入队、仅目标节点可领取，以及任务池与详情时间线实时反映。</p>
 */
class AiJobAssignNodeIT extends AiTestSupport {

    @Test
    void assignNodeEnforcesStatusNodePermissionAndExclusiveClaimEndToEnd() {
        String admin = adminToken();
        String key = nextKey();
        String suffix = key.toLowerCase();
        String targetNodeName = "win-gemini-" + suffix;
        String targetToken = "win-gemini-token-" + suffix + "-0123456789abcdef";
        String offlineNodeName = "offline-node-" + suffix;
        String offlineToken = "offline-node-token-" + suffix + "-0123456789abcdef";
        String disabledNodeName = "disabled-node-" + suffix;
        String disabledToken = "disabled-node-token-" + suffix + "-0123456789abcdef";

        long targetNodeId = 0L;
        long offlineNodeId = 0L;
        long disabledNodeId = 0L;

        try {
            cleanupStaleAiJobs();
            createProject(admin, key);
            configureProject(admin, key, true, allStages(), true, true, 2);
            // 先让默认执行器节点 test-node 心跳上线，用于验证非目标节点不能领取定向任务
            assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

            // 创建 3 个执行器节点：在线目标节点、离线未禁用节点、已禁用节点
            targetNodeId = createNode(admin, targetNodeName, targetToken,
                    Map.of("client", "antigravity", "platform", "windows-amd64"));
            assertThat(heartbeatWith(targetToken).getStatusCode()).isEqualTo(HttpStatus.OK);

            offlineNodeId = createNode(admin, offlineNodeName, offlineToken,
                    Map.of("client", "claude-code-cli", "platform", "darwin-arm64"));

            disabledNodeId = createNode(admin, disabledNodeName, disabledToken,
                    Map.of("client", "zcode", "platform", "linux-amd64"));
            ResponseEntity<String> disableResp = exchange(
                    "/api/v1/ai-config/executor-nodes/" + disabledNodeId,
                    HttpMethod.PUT,
                    jsonEntity(Map.of("enabled", false), admin));
            assertThat(disableResp.getStatusCode()).as(disableResp.getBody())
                    .isEqualTo(HttpStatus.OK);

            // 准备项目管理员与普通成员
            String projectAdminName = memberUsername();
            long projectAdminId = createUser(projectAdminName);
            invite(admin, key, projectAdminId, "ADMIN");
            String projectAdmin = loginAccessToken(projectAdminName, MEMBER_PASSWORD);

            String memberName = memberUsername();
            long memberId = createUser(memberName);
            invite(admin, key, memberId, "MEMBER");
            String member = loginAccessToken(memberName, MEMBER_PASSWORD);

            // 1. 构造 8 种状态任务，验证任务池 canAssign 标识
            String[] allStatuses = {
                    "PRECHECKING", "QUEUED", "WAITING_HUMAN", "FAILED", "CANCELED",
                    "RUNNING", "WAITING_APPROVAL", "SUCCEEDED"
            };
            Map<String, Long> jobIds = new LinkedHashMap<>();
            for (String st : allStatuses) {
                JsonNode item = createRequirement(admin, key, "STEADTRACK-44 " + st + " 任务");
                ResponseEntity<String> created = trigger(admin, item.path("itemKey").asText(),
                        Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
                assertThat(created.getStatusCode()).as(created.getBody())
                        .isEqualTo(HttpStatus.CREATED);
                long jobId = body(created).path("data").path("id").asLong();
                if (!"QUEUED".equals(st)) {
                    jdbcTemplate.update("UPDATE ai_job SET status = ? WHERE id = ?", st, jobId);
                }
                jobIds.put(st, jobId);
            }

            ResponseEntity<String> poolResp = exchange(
                    "/api/v1/ai-jobs?projectKey=" + key + "&size=50",
                    HttpMethod.GET, emptyEntity(admin));
            assertThat(poolResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            Map<Long, JsonNode> poolById = new LinkedHashMap<>();
            for (JsonNode row : body(poolResp).path("data").path("list")) {
                poolById.put(row.path("id").asLong(), row);
            }
            for (String st : new String[]{"PRECHECKING", "QUEUED", "WAITING_HUMAN", "FAILED",
                    "CANCELED"}) {
                assertThat(poolById.get(jobIds.get(st)).path("canAssign").asBoolean())
                        .as("status=%s should be assignable", st).isTrue();
            }
            for (String st : new String[]{"RUNNING", "WAITING_APPROVAL", "SUCCEEDED"}) {
                assertThat(poolById.get(jobIds.get(st)).path("canAssign").asBoolean())
                        .as("status=%s should NOT be assignable", st).isFalse();
            }

            // 2. 权限校验：普通成员禁止指派（403 / 7005）
            ResponseEntity<String> forbidden = assign(member, jobIds.get("QUEUED"),
                    targetNodeName, "普通成员尝试指派", null);
            assertThat(forbidden.getStatusCode()).as(forbidden.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(forbidden).path("code").asInt()).isEqualTo(7005);

            // 3. 节点校验：不存在节点与已禁用节点均拒绝
            ResponseEntity<String> missingNode = assign(admin, jobIds.get("QUEUED"),
                    "not-exists-node", null, null);
            assertThat(missingNode.getStatusCode()).as(missingNode.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            ResponseEntity<String> disabledNode = assign(admin, jobIds.get("QUEUED"),
                    disabledNodeName, null, null);
            assertThat(disabledNode.getStatusCode()).as(disabledNode.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);

            // 4. 禁止状态校验：RUNNING / WAITING_APPROVAL / SUCCEEDED 拒绝指派（409 / 7008）
            for (String forbiddenStatus : new String[]{"RUNNING", "WAITING_APPROVAL", "SUCCEEDED"}) {
                ResponseEntity<String> rejected = assign(admin, jobIds.get(forbiddenStatus),
                        targetNodeName, null, null);
                assertThat(rejected.getStatusCode()).as("status=%s body=%s",
                        forbiddenStatus, rejected.getBody()).isEqualTo(HttpStatus.CONFLICT);
                assertThat(body(rejected).path("code").asInt()).isEqualTo(7008);
            }

            // 5. PRECHECKING 原地更新 target_node_name（允许离线未禁用节点）
            long precheckingId = jobIds.get("PRECHECKING");
            ResponseEntity<String> assignPrechecking = assign(projectAdmin, precheckingId,
                    offlineNodeName, "预检阶段先指定离线节点", null);
            assertThat(assignPrechecking.getStatusCode()).as(assignPrechecking.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode preData = body(assignPrechecking).path("data");
            assertThat(preData.path("id").asLong()).isEqualTo(precheckingId);
            assertThat(preData.path("targetNode").asText()).isEqualTo(offlineNodeName);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT target_node_name FROM ai_job WHERE id = ?",
                    String.class, precheckingId)).isEqualTo(offlineNodeName);

            // 6. QUEUED 由项目管理员指派给目标在线节点：原地更新 + 仅目标节点可领取
            // 先确保并发槽不被上面的模拟 RUNNING 占满，将模拟 RUNNING 改为 SUCCEEDED 以便测试 claim
            jdbcTemplate.update("UPDATE ai_job SET status = 'SUCCEEDED' WHERE id = ?",
                    jobIds.get("RUNNING"));

            long queuedId = jobIds.get("QUEUED");
            ResponseEntity<String> assignQueued = assign(projectAdmin, queuedId,
                    targetNodeName, "由项目管理员指派到 Windows 节点", null);
            assertThat(assignQueued.getStatusCode()).as(assignQueued.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode queuedData = body(assignQueued).path("data");
            assertThat(queuedData.path("id").asLong()).isEqualTo(queuedId);
            assertThat(queuedData.path("status").asText()).isEqualTo("QUEUED");
            assertThat(queuedData.path("targetNode").asText()).isEqualTo(targetNodeName);
            assertThat(queuedData.path("payload").path("targetNode").asText())
                    .isEqualTo(targetNodeName);
            assertThat(hasEventType(queuedData.path("events"), "NODE_ASSIGNED")).isTrue();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT target_node_name FROM ai_job WHERE id = ?",
                    String.class, queuedId)).isEqualTo(targetNodeName);

            // 非目标节点 test-node 尝试 claim → 不可领取该任务
            ResponseEntity<String> claimByOther = executorPostEmpty("/api/v1/ai/executor/claim");
            assertThat(claimByOther.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode otherClaimed = body(claimByOther).path("data");
            if (!otherClaimed.isNull() && !otherClaimed.isMissingNode()) {
                assertThat(otherClaimed.path("id").asLong()).isNotEqualTo(queuedId);
            }

            // 目标节点 win-gemini 尝试 claim → 成功领取且 leaseOwner 为目标节点
            ResponseEntity<String> claimByTarget = exchange("/api/v1/ai/executor/claim",
                    HttpMethod.POST, emptyEntity(targetToken));
            assertThat(claimByTarget.getStatusCode()).as(claimByTarget.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode claimed = body(claimByTarget).path("data");
            assertThat(claimed.path("id").asLong()).isEqualTo(queuedId);
            assertThat(claimed.path("targetNode").asText()).isEqualTo(targetNodeName);
            assertThat(claimed.path("leaseOwner").asText()).isEqualTo(targetNodeName);

            // 任务池列表中实时展示指定节点与实际执行器，且 RUNNING 状态不再允许指派
            ResponseEntity<String> poolAfterClaim = exchange(
                    "/api/v1/ai-jobs?projectKey=" + key + "&status=RUNNING&size=20",
                    HttpMethod.GET, emptyEntity(admin));
            assertThat(poolAfterClaim.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode runningRow = null;
            for (JsonNode row : body(poolAfterClaim).path("data").path("list")) {
                if (row.path("id").asLong() == queuedId) {
                    runningRow = row;
                    break;
                }
            }
            assertThat(runningRow).isNotNull();
            assertThat(runningRow.path("targetNode").asText()).isEqualTo(targetNodeName);
            assertThat(runningRow.path("leaseOwner").asText()).isEqualTo(targetNodeName);
            assertThat(runningRow.path("canAssign").asBoolean()).isFalse();

            // 释放并发槽，便于后续测试重新入队的任务领取
            jdbcTemplate.update("UPDATE ai_job SET status = 'SUCCEEDED' WHERE id = ?", queuedId);

            // 7. FAILED / CANCELED / WAITING_HUMAN 指派给目标节点 → 创建新 QUEUED 任务并落库 target_node_name
            for (String stoppedStatus : new String[]{"FAILED", "CANCELED", "WAITING_HUMAN"}) {
                long sourceId = jobIds.get(stoppedStatus);
                String idemKey = "it-assign-" + stoppedStatus.toLowerCase() + "-" + suffix;
                ResponseEntity<String> requeueResp = assign(admin, sourceId, targetNodeName,
                        "从 " + stoppedStatus + " 重新指派", idemKey);
                assertThat(requeueResp.getStatusCode()).as("status=%s body=%s",
                        stoppedStatus, requeueResp.getBody()).isEqualTo(HttpStatus.OK);
                JsonNode newJob = body(requeueResp).path("data");
                long newJobId = newJob.path("id").asLong();
                assertThat(newJobId).isNotEqualTo(sourceId);
                assertThat(newJob.path("status").asText()).isEqualTo("QUEUED");
                assertThat(newJob.path("targetNode").asText()).isEqualTo(targetNodeName);
                assertThat(newJob.path("attempt").asInt()).isEqualTo(2);
                assertThat(hasEventType(newJob.path("events"), "NODE_ASSIGNED")).isTrue();
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT target_node_name FROM ai_job WHERE id = ?",
                        String.class, newJobId)).isEqualTo(targetNodeName);

                // 同幂等键重复调用返回同一新任务
                ResponseEntity<String> replayResp = assign(admin, sourceId, targetNodeName,
                        "重复请求", idemKey);
                assertThat(replayResp.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(body(replayResp).path("data").path("id").asLong()).isEqualTo(newJobId);

                // 原任务详情也记录了 NODE_ASSIGNED 审计事件
                ResponseEntity<String> sourceDetail = exchange("/api/v1/ai-jobs/" + sourceId,
                        HttpMethod.GET, emptyEntity(admin));
                assertThat(sourceDetail.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(hasEventType(body(sourceDetail).path("data").path("events"),
                        "NODE_ASSIGNED")).isTrue();

                // 新任务同样只能被目标节点领取
                ResponseEntity<String> otherClaim = executorPostEmpty("/api/v1/ai/executor/claim");
                JsonNode otherData = body(otherClaim).path("data");
                if (!otherData.isNull() && !otherData.isMissingNode()) {
                    assertThat(otherData.path("id").asLong()).isNotEqualTo(newJobId);
                }
                ResponseEntity<String> targetClaim = exchange("/api/v1/ai/executor/claim",
                        HttpMethod.POST, emptyEntity(targetToken));
                assertThat(body(targetClaim).path("data").path("id").asLong())
                        .isEqualTo(newJobId);
                // 完结该任务以释放单项目并发槽
                jdbcTemplate.update("UPDATE ai_job SET status = 'SUCCEEDED' WHERE id = ?",
                        newJobId);
            }
        } finally {
            cleanupStaleAiJobs();
            for (long nodeId : new long[]{targetNodeId, offlineNodeId, disabledNodeId}) {
                if (nodeId > 0) {
                    jdbcTemplate.update("DELETE FROM ai_executor_node WHERE id = ?", nodeId);
                }
            }
        }
    }

    private long createNode(String adminToken, String name, String rawToken,
            Map<String, Object> capabilities) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("name", name);
        req.put("token", rawToken);
        req.put("capabilities", capabilities);
        ResponseEntity<String> resp = exchange("/api/v1/ai-config/executor-nodes",
                HttpMethod.POST, jsonEntity(req, adminToken));
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        return body(resp).path("data").path("id").asLong();
    }

    private ResponseEntity<String> heartbeatWith(String rawNodeToken) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("capabilities", Map.of("client", "antigravity", "platform", "windows-amd64"));
        payload.put("status", "ONLINE");
        return exchange("/api/v1/ai/executor/heartbeat", HttpMethod.POST,
                jsonEntity(payload, rawNodeToken));
    }

    private ResponseEntity<String> assign(String bearerToken, long jobId, String targetNode,
            String reason, String idempotencyKey) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("targetNode", targetNode);
        if (reason != null) {
            req.put("reason", reason);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearerToken);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        try {
            HttpEntity<String> entity = new HttpEntity<>(
                    objectMapper.writeValueAsString(req), headers);
            return exchange("/api/v1/ai-jobs/" + jobId + "/assign", HttpMethod.POST, entity);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static boolean hasEventType(JsonNode events, String expectedType) {
        if (events == null || !events.isArray()) {
            return false;
        }
        for (JsonNode event : events) {
            if (expectedType.equals(event.path("eventType").asText())) {
                return true;
            }
        }
        return false;
    }
}
