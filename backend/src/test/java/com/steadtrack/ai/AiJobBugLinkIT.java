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
 * STEADTRACK-73 集成测试：相似异常单聚类、幂等建单与归并关联、任务池与详情双向展示、
 * 追加关联、BUG 完成后查询可重试列表，以及同项目与权限范围校验。
 */
class AiJobBugLinkIT extends AiTestSupport {

    @Test
    void similarErrorsCreateBugIdempotencyLinkAndLifecycleWorkEndToEnd() {
        String admin = adminToken();
        String projectKey = nextKey();
        String otherProjectKey = nextKey();
        createProject(admin, projectKey);
        createProject(admin, otherProjectKey);
        configureProject(admin, projectKey, true, allStages(), true, true, 1);
        configureProject(admin, otherProjectKey, true, allStages(), true, true, 1);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        // 同项目内 3 条同指纹异常单（2 条 FAILED + 1 条 WAITING_HUMAN）
        long job1 = createJobWithState(admin, projectKey, "需求一", "CODING", "FAILED",
                "AI_PIPELINE_FAILED",
                "2026-12-23T10:00:01+08:00 System.IO.IOException: The process cannot access "
                        + "the file 'C:\\Users\\alice\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-101-aa11bb22.txt' because it is being used by another "
                        + "process. Authorization: Bearer top-secret-token-xyz "
                        + "OPENAI_API_KEY=sk-test-secret1234567890");
        long job2 = createJobWithState(admin, projectKey, "需求二", "CODING", "FAILED",
                "AI_PIPELINE_FAILED",
                "2026-12-23T10:05:19+08:00 System.IO.IOException: The process cannot access "
                        + "the file 'C:\\Users\\devuser\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-202-cc33dd44.txt' because it is being used by another "
                        + "process. Authorization: Bearer other-secret-token-abc "
                        + "OPENAI_API_KEY=sk-test-anothersecret999");
        long job3WaitingHuman = createJobWithState(admin, projectKey, "需求三", "CODING",
                "WAITING_HUMAN", "AI_PIPELINE_FAILED",
                "2026-12-23T10:09:00+08:00 System.IO.IOException: The process cannot access "
                        + "the file 'C:\\Users\\ops\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-303-ee55ff66.txt' because it is being used by another "
                        + "process. Authorization: Bearer third-secret-token "
                        + "OPENAI_API_KEY=sk-test-thirdsecret12345");

        // 同项目不同错误 / 不同阶段 / 成功任务，不应归入相似单
        long diffErrorJob = createJobWithState(admin, projectKey, "需求四", "CODING", "FAILED",
                "AI_EXECUTOR_ERROR", "fatal: SSL connect error on git fetch");
        long diffStageJob = createJobWithState(admin, projectKey, "需求五", "TESTING", "FAILED",
                "AI_PIPELINE_FAILED",
                "2026-12-23T10:00:01+08:00 System.IO.IOException: The process cannot access "
                        + "the file 'C:\\Users\\alice\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-404-aa11bb22.txt' because it is being used by another "
                        + "process.");
        long succeededJob = createJobWithState(admin, projectKey, "需求六", "CODING", "SUCCEEDED",
                null, null);

        // 其他项目的相同错误，严禁跨项目聚类或关联
        long otherProjectJob = createJobWithState(admin, otherProjectKey, "他项需求", "CODING",
                "FAILED", "AI_PIPELINE_FAILED",
                "2026-12-23T10:00:01+08:00 System.IO.IOException: The process cannot access "
                        + "the file 'C:\\Users\\alice\\AppData\\Local\\Temp\\"
                        + "steadtrack-prompt-505-aa11bb22.txt' because it is being used by another "
                        + "process. Authorization: Bearer top-secret-token-xyz "
                        + "OPENAI_API_KEY=sk-test-secret1234567890");

        // 1. 相似错误查询
        ResponseEntity<String> similarRes = exchange(
                "/api/v1/ai-jobs/" + job1 + "/similar-errors?limit=50",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(similarRes.getStatusCode()).as(similarRes.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode similarData = body(similarRes).path("data");
        assertThat(similarData.path("projectKey").asText()).isEqualTo(projectKey);
        assertThat(similarData.path("errorFingerprint").asText()).hasSize(16);
        assertThat(similarData.path("suggestedSeverity").asText()).isEqualTo("major");
        assertThat(similarData.path("suggestedPriority").asText()).isEqualTo("P1");
        assertThat(similarData.path("suggestedTitle").asText())
                .startsWith("[AI 异常][CODING/AI_PIPELINE_FAILED]");
        assertThat(similarData.path("suggestedDescription").asText())
                .contains("#" + job1, similarData.path("errorFingerprint").asText())
                .doesNotContain("top-secret-token-xyz", "sk-test-secret1234567890");
        assertThat(similarData.path("canCreateBug").asBoolean()).isTrue();
        assertThat(similarData.path("canTakeover").asBoolean()).isTrue();
        assertThat(similarData.path("hasOpenLinkedBug").asBoolean()).isFalse();

        List<Long> matchedIds = new ArrayList<>();
        for (JsonNode entry : similarData.path("similarJobs")) {
            matchedIds.add(entry.path("id").asLong());
        }
        assertThat(matchedIds).containsExactlyInAnyOrder(job1, job2, job3WaitingHuman);
        assertThat(matchedIds.get(0)).isEqualTo(job1);
        assertThat(matchedIds).doesNotContain(diffErrorJob, diffStageJob, succeededJob,
                otherProjectJob);

        // 2. 勾选 job1 + job2 创建 BUG，同时测试幂等键与 takeoverLinked
        String idemKey = "idem-create-bug-" + job1;
        Map<String, Object> createPayload = new LinkedHashMap<>();
        createPayload.put("title", similarData.path("suggestedTitle").asText());
        createPayload.put("description", similarData.path("suggestedDescription").asText());
        createPayload.put("severity", "critical");
        createPayload.put("priority", "P0");
        createPayload.put("linkJobIds", List.of(job1, job2));
        createPayload.put("takeoverLinked", true);

        ResponseEntity<String> createdRes = postWithIdempotency(
                "/api/v1/ai-jobs/" + job1 + "/create-bug", createPayload, admin, idemKey);
        assertThat(createdRes.getStatusCode()).as(createdRes.getBody())
                .isEqualTo(HttpStatus.CREATED);
        JsonNode createdData = body(createdRes).path("data");
        String bugKey = createdData.path("bug").path("itemKey").asText();
        long bugItemId = createdData.path("bug").path("itemId").asLong();
        assertThat(bugKey).startsWith(projectKey + "-");
        assertThat(createdData.path("idempotentReplay").asBoolean()).isFalse();
        assertThat(longList(createdData.path("linkedJobIds")))
                .containsExactlyInAnyOrder(job1, job2);
        assertThat(longList(createdData.path("takenOverJobIds")))
                .containsExactlyInAnyOrder(job1, job2);

        // 相同 Idempotency-Key 重试返回同一张 BUG，不产生重复 BUG
        ResponseEntity<String> replayRes = postWithIdempotency(
                "/api/v1/ai-jobs/" + job1 + "/create-bug", createPayload, admin, idemKey);
        assertThat(replayRes.getStatusCode()).as(replayRes.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode replayData = body(replayRes).path("data");
        assertThat(replayData.path("idempotentReplay").asBoolean()).isTrue();
        assertThat(replayData.path("bug").path("itemKey").asText()).isEqualTo(bugKey);
        assertThat(longList(replayData.path("linkedJobIds")))
                .containsExactlyInAnyOrder(job1, job2);

        // 不同任务复用同一 Idempotency-Key 被拒绝
        ResponseEntity<String> conflictReplay = postWithIdempotency(
                "/api/v1/ai-jobs/" + job2 + "/create-bug", createPayload, admin, idemKey);
        assertThat(conflictReplay.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // 校验任务池与单任务详情返回 linkedBugs，且 takeoverLinked 已将 job1/job2 转为 WAITING_HUMAN
        ResponseEntity<String> job1Detail = exchange("/api/v1/ai-jobs/" + job1,
                HttpMethod.GET, emptyEntity(admin));
        assertThat(job1Detail.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode job1Node = body(job1Detail).path("data");
        assertThat(job1Node.path("status").asText()).isEqualTo("WAITING_HUMAN");
        assertThat(job1Node.path("linkedBugs")).hasSize(1);
        assertThat(job1Node.path("linkedBugs").get(0).path("itemKey").asText()).isEqualTo(bugKey);
        assertThat(job1Node.path("linkedBugs").get(0).path("closed").asBoolean()).isFalse();
        boolean hasBugLinkedEvent = false;
        for (JsonNode ev : job1Node.path("events")) {
            if ("BUG_LINKED".equals(ev.path("eventType").asText())) {
                hasBugLinkedEvent = true;
            }
        }
        assertThat(hasBugLinkedEvent).isTrue();

        ResponseEntity<String> poolRes = exchange(
                "/api/v1/ai-jobs?projectKey=" + projectKey + "&size=50",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(poolRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        int linkedJobsInPool = 0;
        for (JsonNode row : body(poolRes).path("data").path("list")) {
            long id = row.path("id").asLong();
            if (id == job1 || id == job2) {
                assertThat(row.path("linkedBugs")).hasSize(1);
                assertThat(row.path("linkedBugs").get(0).path("itemKey").asText())
                        .isEqualTo(bugKey);
                linkedJobsInPool++;
            }
        }
        assertThat(linkedJobsInPool).isEqualTo(2);

        // 3. 再次查询已关联未关闭 BUG 的异常单：提示已关联，且 job3 默认仍勾选、job2 默认不勾选
        ResponseEntity<String> secondSimilar = exchange(
                "/api/v1/ai-jobs/" + job1 + "/similar-errors?limit=50",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(secondSimilar.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode secondData = body(secondSimilar).path("data");
        assertThat(secondData.path("hasOpenLinkedBug").asBoolean()).isTrue();
        assertThat(secondData.path("openLinkedBugs")).hasSize(1);
        assertThat(secondData.path("openLinkedBugs").get(0).path("itemKey").asText())
                .isEqualTo(bugKey);
        for (JsonNode item : secondData.path("similarJobs")) {
            long id = item.path("id").asLong();
            if (id == job2) {
                assertThat(item.path("hasOpenLinkedBug").asBoolean()).isTrue();
                assertThat(item.path("defaultSelected").asBoolean()).isFalse();
            } else if (id == job3WaitingHuman) {
                assertThat(item.path("hasOpenLinkedBug").asBoolean()).isFalse();
                assertThat(item.path("defaultSelected").asBoolean()).isTrue();
            }
        }

        // 追加关联 job3 到已有 BUG，不新建重复 BUG
        ResponseEntity<String> appendRes = exchange(
                "/api/v1/ai-jobs/" + job1 + "/link-bug",
                HttpMethod.POST,
                jsonEntity(Map.of(
                        "bugItemKey", bugKey,
                        "linkJobIds", List.of(job3WaitingHuman)), admin));
        assertThat(appendRes.getStatusCode()).as(appendRes.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(appendRes).path("data").path("bug").path("itemKey").asText())
                .isEqualTo(bugKey);

        // 4. BUG 详情页查询关联 AI 异常任务 + BUG 完成后可重试计数
        // 把 job2 重置为 FAILED，模拟其中一条仍待重试
        jdbcTemplate.update("UPDATE ai_job SET status = 'FAILED' WHERE id = ?", job2);
        ResponseEntity<String> linkedBeforeDone = exchange(
                "/api/v1/work-items/" + bugKey + "/linked-ai-jobs",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(linkedBeforeDone.getStatusCode()).as(linkedBeforeDone.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode linkedBefore = body(linkedBeforeDone).path("data");
        assertThat(linkedBefore.path("bugCompleted").asBoolean()).isFalse();
        assertThat(linkedBefore.path("canManageAi").asBoolean()).isTrue();
        assertThat(linkedBefore.path("retryableCount").asInt()).isEqualTo(1);
        assertThat(linkedBefore.path("jobs")).hasSize(3);

        // 将 BUG 状态推进至 done 类别
        Long doneStateId = jdbcTemplate.queryForObject(
                "SELECT s.id FROM workflow_state s JOIN project p ON p.id = s.project_id "
                        + "WHERE p.key = ? AND s.category = 'done' ORDER BY s.sort LIMIT 1",
                Long.class, projectKey);
        assertThat(doneStateId).isNotNull();
        jdbcTemplate.update("UPDATE work_item SET state_id = ? WHERE id = ?",
                doneStateId, bugItemId);

        ResponseEntity<String> linkedAfterDone = exchange(
                "/api/v1/work-items/" + bugKey + "/linked-ai-jobs",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(linkedAfterDone.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode linkedAfter = body(linkedAfterDone).path("data");
        assertThat(linkedAfter.path("bugCompleted").asBoolean()).isTrue();
        assertThat(linkedAfter.path("retryableCount").asInt()).isEqualTo(1);

        // 对应任务的 linkedBugs[].closed 也随 BUG 关闭状态实时反映
        ResponseEntity<String> job1AfterDone = exchange("/api/v1/ai-jobs/" + job1,
                HttpMethod.GET, emptyEntity(admin));
        assertThat(body(job1AfterDone).path("data").path("linkedBugs").get(0)
                .path("closed").asBoolean()).isTrue();

        // 5. 范围与权限校验
        // 5.1 跨项目关联必须被拒绝（403）
        ResponseEntity<String> crossProject = postWithIdempotency(
                "/api/v1/ai-jobs/" + job1 + "/create-bug",
                Map.of("title", "跨项目测试", "linkJobIds", List.of(job1, otherProjectJob)),
                admin, "idem-cross-" + job1);
        assertThat(crossProject.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 5.2 非异常状态（SUCCEEDED）不可提交 BUG（409）
        ResponseEntity<String> nonAbnormal = postWithIdempotency(
                "/api/v1/ai-jobs/" + succeededJob + "/create-bug",
                Map.of("title", "成功单不能提 BUG", "linkJobIds", List.of(succeededJob)),
                admin, "idem-ok-" + succeededJob);
        assertThat(nonAbnormal.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // 5.3 VIEWER 无 CREATE_ITEM 权限被拒绝；MEMBER 不可带 takeoverLinked=true
        String viewerName = memberUsername();
        long viewerId = createUser(viewerName);
        invite(admin, projectKey, viewerId, "VIEWER");
        String viewerToken = loginAccessToken(viewerName, MEMBER_PASSWORD);
        ResponseEntity<String> viewerCreate = postWithIdempotency(
                "/api/v1/ai-jobs/" + diffErrorJob + "/create-bug",
                Map.of("title", "只读成员尝试提单", "linkJobIds", List.of(diffErrorJob)),
                viewerToken, "idem-viewer-" + diffErrorJob);
        assertThat(viewerCreate.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        String memberName = memberUsername();
        long memberId = createUser(memberName);
        invite(admin, projectKey, memberId, "MEMBER");
        String memberToken = loginAccessToken(memberName, MEMBER_PASSWORD);
        ResponseEntity<String> memberTakeoverDenied = postWithIdempotency(
                "/api/v1/ai-jobs/" + diffErrorJob + "/create-bug",
                Map.of("title", "成员带接管提单", "linkJobIds", List.of(diffErrorJob),
                        "takeoverLinked", true),
                memberToken, "idem-member-takeover-" + diffErrorJob);
        assertThat(memberTakeoverDenied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 5.4 非项目成员无权查询相似错误或 BUG 关联任务
        String outsiderName = memberUsername();
        long outsiderId = createUser(outsiderName);
        invite(admin, otherProjectKey, outsiderId, "MEMBER");
        String outsiderToken = loginAccessToken(outsiderName, MEMBER_PASSWORD);
        assertThat(exchange("/api/v1/ai-jobs/" + job1 + "/similar-errors",
                HttpMethod.GET, emptyEntity(outsiderToken)).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/api/v1/work-items/" + bugKey + "/linked-ai-jobs",
                HttpMethod.GET, emptyEntity(outsiderToken)).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    private long createJobWithState(String token, String projectKey, String title, String stage,
            String status, String errorCode, String errorMessage) {
        JsonNode item = createRequirement(token, projectKey, title);
        String itemKey = item.path("itemKey").asText();
        Map<String, Object> triggerPayload = new LinkedHashMap<>();
        triggerPayload.put("stage", stage);
        triggerPayload.put("changeCategory", "ADD_FIELD");
        if (!"CODING".equals(stage)) {
            triggerPayload.put("skipPrerequisites", true);
        }
        ResponseEntity<String> triggered = trigger(token, itemKey, triggerPayload);
        assertThat(triggered.getStatusCode()).as(triggered.getBody())
                .isEqualTo(HttpStatus.CREATED);
        long jobId = body(triggered).path("data").path("id").asLong();
        jdbcTemplate.update(
                "UPDATE ai_job SET status = ?, error_code = ?, error_message = ?, "
                        + "lease_owner = 'test-node', finished_at = now() WHERE id = ?",
                status, errorCode, errorMessage, jobId);
        return jobId;
    }

    private ResponseEntity<String> postWithIdempotency(String url, Object payload, String token,
            String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        try {
            HttpEntity<String> entity =
                    new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
            return exchange(url, HttpMethod.POST, entity);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static List<Long> longList(JsonNode arrayNode) {
        List<Long> list = new ArrayList<>();
        for (JsonNode node : arrayNode) {
            list.add(node.asLong());
        }
        return list;
    }
}
