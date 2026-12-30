package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.ai.service.AiScheduleService;
import com.steadtrack.ai.service.AiScheduleService.ScheduleWindowResult;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-34 集成测试：6 段 Cron（Asia/Shanghai）定时调度、候选过滤、BUG 安全确认、
 * 一次性自动启动、槽位去重、审计/事件/评论、autoAdvance 继承触发方式，以及 GLOBAL 来源。
 */
class AiCronScheduleIT extends AiTestSupport {

    private static final String CUSTOM_CRON = "13 47 3 17 1 *";
    private static final Instant SLOT = Instant.parse("2026-01-16T19:47:13Z");
    private static final String SLOT_TEXT = "2026-01-17T03:47:13+08:00";
    private static final Instant NEXT_SLOT = Instant.parse("2027-01-16T19:47:13Z");
    private static final String GLOBAL_CRON = "19 53 4 18 1 *";
    private static final Instant GLOBAL_SLOT = Instant.parse("2026-01-17T20:53:19Z");
    private static final String GLOBAL_SLOT_TEXT = "2026-01-18T04:53:19+08:00";

    @Autowired
    private AiScheduleService scheduleService;

    @Test
    void customCronTriggersEligibleItemsOnceAuditsAndAutoAdvancesScheduledMode() {
        String admin = adminToken();
        String key = nextKey();
        try {
            restoreGlobalDefaults(admin);
            JsonNode project = createProject(admin, key);
            long projectId = project.path("id").asLong();
            putProjectConfig(admin, key, customProjectPayload());

            assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);
            long ownerId = jdbcTemplate.queryForObject(
                    "SELECT owner_id FROM project WHERE id = ?", Long.class, projectId);
            assertThat(ownerId).isPositive();

            JsonNode r1Item = createRequirement(admin, key, "定时自动启动需求");
            String r1Key = r1Item.path("itemKey").asText();
            long r1ItemId = r1Item.path("id").asLong();
            JsonNode bugUnconfirmed = createBug(admin, key, "待确认修复的 Bug");
            JsonNode bugConfirmed = createBug(admin, key, "已确认修复的 Bug");
            String bugConfirmedKey = bugConfirmed.path("itemKey").asText();
            long bugConfirmedItemId = bugConfirmed.path("id").asLong();
            JsonNode task = createTask(admin, key, "不参与定时的任务");
            JsonNode terminal = createRequirement(admin, key, "已完成需求");
            JsonNode historical = createRequirement(admin, key, "已有历史任务的需求");
            JsonNode disabled = createRequirement(admin, key, "已禁用自动化的需求");
            JsonNode risky = createRequirement(admin, key, "调整登录鉴权逻辑");

            // 终态工作项：项目级 done 状态
            long doneStateId = jdbcTemplate.queryForObject(
                    "INSERT INTO workflow_state(project_id, name, category, sort, active) "
                            + "VALUES (?, ?, 'done', 99, true) RETURNING id",
                    Long.class, projectId, "完成" + key);
            jdbcTemplate.update("UPDATE work_item SET state_id = ? WHERE id = ?",
                    doneStateId, terminal.path("id").asLong());

            // 历史手工任务：任何历史 AI 任务都阻止自动首启
            ResponseEntity<String> historicalTrigger = trigger(admin,
                    historical.path("itemKey").asText(),
                    Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
            assertThat(historicalTrigger.getStatusCode()).as(historicalTrigger.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            long historicalJobId = body(historicalTrigger).path("data").path("id").asLong();
            jdbcTemplate.update("UPDATE ai_job SET status = 'CANCELED' WHERE id = ?",
                    historicalJobId);

            // BUG 人工确认 + 工作项禁用覆盖
            ResponseEntity<String> bugConfig = getItemConfig(admin, bugConfirmedKey);
            assertThat(bugConfig.getStatusCode()).isEqualTo(HttpStatus.OK);
            ResponseEntity<String> confirm = putItemConfig(admin, bugConfirmedKey,
                    Map.of("bugSafeConfirmed", true, "reason", "已确认不影响正常业务"),
                    bugConfig.getHeaders().getETag());
            assertThat(confirm.getStatusCode()).as(confirm.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(confirm).path("data").path("bugSafeConfirmed").asBoolean()).isTrue();

            String disabledKey = disabled.path("itemKey").asText();
            ResponseEntity<String> disabledConfig = getItemConfig(admin, disabledKey);
            assertThat(disabledConfig.getStatusCode()).isEqualTo(HttpStatus.OK);
            ResponseEntity<String> disable = putItemConfig(admin, disabledKey,
                    Map.of("enabled", false, "reason", "暂停自动化"),
                    disabledConfig.getHeaders().getETag());
            assertThat(disable.getStatusCode()).as(disable.getBody()).isEqualTo(HttpStatus.OK);

            // 首次到点：5 个候选，触发 REQUIREMENT + 已确认 BUG，跳过未确认 BUG/禁用/预检阻断
            ScheduleWindowResult result = scheduleService.runAt(SLOT);
            assertThat(result).isEqualTo(new ScheduleWindowResult(1, 2, 3, 0));

            Map<String, Object> run = scheduleRunBySlot(projectId, SLOT_TEXT);
            long runId = ((Number) run.get("id")).longValue();
            assertThat(run.get("status")).isEqualTo("COMPLETED");
            assertThat(run.get("config_source")).isEqualTo("CUSTOM");
            assertThat(run.get("cron_expression")).isEqualTo(CUSTOM_CRON);
            assertThat(run.get("slot_local")).isEqualTo("2026-01-17 03:47:13");
            assertThat(((Number) run.get("candidate_count")).intValue()).isEqualTo(5);
            assertThat(((Number) run.get("triggered_count")).intValue()).isEqualTo(2);
            assertThat(((Number) run.get("skipped_count")).intValue()).isEqualTo(3);
            assertThat(((Number) run.get("failed_count")).intValue()).isEqualTo(0);
            assertThat(run.get("error_message")).isNull();
            assertThat(run.get("finished_at")).isNotNull();

            Map<String, Object> audit = latestScheduleAudit(projectId, runId);
            assertThat(audit.get("message").toString()).contains("定时调度执行完成");
            JsonNode auditData = readJson(audit.get("data").toString());
            assertThat(auditData.path("runId").asLong()).isEqualTo(runId);
            assertThat(auditData.path("projectId").asLong()).isEqualTo(projectId);
            assertThat(auditData.path("scheduledSlot").asText()).isEqualTo(SLOT_TEXT);
            assertThat(auditData.path("cronExpression").asText()).isEqualTo(CUSTOM_CRON);
            assertThat(auditData.path("configSource").asText()).isEqualTo("CUSTOM");
            assertThat(auditData.path("status").asText()).isEqualTo("COMPLETED");
            assertThat(auditData.path("candidateCount").asInt()).isEqualTo(5);
            assertThat(auditData.path("triggeredCount").asInt()).isEqualTo(2);
            assertThat(auditData.path("skippedCount").asInt()).isEqualTo(3);
            assertThat(auditData.path("failedCount").asInt()).isEqualTo(0);

            List<Long> scheduledJobIds = jdbcTemplate.queryForList(
                    "SELECT id FROM ai_job WHERE project_id = ? AND trigger_mode = 'SCHEDULED' "
                            + "ORDER BY id", Long.class, projectId);
            assertThat(scheduledJobIds).hasSize(2);
            long r1JobId = scheduledJobIds.get(0);
            long bugJobId = scheduledJobIds.get(1);

            // REQUIREMENT：默认阶段 TESTING + 默认改动类别 + 项目负责人为操作者
            Map<String, Object> r1Job = jobRow(r1JobId);
            assertThat(((Number) r1Job.get("item_id")).longValue()).isEqualTo(r1ItemId);
            assertThat(r1Job.get("status")).isEqualTo("QUEUED");
            assertThat(r1Job.get("stage")).isEqualTo("TESTING");
            assertThat(r1Job.get("trigger_mode")).isEqualTo("SCHEDULED");
            assertThat(r1Job.get("config_source")).isEqualTo("CUSTOM");
            assertThat(r1Job.get("scheduled_start")).isEqualTo(Boolean.TRUE);
            assertThat(((Number) r1Job.get("created_by")).longValue()).isEqualTo(ownerId);
            assertThat(r1Job.get("idempotency_key")).isEqualTo("scheduled-start-" + r1ItemId);
            JsonNode r1Payload = readJson(r1Job.get("payload").toString());
            assertThat(r1Payload.path("stage").asText()).isEqualTo("TESTING");
            assertThat(r1Payload.path("triggerType").asText()).isEqualTo("START");
            assertThat(r1Payload.path("triggerMode").asText()).isEqualTo("SCHEDULED");
            assertThat(r1Payload.path("configSource").asText()).isEqualTo("CUSTOM");
            assertThat(r1Payload.path("scheduledStart").asBoolean()).isTrue();
            assertThat(r1Payload.path("scheduledSlot").asText()).isEqualTo(SLOT_TEXT);
            assertThat(r1Payload.path("cronExpression").asText()).isEqualTo(CUSTOM_CRON);
            assertThat(r1Payload.path("scheduleRunId").asLong()).isEqualTo(runId);
            assertThat(r1Payload.path("changeCategory").asText()).isEqualTo("PAGE_ADJUST");
            assertThat(r1Payload.path("bugSafeConfirmed").asBoolean()).isFalse();
            assertThat(r1Payload.path("repositoryUrl").asText())
                    .isEqualTo("https://git.example.com/group/app.git");

            // BUG：仅已确认项触发，changeCategory 为空且标记已确认
            Map<String, Object> bugJob = jobRow(bugJobId);
            assertThat(((Number) bugJob.get("item_id")).longValue())
                    .isEqualTo(bugConfirmedItemId);
            assertThat(bugJob.get("stage")).isEqualTo("TESTING");
            assertThat(bugJob.get("trigger_mode")).isEqualTo("SCHEDULED");
            assertThat(bugJob.get("config_source")).isEqualTo("CUSTOM");
            assertThat(bugJob.get("scheduled_start")).isEqualTo(Boolean.TRUE);
            assertThat(((Number) bugJob.get("created_by")).longValue()).isEqualTo(ownerId);
            assertThat(bugJob.get("idempotency_key"))
                    .isEqualTo("scheduled-start-" + bugConfirmedItemId);
            JsonNode bugPayload = readJson(bugJob.get("payload").toString());
            assertThat(bugPayload.path("changeCategory").isNull()
                    || bugPayload.path("changeCategory").isMissingNode()).isTrue();
            assertThat(bugPayload.path("bugSafeConfirmed").asBoolean()).isTrue();
            assertThat(bugPayload.path("scheduledSlot").asText()).isEqualTo(SLOT_TEXT);
            assertThat(bugPayload.path("scheduleRunId").asLong()).isEqualTo(runId);

            // 跳过项均未创建任务；历史项仍只有手工任务
            assertJobCount(bugUnconfirmed.path("id").asLong(), 0);
            assertJobCount(task.path("id").asLong(), 0);
            assertJobCount(terminal.path("id").asLong(), 0);
            assertJobCount(disabled.path("id").asLong(), 0);
            assertJobCount(risky.path("id").asLong(), 0);
            assertJobCount(historical.path("id").asLong(), 1);
            Map<String, Object> historicalRow = jobRow(historicalJobId);
            assertThat(historicalRow.get("status")).isEqualTo("CANCELED");
            assertThat(historicalRow.get("trigger_mode")).isEqualTo("MANUAL");
            assertThat(historicalRow.get("config_source")).isNull();
            assertThat(historicalRow.get("scheduled_start")).isEqualTo(Boolean.FALSE);

            // 工作项事件、评论与 JOB_CREATED 审计
            Map<String, Object> itemEvent = jdbcTemplate.queryForMap(
                    "SELECT new_value, actor_id FROM work_item_event "
                            + "WHERE item_id = ? AND field = 'ai_job_created' "
                            + "ORDER BY id DESC LIMIT 1", r1ItemId);
            assertThat(itemEvent.get("new_value")).isEqualTo("#" + r1JobId + " TESTING 定时触发");
            assertThat(((Number) itemEvent.get("actor_id")).longValue()).isEqualTo(ownerId);

            Map<String, Object> comment = jdbcTemplate.queryForMap(
                    "SELECT body, author_id FROM comment WHERE item_id = ? "
                            + "AND deleted_at IS NULL ORDER BY id DESC LIMIT 1", r1ItemId);
            assertThat(comment.get("body").toString())
                    .contains("🤖 AI 自动化｜", "定时调度", "Asia/Shanghai " + SLOT_TEXT,
                            "配置来源 CUSTOM", "改动类别：PAGE_ADJUST",
                            "分支 agent/" + r1Key);
            assertThat(((Number) comment.get("author_id")).longValue()).isEqualTo(ownerId);

            Map<String, Object> bugComment = jdbcTemplate.queryForMap(
                    "SELECT body FROM comment WHERE item_id = ? AND deleted_at IS NULL "
                            + "ORDER BY id DESC LIMIT 1", bugConfirmedItemId);
            assertThat(bugComment.get("body").toString())
                    .contains("定时调度", "配置来源 CUSTOM", "已确认修复不影响正常业务");

            Map<String, Object> createdEvent = jdbcTemplate.queryForMap(
                    "SELECT data::text AS data FROM ai_job_event WHERE job_id = ? "
                            + "AND event_type = 'JOB_CREATED' ORDER BY seq LIMIT 1", r1JobId);
            JsonNode createdData = readJson(createdEvent.get("data").toString());
            assertThat(createdData.path("triggerMode").asText()).isEqualTo("SCHEDULED");
            assertThat(createdData.path("configSource").asText()).isEqualTo("CUSTOM");
            assertThat(createdData.path("scheduledStart").asBoolean()).isTrue();
            assertThat(createdData.path("actorId").asLong()).isEqualTo(ownerId);
            assertThat(createdData.path("idempotencyKey").asText())
                    .isEqualTo("scheduled-start-" + r1ItemId);

            // 同槽位重复调用（模拟重启/多实例）不再扫描
            assertThat(scheduleService.runAt(SLOT)).isEqualTo(ScheduleWindowResult.ZERO);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_schedule_run WHERE project_id = ?",
                    Integer.class, projectId)).isEqualTo(1);

            // 下一次命中：已有任务的项不再自动启动
            ScheduleWindowResult next = scheduleService.runAt(NEXT_SLOT);
            assertThat(next).isEqualTo(new ScheduleWindowResult(1, 0, 3, 0));
            assertJobCount(r1ItemId, 1);
            assertJobCount(bugConfirmedItemId, 1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_schedule_run WHERE project_id = ?",
                    Integer.class, projectId)).isEqualTo(2);

