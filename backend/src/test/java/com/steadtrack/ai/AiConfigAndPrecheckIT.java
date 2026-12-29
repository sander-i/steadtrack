package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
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
 * STEADTRACK-31 集成测试：AI 配置 ETag/权限、需求级覆盖、预检规则与变更失效、
 * 触发幂等/活动冲突/前置条件、审计与通知（§5/§8.4/§9/§12）。
 */
class AiConfigAndPrecheckIT extends AiTestSupport {

    @Test
    void projectConfigUsesEtagAndEnforcesManagePermission() {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);

        ResponseEntity<String> initial = exchange("/api/v1/projects/" + key + "/ai-config",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(initial.getStatusCode()).as(initial.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode initialData = body(initial).path("data");
        assertThat(initialData.path("featureEnabled").asBoolean()).isTrue();
        assertThat(initialData.path("enabled").asBoolean()).isFalse();
        assertThat(initialData.path("projectKey").asText()).isEqualTo(key);
        assertThat(initialData.path("maxRetries").asInt()).isEqualTo(2);
        assertThat(initialData.path("releaseRequireApproval").asBoolean()).isTrue();
        assertThat(initial.getHeaders().getETag())
                .isEqualTo("\"" + initialData.path("version").asLong() + "\"");

        String initialEtag = initial.getHeaders().getETag();
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("enabled", true);
        update.put("stages", allStages());
        update.put("autoAdvance", true);
        update.put("releaseRequireApproval", true);
        update.put("maxConcurrency", 1);
        update.put("stageTimeoutSeconds", 7200);
        update.put("maxRetries", 2);
        update.put("precheckRules", defaultPrecheckRules());

        ResponseEntity<String> updated = putWithIfMatch(
                "/api/v1/projects/" + key + "/ai-config", update, admin, initialEtag);
        assertThat(updated.getStatusCode()).as(updated.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode updatedData = body(updated).path("data");
        assertThat(updatedData.path("enabled").asBoolean()).isTrue();
        assertThat(updatedData.path("version").asLong())
                .isEqualTo(initialData.path("version").asLong() + 1);
        assertThat(updatedData.path("precheckRules").path("repositoryUrl").asText())
                .isEqualTo("https://git.example.com/group/app.git");
        assertThat(updatedData.path("stages")).hasSize(3);
        assertThat(updated.getHeaders().getETag())
                .isEqualTo("\"" + updatedData.path("version").asLong() + "\"");
        assertThat(updatedData.path("recentChanges").isArray()).isTrue();
        assertThat(updatedData.path("recentChanges")).isNotEmpty();

        // 旧 ETag 更新 → 409 7010，配置不被覆盖
        ResponseEntity<String> conflict = putWithIfMatch(
                "/api/v1/projects/" + key + "/ai-config",
                Map.of("enabled", false), admin, initialEtag);
        assertThat(conflict.getStatusCode()).as(conflict.getBody())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(conflict).path("code").asInt()).isEqualTo(7010);

        // 普通成员：不能读写项目配置、不能预检/触发，但可只读需求级配置
        String username = memberUsername();
        long memberId = createUser(username);
        invite(admin, key, memberId, "MEMBER");
        String member = loginAccessToken(username, MEMBER_PASSWORD);

        ResponseEntity<String> memberGet = exchange("/api/v1/projects/" + key + "/ai-config",
                HttpMethod.GET, emptyEntity(member));
        assertThat(memberGet.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberGet).path("code").asInt()).isEqualTo(7005);

        ResponseEntity<String> memberPut = putWithIfMatch(
                "/api/v1/projects/" + key + "/ai-config", Map.of("enabled", false), member,
                updated.getHeaders().getETag());
        assertThat(memberPut.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberPut).path("code").asInt()).isEqualTo(7005);

        JsonNode item = createRequirement(admin, key, "新增客户列表排序字段");
        String itemKey = item.path("itemKey").asText();

