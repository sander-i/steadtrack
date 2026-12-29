package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-38 集成测试：项目工作区 GET/PUT 默认值、权限、ETag 乐观锁、字段校验、审计、
 * 全局 projectWorkspaces 列表，以及工作区覆盖 precheckRules 并进入预检/任务 payload。
 */
class AiProjectWorkspaceIT extends AiTestSupport {

    @BeforeEach
    void resetJobs() {
        cleanupStaleAiJobs();
    }

    @Test
    void workspaceDefaultsPermissionsValidationEtagAuditAndGlobalList() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String memberName = memberUsername();
        long memberId = createUser(memberName);
        invite(admin, key, memberId, "MEMBER");
        String member = loginAccessToken(memberName, MEMBER_PASSWORD);
        String projectAdminName = memberUsername();
        long projectAdminId = createUser(projectAdminName);
        invite(admin, key, projectAdminId, "ADMIN");
        String projectAdmin = loginAccessToken(projectAdminName, MEMBER_PASSWORD);
        String outsiderName = memberUsername();
        createUser(outsiderName);
        String outsider = loginAccessToken(outsiderName, MEMBER_PASSWORD);
        try {
            // 未配置工作区：返回默认值（name=项目名，其余空，version=0）
            ResponseEntity<String> initial = getWorkspace(admin, key);
            assertThat(initial.getStatusCode()).as(initial.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode initialData = body(initial).path("data");
            assertThat(initialData.path("projectId").asLong()).isEqualTo(projectId);
            assertThat(initialData.path("projectKey").asText()).isEqualTo(key);
            assertThat(initialData.path("projectName").asText()).isEqualTo("AI 项目 " + key);
            assertThat(initialData.path("name").asText()).isEqualTo("AI 项目 " + key);
            assertThat(initialData.path("workspacePath").asText()).isEmpty();
            assertThat(initialData.path("repositoryUrl").asText()).isEmpty();
            assertThat(initialData.path("gitlabProjectId").asText()).isEmpty();
            assertThat(initialData.path("defaultBranch").asText()).isEmpty();
            assertThat(initialData.path("previewUrlTemplate").asText()).isEmpty();
            assertThat(initialData.path("hasRepositoryLink").asBoolean()).isFalse();
            assertThat(initialData.path("hasPreviewTemplate").asBoolean()).isFalse();
            assertThat(initialData.path("repositoryMappingComplete").asBoolean()).isFalse();
            assertThat(initialData.path("version").asLong()).isZero();
            assertThat(initialData.path("updatedBy").isNull()
                    || initialData.path("updatedBy").isMissingNode()).isTrue();
            assertThat(initial.getHeaders().getETag()).isEqualTo("\"0\"");

            // 成员可读；普通成员不可写；非成员不可读
            assertThat(getWorkspace(member, key).getStatusCode()).isEqualTo(HttpStatus.OK);
            Map<String, Object> valid = workspacePayload(" 工作区A ", " /srv/ws ",
                    " https://gitlab.example.com/group/ws.git ", " 77 ", " develop ",
                    " https://preview.example.com/{projectKey}/{itemKey} ");
            ResponseEntity<String> memberPut = putWithIfMatch(
                    "/api/v1/projects/" + key + "/workspace", valid, member, "\"0\"");
            assertThat(memberPut.getStatusCode()).as(memberPut.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(memberPut).path("code").asInt()).isEqualTo(7005);
            ResponseEntity<String> outsiderGet = getWorkspace(outsider, key);
            assertThat(outsiderGet.getStatusCode()).as(outsiderGet.getBody())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(body(outsiderGet).path("code").asInt()).isEqualTo(3010);
            ResponseEntity<String> missingProject = getWorkspace(admin, "ZZ" + key);
            assertThat(missingProject.getStatusCode()).as(missingProject.getBody())
                    .isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(body(missingProject).path("code").asInt()).isEqualTo(3001);

            // If-Match 缺失 4004/428、格式非法 4005/400
            ResponseEntity<String> missingEtag = exchange(
                    "/api/v1/projects/" + key + "/workspace", HttpMethod.PUT,
                    jsonEntity(valid, admin));
            assertThat(missingEtag.getStatusCode()).as(missingEtag.getBody())
                    .isEqualTo(HttpStatus.PRECONDITION_REQUIRED);
            assertThat(body(missingEtag).path("code").asInt()).isEqualTo(4004);
            ResponseEntity<String> invalidEtag = putWithIfMatch(
                    "/api/v1/projects/" + key + "/workspace", valid, admin, "\"abc\"");
            assertThat(invalidEtag.getStatusCode()).as(invalidEtag.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(body(invalidEtag).path("code").asInt()).isEqualTo(4005);

            // 字段校验：成对、URL 前缀、纯数字、长度
            assertBadWorkspacePut(admin, key, "\"0\"",
                    workspacePayload("w", "", "https://gitlab.example.com/g/r", "", "", ""), "同时填写");
            assertBadWorkspacePut(admin, key, "\"0\"",
                    workspacePayload("w", "", "", "42", "", ""), "同时填写");
            assertBadWorkspacePut(admin, key, "\"0\"",
                    workspacePayload("w", "", "ftp://gitlab.example.com/g/r", "42", "", ""), "http://");
            assertBadWorkspacePut(admin, key, "\"0\"",
                    workspacePayload("w", "", "https://gitlab.example.com/g/r", "42a", "", ""), "纯数字");
            assertBadWorkspacePut(admin, key, "\"0\"",
                    workspacePayload("x".repeat(201), "", "", "", "", ""), "200");
            assertBadWorkspacePut(admin, key, "\"0\"",
                    workspacePayload("w", "", "", "", "b".repeat(201), ""), "200");
            assertThat(getWorkspace(admin, key).getHeaders().getETag()).isEqualTo("\"0\"");

            // 系统管理员保存成功：trim、版本递增、响应标记与 ETag
            ResponseEntity<String> saved = putWithIfMatch(
                    "/api/v1/projects/" + key + "/workspace", valid, admin, "\"0\"");
            assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
            JsonNode savedData = body(saved).path("data");
            assertThat(savedData.path("name").asText()).isEqualTo("工作区A");
            assertThat(savedData.path("workspacePath").asText()).isEqualTo("/srv/ws");
            assertThat(savedData.path("repositoryUrl").asText())
                    .isEqualTo("https://gitlab.example.com/group/ws.git");
            assertThat(savedData.path("gitlabProjectId").asText()).isEqualTo("77");
            assertThat(savedData.path("defaultBranch").asText()).isEqualTo("develop");
            assertThat(savedData.path("previewUrlTemplate").asText())
                    .isEqualTo("https://preview.example.com/{projectKey}/{itemKey}");
            assertThat(savedData.path("hasRepositoryLink").asBoolean()).isTrue();
            assertThat(savedData.path("hasPreviewTemplate").asBoolean()).isTrue();
            assertThat(savedData.path("repositoryMappingComplete").asBoolean()).isTrue();
            assertThat(savedData.path("version").asLong()).isEqualTo(1L);
            assertThat(savedData.path("updatedByName").asText()).isNotBlank();
            assertThat(saved.getHeaders().getETag()).isEqualTo("\"1\"");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT version FROM project_workspace WHERE project_id = ?", Long.class,
                    projectId)).isEqualTo(1L);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ai_job_event WHERE project_id = ? AND event_type = "
                            + "'PROJECT_WORKSPACE_UPDATED'", Integer.class, projectId))
                    .isGreaterThanOrEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT data->'workspace'->>'repositoryUrl' FROM ai_job_event "
                            + "WHERE project_id = ? AND event_type = 'PROJECT_WORKSPACE_UPDATED' "
                            + "ORDER BY id DESC LIMIT 1", String.class, projectId))
                    .isEqualTo("https://gitlab.example.com/group/ws.git");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT data->'workspace'->>'gitlabProjectId' FROM ai_job_event "
                            + "WHERE project_id = ? AND event_type = 'PROJECT_WORKSPACE_UPDATED' "
                            + "ORDER BY id DESC LIMIT 1", String.class, projectId))
                    .isEqualTo("77");

            // 旧 ETag 更新 → 409 7010，配置不被覆盖
            ResponseEntity<String> conflict = putWithIfMatch(
                    "/api/v1/projects/" + key + "/workspace",
                    workspacePayload("覆盖尝试", "", "", "", "", ""), admin, "\"0\"");
            assertThat(conflict.getStatusCode()).as(conflict.getBody())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(conflict).path("code").asInt()).isEqualTo(7010);
            assertThat(body(conflict).path("data").path("currentVersion").asLong())
                    .isEqualTo(1L);
            assertThat(body(conflict).path("data").path("expectedVersion").asLong())
                    .isZero();
            ResponseEntity<String> afterConflict = getWorkspace(admin, key);
            assertThat(body(afterConflict).path("data").path("name").asText())
                    .isEqualTo("工作区A");
            assertThat(body(afterConflict).path("data").path("version").asLong()).isEqualTo(1L);

            // 项目 ADMIN（MANAGE_PROJECT）可写
            ResponseEntity<String> projectAdminSaved = putWithIfMatch(
                    "/api/v1/projects/" + key + "/workspace",
                    workspacePayload("工作区B", "", "https://gitlab.example.com/group/b.git", "88",
                            "release", "https://preview.example.com/b/{itemKey}"),
                    projectAdmin, "\"1\"");
            assertThat(projectAdminSaved.getStatusCode()).as(projectAdminSaved.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(body(projectAdminSaved).path("data").path("version").asLong())
                    .isEqualTo(2L);
            assertThat(projectAdminSaved.getHeaders().getETag()).isEqualTo("\"2\"");

            // 全局配置：管理员返回所有未删除项目（无记录项目给默认值）；非管理员空列表
            ResponseEntity<String> globalAdmin = exchange("/api/v1/ai-config/global",
                    HttpMethod.GET, emptyEntity(admin));
            assertThat(globalAdmin.getStatusCode()).as(globalAdmin.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode workspaces = body(globalAdmin).path("data").path("projectWorkspaces");
            assertThat(workspaces.isArray()).isTrue();
            JsonNode mine = findWorkspace(workspaces, key);
            assertThat(mine).as("admin global list contains project workspace").isNotNull();
            assertThat(mine.path("name").asText()).isEqualTo("工作区B");
            assertThat(mine.path("version").asLong()).isEqualTo(2L);
            assertThat(mine.path("gitlabProjectId").asText()).isEqualTo("88");
            ResponseEntity<String> globalMember = exchange("/api/v1/ai-config/global",
                    HttpMethod.GET, emptyEntity(member));
            assertThat(globalMember.getStatusCode()).as(globalMember.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(body(globalMember).path("data").path("projectWorkspaces").isArray())
                    .isTrue();
            assertThat(body(globalMember).path("data").path("projectWorkspaces")).isEmpty();
        } finally {
            jdbcTemplate.update("DELETE FROM ai_job_event WHERE project_id = ?", projectId);
            jdbcTemplate.update("DELETE FROM project_workspace WHERE project_id = ?", projectId);
        }
    }

    @Test
    void workspaceOverridesPrecheckMappingAndFlowsIntoStartNextAndRetryPayloads() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        long firstJobId = 0L;
        long nextJobId = 0L;
        long retryJobId = 0L;
        long secondJobId = 0L;
        try {
            configureProject(admin, key, true, allStages(), true, true, 2);
            ResponseEntity<String> savedWorkspace = putWithIfMatch(
                    "/api/v1/projects/" + key + "/workspace",
                    workspacePayload("工作区WS", "/srv/workspace",
                            "https://workspace.gitlab.example.com/group/repo.git", "9901", "release/ws",
                            "https://ws-preview.example.com/{projectKey}/{itemKey}"),
                    admin, "\"0\"");
            assertThat(savedWorkspace.getStatusCode()).as(savedWorkspace.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(savedWorkspace.getHeaders().getETag()).isEqualTo("\"1\"");
            assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

            // 预检 project_mapping 使用工作区覆盖后的映射
            String itemKey = createRequirement(admin, key, "工作区映射进入预检与任务")
                    .path("itemKey").asText();
            ResponseEntity<String> prechecked = precheck(admin, itemKey,
                    Map.of("changeCategory", "ADD_FIELD"));
            assertThat(prechecked.getStatusCode()).as(prechecked.getBody())
                    .isEqualTo(HttpStatus.OK);
            JsonNode precheckData = body(prechecked).path("data");
            assertThat(precheckData.path("result").asText()).isEqualTo("PASS");
            JsonNode mapping = findCheck(precheckData.path("checks"), "project_mapping");
            assertThat(mapping).as("project_mapping check").isNotNull();
            assertThat(mapping.path("status").asText()).isEqualTo("PASS");
            assertThat(mapping.path("evidence").path("gitlabProjectId").asText())
                    .isEqualTo("9901");

            // 首阶段 payload：baseBranch / workspacePath / 映射来自工作区
            ResponseEntity<String> triggered = trigger(admin, itemKey,
                    Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
            assertThat(triggered.getStatusCode()).as(triggered.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            JsonNode startPayload = body(triggered).path("data").path("payload");
            firstJobId = body(triggered).path("data").path("id").asLong();
            assertWorkspacePayload(startPayload, "release/ws", "/srv/workspace");

            // 完成 CODING → 下一阶段 payload 同样带工作区值
            ResponseEntity<String> claimed = executorPostEmpty("/api/v1/ai/executor/claim");
            assertThat(claimed.getStatusCode()).as(claimed.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(claimed).path("data").path("id").asLong()).isEqualTo(firstJobId);
            ResponseEntity<String> completed = executorPost(
                    "/api/v1/ai/executor/jobs/" + firstJobId + "/complete",
                    Map.of("result", Map.of("success", true, "changed", true,
                                    "commit", "abc123"), "summary", "开发完成",
                            "logTail", "coding log"));
            assertThat(completed.getStatusCode()).as(completed.getBody())
                    .isEqualTo(HttpStatus.OK);
            nextJobId = body(completed).path("data").path("nextJobId").asLong();
            assertThat(nextJobId).isPositive();
            JsonNode nextJob = getJob(admin, nextJobId);
            assertThat(nextJob.path("stage").asText()).isEqualTo("TESTING");
            assertWorkspacePayload(nextJob.path("payload"), "release/ws", "/srv/workspace");

            // 清空工作区 defaultBranch 与 workspacePath；映射字段仍保留
            ResponseEntity<String> clearedWorkspace = putWithIfMatch(
                    "/api/v1/projects/" + key + "/workspace",
                    workspacePayload("工作区WS", "", "https://workspace.gitlab.example.com/group/repo.git",
                            "9901", "", "https://ws-preview.example.com/{projectKey}/{itemKey}"),
                    admin, savedWorkspace.getHeaders().getETag());
            assertThat(clearedWorkspace.getStatusCode()).as(clearedWorkspace.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(clearedWorkspace.getHeaders().getETag()).isEqualTo("\"2\"");

            // 重试在 workspace defaultBranch 为空时保留原 payload 的 baseBranch
            ResponseEntity<String> testingClaim = executorPostEmpty("/api/v1/ai/executor/claim");
            assertThat(testingClaim.getStatusCode()).as(testingClaim.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(body(testingClaim).path("data").path("id").asLong())
                    .isEqualTo(nextJobId);
            ResponseEntity<String> failed = executorPost(
                    "/api/v1/ai/executor/jobs/" + nextJobId + "/fail",
                    Map.of("errorCode", "AI_TEST_FAILED", "errorMessage", "测试失败",
                            "retryable", false, "logTail", "failed log"));
            assertThat(failed.getStatusCode()).as(failed.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(body(failed).path("data").path("status").asText()).isEqualTo("FAILED");
            ResponseEntity<String> retried = exchange(
                    "/api/v1/ai-jobs/" + nextJobId + "/retry", HttpMethod.POST,
                    jsonEntity(Map.of("feedback", "请重新测试", "idempotencyKey",
                            "retry-" + key), admin));
            assertThat(retried.getStatusCode()).as(retried.getBody()).isEqualTo(HttpStatus.OK);
            retryJobId = body(retried).path("data").path("id").asLong();
            JsonNode retryPayload = body(retried).path("data").path("payload");
            assertThat(retryPayload.path("baseBranch").asText()).isEqualTo("release/ws");
            assertThat(retryPayload.path("workspacePath").isNull()
                    || retryPayload.path("workspacePath").isMissingNode()).isTrue();
            assertThat(retryPayload.path("repositoryUrl").asText())
                    .isEqualTo("https://workspace.gitlab.example.com/group/repo.git");
            assertThat(retryPayload.path("gitlabProjectId").asText()).isEqualTo("9901");
            assertThat(retryPayload.path("previewUrlTemplate").asText())
                    .isEqualTo("https://ws-preview.example.com/{projectKey}/{itemKey}");

            // defaultBranch 为空时新任务 baseBranch 回退 main，workspacePath 不出现
            String secondItemKey = createRequirement(admin, key, "工作区分支回退默认值")
                    .path("itemKey").asText();
            ResponseEntity<String> secondTriggered = trigger(admin, secondItemKey,
                    Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
            assertThat(secondTriggered.getStatusCode()).as(secondTriggered.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            secondJobId = body(secondTriggered).path("data").path("id").asLong();
            JsonNode secondPayload = body(secondTriggered).path("data").path("payload");
            assertThat(secondPayload.path("baseBranch").asText()).isEqualTo("main");
            assertThat(secondPayload.path("workspacePath").isNull()
                    || secondPayload.path("workspacePath").isMissingNode()).isTrue();
            assertThat(secondPayload.path("repositoryUrl").asText())
                    .isEqualTo("https://workspace.gitlab.example.com/group/repo.git");
            assertThat(secondPayload.path("gitlabProjectId").asText()).isEqualTo("9901");
            assertThat(secondPayload.path("previewUrlTemplate").asText())
                    .isEqualTo("https://ws-preview.example.com/{projectKey}/{itemKey}");
        } finally {
            if (projectId > 0) {
                jdbcTemplate.update("DELETE FROM ai_job_event WHERE job_id IN "
                        + "(SELECT id FROM ai_job WHERE project_id = ?)", projectId);
                jdbcTemplate.update("DELETE FROM ai_job_event WHERE project_id = ?", projectId);
                jdbcTemplate.update("DELETE FROM ai_job WHERE project_id = ?", projectId);
                jdbcTemplate.update("DELETE FROM project_workspace WHERE project_id = ?",
                        projectId);
            }
        }
    }

    private static void assertWorkspacePayload(JsonNode payload, String baseBranch,
            String workspacePath) {
        assertThat(payload.path("baseBranch").asText()).isEqualTo(baseBranch);
        assertThat(payload.path("workspacePath").asText()).isEqualTo(workspacePath);
        assertThat(payload.path("repositoryUrl").asText())
                .isEqualTo("https://workspace.gitlab.example.com/group/repo.git");
        assertThat(payload.path("gitlabProjectId").asText()).isEqualTo("9901");
        assertThat(payload.path("previewUrlTemplate").asText())
                .isEqualTo("https://ws-preview.example.com/{projectKey}/{itemKey}");
    }

    private void assertBadWorkspacePut(String token, String key, String etag, Object payload,
            String messagePart) {
        ResponseEntity<String> response = putWithIfMatch(
                "/api/v1/projects/" + key + "/workspace", payload, token, etag);
        assertThat(response.getStatusCode()).as(response.getBody())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(response).path("message").asText()).contains(messagePart);
    }

    private ResponseEntity<String> getWorkspace(String token, String key) {
        return exchange("/api/v1/projects/" + key + "/workspace", HttpMethod.GET,
                emptyEntity(token));
    }

    private static Map<String, Object> workspacePayload(String name, String workspacePath,
            String repositoryUrl, String gitlabProjectId, String defaultBranch,
            String previewUrlTemplate) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("workspacePath", workspacePath);
        payload.put("repositoryUrl", repositoryUrl);
        payload.put("gitlabProjectId", gitlabProjectId);
        payload.put("defaultBranch", defaultBranch);
        payload.put("previewUrlTemplate", previewUrlTemplate);
        return payload;
    }

    private static JsonNode findWorkspace(JsonNode workspaces, String key) {
        for (JsonNode workspace : workspaces) {
            if (key.equals(workspace.path("projectKey").asText())) {
                return workspace;
            }
        }
        return null;
    }

    private static JsonNode findCheck(JsonNode checks, String ruleKey) {
        for (JsonNode check : checks) {
            if (ruleKey.equals(check.path("ruleKey").asText())) {
                return check;
            }
        }
        return null;
    }

    private JsonNode getJob(String token, long jobId) {
        ResponseEntity<String> response = exchange("/api/v1/ai-jobs/" + jobId, HttpMethod.GET,
                emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }
}
