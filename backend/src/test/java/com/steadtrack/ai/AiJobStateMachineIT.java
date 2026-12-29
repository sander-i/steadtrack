package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.ai.worker.AiJobLeaseManager;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-31 集成测试：REMOTE_AGENT 内部认证、队列 claim/租约/心跳/事件/完成/失败、
 * 自动推进、重试退避、租约回收、超时、取消、人工接管与发布审批状态机（§7/§8.3/§12）。
 */
class AiJobStateMachineIT extends AiTestSupport {

    @Autowired
    private AiJobLeaseManager leaseManager;

    @BeforeEach
    void resetAiJobsBefore() {
        cleanupStaleAiJobs();
    }

    @AfterEach
    void resetAiJobsAfter() {
        cleanupStaleAiJobs();
    }

    @Test
    void fullPipelineAutoAdvancesAndCompletesAtAcceptance() {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);
        configureProject(admin, key, true, allStages(), true, true, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        String username = memberUsername();
        long memberId = createUser(username);
        invite(admin, key, memberId, "MEMBER");
        String member = loginAccessToken(username, MEMBER_PASSWORD);

        String itemKey = createRequirement(admin, key, "新增客户列表排序字段")
                .path("itemKey").asText();
        ResponseEntity<String> triggered = trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
        assertThat(triggered.getStatusCode()).as(triggered.getBody())
                .isEqualTo(HttpStatus.CREATED);
        long jobId = body(triggered).path("data").path("id").asLong();

        // 执行器认证：无 token / 错误 token / 普通 JWT 都不能访问内部接口
        ResponseEntity<String> missing = exchange("/api/v1/ai/executor/claim", HttpMethod.POST,
                new HttpEntity<>(new HttpHeaders()));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(missing).path("code").asInt()).isEqualTo(2004);