            // 阶段完成后的 autoAdvance 继承定时触发方式与配置来源，仅首阶段 scheduled_start=true
            jdbcTemplate.update("UPDATE ai_job SET status = 'RUNNING', lease_owner = 'test-node', "
                    + "lease_expires_at = now() + interval '1 hour', started_at = now(), "
                    + "heartbeat_at = now() WHERE id = ?", r1JobId);
            ResponseEntity<String> completed = executorPost(
                    "/api/v1/ai/executor/jobs/" + r1JobId + "/complete",
                    Map.of("result", Map.of("passed", true, "passedCount", 3, "failedCount", 0),
                            "summary", "测试通过"));
            assertThat(completed.getStatusCode()).as(completed.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode completedData = body(completed).path("data");
            assertThat(completedData.path("status").asText()).isEqualTo("SUCCEEDED");
            long nextJobId = completedData.path("nextJobId").asLong();
            assertThat(nextJobId).isPositive();

            Map<String, Object> nextJob = jobRow(nextJobId);
            assertThat(nextJob.get("stage")).isEqualTo("ACCEPTANCE");
            assertThat(nextJob.get("status")).isEqualTo("QUEUED");
            assertThat(nextJob.get("trigger_mode")).isEqualTo("SCHEDULED");
            assertThat(nextJob.get("config_source")).isEqualTo("CUSTOM");
            assertThat(nextJob.get("scheduled_start")).isEqualTo(Boolean.FALSE);
            assertThat(((Number) nextJob.get("created_by")).longValue()).isEqualTo(ownerId);
            assertThat(nextJob.get("idempotency_key"))
                    .isEqualTo("auto-" + r1JobId + "-ACCEPTANCE");
            JsonNode nextPayload = readJson(nextJob.get("payload").toString());
            assertThat(nextPayload.path("stage").asText()).isEqualTo("ACCEPTANCE");
            assertThat(nextPayload.path("triggerType").asText()).isEqualTo("STAGE");
            assertThat(nextPayload.path("triggerMode").asText()).isEqualTo("SCHEDULED");
            assertThat(nextPayload.path("configSource").asText()).isEqualTo("CUSTOM");
            assertThat(nextPayload.path("scheduledStart").asBoolean()).isFalse();
            assertThat(nextPayload.path("scheduledSlot").asText()).isEqualTo(SLOT_TEXT);
            assertThat(nextPayload.path("cronExpression").asText()).isEqualTo(CUSTOM_CRON);
            assertThat(nextPayload.path("scheduleRunId").asLong()).isEqualTo(runId);
            assertThat(nextPayload.path("previousJobId").asLong()).isEqualTo(r1JobId);
        } finally {
            disableProject(admin, key);
            restoreGlobalDefaults(admin);
        }
    }

    @Test
    void globalInheritedCronUsesGlobalDefaultsAndConfigSource() {
        String admin = adminToken();
        String key = nextKey();
        try {
            restoreGlobalDefaults(admin);
            Map<String, Object> global = globalPayload(List.of("CODING", "TESTING"), true, true,
                    1, 7200, 2, defaultPrecheckRules(), true, GLOBAL_CRON, "TESTING",
                    "PAGE_ADJUST");
            ResponseEntity<String> globalSaved = putGlobalForced(admin, global);
            assertThat(globalSaved.getStatusCode()).as(globalSaved.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

            JsonNode project = createProject(admin, key);
            long projectId = project.path("id").asLong();
            long ownerId = jdbcTemplate.queryForObject(
                    "SELECT owner_id FROM project WHERE id = ?", Long.class, projectId);

            ResponseEntity<String> initial = getProjectConfig(admin, key);
            assertThat(initial.getStatusCode()).as(initial.getBody()).isEqualTo(HttpStatus.OK);
            Map<String, Object> inherit = new LinkedHashMap<>();
            inherit.put("configMode", "GLOBAL");
            inherit.put("enabled", true);
            inherit.put("precheckRules", defaultPrecheckRules());
            ResponseEntity<String> saved = putProjectConfig(key, inherit, admin,
                    initial.getHeaders().getETag());
            assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode savedData = body(saved).path("data");
            assertThat(savedData.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(savedData.path("effectiveSource").asText()).isEqualTo("GLOBAL");
            assertThat(savedData.path("cronEnabled").asBoolean()).isTrue();
            assertThat(savedData.path("cronExpression").asText()).isEqualTo(GLOBAL_CRON);
            assertThat(savedData.path("defaultStage").asText()).isEqualTo("TESTING");
            assertThat(savedData.path("defaultChangeCategory").asText()).isEqualTo("PAGE_ADJUST");

            JsonNode item = createRequirement(admin, key, "继承全局定时配置的需求");
            long itemId = item.path("id").asLong();
            String itemKey = item.path("itemKey").asText();

            ScheduleWindowResult result = scheduleService.runAt(GLOBAL_SLOT);
            assertThat(result).isEqualTo(new ScheduleWindowResult(1, 1, 0, 0));

            Map<String, Object> run = scheduleRunBySlot(projectId, GLOBAL_SLOT_TEXT);
            long runId = ((Number) run.get("id")).longValue();
            assertThat(run.get("status")).isEqualTo("COMPLETED");
            assertThat(run.get("config_source")).isEqualTo("GLOBAL");
            assertThat(run.get("cron_expression")).isEqualTo(GLOBAL_CRON);
            assertThat(run.get("slot_local")).isEqualTo("2026-01-18 04:53:19");
            assertThat(((Number) run.get("candidate_count")).intValue()).isEqualTo(1);
            assertThat(((Number) run.get("triggered_count")).intValue()).isEqualTo(1);
            assertThat(((Number) run.get("skipped_count")).intValue()).isEqualTo(0);
            assertThat(((Number) run.get("failed_count")).intValue()).isEqualTo(0);
            assertThat(run.get("error_message")).isNull();

            Map<String, Object> audit = latestScheduleAudit(projectId, runId);
            JsonNode auditData = readJson(audit.get("data").toString());
            assertThat(audit.get("message").toString()).contains("定时调度执行完成");
            assertThat(auditData.path("configSource").asText()).isEqualTo("GLOBAL");
            assertThat(auditData.path("scheduledSlot").asText()).isEqualTo(GLOBAL_SLOT_TEXT);
            assertThat(auditData.path("cronExpression").asText()).isEqualTo(GLOBAL_CRON);
            assertThat(auditData.path("candidateCount").asInt()).isEqualTo(1);
            assertThat(auditData.path("triggeredCount").asInt()).isEqualTo(1);

            Long jobId = jdbcTemplate.queryForObject(
                    "SELECT id FROM ai_job WHERE project_id = ? AND trigger_mode = 'SCHEDULED'",
                    Long.class, projectId);
            Map<String, Object> job = jobRow(jobId);
            assertThat(((Number) job.get("item_id")).longValue()).isEqualTo(itemId);
            assertThat(job.get("status")).isEqualTo("QUEUED");
            assertThat(job.get("stage")).isEqualTo("TESTING");
            assertThat(job.get("trigger_mode")).isEqualTo("SCHEDULED");
            assertThat(job.get("config_source")).isEqualTo("GLOBAL");
            assertThat(job.get("scheduled_start")).isEqualTo(Boolean.TRUE);
            assertThat(((Number) job.get("created_by")).longValue()).isEqualTo(ownerId);
            assertThat(job.get("idempotency_key")).isEqualTo("scheduled-start-" + itemId);
            JsonNode payload = readJson(job.get("payload").toString());
            assertThat(payload.path("stage").asText()).isEqualTo("TESTING");
            assertThat(payload.path("triggerType").asText()).isEqualTo("START");
            assertThat(payload.path("triggerMode").asText()).isEqualTo("SCHEDULED");
            assertThat(payload.path("configSource").asText()).isEqualTo("GLOBAL");
            assertThat(payload.path("scheduledStart").asBoolean()).isTrue();
            assertThat(payload.path("scheduledSlot").asText()).isEqualTo(GLOBAL_SLOT_TEXT);
            assertThat(payload.path("cronExpression").asText()).isEqualTo(GLOBAL_CRON);
            assertThat(payload.path("scheduleRunId").asLong()).isEqualTo(runId);
            assertThat(payload.path("changeCategory").asText()).isEqualTo("PAGE_ADJUST");
            assertThat(payload.path("bugSafeConfirmed").asBoolean()).isFalse();
            assertThat(payload.path("repositoryUrl").asText())
                    .isEqualTo("https://git.example.com/group/app.git");

            Map<String, Object> itemEvent = jdbcTemplate.queryForMap(
                    "SELECT new_value, actor_id FROM work_item_event "
                            + "WHERE item_id = ? AND field = 'ai_job_created' "
                            + "ORDER BY id DESC LIMIT 1", itemId);
            assertThat(itemEvent.get("new_value")).isEqualTo("#" + jobId + " TESTING 定时触发");
            assertThat(((Number) itemEvent.get("actor_id")).longValue()).isEqualTo(ownerId);

            Map<String, Object> comment = jdbcTemplate.queryForMap(
                    "SELECT body, author_id FROM comment WHERE item_id = ? "
                            + "AND deleted_at IS NULL ORDER BY id DESC LIMIT 1", itemId);
            assertThat(comment.get("body").toString())
                    .contains("定时调度", "配置来源 GLOBAL", "改动类别：PAGE_ADJUST",
                            "分支 agent/" + itemKey);
            assertThat(((Number) comment.get("author_id")).longValue()).isEqualTo(ownerId);

            Map<String, Object> createdEvent = jdbcTemplate.queryForMap(
                    "SELECT data::text AS data FROM ai_job_event WHERE job_id = ? "
                            + "AND event_type = 'JOB_CREATED' ORDER BY seq LIMIT 1", jobId);
            JsonNode createdData = readJson(createdEvent.get("data").toString());
            assertThat(createdData.path("triggerMode").asText()).isEqualTo("SCHEDULED");
            assertThat(createdData.path("configSource").asText()).isEqualTo("GLOBAL");
            assertThat(createdData.path("scheduledStart").asBoolean()).isTrue();
            assertThat(createdData.path("actorId").asLong()).isEqualTo(ownerId);
        } finally {
            disableProject(admin, key);
            restoreGlobalDefaults(admin);
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private ResponseEntity<String> getGlobal(String token) {
        return exchange("/api/v1/ai-config/global", HttpMethod.GET, emptyEntity(token));
    }

    private ResponseEntity<String> putGlobal(Object payload, String token, String etag) {
        return putWithIfMatch("/api/v1/ai-config/global", payload, token, etag);
    }

    private ResponseEntity<String> putGlobalForced(String token, Object payload) {
        ResponseEntity<String> get = getGlobal(token);
        assertThat(get.getStatusCode()).as(get.getBody()).isEqualTo(HttpStatus.OK);
        return putGlobal(payload, token, get.getHeaders().getETag());
    }

    private void restoreGlobalDefaults(String admin) {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("stages", allStages());
        defaults.put("autoAdvance", true);
        defaults.put("releaseRequireApproval", true);
        defaults.put("maxConcurrency", 1);
        defaults.put("stageTimeoutSeconds", 7200);
        defaults.put("maxRetries", 2);
        defaults.put("precheckRules", defaultPrecheckRules());
        defaults.put("cronEnabled", false);
        defaults.put("cronExpression", "0 0 2 * * *");
        defaults.put("defaultStage", "CODING");
        defaults.put("defaultChangeCategory", "NEW_FEATURE_LOW_RISK");
        ResponseEntity<String> response = putGlobalForced(admin, defaults);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private static Map<String, Object> globalPayload(List<String> stages, boolean autoAdvance,
            boolean releaseRequireApproval, int maxConcurrency, int stageTimeoutSeconds,
            int maxRetries, Object precheckRules, boolean cronEnabled, String cronExpression,
            String defaultStage, String defaultChangeCategory) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stages", stages);
        payload.put("autoAdvance", autoAdvance);
        payload.put("releaseRequireApproval", releaseRequireApproval);
        payload.put("maxConcurrency", maxConcurrency);
        payload.put("stageTimeoutSeconds", stageTimeoutSeconds);
        payload.put("maxRetries", maxRetries);
        payload.put("precheckRules", precheckRules);
        payload.put("cronEnabled", cronEnabled);
        payload.put("cronExpression", cronExpression);
        payload.put("defaultStage", defaultStage);
        payload.put("defaultChangeCategory", defaultChangeCategory);
        return payload;
    }

    private static Map<String, Object> customProjectPayload() {
        return projectPayload(true, List.of("CODING", "TESTING", "ACCEPTANCE"), true, true, 1,
                7200, 2, defaultPrecheckRules(), "CUSTOM", true, CUSTOM_CRON, "TESTING",
                "PAGE_ADJUST");
    }

    private static Map<String, Object> projectPayload(boolean enabled, List<String> stages,
            boolean autoAdvance, boolean releaseRequireApproval, int maxConcurrency,
            int stageTimeoutSeconds, int maxRetries, Object precheckRules, String configMode,
            boolean cronEnabled, String cronExpression, String defaultStage,
            String defaultChangeCategory) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", enabled);
        payload.put("stages", stages);
        payload.put("autoAdvance", autoAdvance);
        payload.put("releaseRequireApproval", releaseRequireApproval);
        payload.put("maxConcurrency", maxConcurrency);
        payload.put("stageTimeoutSeconds", stageTimeoutSeconds);
        payload.put("maxRetries", maxRetries);
        payload.put("precheckRules", precheckRules);
        payload.put("configMode", configMode);
        payload.put("cronEnabled", cronEnabled);
        payload.put("cronExpression", cronExpression);
        payload.put("defaultStage", defaultStage);
        payload.put("defaultChangeCategory", defaultChangeCategory);
        return payload;
    }

    private ResponseEntity<String> getProjectConfig(String token, String key) {
        return exchange("/api/v1/projects/" + key + "/ai-config", HttpMethod.GET,
                emptyEntity(token));
    }

    private ResponseEntity<String> putProjectConfig(String token, String key,
            Object payload) {
        ResponseEntity<String> get = getProjectConfig(token, key);
        assertThat(get.getStatusCode()).as(get.getBody()).isEqualTo(HttpStatus.OK);
        return putProjectConfig(key, payload, token, get.getHeaders().getETag());
    }

    private ResponseEntity<String> putProjectConfig(String key, Object payload, String token,
            String etag) {
        return putWithIfMatch("/api/v1/projects/" + key + "/ai-config", payload, token, etag);
    }

    private ResponseEntity<String> getItemConfig(String token, String itemKey) {
        return exchange("/api/v1/work-items/" + itemKey + "/ai-config", HttpMethod.GET,
                emptyEntity(token));
    }

    private ResponseEntity<String> putItemConfig(String token, String itemKey, Object payload,
            String etag) {
        return putWithIfMatch("/api/v1/work-items/" + itemKey + "/ai-config", payload, token,
                etag);
    }

    private void disableProject(String admin, String key) {
        try {
            ResponseEntity<String> get = getProjectConfig(admin, key);
            if (get.getStatusCode().is2xxSuccessful()) {
                putProjectConfig(key, Map.of("enabled", false, "cronEnabled", false), admin,
                        get.getHeaders().getETag());
            }
        } catch (Exception ignored) {
            // 清理尽力而为，不覆盖原始失败
        }
    }

    private Map<String, Object> scheduleRunBySlot(long projectId, String slotText) {
        return jdbcTemplate.queryForMap(
                "SELECT id, status, config_source, cron_expression, "
                        + "to_char(scheduled_slot AT TIME ZONE 'Asia/Shanghai', "
                        + "'YYYY-MM-DD HH24:MI:SS') AS slot_local, "
                        + "candidate_count, triggered_count, skipped_count, failed_count, "
                        + "error_message, finished_at FROM ai_schedule_run "
                        + "WHERE project_id = ? AND scheduled_slot = ?::timestamptz",
                projectId, slotText);
    }

    private Map<String, Object> latestScheduleAudit(long projectId, long runId) {
        return jdbcTemplate.queryForMap(
                "SELECT message, data::text AS data FROM ai_job_event "
                        + "WHERE project_id = ? AND event_type = 'SCHEDULE_RUN' "
                        + "AND data->>'runId' = ? ORDER BY id DESC LIMIT 1",
                projectId, String.valueOf(runId));
    }

    private Map<String, Object> jobRow(long jobId) {
        return jdbcTemplate.queryForMap(
                "SELECT id, item_id, stage, status, trigger_mode, config_source, "
                        + "scheduled_start, created_by, idempotency_key, payload::text AS payload "
                        + "FROM ai_job WHERE id = ?", jobId);
    }

    private void assertJobCount(long itemId, int expected) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ai_job WHERE item_id = ?", Integer.class, itemId);
        assertThat(count).as("jobs for item %s", itemId).isEqualTo(expected);
    }

    private JsonNode readJson(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