        ResponseEntity<String> memberPrecheck = precheck(member, itemKey,
                Map.of("changeCategory", "ADD_FIELD"));
        assertThat(memberPrecheck.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberPrecheck).path("code").asInt()).isEqualTo(7005);

        ResponseEntity<String> memberTrigger = trigger(member, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
        assertThat(memberTrigger.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberTrigger).path("code").asInt()).isEqualTo(7005);

        ResponseEntity<String> memberItemConfig = exchange(
                "/api/v1/work-items/" + itemKey + "/ai-config", HttpMethod.GET,
                emptyEntity(member));
        assertThat(memberItemConfig.getStatusCode()).as(memberItemConfig.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode memberItemData = body(memberItemConfig).path("data");
        assertThat(memberItemData.path("canManage").asBoolean()).isFalse();
        assertThat(memberItemData.path("featureEnabled").asBoolean()).isTrue();

        ResponseEntity<String> memberItemPut = putWithIfMatch(
                "/api/v1/work-items/" + itemKey + "/ai-config",
                Map.of("enabled", false), member, memberItemConfig.getHeaders().getETag());
        assertThat(memberItemPut.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberItemPut).path("code").asInt()).isEqualTo(7005);
    }

    @Test
    void precheckPassesBlocksAndInvalidatesOnItemChange() {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);
        configureProject(admin, key, true, allStages(), true, true, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        // 低风险合规需求 → PASS
        JsonNode item = createRequirement(admin, key, "新增客户列表排序字段");
        String itemKey = item.path("itemKey").asText();
        ResponseEntity<String> passResponse = precheck(admin, itemKey,
                Map.of("changeCategory", "ADD_FIELD"));
        assertThat(passResponse.getStatusCode()).as(passResponse.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode pass = body(passResponse).path("data");
        assertThat(pass.path("result").asText()).isEqualTo("PASS");
        assertThat(pass.path("ruleVersion").asText()).isNotBlank();
        assertThat(pass.path("stage").asText()).isEqualTo("CODING");
        assertThat(pass.path("stale").asBoolean()).isFalse();
        assertThat(blockKeys(pass.path("checks"))).isEmpty();

        // 缺改动类别 → BLOCK
        JsonNode missingCategory = body(precheck(admin, itemKey, Map.of())).path("data");
        assertThat(missingCategory.path("result").asText()).isEqualTo("BLOCK");
        assertThat(blockKeys(missingCategory.path("checks"))).contains("change_category");

        // 高风险关键词 → BLOCK high_risk
        JsonNode risky = createRequirement(admin, key, "调整登录鉴权逻辑");
        JsonNode riskyPrecheck = body(precheck(admin, risky.path("itemKey").asText(),
                Map.of("changeCategory", "ADD_FIELD"))).path("data");
        assertThat(riskyPrecheck.path("result").asText()).isEqualTo("BLOCK");
        assertThat(blockKeys(riskyPrecheck.path("checks"))).contains("high_risk");

        // 跨项目 → BLOCK cross_project
        JsonNode cross = createRequirement(admin, key, "对接跨项目接口");
        JsonNode crossPrecheck = body(precheck(admin, cross.path("itemKey").asText(),
                Map.of("changeCategory", "ADD_FIELD"))).path("data");
        assertThat(blockKeys(crossPrecheck.path("checks"))).contains("cross_project");

        // BUG 未确认安全 → BLOCK change_category；确认后 PASS
        JsonNode bug = createBug(admin, key, "列表排序错乱");
        String bugKey = bug.path("itemKey").asText();
        JsonNode unconfirmed = body(precheck(admin, bugKey,
                Map.of("bugSafeConfirmed", false))).path("data");
        assertThat(unconfirmed.path("result").asText()).isEqualTo("BLOCK");
        assertThat(blockKeys(unconfirmed.path("checks"))).contains("change_category");
        JsonNode confirmed = body(precheck(admin, bugKey,
                Map.of("bugSafeConfirmed", true))).path("data");
        assertThat(confirmed.path("result").asText()).isEqualTo("PASS");

        // 需求内容变更后，历史预检标 stale（需求级配置 latestPrecheck）
        JsonNode latestPass = body(precheck(admin, itemKey,
                Map.of("changeCategory", "ADD_FIELD"))).path("data");
        assertThat(latestPass.path("result").asText()).isEqualTo("PASS");
        ResponseEntity<String> patch = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.PATCH, entityWithIfMatch(Map.of("title", "新增客户列表排序字段（二期）"),
                admin, "\"0\""));
        assertThat(patch.getStatusCode()).as(patch.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> itemConfig = exchange("/api/v1/work-items/" + itemKey + "/ai-config",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(itemConfig.getStatusCode()).as(itemConfig.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode latest = body(itemConfig).path("data").path("latestPrecheck");
        assertThat(latest.path("result").asText()).isEqualTo("PASS");
        assertThat(latest.path("stale").asBoolean()).isTrue();

        // 需求级关闭 → 预检 BLOCK item_enabled
        String etag = itemConfig.getHeaders().getETag();
        Map<String, Object> override = new LinkedHashMap<>();
        override.put("enabled", false);
        override.put("reason", "暂缓自动化");
        ResponseEntity<String> overridden = putWithIfMatch(
                "/api/v1/work-items/" + itemKey + "/ai-config", override, admin, etag);
        assertThat(overridden.getStatusCode()).as(overridden.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode overrideData = body(overridden).path("data");
        assertThat(overrideData.path("version").asLong()).isEqualTo(1L);
        assertThat(overrideData.path("effective").path("enabled").asBoolean()).isFalse();
        assertThat(overrideData.path("itemOverride").path("reason").asText())
                .isEqualTo("暂缓自动化");

        JsonNode disabledPrecheck = body(precheck(admin, itemKey,
                Map.of("changeCategory", "ADD_FIELD"))).path("data");
        assertThat(disabledPrecheck.path("result").asText()).isEqualTo("BLOCK");
        assertThat(blockKeys(disabledPrecheck.path("checks"))).contains("item_enabled");

        // TASK 类型不支持需求级配置
        JsonNode task = createTask(admin, key, "普通任务");
        String taskKey = task.path("itemKey").asText();
        ResponseEntity<String> taskConfig = exchange("/api/v1/work-items/" + taskKey + "/ai-config",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(taskConfig.getStatusCode()).as(taskConfig.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> taskPut = putWithIfMatch(
                "/api/v1/work-items/" + taskKey + "/ai-config",
                Map.of("enabled", true), admin, taskConfig.getHeaders().getETag());
        assertThat(taskPut.getStatusCode()).as(taskPut.getBody())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(taskPut).path("code").asInt()).isEqualTo(7003);
    }

    @Test
    void triggerIsIdempotentRejectsActiveAndBlockedAndEnforcesPrerequisites() {
        String admin = adminToken();
        String key = nextKey();
        createProject(admin, key);
        configureProject(admin, key, true, allStages(), true, false, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        // 提前加一名 ADMIN 成员，验证通知收件人
        String username = memberUsername();
        long memberId = createUser(username);
        invite(admin, key, memberId, "ADMIN");

        JsonNode item = createRequirement(admin, key, "新增客户列表排序字段");
        String itemKey = item.path("itemKey").asText();
        long itemId = item.path("id").asLong();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stage", "CODING");
        body.put("changeCategory", "ADD_FIELD");
        body.put("idempotencyKey", "idem-" + key);
        ResponseEntity<String> first = trigger(admin, itemKey, body);
        assertThat(first.getStatusCode()).as(first.getBody())
                .isEqualTo(HttpStatus.CREATED);
        JsonNode firstJob = body(first).path("data");
        long jobId = firstJob.path("id").asLong();
        assertThat(firstJob.path("status").asText()).isEqualTo("QUEUED");
        assertThat(firstJob.path("stage").asText()).isEqualTo("CODING");
        assertThat(firstJob.path("idempotencyKey").asText()).isEqualTo("idem-" + key);
        assertThat(firstJob.path("active").asBoolean()).isTrue();
        assertThat(firstJob.path("attempt").asInt()).isEqualTo(1);

        // 同幂等键重放 → 返回同一任务，不重复创建
        ResponseEntity<String> replay = trigger(admin, itemKey, body);
        assertThat(replay.getStatusCode()).as(replay.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(body(replay).path("data").path("id").asLong()).isEqualTo(jobId);

        // 不同幂等键但已有活动任务 → 409 7004
        ResponseEntity<String> active = trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD",
                        "idempotencyKey", "other-" + key));
        assertThat(active.getStatusCode()).as(active.getBody())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(active).path("code").asInt()).isEqualTo(7004);

        // 列表与详情
        ResponseEntity<String> list = exchange(
                "/api/v1/work-items/" + itemKey + "/ai-jobs?page=1&size=20", HttpMethod.GET,
                emptyEntity(admin));
        assertThat(list.getStatusCode()).as(list.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(list).path("data").path("total").asLong()).isEqualTo(1L);
        ResponseEntity<String> detail = exchange("/api/v1/ai-jobs/" + jobId, HttpMethod.GET,
                emptyEntity(admin));
        assertThat(detail.getStatusCode()).as(detail.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(detail).path("data").path("events").size()).isGreaterThanOrEqualTo(1);

        // 预检阻断的触发 → 409 7002 + 预检明细
        JsonNode risky = createRequirement(admin, key, "调整登录鉴权逻辑");
        ResponseEntity<String> blocked = trigger(admin, risky.path("itemKey").asText(),
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
        assertThat(blocked.getStatusCode()).as(blocked.getBody())
                .isEqualTo(HttpStatus.CONFLICT);
        JsonNode blockedBody = body(blocked);
        assertThat(blockedBody.path("code").asInt()).isEqualTo(7002);
        assertThat(blockedBody.path("data").path("result").asText()).isEqualTo("BLOCK");
        assertThat(blockedBody.path("data").path("checks").isArray()).isTrue();

        // 前置阶段未完成直接触发 TESTING → 409 7003；skipPrerequisites 可放行
        JsonNode second = createRequirement(admin, key, "新增列表导出按钮");
        String secondKey = second.path("itemKey").asText();
        ResponseEntity<String> prereq = trigger(admin, secondKey,
                Map.of("stage", "TESTING", "changeCategory", "ADD_FIELD"));
        assertThat(prereq.getStatusCode()).as(prereq.getBody())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(prereq).path("code").asInt()).isEqualTo(7003);

        ResponseEntity<String> skip = trigger(admin, secondKey,
                Map.of("stage", "TESTING", "changeCategory", "ADD_FIELD",
                        "skipPrerequisites", true));
        assertThat(skip.getStatusCode()).as(skip.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(body(skip).path("data").path("stage").asText()).isEqualTo("TESTING");

        // 审计、评论与通知
        Integer events = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_item_event WHERE item_id = ? AND field = 'ai_job_created'",
                Integer.class, itemId);
        assertThat(events).isNotNull().isGreaterThanOrEqualTo(1);
        Integer comments = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM comment WHERE item_id = ? AND body LIKE '🤖 AI 自动化｜%'",
                Integer.class, itemId);
        assertThat(comments).isNotNull().isGreaterThanOrEqualTo(1);
        Integer notifications = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE user_id = ? AND type = 'AI_AUTOMATION'",
                Integer.class, memberId);
        assertThat(notifications).isNotNull().isGreaterThanOrEqualTo(1);
        cleanupStaleAiJobs();
    }
}