        HttpHeaders badHeaders = new HttpHeaders();
        badHeaders.setBearerAuth("wrong-token");
        ResponseEntity<String> bad = exchange("/api/v1/ai/executor/claim", HttpMethod.POST,
                new HttpEntity<>(badHeaders));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(bad).path("code").asInt()).isEqualTo(2005);

        ResponseEntity<String> jwtOnExecutor = exchange("/api/v1/ai/executor/claim",
                HttpMethod.POST, emptyEntity(admin));
        assertThat(jwtOnExecutor.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(jwtOnExecutor).path("code").asInt()).isEqualTo(2005);

        // 普通用户访问业务接口不受执行器过滤器影响；执行器 token 也不能访问业务接口
        ResponseEntity<String> executorOnBusiness = exchange(
                "/api/v1/work-items/" + itemKey + "/ai-config", HttpMethod.GET,
                emptyEntity(EXECUTOR_TOKEN));
        assertThat(executorOnBusiness.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 领取 CODING（FOR UPDATE SKIP LOCKED）
        JsonNode claimed = claimJob();
        assertThat(claimed.path("id").asLong()).isEqualTo(jobId);
        assertThat(claimed.path("stage").asText()).isEqualTo("CODING");
        assertThat(claimed.path("attempt").asInt()).isEqualTo(1);
        assertThat(claimed.path("leaseOwner").asText()).isEqualTo("test-node");
        assertThat(claimed.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(claimed.path("payload").path("branch").asText())
                .isEqualTo("agent/" + itemKey);

        // 无更多可领取任务 → data 为 null
        JsonNode emptyClaim = claimJob();
        assertThat(emptyClaim.isNull() || emptyClaim.isMissingNode()).isTrue();

        // 执行器进度事件 + 心跳返回续租与取消信号
        ResponseEntity<String> event = executorPost(
                "/api/v1/ai/executor/jobs/" + jobId + "/events",
                Map.of("eventType", "progress", "message", "开始实现",
                        "data", Map.of("percent", 40)));
        assertThat(event.getStatusCode()).as(event.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(event).path("data").path("cancelRequested").asBoolean()).isFalse();
        ResponseEntity<String> hb = heartbeat();
        assertThat(hb.getStatusCode()).as(hb.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(hb).path("data").path("cancelJobIds")).isEmpty();

        // 完成 CODING → 成功并自动排入 TESTING
        String commitSha = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2";
        ResponseEntity<String> codingDone = complete(jobId,
                Map.of("result", Map.of("success", true, "changed", true,
                                "commit", commitSha, "commitSha", commitSha,
                                "changedFiles", List.of("src/Feature.java"),
                                "previewUrl", "https://preview.example.com/x"),
                        "summary", "开发完成", "logTail", "coding log"));
        assertThat(codingDone.getStatusCode()).as(codingDone.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode codingOutcome = body(codingDone).path("data");
        assertThat(codingOutcome.path("status").asText()).isEqualTo("SUCCEEDED");
        long testingId = codingOutcome.path("nextJobId").asLong();
        assertThat(testingId).isPositive();
        assertThat(codingOutcome.path("waitingHuman").asBoolean()).isFalse();

        // 重复 complete → 幂等重放，不重复推进
        ResponseEntity<String> replay = complete(jobId,
                Map.of("result", Map.of("success", true, "changed", true)));
        assertThat(replay.getStatusCode()).as(replay.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(replay).path("data").path("idempotentReplay").asBoolean()).isTrue();
        assertThat(body(replay).path("data").path("status").asText()).isEqualTo("SUCCEEDED");

        JsonNode testing = claimJob();
        assertThat(testing.path("id").asLong()).isEqualTo(testingId);
        assertThat(testing.path("stage").asText()).isEqualTo("TESTING");
        ResponseEntity<String> testingDone = complete(testingId,
                Map.of("result", Map.of("passed", true, "passedCount", 12, "failedCount", 0,
                                "commands", List.of("mvn -B test")),
                        "summary", "测试通过"));
        assertThat(testingDone.getStatusCode()).as(testingDone.getBody())
                .isEqualTo(HttpStatus.OK);
        long acceptanceId = body(testingDone).path("data").path("nextJobId").asLong();
        assertThat(acceptanceId).isPositive();

        JsonNode acceptance = claimJob();
        assertThat(acceptance.path("id").asLong()).isEqualTo(acceptanceId);
        assertThat(acceptance.path("stage").asText()).isEqualTo("ACCEPTANCE");
        ResponseEntity<String> acceptanceDone = complete(acceptanceId,
                Map.of("result", Map.of("accepted", true, "sourceSha", commitSha,
                                "acceptanceTestsRef", "https://preview.example.com/x"),
                        "summary", "验收通过"));
        assertThat(acceptanceDone.getStatusCode()).as(acceptanceDone.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode acceptanceOutcome = body(acceptanceDone).path("data");
        assertThat(acceptanceOutcome.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(acceptanceOutcome.path("waitingHuman").asBoolean()).isFalse();
        assertThat(acceptanceOutcome.path("nextJobId").isNull()
                || acceptanceOutcome.path("nextJobId").isMissingNode()).isTrue();
        assertThat(claimJob().isNull() || claimJob().isMissingNode()).isTrue();

        JsonNode finished = getJob(admin, acceptanceId);
        assertThat(finished.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(finished.path("canApproveRelease").asBoolean()).isFalse();
        assertThat(finished.path("result").path("registeredInCandidatePool").asBoolean()).isTrue();
        assertThat(finished.path("result").path("sourceSha").asText()).isEqualTo(commitSha);

        // 已注册进入项目待集成候选池（delivery_candidate）
        Integer candidateCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_candidate c "
                        + "JOIN work_item w ON w.id = c.work_item_id "
                        + "WHERE w.item_key = ? AND c.source_sha = ? AND c.status = 'AVAILABLE'",
                Integer.class, itemKey, commitSha);
        assertThat(candidateCount).isEqualTo(1);

        // 普通成员禁止审批（403）；负责人调用旧单任务 approve-release 返回 410 迁移提示
        ResponseEntity<String> memberApprove = exchange(
                "/api/v1/ai-jobs/" + acceptanceId + "/approve-release", HttpMethod.POST,
                jsonEntity(Map.of("note", "同意"), member));
        assertThat(memberApprove.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberApprove).path("code").asInt()).isEqualTo(7005);

        ResponseEntity<String> deprecatedApprove = exchange(
                "/api/v1/ai-jobs/" + acceptanceId + "/approve-release", HttpMethod.POST,
                jsonEntity(Map.of("note", "同意合并"), admin));
        assertThat(deprecatedApprove.getStatusCode()).as(deprecatedApprove.getBody())
                .isEqualTo(HttpStatus.GONE);
        assertThat(body(deprecatedApprove).path("message").asText())
                .contains("/projects/" + key + "/releases");

        // 工作项保持未完成（待发布审核），由联合迭代发布统一收口；事件包含入池记录
        ResponseEntity<String> itemResponse = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(admin));
        assertThat(itemResponse.getStatusCode()).as(itemResponse.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(itemResponse).path("data").path("stateCategory").asText())
                .isNotEqualTo("done");

        List<String> eventTypes = new java.util.ArrayList<>();
        finished.path("events").forEach(e -> eventTypes.add(e.path("eventType").asText()));
        assertThat(eventTypes).contains("JOB_CREATED", "STAGE_STARTED", "STAGE_SUCCEEDED");
    }

    @Test
    void failureAutoRetriesWithBackoffThenManualRetryCreatesNewAttempt() throws Exception {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);
        configureProject(admin, key, true, allStages(), true, false, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        String itemKey = createRequirement(admin, key, "新增列表筛选字段")
                .path("itemKey").asText();
        long jobId = body(trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD")))
                .path("data").path("id").asLong();

        // 第 1 次失败（可重试）→ 自动重试 1/2，退避 1 秒
        assertThat(claimJob().path("id").asLong()).isEqualTo(jobId);
        ResponseEntity<String> fail1 = fail(jobId, "AI_CODING_FAILED", "编译失败", true);
        assertThat(fail1.getStatusCode()).as(fail1.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode fail1Data = body(fail1).path("data");
        assertThat(fail1Data.path("status").asText()).isEqualTo("QUEUED");
        assertThat(fail1Data.path("attempt").asInt()).isEqualTo(2);
        assertThat(fail1Data.path("nextAttemptAt").isNull()).isFalse();
        assertThat(fail1Data.path("idempotentReplay").asBoolean()).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT started_at FROM ai_job WHERE id = ?", OffsetDateTime.class, jobId))
                .as("自动重试入队后 must 清空 started_at")
                .isNull();

        Thread.sleep(1200);
        assertThat(claimJob().path("attempt").asInt()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT started_at >= now() - interval '5 seconds' FROM ai_job WHERE id = ?",
                Boolean.class, jobId))
                .as("重试 attempt 领取后 started_at 应为本次领取时间")
                .isTrue();
        // 第 2 次失败 → 自动重试 2/2，退避 2 秒
        ResponseEntity<String> fail2 = fail(jobId, "AI_CODING_FAILED", "编译仍失败", true);
        JsonNode fail2Data = body(fail2).path("data");
        assertThat(fail2Data.path("status").asText()).isEqualTo("QUEUED");
        assertThat(fail2Data.path("attempt").asInt()).isEqualTo(3);

        Thread.sleep(2200);
        assertThat(claimJob().path("attempt").asInt()).isEqualTo(3);
        // 第 3 次失败 → 超过 maxRetries，任务 FAILED
        ResponseEntity<String> fail3 = fail(jobId, "AI_CODING_FAILED", "连续失败", true);
        assertThat(fail3.getStatusCode()).as(fail3.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode fail3Data = body(fail3).path("data");
        assertThat(fail3Data.path("status").asText()).isEqualTo("FAILED");
        assertThat(fail3Data.path("attempt").asInt()).isEqualTo(3);

        JsonNode failed = getJob(admin, jobId);
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.path("errorCode").asText()).isEqualTo("AI_CODING_FAILED");
        assertThat(failed.path("canRetry").asBoolean()).isTrue();

        // 重复 fail 回调 → 幂等重放，不改变状态
        ResponseEntity<String> replayFail = fail(jobId, "AI_CODING_FAILED", "重复回调", true);
        assertThat(replayFail.getStatusCode()).as(replayFail.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(replayFail).path("data").path("idempotentReplay").asBoolean()).isTrue();
        assertThat(body(replayFail).path("data").path("status").asText()).isEqualTo("FAILED");

        // 人工重试：新任务行 attempt+1、携带反馈、同幂等键重放返回同一新任务
        String retryKey = "retry-" + key;
        ResponseEntity<String> retried = exchange("/api/v1/ai-jobs/" + jobId + "/retry",
                HttpMethod.POST, jsonEntity(
                        Map.of("feedback", "请先修复编译错误", "idempotencyKey", retryKey), admin));
        assertThat(retried.getStatusCode()).as(retried.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode retryJob = body(retried).path("data");
        long newJobId = retryJob.path("id").asLong();
        assertThat(newJobId).isNotEqualTo(jobId);
        assertThat(retryJob.path("status").asText()).isEqualTo("QUEUED");
        assertThat(retryJob.path("attempt").asInt()).isEqualTo(4);
        assertThat(retryJob.path("payload").path("feedback").asText())
                .isEqualTo("请先修复编译错误");
        assertThat(retryJob.path("idempotencyKey").asText()).isEqualTo(retryKey);

        ResponseEntity<String> retriedReplay = exchange("/api/v1/ai-jobs/" + jobId + "/retry",
                HttpMethod.POST, jsonEntity(
                        Map.of("feedback", "请先修复编译错误", "idempotencyKey", retryKey), admin));
        assertThat(retriedReplay.getStatusCode()).as(retriedReplay.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(retriedReplay).path("data").path("id").asLong()).isEqualTo(newJobId);

        // 取消排队中任务 → CANCELED；再次取消幂等
        ResponseEntity<String> canceled = exchange("/api/v1/ai-jobs/" + newJobId + "/cancel",
                HttpMethod.POST, jsonEntity(Map.of("reason", "改用人工修复"), admin));
        assertThat(canceled.getStatusCode()).as(canceled.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(canceled).path("data").path("status").asText()).isEqualTo("CANCELED");
        ResponseEntity<String> canceledAgain = exchange(
                "/api/v1/ai-jobs/" + newJobId + "/cancel", HttpMethod.POST,
                jsonEntity(Map.of("reason", "再次取消"), admin));
        assertThat(canceledAgain.getStatusCode()).as(canceledAgain.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(canceledAgain).path("data").path("status").asText()).isEqualTo("CANCELED");
    }

    @Test
    void leaseExpiryReclaimsJobAndTimeoutFailsJob() {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);
        configureProject(admin, key, true, allStages(), true, false, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        String itemKey = createRequirement(admin, key, "新增列表分页参数")
                .path("itemKey").asText();
        long jobId = body(trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD")))
                .path("data").path("id").asLong();
        assertThat(claimJob().path("id").asLong()).isEqualTo(jobId);

        // 模拟执行器失联：租约过期 → sweep 回收并重新入队（attempt 1 → 2）
        jdbcTemplate.update(
                "UPDATE ai_job SET lease_expires_at = now() - interval '5 minutes' WHERE id = ?",
                jobId);
        leaseManager.sweepNow();
        JsonNode reclaimed = getJob(admin, jobId);
        assertThat(reclaimed.path("status").asText()).isEqualTo("QUEUED");
        assertThat(reclaimed.path("attempt").asInt()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT started_at FROM ai_job WHERE id = ?", OffsetDateTime.class, jobId))
                .as("租约回收重新入队后 must 清空 started_at")
                .isNull();

        JsonNode second = claimJob();
        assertThat(second.path("id").asLong()).isEqualTo(jobId);
        assertThat(second.path("attempt").asInt()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT started_at >= now() - interval '5 seconds' FROM ai_job WHERE id = ?",
                Boolean.class, jobId))
                .as("租约回收后重新领取 started_at 应为本次领取时间")
                .isTrue();

        // 模拟阶段超时：started_at 超过 7200 秒 → sweep 标记 FAILED（AI_TIMEOUT，不自动重试）
        jdbcTemplate.update(
                "UPDATE ai_job SET started_at = now() - interval '3 hours', "
                        + "lease_expires_at = now() + interval '10 minutes' WHERE id = ?",
                jobId);
        leaseManager.sweepNow();
        JsonNode timedOut = getJob(admin, jobId);
        assertThat(timedOut.path("status").asText()).isEqualTo("FAILED");
        assertThat(timedOut.path("errorCode").asText()).isEqualTo("AI_TIMEOUT");
        assertThat(timedOut.path("result").path("timeoutSeconds").asInt()).isEqualTo(7200);
    }

    @Test
    void cancelAndTakeoverConvergeRunningJobAtSafePoint() {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);
        configureProject(admin, key, true, allStages(), true, false, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        // 1) 取消 RUNNING 任务：先下发 cancelRequested，执行器回调后收敛为 CANCELED
        String itemKey = createRequirement(admin, key, "新增列表刷新按钮")
                .path("itemKey").asText();
        long jobId = body(trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD")))
                .path("data").path("id").asLong();
        assertThat(claimJob().path("id").asLong()).isEqualTo(jobId);

        ResponseEntity<String> cancelRequested = exchange("/api/v1/ai-jobs/" + jobId + "/cancel",
                HttpMethod.POST, jsonEntity(Map.of("reason", "需求变更"), admin));
        assertThat(cancelRequested.getStatusCode()).as(cancelRequested.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(cancelRequested).path("data").path("status").asText())
                .isEqualTo("RUNNING");
        assertThat(body(cancelRequested).path("data").path("cancelRequested").asBoolean())
                .isTrue();

        ResponseEntity<String> hb = heartbeat();
        assertThat(body(hb).path("data").path("cancelJobIds")).isNotEmpty();
        boolean hasJobId = false;
        for (JsonNode id : body(hb).path("data").path("cancelJobIds")) {
            if (id.asLong() == jobId) {
                hasJobId = true;
            }
        }
        assertThat(hasJobId).isTrue();

        ResponseEntity<String> event = executorPost(
                "/api/v1/ai/executor/jobs/" + jobId + "/events",
                Map.of("eventType", "progress", "message", "safe point"));
        assertThat(body(event).path("data").path("cancelRequested").asBoolean()).isTrue();

        ResponseEntity<String> completedAfterCancel = complete(jobId,
                Map.of("result", Map.of("success", true, "changed", true),
                        "summary", "安全点完成"));
        assertThat(completedAfterCancel.getStatusCode()).as(completedAfterCancel.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(completedAfterCancel).path("data").path("status").asText())
                .isEqualTo("CANCELED");
        assertThat(getJob(admin, jobId).path("status").asText()).isEqualTo("CANCELED");

        // 2) 人工接管 RUNNING 任务：标记 humanHandled，执行器安全点回调后收敛为 CANCELED
        String secondKey = createRequirement(admin, key, "新增列表密度设置")
                .path("itemKey").asText();
        long secondJobId = body(trigger(admin, secondKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD")))
                .path("data").path("id").asLong();
        assertThat(claimJob().path("id").asLong()).isEqualTo(secondJobId);

        ResponseEntity<String> takeover = exchange(
                "/api/v1/ai-jobs/" + secondJobId + "/takeover", HttpMethod.POST,
                jsonEntity(Map.of("reason", "人工直接修改"), admin));
        assertThat(takeover.getStatusCode()).as(takeover.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(takeover).path("data").path("status").asText()).isEqualTo("RUNNING");
        assertThat(body(takeover).path("data").path("payload").path("humanHandled").asBoolean())
                .isTrue();

        ResponseEntity<String> takenOver = fail(secondJobId, "AI_INTERRUPTED", "执行器安全退出",
                true);
        assertThat(takenOver.getStatusCode()).as(takenOver.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(takenOver).path("data").path("status").asText()).isEqualTo("CANCELED");
        JsonNode takenJob = getJob(admin, secondJobId);
        assertThat(takenJob.path("status").asText()).isEqualTo("CANCELED");
        assertThat(takenJob.path("result").path("humanHandled").asBoolean()).isTrue();

        // 3) 失败任务人工接管 → WAITING_HUMAN，不再自动推进
        String thirdKey = createRequirement(admin, key, "新增列表导出设置")
                .path("itemKey").asText();
        long thirdJobId = body(trigger(admin, thirdKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD")))
                .path("data").path("id").asLong();
        assertThat(claimJob().path("id").asLong()).isEqualTo(thirdJobId);
        ResponseEntity<String> failed = fail(thirdJobId, "AI_BLOCKED", "不可重试错误", false);
        assertThat(failed.getStatusCode()).as(failed.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(failed).path("data").path("status").asText()).isEqualTo("FAILED");

        ResponseEntity<String> takeoverFailed = exchange(
                "/api/v1/ai-jobs/" + thirdJobId + "/takeover", HttpMethod.POST,
                jsonEntity(Map.of("reason", "人工接管失败任务"), admin));
        assertThat(takeoverFailed.getStatusCode()).as(takeoverFailed.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(takeoverFailed).path("data").path("status").asText())
                .isEqualTo("WAITING_HUMAN");
        assertThat(body(takeoverFailed).path("data").path("waitingHuman").asBoolean()).isTrue();
    }

    @Test
    void stageEffortWritebackEndToEndAcrossCompleteFailIdempotentAndRelease() {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);
        configureProject(admin, key, true, allStages(), true, false, 1);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode reqItem = createRequirement(admin, key, "端到端验证 AI 阶段工时回写");
        String itemKey = reqItem.path("itemKey").asText();
        long itemId = reqItem.path("id").asLong();

        // 1) CODING 首次失败（携带合规预估 + 实际耗时 1800s）触发自动重试，第二次完成上报 900s + 无效预估（buffer < 20%）
        long codingJobId = body(trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD")))
                .path("data").path("id").asLong();
        assertThat(claimJob().path("id").asLong()).isEqualTo(codingJobId);

        Map<String, Object> failPayload = new LinkedHashMap<>();
        failPayload.put("errorCode", "AI_CODING_FAILED");
        failPayload.put("errorMessage", "首轮编译失败");
        failPayload.put("retryable", true);
        failPayload.put("actualSeconds", 1800);
        failPayload.put("baseEstimatedHours", 4);
        failPayload.put("bufferHours", 1);
        ResponseEntity<String> failResp = executorPost(
                "/api/v1/ai/executor/jobs/" + codingJobId + "/fail", failPayload);
        assertThat(failResp.getStatusCode()).as(failResp.getBody()).isEqualTo(HttpStatus.OK);

        // 等待 1s 退避并再次领取第 2 次尝试
        jdbcTemplate.update(
                "UPDATE ai_job SET next_attempt_at = now() - interval '5 seconds' WHERE id = ?",
                codingJobId);
        JsonNode codingAttempt2 = claimJob();
        assertThat(codingAttempt2.path("id").asLong()).isEqualTo(codingJobId);
        assertThat(codingAttempt2.path("attempt").asInt()).isEqualTo(2);

        String codingSha = "b1c2d3e4f5a6b1c2d3e4f5a6b1c2d3e4f5a6b1c2";
        Map<String, Object> codingCompletePayload = new LinkedHashMap<>();
        codingCompletePayload.put("result", Map.of("success", true, "changed", true,
                "commit", codingSha, "commitSha", codingSha));
        codingCompletePayload.put("summary", "开发完成");
        codingCompletePayload.put("actualSeconds", 900);
        // 无效预估（0.5 < 10 * 20%）：不得覆盖首轮已写入的 4 + 1 = 5
        codingCompletePayload.put("baseEstimatedHours", 10);
        codingCompletePayload.put("bufferHours", 0.5);
        ResponseEntity<String> codingDone = complete(codingJobId, codingCompletePayload);
        assertThat(codingDone.getStatusCode()).as(codingDone.getBody()).isEqualTo(HttpStatus.OK);
        long testingJobId = body(codingDone).path("data").path("nextJobId").asLong();
        assertThat(testingJobId).isPositive();

        // 重复回调 complete 幂等，不产生重复 attempt 或重复累计
        ResponseEntity<String> codingReplay = complete(codingJobId, codingCompletePayload);
        assertThat(codingReplay.getStatusCode()).as(codingReplay.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(codingReplay).path("data").path("idempotentReplay").asBoolean()).isTrue();

        // 2) TESTING 使用旧版执行器请求体（不带任何工时字段），应正常完成并按执行时长回写 actualSeconds
        JsonNode claimedTesting = claimJob();
        assertThat(claimedTesting.path("id").asLong()).isEqualTo(testingJobId);
        ResponseEntity<String> testingDone = complete(testingJobId,
                Map.of("result", Map.of("passed", true, "passedCount", 5, "failedCount", 0),
                        "summary", "旧执行器测试通过"));
        assertThat(testingDone.getStatusCode()).as(testingDone.getBody()).isEqualTo(HttpStatus.OK);
        long acceptanceJobId = body(testingDone).path("data").path("nextJobId").asLong();
        assertThat(acceptanceJobId).isPositive();

        // 3) ACCEPTANCE 上报实际耗时 1800s + 合规预估 2 + 0.5 = 2.5，并在完成后直接收口为 SUCCEEDED
        JsonNode claimedAcceptance = claimJob();
        assertThat(claimedAcceptance.path("id").asLong()).isEqualTo(acceptanceJobId);
        Map<String, Object> acceptancePayload = new LinkedHashMap<>();
        acceptancePayload.put("result", Map.of("accepted", true, "sourceSha", codingSha));
        acceptancePayload.put("summary", "验收通过");
        acceptancePayload.put("actualSeconds", 1800);
        acceptancePayload.put("baseEstimatedHours", 2);
        acceptancePayload.put("bufferHours", 0.5);
        ResponseEntity<String> acceptanceDone = complete(acceptanceJobId, acceptancePayload);
        assertThat(acceptanceDone.getStatusCode()).as(acceptanceDone.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(acceptanceDone).path("data").path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(body(acceptanceDone).path("data").path("nextJobId").isNull()).isTrue();

        // 验证数据库落库：attempt 共 4 条（DEVELOPMENT 2 条 + QUALITY_CHECK 1 条 + PRODUCT_ACCEPTANCE 1 条）
        Long attemptCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_item_stage_ai_attempt WHERE item_id = ?",
                Long.class, itemId);
        assertThat(attemptCount).isEqualTo(4L);

        Long aiAssignCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_item_stage_assignment "
                        + "WHERE item_id = ? AND assignee_type = 'AI' AND removed_at IS NULL",
                Long.class, itemId);
        assertThat(aiAssignCount).isEqualTo(3L);

        // 验证阶段工时查询接口与需求总预估回写（5 + 2.5 = 7.5）
        ResponseEntity<String> effortsResp = exchange(
                "/api/v1/work-items/" + itemKey + "/stage-efforts",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(effortsResp.getStatusCode()).as(effortsResp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode efforts = body(effortsResp).path("data");
        assertThat(efforts.path("totals").path("estimatedHours").decimalValue())
                .isEqualByComparingTo("7.5");
        assertThat(efforts.path("totals").path("aiTotals").path("actualHours").decimalValue())
                .isGreaterThanOrEqualTo(new java.math.BigDecimal("1.25"));

        ResponseEntity<String> itemResp = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(admin));
        assertThat(itemResp.getStatusCode()).as(itemResp.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(itemResp).path("data").path("estimateHours").decimalValue())
                .isEqualByComparingTo("7.5");
    }

    // ------------------------------------------------------------------

    private JsonNode claimJob() {
        ResponseEntity<String> response = executorPostEmpty("/api/v1/ai/executor/claim");
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> complete(long jobId, Map<String, Object> payload) {
        return executorPost("/api/v1/ai/executor/jobs/" + jobId + "/complete", payload);
    }

    private ResponseEntity<String> fail(long jobId, String code, String message,
            boolean retryable) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("errorCode", code);
        payload.put("errorMessage", message);
        payload.put("retryable", retryable);
        payload.put("logTail", "error log");
        return executorPost("/api/v1/ai/executor/jobs/" + jobId + "/fail", payload);
    }

    private JsonNode getJob(String token, long jobId) {
        ResponseEntity<String> response = exchange("/api/v1/ai-jobs/" + jobId, HttpMethod.GET,
                emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }
}
