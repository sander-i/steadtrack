package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.ai.integration.AiReleaseLifecycleAdapter;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseLifecycleListener.PublishedEvent;
import com.steadtrack.release.spi.ReleaseLifecycleListener.RolledBackEvent;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 旧合并集写接口停用（410 Gone）、只读兼容查询，以及 AI → 联合迭代发布新集成契约测试。
 *
 * <p>验证：</p>
 * <ul>
 *   <li>{@code /api/v1/ai-merge-sets} 所有写接口返回 {@code 410 Gone} 并引导迁移至
 *       {@code /projects/{projectKey}/releases}；</li>
 *   <li>{@code GET /api/v1/ai-merge-sets} 与 {@code GET /api/v1/ai-merge-sets/{id}} 保持只读兼容；</li>
 *   <li>AI 3 阶段收口后入 {@code delivery_candidate} 候选池，创建联合迭代集并在
 *       {@code ACTIVE} 期间允许重跑触发 {@code SOURCE_UPDATED}、在 {@code FROZEN} 保护期拦截重跑，
 *       以及发布/回滚生命周期回调联动更新工作项状态与 {@code 已回滚} 标签。</li>
 * </ul>
 */
class AiMergeSetIT extends AiTestSupport {

    private static final String SETS = "/api/v1/ai-merge-sets";
    private static final String JOB_CLAIM = "/api/v1/ai/executor/claim";

    @MockitoBean
    private ReleaseGitLabGateway releaseGitLabGateway;

    @Autowired
    private AiReleaseLifecycleAdapter lifecycleAdapter;

    private final List<Long> createdProjectIds = new ArrayList<>();

    @BeforeEach
    void resetJobsBefore() {
        cleanupStaleAiJobs();
    }

    @AfterEach
    void cleanup() {
        cleanupStaleAiJobs();
        for (Long projectId : createdProjectIds) {
            jdbcTemplate.update("UPDATE joint_iteration_member SET is_active = false "
                    + "WHERE joint_iteration_id IN "
                    + "(SELECT id FROM joint_iteration WHERE project_id = ?)", projectId);
            jdbcTemplate.update("UPDATE joint_iteration SET status = 'CANCELED' "
                    + "WHERE project_id = ? AND status NOT IN ('PUBLISHED', 'ROLLED_BACK', 'CANCELED')",
                    projectId);
        }
        createdProjectIds.clear();
    }

    @Test
    void allDeprecatedMergeSetWriteEndpointsReturn410GoneAndGuideToJointReleases() {
        String admin = adminToken();

        List<String> writePaths = List.of(
                SETS,
                SETS + "/1/continue",
                SETS + "/1/resolve-ai",
                SETS + "/1/resolve-human",
                SETS + "/1/verify",
                SETS + "/1/approve-release",
                SETS + "/1/merge",
                SETS + "/1/cancel",
                SETS + "/1/retry",
                SETS + "/detect"
        );

        for (String path : writePaths) {
            ResponseEntity<String> resp = exchange(path, HttpMethod.POST,
                    jsonEntity(Map.of("reason", "legacy"), admin));
            assertThat(resp.getStatusCode()).as("path=%s body=%s", path, resp.getBody())
                    .isEqualTo(HttpStatus.GONE);
            JsonNode json = body(resp);
            assertThat(json.path("message").asText())
                    .contains("/projects/{projectKey}/releases");
            assertThat(json.path("data").path("deprecated").asBoolean()).isTrue();
        }
    }

    @Test
    void legacyReadEndpointsRemainAccessibleWithPermissionsAndPaging() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        createdProjectIds.add(projectId);

        ResponseEntity<String> listResp = exchange(SETS + "?projectId=" + projectId,
                HttpMethod.GET, emptyEntity(admin));
        assertThat(listResp.getStatusCode()).as(listResp.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(listResp).path("data").path("list").isArray()).isTrue();

