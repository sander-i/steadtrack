package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-34 集成测试：全局配置权限/ETag/审计/校验、项目配置继承与自定义切换、
 * 旧客户端兼容、项目自定义触发频率一览与 BUG 安全确认持久化。
 */
class AiGlobalAndProjectConfigIT extends AiTestSupport {

    @Test
    void globalConfigReadUpdateEtagAuditValidationAndCronOverview() {
        String admin = adminToken();
        String p1Key = nextKey();
        String p2Key = nextKey();
        try {
            restoreGlobalDefaults(admin);
            ResponseEntity<String> initial = getGlobal(admin);
            assertThat(initial.getStatusCode()).as(initial.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode initialData = body(initial).path("data");
            long initialVersion = initialData.path("version").asLong();
            String initialEtag = initial.getHeaders().getETag();

            assertThat(initialData.path("featureEnabled").asBoolean()).isTrue();
            assertThat(initialData.path("editable").asBoolean()).isTrue();
            assertThat(initialData.path("stages")).hasSize(3);
            assertThat(initialData.path("autoAdvance").asBoolean()).isTrue();
            assertThat(initialData.path("releaseRequireApproval").asBoolean()).isTrue();
            assertThat(initialData.path("maxConcurrency").asInt()).isEqualTo(1);
            assertThat(initialData.path("stageTimeoutSeconds").asInt()).isEqualTo(7200);
            assertThat(initialData.path("maxRetries").asInt()).isEqualTo(2);
            assertThat(initialData.path("cronEnabled").asBoolean()).isFalse();
            assertThat(initialData.path("cronExpression").asText()).isEqualTo("0 0 2 * * *");
            assertThat(initialData.path("defaultStage").asText()).isEqualTo("CODING");
            assertThat(initialData.path("defaultChangeCategory").asText())
                    .isEqualTo("NEW_FEATURE_LOW_RISK");
            assertThat(initialData.path("projectCronSettings").isArray()).isTrue();

            JsonNode executorConfig = initialData.path("executorConfig");
            assertThat(executorConfig.path("mode").asText()).isEqualTo("REMOTE_AGENT");
            assertThat(executorConfig.path("defaultNodeName").asText()).isEqualTo("test-node");
            assertThat(executorConfig.path("serviceTokenConfigured").asBoolean()).isTrue();
            assertThat(executorConfig.path("configuredNodeCount").asInt()).isEqualTo(1);
            assertThat(executorConfig.path("leaseSeconds").asInt()).isEqualTo(60);
            assertThat(executorConfig.path("heartbeatIntervalSeconds").asInt()).isEqualTo(15);
            assertThat(executorConfig.path("executorHeartbeatTimeoutSeconds").asInt())
                    .isEqualTo(45);
            assertThat(executorConfig.path("pollIntervalMs").asLong()).isEqualTo(3600000L);
            assertThat(executorConfig.path("maxGlobalConcurrency").asInt()).isEqualTo(10);
            assertThat(executorConfig.path("scheduleEnabled").asBoolean()).isTrue();
            assertThat(executorConfig.path("scheduleTickMs").asLong()).isEqualTo(3600000L);
            assertThat(executorConfig.path("scheduleMaxSlotsPerProject").asInt()).isEqualTo(10);
            assertThat(executorConfig.path("localMock").asBoolean()).isFalse();

            JsonNode executorNodes = initialData.path("executorNodes");
            assertThat(executorNodes.isArray()).isTrue();
            int onlineNodes = 0;
            int activeJobs = 0;
            for (JsonNode node : executorNodes) {
                if (node.path("online").asBoolean()) {
                    onlineNodes++;
                }
                activeJobs += node.path("activeJobs").asInt();
            }
            JsonNode agentPoolSummary = initialData.path("agentPoolSummary");
            assertThat(agentPoolSummary.path("total").asInt()).isEqualTo(executorNodes.size());
            assertThat(agentPoolSummary.path("online").asInt()).isEqualTo(onlineNodes);
            assertThat(agentPoolSummary.path("offline").asInt())
                    .isEqualTo(executorNodes.size() - onlineNodes);
            assertThat(agentPoolSummary.path("activeJobs").asInt()).isEqualTo(activeJobs);
            assertThat(initial.getBody()).doesNotContain(EXECUTOR_TOKEN)
                    .doesNotContain("token_hash")
                    .doesNotContain("tokenHash");

            JsonNode p1 = createProject(admin, p1Key);
            createProject(admin, p2Key);
            String username = memberUsername();
            long memberId = createUser(username);
            invite(admin, p1Key, memberId, "MEMBER");
            String member = loginAccessToken(username, MEMBER_PASSWORD);

            ResponseEntity<String> memberGlobal = getGlobal(member);
            assertThat(memberGlobal.getStatusCode()).as(memberGlobal.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode memberData = body(memberGlobal).path("data");
            assertThat(memberData.path("editable").asBoolean()).isFalse();
            JsonNode memberP1 = findCronSetting(memberData.path("projectCronSettings"), p1Key);
            assertThat(memberP1).isNotNull();
            assertThat(findCronSetting(memberData.path("projectCronSettings"), p2Key)).isNull();
            assertThat(memberP1.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(memberP1.path("effectiveSource").asText()).isEqualTo("GLOBAL");
            assertThat(memberP1.path("enabled").asBoolean()).isFalse();
            assertThat(memberP1.path("cronEnabled").asBoolean()).isFalse();
            assertThat(memberP1.path("cronExpression").asText()).isEqualTo("0 0 2 * * *");
            assertThat(memberP1.path("cronDescription").asText()).isEqualTo("每天 02:00:00");

            JsonNode adminView = body(getGlobal(admin)).path("data");
            assertThat(findCronSetting(adminView.path("projectCronSettings"), p1Key)).isNotNull();
            assertThat(findCronSetting(adminView.path("projectCronSettings"), p2Key)).isNotNull();

            ResponseEntity<String> denied = putGlobal(Map.of("maxRetries", 3), member,
                    memberGlobal.getHeaders().getETag());
            assertThat(denied.getStatusCode()).as(denied.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(denied).path("code").asInt()).isEqualTo(7005);

            // 过期 ETag → 409 7010，配置不落库
            ResponseEntity<String> stale = putGlobal(Map.of("maxRetries", 5), admin,
                    "\"" + (initialVersion + 1) + "\"");
            assertThat(stale.getStatusCode()).as(stale.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(stale).path("code").asInt()).isEqualTo(7010);
            assertThat(body(getGlobal(admin)).path("data").path("version").asLong())
                    .isEqualTo(initialVersion);

            // 校验：6 段 Cron、默认阶段/类别合法性、数值范围
            assertBadRequest(admin, initialEtag,
                    globalPayload(null, null, null, null, null, null, null, true,
                            "0 2 * * *", null, null));
            assertBadRequest(admin, initialEtag,
                    globalPayload(List.of("CODING", "TESTING"), null, null, null, null, null,
                            null, null, null, "RELEASE", null));
            Map<String, Object> restrictedRules = defaultPrecheckRules();
            restrictedRules.put("allowedChangeCategories", List.of("PAGE_ADJUST"));
            assertBadRequest(admin, initialEtag,
                    globalPayload(null, null, null, null, null, null, restrictedRules, null,
                            null, null, "ADD_FIELD"));
            assertBadRequest(admin, initialEtag,
                    globalPayload(null, null, null, 0, null, null, null, null, null, null,
                            null));
            assertBadRequest(admin, initialEtag,
                    globalPayload(null, null, null, null, 30, null, null, null, null, null,
                            null));
            assertBadRequest(admin, initialEtag,
                    globalPayload(null, null, null, null, null, 11, null, null, null, null,
                            null));
            assertThat(body(getGlobal(admin)).path("data").path("version").asLong())
                    .isEqualTo(initialVersion);

            // 合法保存：全局共享规则落库并剥离仓库映射
            Map<String, Object> rules = defaultPrecheckRules();
            rules.put("allowedTypes", List.of("REQUIREMENT"));
            rules.put("estimateThresholdHours", 8);
            rules.put("childThreshold", 3);
            rules.put("highRiskKeywords", List.of("登录"));
            rules.put("allowedChangeCategories", List.of("PAGE_ADJUST"));
            Map<String, Object> update = globalPayload(List.of("CODING", "TESTING"), false,
                    false, 3, 1800, 4, rules, true, "30 15 9 * * 1", "TESTING",
                    "PAGE_ADJUST");
            ResponseEntity<String> saved = putGlobal(update, admin, initialEtag);
            assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode savedData = body(saved).path("data");
            long newVersion = savedData.path("version").asLong();
            assertThat(newVersion).isEqualTo(initialVersion + 1);
            assertThat(saved.getHeaders().getETag()).isEqualTo("\"" + newVersion + "\"");
            assertThat(savedData.path("stages")).hasSize(2);
            assertThat(savedData.path("stages").get(0).asText()).isEqualTo("CODING");
            assertThat(savedData.path("autoAdvance").asBoolean()).isFalse();
            assertThat(savedData.path("releaseRequireApproval").asBoolean()).isFalse();
            assertThat(savedData.path("maxConcurrency").asInt()).isEqualTo(3);
            assertThat(savedData.path("stageTimeoutSeconds").asInt()).isEqualTo(1800);
            assertThat(savedData.path("maxRetries").asInt()).isEqualTo(4);
            assertThat(savedData.path("cronEnabled").asBoolean()).isTrue();
            assertThat(savedData.path("cronExpression").asText()).isEqualTo("30 15 9 * * 1");
            assertThat(savedData.path("defaultStage").asText()).isEqualTo("TESTING");
            assertThat(savedData.path("defaultChangeCategory").asText()).isEqualTo("PAGE_ADJUST");
            assertThat(savedData.path("precheckRules").path("repositoryUrl").asText()).isEmpty();
            assertThat(savedData.path("precheckRules").path("gitlabProjectId").asText())
                    .isEmpty();
            assertThat(savedData.path("precheckRules").path("previewUrlTemplate").asText())
                    .isEmpty();
            assertThat(savedData.path("updatedAt").asText()).isNotBlank();
            assertThat(savedData.path("executorConfig").path("mode").asText())
                    .isEqualTo("REMOTE_AGENT");
            assertThat(savedData.path("executorNodes").isArray()).isTrue();
            assertThat(savedData.path("agentPoolSummary").path("total").asInt())
                    .isEqualTo(savedData.path("executorNodes").size());
            assertThat(saved.getBody()).doesNotContain(EXECUTOR_TOKEN)
                    .doesNotContain("token_hash")
                    .doesNotContain("tokenHash");

            Integer auditCount = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE event_type = 'GLOBAL_CONFIG_UPDATED' "
                            + "AND job_id IS NULL AND project_id IS NULL "
                            + "AND data->>'version' = ? AND data->'config'->>'cronExpression' = ?",
                    Integer.class, String.valueOf(newVersion), "30 15 9 * * 1");
            assertThat(auditCount).isNotNull().isGreaterThanOrEqualTo(1);

            // 全局页实时反映继承项目的最新 Cron 描述
            ResponseEntity<String> inheritedView = getGlobal(admin);
            JsonNode inheritedP1 = findCronSetting(
                    body(inheritedView).path("data").path("projectCronSettings"), p1Key);
            assertThat(inheritedP1).isNotNull();
            assertThat(inheritedP1.path("cronEnabled").asBoolean()).isTrue();
            assertThat(inheritedP1.path("cronExpression").asText()).isEqualTo("30 15 9 * * 1");
            assertThat(inheritedP1.path("cronDescription").asText()).isEqualTo("每周一 09:15:30");

            // 项目改为自定义 Cron 后，管理员与成员的一览实时变化
            ResponseEntity<String> p1Config = getProjectConfig(admin, p1Key);
            long p1Version = body(p1Config).path("data").path("version").asLong();
            Map<String, Object> custom = projectPayload(true, allStages(), true, true, 1, 7200,
                    2, defaultPrecheckRules(), "CUSTOM", true, "0 0 3 * * *", "CODING",
                    "NEW_FEATURE_LOW_RISK");
            ResponseEntity<String> p1Saved = putProjectConfig(p1Key, custom, admin,
                    "\"" + p1Version + "\"");
            assertThat(p1Saved.getStatusCode()).as(p1Saved.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode customView = findCronSetting(
                    body(getGlobal(admin)).path("data").path("projectCronSettings"), p1Key);
            assertThat(customView.path("configMode").asText()).isEqualTo("CUSTOM");
            assertThat(customView.path("effectiveSource").asText()).isEqualTo("CUSTOM");
            assertThat(customView.path("enabled").asBoolean()).isTrue();
            assertThat(customView.path("cronEnabled").asBoolean()).isTrue();
            assertThat(customView.path("cronExpression").asText()).isEqualTo("0 0 3 * * *");
            assertThat(customView.path("cronDescription").asText()).isEqualTo("每天 03:00:00");
            assertThat(customView.path("updatedAt").asText()).isNotBlank();

            // 修改表达式后，全局页立即返回新描述（实时查库）
            long p1Current = body(getProjectConfig(admin, p1Key)).path("data").path("version")
                    .asLong();
            ResponseEntity<String> p1Updated = putProjectConfig(p1Key,
                    Map.of("cronExpression", "*/10 * * * * *"), admin, "\"" + p1Current + "\"");
            assertThat(p1Updated.getStatusCode()).as(p1Updated.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode updatedView = findCronSetting(
                    body(getGlobal(member)).path("data").path("projectCronSettings"), p1Key);
            assertThat(updatedView.path("cronDescription").asText()).isEqualTo("每 10 秒");

            // 关闭项目 Cron 后一览同步为关闭
            long p1Latest = body(getProjectConfig(admin, p1Key)).path("data").path("version")
                    .asLong();
            ResponseEntity<String> disabled = putProjectConfig(p1Key, Map.of("cronEnabled", false),
                    admin, "\"" + p1Latest + "\"");
            assertThat(disabled.getStatusCode()).as(disabled.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode disabledView = findCronSetting(
                    body(getGlobal(admin)).path("data").path("projectCronSettings"), p1Key);
            assertThat(disabledView.path("cronEnabled").asBoolean()).isFalse();
            assertThat(disabledView.path("cronExpression").asText())
                    .isEqualTo("*/10 * * * * *");
            assertThat(p1.path("key").asText()).isEqualTo(p1Key);
        } finally {
            restoreGlobalDefaults(admin);
        }
    }

    @Test
    void projectConfigInheritanceCustomSwitchingCompatValidationAndBugConfirmation() {
        String admin = adminToken();
        String key = nextKey();
        String legacyKey = nextKey();
        try {
            restoreGlobalDefaults(admin);
            Map<String, Object> globalRules = defaultPrecheckRules();
            globalRules.put("allowedTypes", List.of("REQUIREMENT"));
            globalRules.put("highRiskKeywords", List.of("登录"));
            globalRules.put("allowedChangeCategories", List.of("PAGE_ADJUST"));
            Map<String, Object> globalUpdate = globalPayload(List.of("CODING", "TESTING"), false,
                    false, 3, 1800, 4, globalRules, true, "30 15 9 * * 1", "TESTING",
                    "PAGE_ADJUST");
            ResponseEntity<String> globalSaved = putGlobalForced(admin, globalUpdate);
            assertThat(globalSaved.getStatusCode()).as(globalSaved.getBody())
                    .isEqualTo(HttpStatus.OK);

            createProject(admin, key);

            // 无配置行 → 默认继承 GLOBAL；生效值来自全局共享配置
            ResponseEntity<String> initial = getProjectConfig(admin, key);
            assertThat(initial.getStatusCode()).as(initial.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode initialData = body(initial).path("data");
            assertThat(initialData.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(initialData.path("effectiveSource").asText()).isEqualTo("GLOBAL");
            assertThat(initialData.path("enabled").asBoolean()).isFalse();
            assertThat(initialData.path("stages")).hasSize(2);
            assertThat(initialData.path("maxRetries").asInt()).isEqualTo(4);
            assertThat(initialData.path("cronEnabled").asBoolean()).isTrue();
            assertThat(initialData.path("cronExpression").asText()).isEqualTo("30 15 9 * * 1");
            assertThat(initialData.path("defaultStage").asText()).isEqualTo("TESTING");
            assertThat(initialData.path("defaultChangeCategory").asText()).isEqualTo("PAGE_ADJUST");
            JsonNode initialCustom = initialData.path("customConfig");
            assertThat(initialCustom.path("stages")).hasSize(3);
            assertThat(initialCustom.path("autoAdvance").asBoolean()).isTrue();
            assertThat(initialCustom.path("maxConcurrency").asInt()).isEqualTo(1);
            assertThat(initialCustom.path("maxRetries").asInt()).isEqualTo(2);
            assertThat(initialCustom.path("cronEnabled").asBoolean()).isFalse();
            assertThat(initialCustom.path("cronExpression").asText()).isEqualTo("0 0 2 * * *");
            assertThat(initialCustom.path("defaultStage").asText()).isEqualTo("CODING");
            assertThat(initialCustom.path("defaultChangeCategory").asText())
                    .isEqualTo("NEW_FEATURE_LOW_RISK");

            // GLOBAL：仅启用开关与仓库映射生效；其他回传字段被忽略但会校验
            Map<String, Object> mappingOne = defaultPrecheckRules();
            mappingOne.put("repositoryUrl", "https://git.example.com/group/p1.git");
            mappingOne.put("gitlabProjectId", "101");
            mappingOne.put("previewUrlTemplate", "https://preview.example.com/p1/{itemKey}");
            mappingOne.put("allowedTypes", List.of("REQUIREMENT"));
            Map<String, Object> inheritPayload = new LinkedHashMap<>();
            inheritPayload.put("configMode", "GLOBAL");
            inheritPayload.put("enabled", true);
            inheritPayload.put("maxRetries", 9);
            inheritPayload.put("precheckRules", mappingOne);
            ResponseEntity<String> inherited = putProjectConfig(key, inheritPayload, admin,
                    "\"" + initialData.path("version").asLong() + "\"");
            assertThat(inherited.getStatusCode()).as(inherited.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode inheritedData = body(inherited).path("data");
            assertThat(inheritedData.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(inheritedData.path("effectiveSource").asText()).isEqualTo("GLOBAL");
            assertThat(inheritedData.path("enabled").asBoolean()).isTrue();
            assertThat(inheritedData.path("stages")).hasSize(2);
            assertThat(inheritedData.path("autoAdvance").asBoolean()).isFalse();
            assertThat(inheritedData.path("maxRetries").asInt()).isEqualTo(4);
            assertThat(inheritedData.path("cronEnabled").asBoolean()).isTrue();
            assertThat(inheritedData.path("cronExpression").asText()).isEqualTo("30 15 9 * * 1");
            assertThat(inheritedData.path("defaultStage").asText()).isEqualTo("TESTING");
            assertThat(inheritedData.path("precheckRules").path("allowedTypes")).hasSize(1);
            assertThat(inheritedData.path("precheckRules").path("repositoryUrl").asText())
                    .isEqualTo("https://git.example.com/group/p1.git");
            assertThat(inheritedData.path("precheckRules").path("gitlabProjectId").asText())
                    .isEqualTo("101");
            assertThat(inheritedData.path("precheckRules").path("highRiskKeywords")).hasSize(1);
            JsonNode inheritedCustom = inheritedData.path("customConfig");
            assertThat(inheritedCustom.path("stages")).hasSize(3);
            assertThat(inheritedCustom.path("maxRetries").asInt()).isEqualTo(2);
            assertThat(inheritedCustom.path("cronEnabled").asBoolean()).isFalse();
            assertThat(inheritedCustom.path("precheckRules").path("allowedTypes")).hasSize(2);
            assertThat(inheritedCustom.path("precheckRules").path("repositoryUrl").asText())
                    .isEqualTo("https://git.example.com/group/p1.git");
            assertThat(inheritedData.path("version").asLong()).isEqualTo(1L);

            JsonNode auditData = latestConfigAudit(key);
            assertThat(auditData.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(auditData.path("mode").asText()).isEqualTo("GLOBAL");
            assertThat(auditData.path("config").path("maxRetries").asInt()).isEqualTo(4);
            assertThat(auditData.path("effective").path("maxRetries").asInt()).isEqualTo(4);
            assertThat(auditData.path("custom").path("maxRetries").asInt()).isEqualTo(2);
            assertThat(auditData.path("custom").path("precheckRules").path("repositoryUrl")
                    .asText()).isEqualTo("https://git.example.com/group/p1.git");

            // 切换 CUSTOM：整套自定义配置生效
            Map<String, Object> customRules = defaultPrecheckRules();
            customRules.put("repositoryUrl", "https://git.example.com/group/p1.git");
            customRules.put("gitlabProjectId", "101");
            customRules.put("previewUrlTemplate", "https://preview.example.com/p1/{itemKey}");
            Map<String, Object> customPayload = projectPayload(true,
                    List.of("CODING", "TESTING", "ACCEPTANCE"), true, true, 2, 3600, 1,
                    customRules, "CUSTOM", true, "0 0 3 * * *", "ACCEPTANCE", "ADD_FIELD");
            ResponseEntity<String> custom = putProjectConfig(key, customPayload, admin,
                    "\"" + inheritedData.path("version").asLong() + "\"");
            assertThat(custom.getStatusCode()).as(custom.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode customData = body(custom).path("data");
            assertThat(customData.path("configMode").asText()).isEqualTo("CUSTOM");
            assertThat(customData.path("effectiveSource").asText()).isEqualTo("CUSTOM");
            assertThat(customData.path("stages")).hasSize(3);
            assertThat(customData.path("autoAdvance").asBoolean()).isTrue();
            assertThat(customData.path("maxConcurrency").asInt()).isEqualTo(2);
            assertThat(customData.path("stageTimeoutSeconds").asInt()).isEqualTo(3600);
            assertThat(customData.path("maxRetries").asInt()).isEqualTo(1);
            assertThat(customData.path("cronEnabled").asBoolean()).isTrue();
            assertThat(customData.path("cronExpression").asText()).isEqualTo("0 0 3 * * *");
            assertThat(customData.path("defaultStage").asText()).isEqualTo("ACCEPTANCE");
            assertThat(customData.path("defaultChangeCategory").asText()).isEqualTo("ADD_FIELD");
            assertThat(customData.path("customConfig").path("stages")).hasSize(3);
            assertThat(customData.path("customConfig").path("maxRetries").asInt()).isEqualTo(1);
            assertThat(customData.path("version").asLong()).isEqualTo(2L);
            assertThat(latestConfigAudit(key).path("configMode").asText()).isEqualTo("CUSTOM");

            // 切回 GLOBAL：自定义值保留，仅生效值改为全局 + 新映射
            Map<String, Object> mappingTwo = new LinkedHashMap<>();
            mappingTwo.put("repositoryUrl", "https://git.example.com/group/p2.git");
            mappingTwo.put("gitlabProjectId", "202");
            mappingTwo.put("previewUrlTemplate", "https://preview.example.com/p2/{itemKey}");
            Map<String, Object> backToGlobal = new LinkedHashMap<>();
            backToGlobal.put("configMode", "GLOBAL");
            backToGlobal.put("enabled", true);
            backToGlobal.put("precheckRules", mappingTwo);
            ResponseEntity<String> switched = putProjectConfig(key, backToGlobal, admin,
                    "\"" + customData.path("version").asLong() + "\"");
            assertThat(switched.getStatusCode()).as(switched.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode switchedData = body(switched).path("data");
            assertThat(switchedData.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(switchedData.path("stages")).hasSize(2);
            assertThat(switchedData.path("maxRetries").asInt()).isEqualTo(4);
            assertThat(switchedData.path("cronExpression").asText()).isEqualTo("30 15 9 * * 1");
            assertThat(switchedData.path("precheckRules").path("repositoryUrl").asText())
                    .isEqualTo("https://git.example.com/group/p2.git");
            JsonNode preservedCustom = switchedData.path("customConfig");
            assertThat(preservedCustom.path("stages")).hasSize(3);
            assertThat(preservedCustom.path("autoAdvance").asBoolean()).isTrue();
            assertThat(preservedCustom.path("maxConcurrency").asInt()).isEqualTo(2);
            assertThat(preservedCustom.path("stageTimeoutSeconds").asInt()).isEqualTo(3600);
            assertThat(preservedCustom.path("maxRetries").asInt()).isEqualTo(1);
            assertThat(preservedCustom.path("cronEnabled").asBoolean()).isTrue();
            assertThat(preservedCustom.path("cronExpression").asText()).isEqualTo("0 0 3 * * *");
            assertThat(preservedCustom.path("defaultStage").asText()).isEqualTo("ACCEPTANCE");
            assertThat(preservedCustom.path("defaultChangeCategory").asText())
                    .isEqualTo("ADD_FIELD");
            assertThat(preservedCustom.path("precheckRules").path("repositoryUrl").asText())
                    .isEqualTo("https://git.example.com/group/p2.git");

            // 再切回 CUSTOM：恢复保留的自定义值
            ResponseEntity<String> restored = putProjectConfig(key, Map.of("configMode", "CUSTOM"),
                    admin, "\"" + switchedData.path("version").asLong() + "\"");
            assertThat(restored.getStatusCode()).as(restored.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode restoredData = body(restored).path("data");
            assertThat(restoredData.path("configMode").asText()).isEqualTo("CUSTOM");
            assertThat(restoredData.path("enabled").asBoolean()).isTrue();
            assertThat(restoredData.path("stages")).hasSize(3);
            assertThat(restoredData.path("autoAdvance").asBoolean()).isTrue();
            assertThat(restoredData.path("maxConcurrency").asInt()).isEqualTo(2);
            assertThat(restoredData.path("maxRetries").asInt()).isEqualTo(1);
            assertThat(restoredData.path("cronEnabled").asBoolean()).isTrue();
            assertThat(restoredData.path("cronExpression").asText()).isEqualTo("0 0 3 * * *");
            assertThat(restoredData.path("defaultStage").asText()).isEqualTo("ACCEPTANCE");
            assertThat(restoredData.path("defaultChangeCategory").asText()).isEqualTo("ADD_FIELD");
            assertThat(restoredData.path("precheckRules").path("repositoryUrl").asText())
                    .isEqualTo("https://git.example.com/group/p2.git");
            assertThat(restoredData.path("version").asLong()).isEqualTo(4L);

            // 关闭 Cron，避免测试项目残留定时任务
            ResponseEntity<String> cronOff = putProjectConfig(key, Map.of("cronEnabled", false),
                    admin, "\"" + restoredData.path("version").asLong() + "\"");
            assertThat(cronOff.getStatusCode()).as(cronOff.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(cronOff).path("data").path("cronEnabled").asBoolean()).isFalse();

            // 旧客户端（无 configMode）：无记录创建 CUSTOM；已有记录保持原方式
            createProject(admin, legacyKey);
            Map<String, Object> legacyCreate = new LinkedHashMap<>();
            legacyCreate.put("enabled", true);
            legacyCreate.put("stages", List.of("TESTING", "ACCEPTANCE"));
            legacyCreate.put("autoAdvance", false);
            legacyCreate.put("releaseRequireApproval", true);
            legacyCreate.put("maxConcurrency", 1);
            legacyCreate.put("stageTimeoutSeconds", 7200);
            legacyCreate.put("maxRetries", 2);
            legacyCreate.put("precheckRules", defaultPrecheckRules());
            ResponseEntity<String> legacy = putProjectConfig(legacyKey, legacyCreate, admin, "\"0\"");
            assertThat(legacy.getStatusCode()).as(legacy.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode legacyData = body(legacy).path("data");
            assertThat(legacyData.path("configMode").asText()).isEqualTo("CUSTOM");
            assertThat(legacyData.path("enabled").asBoolean()).isTrue();
            assertThat(legacyData.path("stages")).hasSize(2);
            assertThat(legacyData.path("defaultStage").asText()).isEqualTo("TESTING");
            assertThat(legacyData.path("cronEnabled").asBoolean()).isFalse();
            assertThat(legacyData.path("cronExpression").asText()).isEqualTo("0 0 2 * * *");
            assertThat(legacyData.path("version").asLong()).isEqualTo(1L);

            ResponseEntity<String> legacyUpdate = putProjectConfig(legacyKey,
                    Map.of("enabled", false), admin, "\"" + legacyData.path("version").asLong() + "\"");
            assertThat(legacyUpdate.getStatusCode()).as(legacyUpdate.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode legacyUpdatedData = body(legacyUpdate).path("data");
            assertThat(legacyUpdatedData.path("configMode").asText()).isEqualTo("CUSTOM");
            assertThat(legacyUpdatedData.path("enabled").asBoolean()).isFalse();
            assertThat(legacyUpdatedData.path("stages")).hasSize(2);
            assertThat(legacyUpdatedData.path("autoAdvance").asBoolean()).isFalse();
            assertThat(legacyUpdatedData.path("maxRetries").asInt()).isEqualTo(2);

            ResponseEntity<String> legacyToGlobal = putProjectConfig(legacyKey,
                    Map.of("configMode", "GLOBAL", "enabled", true), admin,
                    "\"" + legacyUpdatedData.path("version").asLong() + "\"");
            assertThat(legacyToGlobal.getStatusCode()).as(legacyToGlobal.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode legacyGlobalData = body(legacyToGlobal).path("data");
            assertThat(legacyGlobalData.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(legacyGlobalData.path("stages")).hasSize(2);
            assertThat(legacyGlobalData.path("autoAdvance").asBoolean()).isFalse();
            assertThat(legacyGlobalData.path("maxRetries").asInt()).isEqualTo(4);
            assertThat(legacyGlobalData.path("defaultStage").asText()).isEqualTo("TESTING");
            assertThat(legacyGlobalData.path("customConfig").path("stages")).hasSize(2);
            assertThat(legacyGlobalData.path("customConfig").path("autoAdvance").asBoolean())
                    .isFalse();

            ResponseEntity<String> legacyOnGlobal = putProjectConfig(legacyKey,
                    Map.of("enabled", false), admin,
                    "\"" + legacyGlobalData.path("version").asLong() + "\"");
            assertThat(legacyOnGlobal.getStatusCode()).as(legacyOnGlobal.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode legacyOnGlobalData = body(legacyOnGlobal).path("data");
            assertThat(legacyOnGlobalData.path("configMode").asText()).isEqualTo("GLOBAL");
            assertThat(legacyOnGlobalData.path("enabled").asBoolean()).isFalse();
            assertThat(legacyOnGlobalData.path("maxRetries").asInt()).isEqualTo(4);

            // 校验失败均为 400 且不改变版本
            long stableVersion = legacyOnGlobalData.path("version").asLong();
            String stableEtag = "\"" + stableVersion + "\"";
            assertBadProjectRequest(admin, legacyKey, stableEtag, Map.of("configMode", "OTHER"));
            assertBadProjectRequest(admin, legacyKey, stableEtag, Map.of("configMode", "CUSTOM",
                    "cronEnabled", true, "cronExpression", "0 2 * * *"));
            assertBadProjectRequest(admin, legacyKey, stableEtag, Map.of("configMode", "CUSTOM",
                    "stages", List.of("CODING"), "defaultStage", "TESTING"));
            assertBadProjectRequest(admin, legacyKey, stableEtag, Map.of("configMode", "CUSTOM",
                    "defaultChangeCategory", "UNKNOWN_CATEGORY"));
            Map<String, Object> narrowRules = defaultPrecheckRules();
            narrowRules.put("allowedChangeCategories", List.of("ADD_FIELD"));
            assertBadProjectRequest(admin, legacyKey, stableEtag, Map.of("configMode", "CUSTOM",
                    "precheckRules", narrowRules, "defaultChangeCategory", "PAGE_ADJUST"));
            assertBadProjectRequest(admin, legacyKey, stableEtag,
                    Map.of("configMode", "CUSTOM", "maxConcurrency", 0));
            assertBadProjectRequest(admin, legacyKey, stableEtag,
                    Map.of("configMode", "CUSTOM", "stageTimeoutSeconds", 30));
            assertBadProjectRequest(admin, legacyKey, stableEtag,
                    Map.of("configMode", "CUSTOM", "maxRetries", 11));
            assertBadProjectRequest(admin, legacyKey, stableEtag,
                    Map.of("configMode", "GLOBAL", "cronEnabled", true, "cronExpression", "bad"));
            assertThat(body(getProjectConfig(admin, legacyKey)).path("data").path("version").asLong())
                    .isEqualTo(stableVersion);

            // BUG 安全确认持久化、返回且在未传时保留原值
            JsonNode bug = createBug(admin, legacyKey, "列表排序错乱");
            String bugKey = bug.path("itemKey").asText();
            ResponseEntity<String> itemConfig = getItemConfig(admin, bugKey);
            assertThat(itemConfig.getStatusCode()).as(itemConfig.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode itemData = body(itemConfig).path("data");
            assertThat(itemData.path("bugSafeConfirmed").asBoolean()).isFalse();
            assertThat(itemData.path("itemOverride").path("bugSafeConfirmed").asBoolean())
                    .isFalse();
            assertThat(itemData.path("canManage").asBoolean()).isTrue();

            ResponseEntity<String> confirm = putItemConfig(bugKey,
                    Map.of("bugSafeConfirmed", true, "reason", "已确认不影响正常业务"), admin,
                    itemConfig.getHeaders().getETag());
            assertThat(confirm.getStatusCode()).as(confirm.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode confirmed = body(confirm).path("data");
            assertThat(confirmed.path("bugSafeConfirmed").asBoolean()).isTrue();
            assertThat(confirmed.path("itemOverride").path("bugSafeConfirmed").asBoolean())
                    .isTrue();
            assertThat(confirmed.path("itemOverride").path("hasOverride").asBoolean()).isTrue();
            assertThat(confirmed.path("itemOverride").path("reason").asText())
                    .isEqualTo("已确认不影响正常业务");
            assertThat(confirmed.path("version").asLong()).isEqualTo(1L);
            assertThat(confirmed.path("effective").path("itemOverridden").asBoolean()).isTrue();
            assertThat(confirmed.path("effective").path("source").asText())
                    .isEqualTo("ITEM_OVERRIDE");
            assertThat(confirmed.path("effective").path("maxRetries").asInt()).isEqualTo(4);

            ResponseEntity<String> preserve = putItemConfig(bugKey, Map.of("enabled", true), admin,
                    confirm.getHeaders().getETag());
            assertThat(preserve.getStatusCode()).as(preserve.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode preserved = body(preserve).path("data");
            assertThat(preserved.path("bugSafeConfirmed").asBoolean()).isTrue();
            assertThat(preserved.path("itemOverride").path("bugSafeConfirmed").asBoolean())
                    .isTrue();
            assertThat(preserved.path("version").asLong()).isEqualTo(2L);
            assertThat(body(getItemConfig(admin, bugKey)).path("data").path("bugSafeConfirmed")
                    .asBoolean()).isTrue();

            Integer overrideEvents = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE project_id = ? "
                            + "AND event_type = 'ITEM_CONFIG_UPDATED' "
                            + "AND data->>'bugSafeConfirmed' = 'true'",
                    Integer.class, body(getProjectConfig(admin, legacyKey)).path("data")
                            .path("projectId").asLong());
            assertThat(overrideEvents).isNotNull().isGreaterThanOrEqualTo(1);
        } finally {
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
        defaults.put("precheckRules", PrecheckRules.defaults().toMap());
        defaults.put("cronEnabled", false);
        defaults.put("cronExpression", "0 0 2 * * *");
        defaults.put("defaultStage", "CODING");
        defaults.put("defaultChangeCategory", "NEW_FEATURE_LOW_RISK");
        ResponseEntity<String> response = putGlobalForced(admin, defaults);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private static Map<String, Object> globalPayload(List<String> stages, Boolean autoAdvance,
            Boolean releaseRequireApproval, Integer maxConcurrency, Integer stageTimeoutSeconds,
            Integer maxRetries, Object precheckRules, Boolean cronEnabled, String cronExpression,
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

    private static Map<String, Object> projectPayload(boolean enabled, List<String> stages,
            boolean autoAdvance, boolean releaseRequireApproval, int maxConcurrency,
            int stageTimeoutSeconds, int maxRetries, Object precheckRules, String configMode,
            Boolean cronEnabled, String cronExpression, String defaultStage,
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

    private ResponseEntity<String> putProjectConfig(String key, Object payload, String token,
            String etag) {
        return putWithIfMatch("/api/v1/projects/" + key + "/ai-config", payload, token, etag);
    }

    private ResponseEntity<String> getItemConfig(String token, String itemKey) {
        return exchange("/api/v1/work-items/" + itemKey + "/ai-config", HttpMethod.GET,
                emptyEntity(token));
    }

    private ResponseEntity<String> putItemConfig(String itemKey, Object payload, String token,
            String etag) {
        return putWithIfMatch("/api/v1/work-items/" + itemKey + "/ai-config", payload, token,
                etag);
    }

    private void assertBadRequest(String token, String etag, Object payload) {
        ResponseEntity<String> response = putGlobal(payload, token, etag);
        assertThat(response.getStatusCode()).as("payload=%s body=%s", payload, response.getBody())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private void assertBadProjectRequest(String token, String key, String etag, Object payload) {
        ResponseEntity<String> response = putProjectConfig(key, payload, token, etag);
        assertThat(response.getStatusCode()).as("payload=%s body=%s", payload, response.getBody())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private static JsonNode findCronSetting(JsonNode settings, String projectKey) {
        if (settings != null) {
            for (JsonNode entry : settings) {
                if (projectKey.equals(entry.path("projectKey").asText())) {
                    return entry;
                }
            }
        }
        return null;
    }

    private JsonNode latestConfigAudit(String projectKey) {
        String json = jdbcTemplate.queryForObject(
                "SELECT e.data::text FROM ai_job_event e JOIN project p ON p.id = e.project_id "
                        + "WHERE p.key = ? AND e.event_type = 'CONFIG_UPDATED' "
                        + "AND e.job_id IS NULL ORDER BY e.id DESC LIMIT 1",
                String.class, projectKey);
        try {
            return objectMapper.readTree(json);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