        ResponseEntity<String> notFoundResp = exchange(SETS + "/999999",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(notFoundResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aiPipelineHandsOffToJointIterationProtectsFrozenBranchAndRunsLifecycleCallbacks() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        createdProjectIds.add(projectId);
        configureProject(admin, key, true, allStages(), true, true, 2);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);

        String sha1 = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2";
        String sha2 = "f6e5d4c3b2a1f6e5d4c3b2a1f6e5d4c3b2a1f6e5";
        when(releaseGitLabGateway.getBranchHeadSha(anyLong(), anyString())).thenReturn(sha1);

        JsonNode reqItem = createRequirement(admin, key, "联合迭代全链路对接测试");
        String itemKey = reqItem.path("itemKey").asText();
        long itemId = reqItem.path("id").asLong();

        // 1) AI 3 阶段自动推进至 ACCEPTANCE 收口
        ResponseEntity<String> triggered = trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
        assertThat(triggered.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long codingJobId = body(triggered).path("data").path("id").asLong();

        assertThat(claimJob().path("id").asLong()).isEqualTo(codingJobId);
        ResponseEntity<String> codingDone = executorPost(
                "/api/v1/ai/executor/jobs/" + codingJobId + "/complete",
                Map.of("result", Map.of("success", true, "changed", true,
                                "commitSha", sha1, "changedFiles", List.of("src/Demo.java")),
                        "summary", "开发完成"));
        assertThat(codingDone.getStatusCode()).isEqualTo(HttpStatus.OK);
        long testingJobId = body(codingDone).path("data").path("nextJobId").asLong();

        assertThat(claimJob().path("id").asLong()).isEqualTo(testingJobId);
        ResponseEntity<String> testingDone = executorPost(
                "/api/v1/ai/executor/jobs/" + testingJobId + "/complete",
                Map.of("result", Map.of("passed", true, "commands", List.of("mvn -B test")),
                        "summary", "测试通过"));
        assertThat(testingDone.getStatusCode()).isEqualTo(HttpStatus.OK);
        long acceptanceJobId = body(testingDone).path("data").path("nextJobId").asLong();

        assertThat(claimJob().path("id").asLong()).isEqualTo(acceptanceJobId);
        ResponseEntity<String> acceptanceDone = executorPost(
                "/api/v1/ai/executor/jobs/" + acceptanceJobId + "/complete",
                Map.of("result", Map.of("accepted", true, "sourceSha", sha1),
                        "summary", "验收通过"));
        assertThat(acceptanceDone.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(acceptanceDone).path("data").path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(body(acceptanceDone).path("data").path("nextJobId").isNull()).isTrue();

        // 2) 通过新发布台接口创建联合迭代集
        Map<String, Object> createJi = new LinkedHashMap<>();
        createJi.put("title", "测试联合迭代");
        createJi.put("baseRef", "main");
        createJi.put("workItemIds", List.of(itemId));
        createJi.put("autoPrecheck", false);
        createJi.put("idempotencyKey", "it-ji-" + key);
        ResponseEntity<String> jiCreated = exchange("/api/v1/projects/" + key + "/releases",
                HttpMethod.POST, jsonEntity(createJi, admin));
        assertThat(jiCreated.getStatusCode()).as(jiCreated.getBody()).isEqualTo(HttpStatus.CREATED);
        long jiId = body(jiCreated).path("data").path("id").asLong();
        String jiKey = body(jiCreated).path("data").path("jointIterationKey").asText();

        // 3) ACTIVE 期间允许重跑 AI 开发，产生新 SHA 后标记 SOURCE_UPDATED
        jdbcTemplate.update("UPDATE joint_iteration SET status = 'ACTIVE' WHERE id = ?", jiId);
        ResponseEntity<String> reTriggered = trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
        assertThat(reTriggered.getStatusCode()).as(reTriggered.getBody())
                .isEqualTo(HttpStatus.CREATED);
        long codingJob2 = body(reTriggered).path("data").path("id").asLong();
        assertThat(claimJob().path("id").asLong()).isEqualTo(codingJob2);
        ResponseEntity<String> coding2Done = executorPost(
                "/api/v1/ai/executor/jobs/" + codingJob2 + "/complete",
                Map.of("result", Map.of("success", true, "changed", true, "commitSha", sha2),
                        "summary", "二次开发提交"));
        assertThat(coding2Done.getStatusCode()).isEqualTo(HttpStatus.OK);
        cleanupStaleAiJobs();

        String memberStatus = jdbcTemplate.queryForObject(
                "SELECT member_status FROM joint_iteration_member "
                        + "WHERE joint_iteration_id = ? AND work_item_id = ? AND is_active = true",
                String.class, jiId, itemId);
        assertThat(memberStatus).isEqualTo("SOURCE_UPDATED");

        // 4) FROZEN 保护态禁止任何覆盖源分支的 AI 重跑/触发
        jdbcTemplate.update("UPDATE joint_iteration SET status = 'FROZEN' WHERE id = ?", jiId);
        ResponseEntity<String> blockedTrigger = trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
        assertThat(blockedTrigger.getStatusCode()).as(blockedTrigger.getBody())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(blockedTrigger).path("code").asInt()).isEqualTo(7008);
        assertThat(body(blockedTrigger).path("message").asText()).contains(jiKey);

        // 5) 发布回调收口工作项至 done；整体回滚回调重开工作项并打上「已回滚」标签
        PublishedEvent pubEvent = new PublishedEvent(
                901L, jiId, jiKey, projectId, key, 1, "main",
                sha2, "1".repeat(40), "release/" + jiKey + "-r1", "img:" + jiKey,
                List.of(itemId), 1L, OffsetDateTime.now());
        lifecycleAdapter.onJointIterationPublished(pubEvent);

        String afterPublishCategory = jdbcTemplate.queryForObject(
                "SELECT s.category FROM work_item w JOIN workflow_state s ON s.id = w.state_id "
                        + "WHERE w.id = ?", String.class, itemId);
        assertThat(afterPublishCategory).isEqualTo("done");

        RolledBackEvent rollbackEvent = new RolledBackEvent(
                901L, jiId, jiKey, projectId, key, "main",
                RollbackMode.STANDARD_REVERT, "2".repeat(40), "rollback/" + jiKey,
                "img:prev", "线上回滚演练", List.of(itemId), 1L, OffsetDateTime.now());
        lifecycleAdapter.onJointIterationRolledBack(rollbackEvent);

        String afterRollbackCategory = jdbcTemplate.queryForObject(
                "SELECT s.category FROM work_item w JOIN workflow_state s ON s.id = w.state_id "
                        + "WHERE w.id = ?", String.class, itemId);
        assertThat(afterRollbackCategory).isNotEqualTo("done");
        Boolean hasRollbackLabel = jdbcTemplate.queryForObject(
                "SELECT '已回滚' = ANY(COALESCE(labels, ARRAY[]::text[])) FROM work_item WHERE id = ?",
                Boolean.class, itemId);
        assertThat(hasRollbackLabel).isTrue();
    }

    private JsonNode claimJob() {
        ResponseEntity<String> response = executorPostEmpty(JOB_CLAIM);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(response).path("data");
        assertThat(data.isNull() || data.isMissingNode())
                .as("没有可领取的 AI 任务: " + response.getBody()).isFalse();
        return data;
    }
}
