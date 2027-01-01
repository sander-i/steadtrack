package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.steadtrack.ai.AiTestSupport;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.QueueDriftPolicy;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.service.PublishQueueService;
import com.steadtrack.release.service.ReleaseRollbackService;
import com.steadtrack.release.service.ReleaseRollbackService.SafeReapplyPlan;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 联合迭代发布体系六大核心不变量全链路回归集成测试（真实 PostgreSQL 16 + 随机端口 HTTP + 受控 GitLab HTTP 端点）。
 */
class JointIterationInvariantsIT extends AiTestSupport {

    private static final String GITLAB_TOKEN = "glpat-invariants-test-token";
    private static final String BASE_S0 = "1000000000000000000000000000000000000000";
    private static final String BASE_S1 = "1111111111111111111111111111111111111111";
    private static final String BASE_S2 = "1222222222222222222222222222222222222222";

    private static final String SHA_TASK1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_TASK2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_TASK3 = "cccccccccccccccccccccccccccccccccccccccc";
    private static final String SHA_RES_2 = "2222222222222222222222222222222222222222";
    private static final String SHA_RES_3 = "3333333333333333333333333333333333333333";

    private static final ControlledGitLabServer GITLAB = new ControlledGitLabServer();

    static {
        GITLAB.start();
    }

    @Autowired
    private PublishQueueService publishQueueService;

    @Autowired
    private ReleaseRollbackService rollbackService;

    @DynamicPropertySource
    static void registerReleaseGitLabProperties(DynamicPropertyRegistry registry) {
        registry.add("steadtrack.release.gitlab-base-url", GITLAB::baseUrl);
        registry.add("steadtrack.release.gitlab-token", () -> GITLAB_TOKEN);
        registry.add("steadtrack.release.artifact-promote.base-url", GITLAB::baseUrl);
        registry.add("steadtrack.release.artifact-promote.token", () -> GITLAB_TOKEN);
    }

    @BeforeEach
    void resetStateBefore() {
        cleanupStaleAiJobs();
        cleanupStaleReleaseRuns();
        GITLAB.reset();
    }

    @AfterEach
    void resetStateAfter() {
        cleanupStaleAiJobs();
        cleanupStaleReleaseRuns();
    }

    private void cleanupStaleReleaseRuns() {
        jdbcTemplate.update(
                "UPDATE joint_iteration_run SET status = 'CANCELED', lease_owner = NULL, "
                        + "lease_expires_at = NULL, finished_at = now(), updated_at = now() "
                        + "WHERE status IN ('QUEUED', 'RUNNING')");
    }

    @Test
    void projectBranchesReturnShortNamesAndForwardSearchToGitLab() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String pid = String.valueOf(1000 + projectId);
        configureReleaseProject(admin, key, pid);
        GITLAB.setBranchHead(pid, "main", BASE_S0);
        GITLAB.setBranchHead(pid, "release/v2", SHA_TASK1);

        var response = exchange("/api/v1/projects/" + key + "/releases/branches?keyword=release",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(response).path("data");
        assertThat(data.path("defaultBranch").asText()).isEqualTo("main");
        assertThat(data.path("branches")).hasSize(1);
        assertThat(data.path("branches").get(0).asText()).isEqualTo("release/v2");
    }

    /**
     * 端到端 HTTP 全流程 + 不变量 1（零嵌套）+ 不变量 6（整体回滚、工作项重开与防丢代码校验）。
     */
    @Test
    void invariant1_zeroNestingAndEndToEndAiHumanLifecycleWithRollbackAndSafeReapply() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String gitlabPid = String.valueOf(1000 + projectId);
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S0);
        configureReleaseProject(admin, key, gitlabPid);

        // AI 任务 1 与 AI 任务 2 走完整 CODING -> TESTING -> ACCEPTANCE 自动入候选池
        String item1Key = createRequirement(admin, key, "AI 订单接口").path("itemKey").asText();
        long item1Id = workItemIdByKey(item1Key);
        completeAiToAcceptance(admin, item1Key, SHA_TASK1,
                List.of("backend/src/Order.java", "shared/config.yml"),
                List.of("mvn test -Dtest=OrderTest"));

        String item2Key = createRequirement(admin, key, "AI 库存扣减").path("itemKey").asText();
        long item2Id = workItemIdByKey(item2Key);
        completeAiToAcceptance(admin, item2Key, SHA_TASK2,
                List.of("backend/src/Stock.java", "shared/config.yml"),
                List.of("mvn test -Dtest=StockTest"));

        // 人工任务 3 通过候选池 HTTP API 登记
        String item3Key = createRequirement(admin, key, "人工结算展示").path("itemKey").asText();
        long item3Id = workItemIdByKey(item3Key);
        String humanBranch = "feat/" + item3Key;
        GITLAB.setBranchHead(gitlabPid, humanBranch, SHA_TASK3);
        ResponseEntity<String> regResp = exchange("/api/v1/projects/" + key + "/releases/candidates",
                HttpMethod.POST,
                jsonEntity(Map.of(
                        "workItemId", item3Id,
                        "sourceBranch", humanBranch,
                        "changedFiles", List.of("frontend/Settle.vue", "shared/config.yml"),
                        "acceptanceTestCommands", List.of("pnpm test:settle"),
                        "acceptanceTestsRef", "人工自测通过",
                        "requirementSpecRef", "结算页调整"), admin));
        assertThat(regResp.getStatusCode()).as(regResp.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(regResp).path("data").path("producerType").asText()).isEqualTo("HUMAN");

        // 在 GitLab 登记单任务遗留 opened MR，校验发布成功后由 AiReleaseLifecycleAdapter 自动关闭
        long singleMr1 = GITLAB.registerOpenedMr(gitlabPid, "agent/" + item1Key, "main", SHA_TASK1);
        long singleMr2 = GITLAB.registerOpenedMr(gitlabPid, "agent/" + item2Key, "main", SHA_TASK2);
        long singleMr3 = GITLAB.registerOpenedMr(gitlabPid, humanBranch, "main", SHA_TASK3);

        // 查询候选池应包含 3 条 AVAILABLE 记录（AI + HUMAN）
        ResponseEntity<String> candList = exchange(
                "/api/v1/projects/" + key + "/releases/candidates?status=AVAILABLE",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(candList.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(candList).path("data")).hasSize(3);

        // 创建联合迭代集（autoPrecheck=true）-> 生成 r1
        ResponseEntity<String> createResp = exchange("/api/v1/projects/" + key + "/releases",
                HttpMethod.POST,
                jsonEntity(Map.of(
                        "title", "三需求联合发布",
                        "baseRef", "main",
                        "workItemIds", List.of(item1Id, item2Id, item3Id),
                        "autoPrecheck", true,
                        "idempotencyKey", "ji-e2e-" + key), admin));
        assertThat(createResp.getStatusCode()).as(createResp.getBody()).isEqualTo(HttpStatus.CREATED);
        long jiId = body(createResp).path("data").path("id").asLong();
        assertThat(body(createResp).path("data").path("currentRevision").asInt()).isEqualTo(1);
        assertThat(body(createResp).path("data").path("selectedRevision").path("status").asText())
                .isEqualTo("PRECHECKING");

        // r1 预检命中 shared/config.yml 并发冲突（task2 与 task1 冲突，task3 与 task1/task2 冲突）
        JsonNode preRun1 = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        assertThat(preRun1.path("revision").asInt()).isEqualTo(1);
        completeReleaseRun(preRun1.path("id").asLong(), Map.of(
                "passed", false,
                "baseSha", BASE_S0,
                "l1Conflicts", List.of(
                        Map.of("workItemId", item2Id, "itemKey", item2Key, "mergeOrder", 2,
                                "sourceSha", SHA_TASK2, "effectiveSha", SHA_TASK2,
                                "conflictWithWorkItemIds", List.of(item1Id),
                                "conflictFiles", List.of("shared/config.yml")),
                        Map.of("workItemId", item3Id, "itemKey", item3Key, "mergeOrder", 3,
                                "sourceSha", SHA_TASK3, "effectiveSha", SHA_TASK3,
                                "conflictWithWorkItemIds", List.of(item1Id, item2Id),
                                "conflictFiles", List.of("shared/config.yml"))),
                "migrationCollisions", List.of(),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "MEDIUM",
                "summary", "shared/config.yml 存在三方冲突"));

        // main 第一次前进 -> rebase-base 生成 r2（r1 置 SUPERSEDED）
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S1);
        ResponseEntity<String> rebase1 = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/rebase-base",
                HttpMethod.POST, jsonEntity(Map.of("reason", "main 第一次前进"), admin));
        assertThat(rebase1.getStatusCode()).as(rebase1.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(rebase1).path("data").path("currentRevision").asInt()).isEqualTo(2);

        // r2 预检仍然冲突（3 个任务），随后通过 AI 与人工分别解决冲突 -> 生成 r3、r4
        JsonNode preRun2 = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        completeReleaseRun(preRun2.path("id").asLong(), Map.of(
                "passed", false,
                "baseSha", BASE_S1,
                "l1Conflicts", List.of(
                        Map.of("workItemId", item2Id, "itemKey", item2Key, "mergeOrder", 2,
                                "sourceSha", SHA_TASK2, "effectiveSha", SHA_TASK2,
                                "conflictWithWorkItemIds", List.of(item1Id),
                                "conflictFiles", List.of("shared/config.yml"))),
                "migrationCollisions", List.of(),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "MEDIUM",
                "summary", "r2 仍存在冲突"));

        // 解决 task2 冲突（AI 派发）-> 生成 r3
        ResponseEntity<String> resolve2Resp = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/resolve-conflicts",
                HttpMethod.POST, jsonEntity(Map.of(
                        "mode", "AI",
                        "memberWorkItemId", item2Id), admin));
        assertThat(resolve2Resp.getStatusCode()).as(resolve2Resp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode resolveRun2 = claimReleaseRun(projectId, "RELEASE_RESOLVE");
        String hash2 = resolveRun2.path("payload").path("resolvedAgainstHash").asText();
        completeReleaseRun(resolveRun2.path("id").asLong(), Map.of(
                "resolved", true,
                "resolutionKey", resolveRun2.path("payload").path("resolutionKey").asText(),
                "resolutionBranch", "resolve/ji-" + jiId + "/" + item2Key + "/r2",
                "resolvedCommitSha", SHA_RES_2,
                "resolvedAgainstHash", hash2,
                "decisionSummary", "合并 task1 与 task2 配置",
                "testResults", List.of(
                        Map.of("workItemId", item1Id, "itemKey", item1Key, "passed", true),
                        Map.of("workItemId", item2Id, "itemKey", item2Key, "passed", true)),
                "allTestsPassed", true,
                "suggestedRiskLevel", "MEDIUM",
                "modifiedFiles", List.of("shared/config.yml")));

        // main 第二次前进并 rebase-base -> 生成 r4
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S2);
        ResponseEntity<String> rebase2 = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/rebase-base",
                HttpMethod.POST, jsonEntity(Map.of("reason", "main 第二次前进"), admin));
        assertThat(rebase2.getStatusCode()).as(rebase2.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(rebase2).path("data").path("currentRevision").asInt()).isEqualTo(4);

        // 校验不变量 1（零嵌套）：全程仅 1 个 JointIteration，r1~r3 全部 SUPERSEDED，成员严格扁平
        Integer jiCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM joint_iteration WHERE project_id = ?",
                Integer.class, projectId);
        assertThat(jiCount).isEqualTo(1);
        List<String> histStatuses = jdbcTemplate.queryForList(
                "SELECT status FROM joint_iteration_revision "
                        + "WHERE joint_iteration_id = ? AND revision < 4 ORDER BY revision",
                String.class, jiId);
        assertThat(histStatuses).containsExactly("SUPERSEDED", "SUPERSEDED", "SUPERSEDED");

        // 历史 revision=1 只读查询且禁止变更
        ResponseEntity<String> rev1View = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "?revision=1",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(rev1View.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(rev1View).path("data").path("selectedRevision").path("status").asText())
                .isEqualTo("SUPERSEDED");
        assertThat(body(rev1View).path("data").path("capabilities").path("canEditMembers")
                .asBoolean()).isFalse();
        assertThat(body(rev1View).path("data").path("selectedRevision").path("members")).hasSize(3);

        // 在 r4 重新完成预检 -> 构建验证 -> 审批冻结 -> 原子发布 -> 整体回滚
        String simTree = "9999999999999999999999999999999999999999";
        String intHead = "8888888888888888888888888888888888888888";
        String releaseCommit = "7777777777777777777777777777777777777777";
        String rollbackCommit = "6666666666666666666666666666666666666666";

        JsonNode preRun4 = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        assertThat(preRun4.path("revision").asInt()).isEqualTo(4);
        completeReleaseRun(preRun4.path("id").asLong(), Map.of(
                "passed", true,
                "baseSha", BASE_S2,
                "simulatedTreeSha", simTree,
                "l1Conflicts", List.of(),
                "migrationCollisions", List.of(),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "LOW"));

        long intMrIid = GITLAB.registerOpenedMr(
                gitlabPid, "integration/ji-" + jiId + "/r4", "main", intHead);
        JsonNode buildRun4 = claimReleaseRun(projectId, "RELEASE_BUILD_VERIFY");
        completeReleaseRun(buildRun4.path("id").asLong(), Map.ofEntries(
                Map.entry("passed", true),
                Map.entry("baseSha", BASE_S2),
                Map.entry("integrationBranch", "integration/ji-" + jiId + "/r4"),
                Map.entry("integrationHeadSha", intHead),
                Map.entry("verifiedTreeSha", simTree),
                Map.entry("mrIid", intMrIid),
                Map.entry("mrUrl", "https://gitlab.example.com/mr/" + intMrIid),
                Map.entry("artifactRef", "rc-ji" + jiId + "-r4-99999999"),
                Map.entry("previewUrl", "https://preview.example.com/ji-" + jiId + "-r4"),
                Map.entry("detectedRollbackMode", "STANDARD_REVERT"),
                Map.entry("containsDbMigration", false)));

        ResponseEntity<String> freezeResp = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true, "note", "批准发布"), admin));
        assertThat(freezeResp.getStatusCode()).as(freezeResp.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(freezeResp).path("data").path("status").asText()).isEqualTo("PUBLISHING");

        GITLAB.setCommitTree(gitlabPid, releaseCommit, simTree);
        GITLAB.setBranchHead(gitlabPid, "main", releaseCommit);
        JsonNode pubRun = claimReleaseRun(projectId, "RELEASE_PUBLISH");
        completeReleaseRun(pubRun.path("id").asLong(), Map.of(
                "published", true,
                "releaseCommitSha", releaseCommit,
                "verifiedTreeSha", simTree,
                "releaseTag", "release/JI-" + jiId + "-r4",
                "artifactRef", "rc-ji" + jiId + "-r4-99999999",
                "cleanedBranches", List.of("integration/ji-" + jiId + "/r4")));

        ResponseEntity<String> publishedDetail = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId, HttpMethod.GET, emptyEntity(admin));
        assertThat(body(publishedDetail).path("data").path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(body(publishedDetail).path("data").path("releaseSnapshot").path("releaseTag").asText())
                .isEqualTo("release/JI-" + jiId + "-r4");

        // 工作项已自动流转为 done，且原单任务遗留 MR 已被关闭
        for (String itemKey : List.of(item1Key, item2Key, item3Key)) {
            JsonNode itemView = body(exchange("/api/v1/work-items/" + itemKey,
                    HttpMethod.GET, emptyEntity(admin))).path("data");
            assertThat(itemView.path("stateCategory").asText()).isEqualTo("done");
        }
        assertThat(GITLAB.getMrState(gitlabPid, singleMr1)).isEqualTo("closed");
        assertThat(GITLAB.getMrState(gitlabPid, singleMr2)).isEqualTo("closed");
        assertThat(GITLAB.getMrState(gitlabPid, singleMr3)).isEqualTo("closed");

        // 触发整体回滚 -> 执行 ROLLBACK -> 状态置 ROLLED_BACK、工作项重开并打「已回滚」标签
        ResponseEntity<String> rbDispatch = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/rollback",
                HttpMethod.POST, jsonEntity(Map.of("reason", "回归故障"), admin));
        assertThat(rbDispatch.getStatusCode()).as(rbDispatch.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode rbRun = claimReleaseRun(projectId, "RELEASE_ROLLBACK");
        completeReleaseRun(rbRun.path("id").asLong(), Map.of(
                "rolledBack", true,
                "rollbackCommitSha", rollbackCommit,
                "rollbackTag", "rollback/JI-" + jiId,
                "restoredArtifactRef", "release:prev",
                "summary", "回滚完成"));

        ResponseEntity<String> rolledBackDetail = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId, HttpMethod.GET, emptyEntity(admin));
        assertThat(body(rolledBackDetail).path("data").path("status").asText())
                .isEqualTo("ROLLED_BACK");
        assertThat(body(rolledBackDetail).path("data").path("releaseSnapshot").path("rolledBack")
                .asBoolean()).isTrue();
        for (String itemKey : List.of(item1Key, item2Key, item3Key)) {
            JsonNode itemView = body(exchange("/api/v1/work-items/" + itemKey,
                    HttpMethod.GET, emptyEntity(admin))).path("data");
            assertThat(itemView.path("stateCategory").asText()).isNotEqualTo("done");
            List<String> labels = new ArrayList<>();
            itemView.path("labels").forEach(l -> labels.add(l.asText()));
            assertThat(labels).contains("已回滚");
        }

        // 防丢代码校验：若尝试重用曾被 revert 的旧分支 SHA_TASK1 二次重发，必须给出 cherry-pick 重放计划
        GITLAB.setBranchHead(gitlabPid, "main", rollbackCommit);
        Optional<SafeReapplyPlan> reapplyPlan = rollbackService.checkSafeReapplyRequirement(
                item1Id, item1Key, SHA_TASK1);
        assertThat(reapplyPlan).isPresent();
        assertThat(reapplyPlan.get().requiresReplay()).isTrue();
        assertThat(reapplyPlan.get().latestBaseSha()).isEqualTo(rollbackCommit);
        assertThat(reapplyPlan.get().warning()).contains("静默丢弃代码");
        assertThat(String.join("\n", reapplyPlan.get().gitCommands()))
                .contains("git cherry-pick " + SHA_TASK1);
    }

    /**
     * 不变量 2（依赖失效防偷渡）：移除前序 task1 后，下游 task2 的 effective_sha 强制重置回 source_sha、
     * resolution_id 清空且成员状态标 INVALIDATED，绝不偷渡 task1 代码。
     */
    @Test
    void invariant2_removingPrecedingMemberInvalidatesDownstreamResolutionWithoutSmugglingCode() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String gitlabPid = String.valueOf(1000 + projectId);
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S0);
        configureReleaseProject(admin, key, gitlabPid);

        long item1Id = registerManualItem(admin, key, gitlabPid, "任务1", "feat/t1", SHA_TASK1,
                List.of("shared.txt"));
        long item2Id = registerManualItem(admin, key, gitlabPid, "任务2", "feat/t2", SHA_TASK2,
                List.of("shared.txt"));
        long item3Id = registerManualItem(admin, key, gitlabPid, "任务3", "feat/t3", SHA_TASK3,
                List.of("shared.txt"));

        ResponseEntity<String> created = exchange("/api/v1/projects/" + key + "/releases",
                HttpMethod.POST, jsonEntity(Map.of(
                        "title", "防偷渡验证",
                        "baseRef", "main",
                        "workItemIds", List.of(item1Id, item2Id, item3Id),
                        "autoPrecheck", true), admin));
        long jiId = body(created).path("data").path("id").asLong();

        // r1 预检命中 task2 与 task1 冲突
        JsonNode preRun = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        String item2Key = body(created).path("data").path("selectedRevision").path("members")
                .get(1).path("itemKey").asText();
        completeReleaseRun(preRun.path("id").asLong(), Map.of(
                "passed", false,
                "baseSha", BASE_S0,
                "l1Conflicts", List.of(Map.of(
                        "workItemId", item2Id, "itemKey", item2Key, "mergeOrder", 2,
                        "sourceSha", SHA_TASK2, "effectiveSha", SHA_TASK2,
                        "conflictWithWorkItemIds", List.of(item1Id),
                        "conflictFiles", List.of("shared.txt"))),
                "migrationCollisions", List.of(),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "MEDIUM"));

        // 人工登记 task2 基于 [task1] 的冲突解决提交 SHA_RES_2 -> 生成 r2
        String resBranch = "resolve/ji-" + jiId + "/" + item2Key + "/r1";
        GITLAB.setBranchHead(gitlabPid, resBranch, SHA_RES_2);
        ResponseEntity<String> resolveResp = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/resolve-conflicts",
                HttpMethod.POST, jsonEntity(Map.of(
                        "mode", "HUMAN",
                        "memberWorkItemId", item2Id,
                        "resolutionBranch", resBranch,
                        "resolvedCommitSha", SHA_RES_2,
                        "decisionSummary", "合并 task1 与 task2",
                        "suggestedRiskLevel", "MEDIUM"), admin));
        assertThat(resolveResp.getStatusCode()).as(resolveResp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode r2Data = body(resolveResp).path("data");
        assertThat(r2Data.path("currentRevision").asInt()).isEqualTo(2);
        JsonNode r2Task2 = r2Data.path("selectedRevision").path("members").get(1);
        assertThat(r2Task2.path("effectiveSha").asText()).isEqualTo(SHA_RES_2);
        assertThat(r2Task2.path("resolvedAgainstHash").asText()).isNotBlank();
        long resId = r2Task2.path("resolutionId").asLong();
        assertThat(resId).isPositive();

        // 移出前序成员 task1 -> 生成 r3
        ResponseEntity<String> removeResp = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/members",
                HttpMethod.PUT, jsonEntity(Map.of(
                        "action", "REMOVE",
                        "targetWorkItemId", item1Id,
                        "reason", "task1 需求撤回"), admin));
        assertThat(removeResp.getStatusCode()).as(removeResp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode r3Data = body(removeResp).path("data");
        assertThat(r3Data.path("currentRevision").asInt()).isEqualTo(3);

        JsonNode r3Task2 = r3Data.path("selectedRevision").path("members").get(0);
        assertThat(r3Task2.path("workItemId").asLong()).isEqualTo(item2Id);
        assertThat(r3Task2.path("effectiveSha").asText()).isEqualTo(SHA_TASK2);
        assertThat(r3Task2.path("sourceSha").asText()).isEqualTo(SHA_TASK2);
        assertThat(r3Task2.path("resolutionId").isNull() || r3Task2.path("resolutionId").isMissingNode())
                .isTrue();
        assertThat(r3Task2.path("resolvedAgainstHash").isNull()
                || r3Task2.path("resolvedAgainstHash").isMissingNode()).isTrue();
        assertThat(r3Task2.path("memberStatus").asText()).isEqualTo("INVALIDATED");

        // 原冲突解决记录在数据库中已标记 INVALIDATED
        String resStatus = jdbcTemplate.queryForObject(
                "SELECT approval_status FROM joint_iteration_conflict_resolution WHERE id = ?",
                String.class, resId);
        assertThat(resStatus).isEqualTo("INVALIDATED");
    }

    /**
     * 不变量 3（树哈希强一致 & 队列锁释放不卡死）：
     * 远端 tree_sha 失配（9008）与 base_sha 漂移（9007）均强制阻断原子发布并释放队列锁。
     */
    @Test
    void invariant3_treeShaMismatchAndBaseDriftBlockPublishWithoutDeadlockingQueue() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String gitlabPid = String.valueOf(1000 + projectId);
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S0);
        configureReleaseProject(admin, key, gitlabPid);

        long item1Id = registerManualItem(admin, key, gitlabPid, "树哈希校验任务1", "feat/tree1",
                SHA_TASK1, List.of("src/A.java"));
        long ji1 = createPrecheckAndBuildReady(admin, key, projectId, gitlabPid,
                "树哈希失配验证", List.of(item1Id), BASE_S0, "tree_expected_1", "head_1");

        // 冻结并入队 -> 进入 PUBLISHING
        ResponseEntity<String> freeze1 = exchange(
                "/api/v1/projects/" + key + "/releases/" + ji1 + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin));
        assertThat(body(freeze1).path("data").path("status").asText()).isEqualTo("PUBLISHING");

        // 模拟合并后远端 tree_sha 被篡改，执行器上报 complete 时服务端强制阻断返回 9008
        JsonNode pubRun1 = claimReleaseRun(projectId, "RELEASE_PUBLISH");
        String attemptKey1 = "run-" + pubRun1.path("id").asLong() + "-attempt-1";
        ResponseEntity<String> tamperedComplete = executorPost(
                "/api/v1/release/executor/runs/" + pubRun1.path("id").asLong() + "/complete",
                Map.of("attemptKey", attemptKey1,
                        "summary", "tampered",
                        "result", Map.of(
                                "published", true,
                                "releaseCommitSha", "c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1",
                                "verifiedTreeSha", "tampered_tree_sha_9999",
                                "releaseTag", "release/JI-" + ji1 + "-r1")));
        assertThat(tamperedComplete.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(tamperedComplete).path("code").asInt()).isEqualTo(9008);

        // 校验集合已退出 PUBLISHING（队列锁已释放不卡死）
        JsonNode ji1After = body(exchange("/api/v1/projects/" + key + "/releases/" + ji1,
                HttpMethod.GET, emptyEntity(admin))).path("data");
        assertThat(ji1After.path("status").asText()).isEqualTo("ACTIVE");

        // 第二个集合使用网关直接发布时遇到 base_sha 并发前进 -> 返回 9007 且队列锁释放
        long item2Id = registerManualItem(admin, key, gitlabPid, "基线漂移任务2", "feat/tree2",
                SHA_TASK2, List.of("src/B.java"));
        long ji2 = createPrecheckAndBuildReady(admin, key, projectId, gitlabPid,
                "基线漂移验证", List.of(item2Id), BASE_S0, "tree_expected_2", "head_2");
        ResponseEntity<String> freeze2 = exchange(
                "/api/v1/projects/" + key + "/releases/" + ji2 + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin));
        assertThat(body(freeze2).path("data").path("status").asText()).isEqualTo("PUBLISHING");

        // 模拟竞态导致远端 main 已推进到 BASE_S1
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S1);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> publishQueueService.executeAtomicPublishViaGateway(ji2, 1L))
                .isInstanceOf(com.steadtrack.common.web.BusinessException.class)
                .satisfies(ex -> assertThat(((com.steadtrack.common.web.BusinessException) ex)
                        .getErrorCode().code()).isEqualTo(9007));

        JsonNode ji2After = body(exchange("/api/v1/projects/" + key + "/releases/" + ji2,
                HttpMethod.GET, emptyEntity(admin))).path("data");
        assertThat(ji2After.path("status").asText()).isEqualTo("ACTIVE");

        // 验证队列已彻底空闲，后续新集合可以正常入队拿锁
        ResponseEntity<String> queueResp = exchange(
                "/api/v1/projects/" + key + "/releases/queue?baseRef=main",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(body(queueResp).path("data").path("publishing").isNull()).isTrue();
    }

    /**
     * 不变量 4（风险不可降级）：命中 db/migration/** 时即使执行器自报 LOW，规则引擎仍强制锁定 HIGH，
     * 未人工审批冲突解决前冻结被 9010 阻断；审批通过后允许冻结。
     */
    @Test
    void invariant4_highRiskRuleCannotBeDowngradedAndBlocksFreezeUntilApproved() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String gitlabPid = String.valueOf(1000 + projectId);
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S0);
        configureReleaseProject(admin, key, gitlabPid);

        long item1Id = registerManualItem(admin, key, gitlabPid, "迁移脚本任务1", "feat/mig1",
                SHA_TASK1, List.of("backend/src/main/resources/db/migration/V98__a.sql"));
        long item2Id = registerManualItem(admin, key, gitlabPid, "迁移脚本任务2", "feat/mig2",
                SHA_TASK2, List.of("backend/src/main/resources/db/migration/V98__b.sql"));

        ResponseEntity<String> created = exchange("/api/v1/projects/" + key + "/releases",
                HttpMethod.POST, jsonEntity(Map.of(
                        "title", "高风险迁移验证",
                        "baseRef", "main",
                        "workItemIds", List.of(item1Id, item2Id),
                        "autoPrecheck", true), admin));
        long jiId = body(created).path("data").path("id").asLong();
        assertThat(body(created).path("data").path("selectedRevision").path("ruleRiskLevel")
                .asText()).isEqualTo("HIGH");

        String item2Key = body(created).path("data").path("selectedRevision").path("members")
                .get(1).path("itemKey").asText();
        JsonNode preRun = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        // 执行器自报 LOW 且存在迁移版本号碰撞
        completeReleaseRun(preRun.path("id").asLong(), Map.of(
                "passed", false,
                "baseSha", BASE_S0,
                "l1Conflicts", List.of(Map.of(
                        "workItemId", item2Id, "itemKey", item2Key, "mergeOrder", 2,
                        "sourceSha", SHA_TASK2, "effectiveSha", SHA_TASK2,
                        "conflictWithWorkItemIds", List.of(item1Id),
                        "conflictFiles", List.of("backend/src/main/resources/db/migration/V98__b.sql"))),
                "migrationCollisions", List.of(Map.of(
                        "migrationVersion", "V98",
                        "files", List.of("backend/src/main/resources/db/migration/V98__a.sql",
                                "backend/src/main/resources/db/migration/V98__b.sql"),
                        "workItemIds", List.of(item1Id, item2Id))),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "LOW"));

        // AI 解决冲突时也故意自报 suggestedRiskLevel = LOW
        exchange("/api/v1/projects/" + key + "/releases/" + jiId + "/resolve-conflicts",
                HttpMethod.POST, jsonEntity(Map.of("mode", "AI", "memberWorkItemId", item2Id), admin));
        JsonNode resolveRun = claimReleaseRun(projectId, "RELEASE_RESOLVE");
        String hash = resolveRun.path("payload").path("resolvedAgainstHash").asText();
        completeReleaseRun(resolveRun.path("id").asLong(), Map.of(
                "resolved", true,
                "resolutionKey", resolveRun.path("payload").path("resolutionKey").asText(),
                "resolutionBranch", "resolve/ji-" + jiId + "/" + item2Key + "/r1",
                "resolvedCommitSha", SHA_RES_2,
                "resolvedAgainstHash", hash,
                "decisionSummary", "重命名为 V99 并保留逻辑",
                "testResults", List.of(Map.of("workItemId", item2Id, "itemKey", item2Key, "passed", true)),
                "allTestsPassed", true,
                "suggestedRiskLevel", "LOW",
                "modifiedFiles", List.of("backend/src/main/resources/db/migration/V99__b.sql")));

        // r2 预检通过 & 构建验证通过（READY）
        JsonNode preRun2 = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        completeReleaseRun(preRun2.path("id").asLong(), Map.of(
                "passed", true,
                "baseSha", BASE_S0,
                "simulatedTreeSha", "4444444444444444444444444444444444444444",
                "l1Conflicts", List.of(),
                "migrationCollisions", List.of(),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "LOW"));
        JsonNode buildRun2 = claimReleaseRun(projectId, "RELEASE_BUILD_VERIFY");
        completeReleaseRun(buildRun2.path("id").asLong(), Map.of(
                "passed", true,
                "baseSha", BASE_S0,
                "integrationBranch", "integration/ji-" + jiId + "/r2",
                "integrationHeadSha", "5555555555555555555555555555555555555555",
                "verifiedTreeSha", "4444444444444444444444444444444444444444",
                "mrIid", 301L,
                "containsDbMigration", true,
                "detectedRollbackMode", "FORWARD_FIX_ONLY"));

        ResponseEntity<String> r2Detail = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId, HttpMethod.GET, emptyEntity(admin));
        JsonNode rev2 = body(r2Detail).path("data").path("selectedRevision");
        assertThat(rev2.path("ruleRiskLevel").asText()).isEqualTo("HIGH");
        assertThat(rev2.path("riskLevel").asText()).isEqualTo("HIGH");
        long resolutionId = rev2.path("conflictResolutions").get(0).path("id").asLong();
        assertThat(rev2.path("conflictResolutions").get(0).path("finalRiskLevel").asText())
                .isEqualTo("HIGH");
        assertThat(rev2.path("conflictResolutions").get(0).path("approvalStatus").asText())
                .isEqualTo("PENDING");

        // 未人工审批冲突解决前严禁冻结入队 -> 9010
        ResponseEntity<String> blockedFreeze = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin));
        assertThat(blockedFreeze.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(blockedFreeze).path("code").asInt()).isEqualTo(9010);

        // 人工审批批准冲突解决后 -> 冻结成功
        ResponseEntity<String> approved = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId
                        + "/resolutions/" + resolutionId + "/approve",
                HttpMethod.POST, jsonEntity(Map.of("approved", true, "note", "人工确认安全"), admin));
        assertThat(approved.getStatusCode()).as(approved.getBody()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> allowedFreeze = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", false), admin));
        assertThat(allowedFreeze.getStatusCode()).as(allowedFreeze.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(allowedFreeze).path("data").path("status").asText()).isEqualTo("FROZEN");

        // 补充验证：FORWARD_FIX_ONLY 快照触发回滚 -> 被 9014 拒绝（不变量 6）
        // 复用 r2 前先解冻或直接对已冻结集合重新入队发布
        ResponseEntity<String> unfreezeForPub = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/unfreeze",
                HttpMethod.POST, jsonEntity(Map.of("reason", "准备入队"), admin));
        assertThat(unfreezeForPub.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> freezeAndPub = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin));
        assertThat(freezeAndPub.getStatusCode()).as(freezeAndPub.getBody()).isEqualTo(HttpStatus.OK);
        GITLAB.setCommitTree(gitlabPid, "abababababababababababababababababababab",
                "4444444444444444444444444444444444444444");
        GITLAB.setBranchHead(gitlabPid, "main", "abababababababababababababababababababab");
        JsonNode pubRun = claimReleaseRun(projectId, "RELEASE_PUBLISH");
        completeReleaseRun(pubRun.path("id").asLong(), Map.of(
                "published", true,
                "releaseCommitSha", "abababababababababababababababababababab",
                "verifiedTreeSha", "4444444444444444444444444444444444444444",
                "releaseTag", "release/JI-" + jiId + "-r2",
                "artifactRef", "rc-ji" + jiId + "-r2"));

        ResponseEntity<String> forwardFixBlock = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId + "/rollback",
                HttpMethod.POST, jsonEntity(Map.of("reason", "尝试回滚不可逆 DDL"), admin));
        assertThat(forwardFixBlock.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(forwardFixBlock).path("code").asInt()).isEqualTo(9014);
    }

    /**
     * 不变量 5（队列防雪崩）：
     * 1) AUTO_REVERIFY_INHERIT 下 JI-1 发布推进 S0 -> S1 后，JI-2 自动基于 S1 生成 r2 并继承审批自动推进发布；
     * 2) STRICT_REAPPROVE 下 JI-3 发布推进 S1 -> S2 后，JI-4 自动生成 r2 并退回 ACTIVE 待人工重批。
     */
    @Test
    void invariant5_publishQueuePreventsAvalancheUnderBothDriftPolicies() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String gitlabPid = String.valueOf(1000 + projectId);
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S0);
        configureReleaseProject(admin, key, gitlabPid);

        // --- 策略 1：AUTO_REVERIFY_INHERIT ---
        long item1Id = registerManualItem(admin, key, gitlabPid, "队列A", "feat/qa", SHA_TASK1,
                List.of("src/Qa.java"));
        long item2Id = registerManualItem(admin, key, gitlabPid, "队列B", "feat/qb", SHA_TASK2,
                List.of("src/Qb.java"));

        long ji1 = createPrecheckAndBuildReady(admin, key, projectId, gitlabPid,
                "JI-1", List.of(item1Id), BASE_S0, "tree_a_1", "head_a_1");
        long ji2 = createPrecheckAndBuildReady(admin, key, projectId, gitlabPid,
                "JI-2", List.of(item2Id), BASE_S0, "tree_b_1", "head_b_1");

        // JI-1 先入队进入 PUBLISHING；JI-2 后入队处于 QUEUED
        assertThat(body(exchange("/api/v1/projects/" + key + "/releases/" + ji1 + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin)))
                .path("data").path("status").asText()).isEqualTo("PUBLISHING");
        JsonNode f2 = body(exchange("/api/v1/projects/" + key + "/releases/" + ji2 + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin))).path("data");
        assertThat(f2.path("status").asText()).isEqualTo("QUEUED");
        assertThat(f2.path("queuePosition").asInt()).isEqualTo(1);

        // JI-1 发布成功推进基线 S0 -> S1
        GITLAB.setCommitTree(gitlabPid, BASE_S1, "tree_a_1");
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S1);
        JsonNode pub1 = claimReleaseRun(projectId, "RELEASE_PUBLISH");
        completeReleaseRun(pub1.path("id").asLong(), Map.of(
                "published", true,
                "releaseCommitSha", BASE_S1,
                "verifiedTreeSha", "tree_a_1",
                "releaseTag", "release/JI-" + ji1 + "-r1",
                "artifactRef", "rc-ji" + ji1 + "-r1"));

        // JI-2 应自动基于 S1 生成 r2，保持 QUEUED 并自动派发 r2 PRECHECK
        JsonNode ji2AfterDrift = body(exchange("/api/v1/projects/" + key + "/releases/" + ji2,
                HttpMethod.GET, emptyEntity(admin))).path("data");
        assertThat(ji2AfterDrift.path("status").asText()).isEqualTo("QUEUED");
        assertThat(ji2AfterDrift.path("currentRevision").asInt()).isEqualTo(2);
        assertThat(ji2AfterDrift.path("selectedRevision").path("baseSha").asText()).isEqualTo(BASE_S1);
        assertThat(ji2AfterDrift.path("selectedRevision").path("status").asText())
                .isEqualTo("PRECHECKING");

        // 执行器完成 JI-2 r2 预检与构建验证（无冲突、无新增高风险）-> 自动继承审批进入 PUBLISHING
        JsonNode pre2 = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        assertThat(pre2.path("jointIterationId").asLong()).isEqualTo(ji2);
        assertThat(pre2.path("revision").asInt()).isEqualTo(2);
        completeReleaseRun(pre2.path("id").asLong(), Map.of(
                "passed", true,
                "baseSha", BASE_S1,
                "simulatedTreeSha", "tree_b_2",
                "l1Conflicts", List.of(),
                "migrationCollisions", List.of(),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "LOW"));

        JsonNode build2 = claimReleaseRun(projectId, "RELEASE_BUILD_VERIFY");
        assertThat(build2.path("jointIterationId").asLong()).isEqualTo(ji2);
        completeReleaseRun(build2.path("id").asLong(), Map.of(
                "passed", true,
                "baseSha", BASE_S1,
                "integrationBranch", "integration/ji-" + ji2 + "/r2",
                "integrationHeadSha", "head_b_2",
                "verifiedTreeSha", "tree_b_2",
                "mrIid", 502L));

        JsonNode ji2Publishing = body(exchange("/api/v1/projects/" + key + "/releases/" + ji2,
                HttpMethod.GET, emptyEntity(admin))).path("data");
        assertThat(ji2Publishing.path("status").asText()).isEqualTo("PUBLISHING");

        GITLAB.setCommitTree(gitlabPid, BASE_S2, "tree_b_2");
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S2);
        JsonNode pub2 = claimReleaseRun(projectId, "RELEASE_PUBLISH");
        assertThat(pub2.path("jointIterationId").asLong()).isEqualTo(ji2);
        completeReleaseRun(pub2.path("id").asLong(), Map.of(
                "published", true,
                "releaseCommitSha", BASE_S2,
                "verifiedTreeSha", "tree_b_2",
                "releaseTag", "release/JI-" + ji2 + "-r2",
                "artifactRef", "rc-ji" + ji2 + "-r2"));
        assertThat(body(exchange("/api/v1/projects/" + key + "/releases/" + ji2,
                HttpMethod.GET, emptyEntity(admin))).path("data").path("status").asText())
                .isEqualTo("PUBLISHED");

        // --- 策略 2：STRICT_REAPPROVE ---
        ResponseEntity<String> policyGet = exchange(
                "/api/v1/projects/" + key + "/releases/policy", HttpMethod.GET, emptyEntity(admin));
        String policyEtag = policyGet.getHeaders().getETag();
        ResponseEntity<String> policyPut = putWithIfMatch(
                "/api/v1/projects/" + key + "/releases/policy",
                Map.of("queueDriftPolicy", QueueDriftPolicy.STRICT_REAPPROVE.name()),
                admin, policyEtag);
        assertThat(policyPut.getStatusCode()).isEqualTo(HttpStatus.OK);

        long item3Id = registerManualItem(admin, key, gitlabPid, "队列C", "feat/qc", SHA_TASK1,
                List.of("src/Qc.java"));
        long item4Id = registerManualItem(admin, key, gitlabPid, "队列D", "feat/qd", SHA_TASK2,
                List.of("src/Qd.java"));
        long ji3 = createPrecheckAndBuildReady(admin, key, projectId, gitlabPid,
                "JI-3", List.of(item3Id), BASE_S2, "tree_c_1", "head_c_1");
        long ji4 = createPrecheckAndBuildReady(admin, key, projectId, gitlabPid,
                "JI-4", List.of(item4Id), BASE_S2, "tree_d_1", "head_d_1");

        exchange("/api/v1/projects/" + key + "/releases/" + ji3 + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin));
        exchange("/api/v1/projects/" + key + "/releases/" + ji4 + "/freeze",
                HttpMethod.POST, jsonEntity(Map.of("enqueueImmediately", true), admin));

        String baseS3 = "1333333333333333333333333333333333333333";
        GITLAB.setCommitTree(gitlabPid, baseS3, "tree_c_1");
        GITLAB.setBranchHead(gitlabPid, "main", baseS3);
        JsonNode pub3 = claimReleaseRun(projectId, "RELEASE_PUBLISH");
        completeReleaseRun(pub3.path("id").asLong(), Map.of(
                "published", true,
                "releaseCommitSha", baseS3,
                "verifiedTreeSha", "tree_c_1",
                "releaseTag", "release/JI-" + ji3 + "-r1",
                "artifactRef", "rc-ji" + ji3 + "-r1"));

        JsonNode ji4Strict = body(exchange("/api/v1/projects/" + key + "/releases/" + ji4,
                HttpMethod.GET, emptyEntity(admin))).path("data");
        assertThat(ji4Strict.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(ji4Strict.path("currentRevision").asInt()).isEqualTo(2);
        assertThat(ji4Strict.path("frozenRevision").isNull()).isTrue();
        assertThat(ji4Strict.path("queuePosition").isNull()).isTrue();
        assertThat(ji4Strict.path("selectedRevision").path("baseSha").asText()).isEqualTo(baseS3);
    }

    /**
     * 真实 PostgreSQL 16 并发约束与唯一索引测试：
     * 1) V31 uk_ji_member_active_work_item 并发防重（同一工作项不可同时加入两个活跃集合）；
     * 2) uk_ji_publishing_per_branch 保证同分支最多 1 个 PUBLISHING。
     */
    @Test
    void postgresUniqueIndexesEnforceSingleActiveOwnershipAndSinglePublishingPerBranch()
            throws Exception {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String gitlabPid = String.valueOf(1000 + projectId);
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S0);
        configureReleaseProject(admin, key, gitlabPid);

        long sharedItemId = registerManualItem(admin, key, gitlabPid, "并发独占任务",
                "feat/exclusive", SHA_TASK1, List.of("src/Ex.java"));

        // 并发两个线程尝试用同一 workItemId 创建联合迭代集
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return exchange("/api/v1/projects/" + key + "/releases",
                            HttpMethod.POST, jsonEntity(Map.of(
                                    "title", "并发集合-" + idx,
                                    "baseRef", "main",
                                    "workItemIds", List.of(sharedItemId),
                                    "autoPrecheck", false), admin));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int createdCount = 0;
            int conflictCount = 0;
            for (Future<ResponseEntity<String>> f : futures) {
                ResponseEntity<String> r = f.get(15, TimeUnit.SECONDS);
                if (r.getStatusCode() == HttpStatus.CREATED) {
                    createdCount++;
                } else if (r.getStatusCode() == HttpStatus.CONFLICT) {
                    assertThat(body(r).path("code").asInt()).isEqualTo(9003);
                    conflictCount++;
                }
            }
            assertThat(createdCount).isEqualTo(1);
            assertThat(conflictCount).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        Integer activeMemberRows = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM joint_iteration_member "
                        + "WHERE work_item_id = ? AND is_active = true",
                Integer.class, sharedItemId);
        assertThat(activeMemberRows).isEqualTo(1);

        // 验证数据库层 uk_ji_publishing_per_branch 局部唯一索引物理阻断同分支第二个 PUBLISHING
        long jiA = jdbcTemplate.queryForObject(
                "INSERT INTO joint_iteration (project_id, title, base_ref, status) "
                        + "VALUES (?, 'pub-A', 'refs/heads/main', 'PUBLISHING') RETURNING id",
                Long.class, projectId);
        assertThat(jiA).isPositive();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO joint_iteration (project_id, title, base_ref, status) "
                        + "VALUES (?, 'pub-B', 'refs/heads/main', 'PUBLISHING')",
                projectId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uk_ji_publishing_per_branch");
    }

    // ------------------------------------------------------------------
    // 共享测试辅助
    // ------------------------------------------------------------------

    private void configureReleaseProject(String admin, String key, String gitlabProjectId) {
        configureProject(admin, key, true, allStages(), true, false, 1);
        ResponseEntity<String> wsGet = exchange("/api/v1/projects/" + key + "/workspace",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(wsGet.getStatusCode()).isEqualTo(HttpStatus.OK);
        String etag = wsGet.getHeaders().getETag();
        ResponseEntity<String> wsPut = putWithIfMatch("/api/v1/projects/" + key + "/workspace",
                Map.of(
                        "name", "发布工作区 " + key,
                        "repositoryUrl", "https://gitlab.example.com/team/" + key.toLowerCase() + ".git",
                        "gitlabProjectId", gitlabProjectId,
                        "defaultBranch", "main",
                        "previewUrlTemplate", "https://preview.example.com/{projectKey}/{jointIterationKey}"),
                admin, etag);
        assertThat(wsPut.getStatusCode()).as(wsPut.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(heartbeat().getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void jointIterationSummaryAndDetailExposeLinkedIterationStage() {
        String admin = adminToken();
        String key = nextKey();
        long projectId = createProject(admin, key).path("id").asLong();
        String gitlabPid = String.valueOf(1000 + projectId);
        GITLAB.setBranchHead(gitlabPid, "main", BASE_S0);
        configureReleaseProject(admin, key, gitlabPid);

        ResponseEntity<String> iterResp = exchange("/api/v1/projects/" + key + "/iterations",
                HttpMethod.POST,
                jsonEntity(Map.of("name", "联合发布迭代", "baseBranch", "main"), admin));
        assertThat(iterResp.getStatusCode()).as(iterResp.getBody()).isEqualTo(HttpStatus.OK);
        long iterationId = body(iterResp).path("data").path("id").asLong();

        long itemId = registerManualItem(admin, key, gitlabPid, "环境映射任务",
                "feat/env-stage", SHA_TASK1, List.of("backend/src/Env.java"));

        ResponseEntity<String> created = exchange("/api/v1/projects/" + key + "/releases",
                HttpMethod.POST, jsonEntity(Map.of(
                        "title", "迭代阶段映射测试",
                        "iterationId", iterationId,
                        "baseRef", "main",
                        "workItemIds", List.of(itemId),
                        "autoPrecheck", false), admin));
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.CREATED);
        long jiId = body(created).path("data").path("id").asLong();
        assertThat(body(created).path("data").path("iterationStage").asText()).isEqualTo("DEV");

        ResponseEntity<String> patched = exchange(
                "/api/v1/projects/" + key + "/iterations/" + iterationId,
                HttpMethod.PATCH, jsonEntity(Map.of("status", "INTEGRATION_TEST"), admin));
        assertThat(patched.getStatusCode()).as(patched.getBody()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> detailResp = exchange(
                "/api/v1/projects/" + key + "/releases/" + jiId,
                HttpMethod.GET, emptyEntity(admin));
        assertThat(detailResp.getStatusCode()).as(detailResp.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(detailResp).path("data").path("iterationStage").asText())
                .isEqualTo("INTEGRATION_TEST");

        ResponseEntity<String> listResp = exchange("/api/v1/projects/" + key + "/releases",
                HttpMethod.GET, emptyEntity(admin));
        assertThat(listResp.getStatusCode()).as(listResp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode summary = body(listResp).path("data").path("list").get(0);
        assertThat(summary.path("id").asLong()).isEqualTo(jiId);
        assertThat(summary.path("iterationStage").asText()).isEqualTo("INTEGRATION_TEST");
        assertThat(summary.has("currentRevisionMrUrl")).isTrue();
        assertThat(summary.has("currentRevisionIntegrationBranch")).isTrue();
    }

    private void completeAiToAcceptance(String admin, String itemKey, String sha,
            List<String> changedFiles, List<String> commands) {
        ResponseEntity<String> triggered = trigger(admin, itemKey,
                Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"));
        assertThat(triggered.getStatusCode()).as(triggered.getBody()).isEqualTo(HttpStatus.CREATED);
        long codingId = body(triggered).path("data").path("id").asLong();

        JsonNode claimedCoding = claimAiJobById(codingId);
        assertThat(claimedCoding.path("stage").asText()).isEqualTo("CODING");
        ResponseEntity<String> codingDone = executorPost(
                "/api/v1/ai/executor/jobs/" + codingId + "/complete",
                Map.of("result", Map.of(
                        "success", true, "changed", true,
                        "commit", sha, "commitSha", sha,
                        "changedFiles", changedFiles),
                        "summary", "coding done"));
        long testingId = body(codingDone).path("data").path("nextJobId").asLong();

        JsonNode claimedTesting = claimAiJobById(testingId);
        assertThat(claimedTesting.path("stage").asText()).isEqualTo("TESTING");
        ResponseEntity<String> testingDone = executorPost(
                "/api/v1/ai/executor/jobs/" + testingId + "/complete",
                Map.of("result", Map.of("passed", true, "commands", commands),
                        "summary", "testing done"));
        long accId = body(testingDone).path("data").path("nextJobId").asLong();

        JsonNode claimedAcc = claimAiJobById(accId);
        assertThat(claimedAcc.path("stage").asText()).isEqualTo("ACCEPTANCE");
        ResponseEntity<String> accDone = executorPost(
                "/api/v1/ai/executor/jobs/" + accId + "/complete",
                Map.of("result", Map.of(
                        "accepted", true,
                        "sourceSha", sha,
                        "changedFiles", changedFiles,
                        "acceptanceTestCommands", commands,
                        "acceptanceTestsRef", "AI 验收通过"),
                        "summary", "acceptance done"));
        assertThat(accDone.getStatusCode()).as(accDone.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(accDone).path("data").path("status").asText()).isEqualTo("SUCCEEDED");
    }

    private JsonNode claimAiJobById(long expectedId) {
        ResponseEntity<String> resp = executorPostEmpty("/api/v1/ai/executor/claim");
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(resp).path("data");
        assertThat(data.path("id").asLong()).isEqualTo(expectedId);
        return data;
    }

    private long registerManualItem(String admin, String key, String gitlabPid, String title,
            String branch, String sha, List<String> changedFiles) {
        String itemKey = createRequirement(admin, key, title).path("itemKey").asText();
        long itemId = workItemIdByKey(itemKey);
        GITLAB.setBranchHead(gitlabPid, branch, sha);
        ResponseEntity<String> resp = exchange("/api/v1/projects/" + key + "/releases/candidates",
                HttpMethod.POST, jsonEntity(Map.of(
                        "workItemId", itemId,
                        "sourceBranch", branch,
                        "sourceSha", sha,
                        "changedFiles", changedFiles,
                        "acceptanceTestCommands", List.of("mvn test")), admin));
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        return itemId;
    }

    private long createPrecheckAndBuildReady(String admin, String key, long projectId,
            String gitlabPid, String title, List<Long> itemIds, String baseSha,
            String verifiedTreeSha, String integrationHeadSha) {
        ResponseEntity<String> created = exchange("/api/v1/projects/" + key + "/releases",
                HttpMethod.POST, jsonEntity(Map.of(
                        "title", title,
                        "baseRef", "main",
                        "workItemIds", itemIds,
                        "autoPrecheck", true), admin));
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.CREATED);
        long jiId = body(created).path("data").path("id").asLong();

        JsonNode pre = claimReleaseRun(projectId, "RELEASE_PRECHECK");
        completeReleaseRun(pre.path("id").asLong(), Map.of(
                "passed", true,
                "baseSha", baseSha,
                "simulatedTreeSha", verifiedTreeSha,
                "l1Conflicts", List.of(),
                "migrationCollisions", List.of(),
                "unmergeableBinaryOrLockFiles", List.of(),
                "l2Overlaps", List.of(),
                "suggestedRiskLevel", "LOW"));

        long mrIid = GITLAB.registerOpenedMr(
                gitlabPid, "integration/ji-" + jiId + "/r1", "main", integrationHeadSha);
        JsonNode build = claimReleaseRun(projectId, "RELEASE_BUILD_VERIFY");
        completeReleaseRun(build.path("id").asLong(), Map.of(
                "passed", true,
                "baseSha", baseSha,
                "integrationBranch", "integration/ji-" + jiId + "/r1",
                "integrationHeadSha", integrationHeadSha,
                "verifiedTreeSha", verifiedTreeSha,
                "mrIid", mrIid,
                "mrUrl", "https://gitlab.example.com/mr/" + mrIid,
                "artifactRef", "rc-ji" + jiId + "-r1-" + verifiedTreeSha.substring(0, 8),
                "detectedRollbackMode", RollbackMode.STANDARD_REVERT.name(),
                "containsDbMigration", false));
        return jiId;
    }

    private JsonNode claimReleaseRun(long projectId, String expectedType) {
        ResponseEntity<String> resp = executorPost("/api/v1/release/executor/runs/claim",
                Map.of("supportedRunTypes", List.of(expectedType),
                        "projectIds", List.of(projectId)));
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(resp).path("data");
        assertThat(data.isNull() || data.isMissingNode())
                .as("expected release run %s for project %s", expectedType, projectId)
                .isFalse();
        assertThat(data.path("runType").asText()).isEqualTo(expectedType);
        return data;
    }

    private void completeReleaseRun(long runId, Map<String, Object> result) {
        ResponseEntity<String> resp = executorPost(
                "/api/v1/release/executor/runs/" + runId + "/complete",
                Map.of("attemptKey", "run-" + runId + "-attempt-1",
                        "summary", "ok",
                        "result", result));
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(resp).path("data").path("status").asText()).isEqualTo("SUCCEEDED");
    }

    private long workItemIdByKey(String itemKey) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM work_item WHERE item_key = ?", Long.class, itemKey);
        assertThat(id).isNotNull();
        return id;
    }

    // ------------------------------------------------------------------
    // 内嵌受控测试 GitLab HTTP 端点（真实模拟 /api/v4/*）
    // ------------------------------------------------------------------

    static final class ControlledGitLabServer {

        private final ObjectMapper mapper = new ObjectMapper();
        private final AtomicLong mrSeq = new AtomicLong(200);
        private final Map<String, Map<String, String>> branchesByPid = new ConcurrentHashMap<>();
        private final Map<String, Map<String, String>> commitTreesByPid = new ConcurrentHashMap<>();
        private final Map<String, Map<Long, MrState>> mrsByPid = new ConcurrentHashMap<>();
        private final List<String> deletedBranches = new CopyOnWriteArrayList<>();
        private final List<String> createdTags = new CopyOnWriteArrayList<>();
        private HttpServer server;

        static final class MrState {
            final long iid;
            final String sourceBranch;
            final String targetBranch;
            String sha;
            String state = "opened";
            String mergeCommitSha;
            String mergeTreeSha;

            MrState(long iid, String sourceBranch, String targetBranch, String sha) {
                this.iid = iid;
                this.sourceBranch = sourceBranch;
                this.targetBranch = targetBranch;
                this.sha = sha;
            }
        }

        void start() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/api/v4/", this::handle);
                server.createContext("/promote", this::handlePromote);
                server.start();
            } catch (IOException ex) {
                throw new IllegalStateException("启动受控 GitLab HTTP 测试端点失败", ex);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            branchesByPid.clear();
            commitTreesByPid.clear();
            mrsByPid.clear();
            deletedBranches.clear();
            createdTags.clear();
        }

        void setBranchHead(String pid, String branch, String sha) {
            branchesByPid.computeIfAbsent(pid, k -> new ConcurrentHashMap<>())
                    .put(normalize(branch), sha);
        }

        void setCommitTree(String pid, String commitSha, String treeSha) {
            commitTreesByPid.computeIfAbsent(pid, k -> new ConcurrentHashMap<>())
                    .put(commitSha, treeSha);
        }

        long registerOpenedMr(String pid, String sourceBranch, String targetBranch, String sha) {
            long iid = mrSeq.incrementAndGet();
            mrsByPid.computeIfAbsent(pid, k -> new ConcurrentHashMap<>())
                    .put(iid, new MrState(iid, normalize(sourceBranch), normalize(targetBranch), sha));
            return iid;
        }

        String getMrState(String pid, long iid) {
            MrState st = mrsByPid.getOrDefault(pid, Map.of()).get(iid);
            return st == null ? null : st.state;
        }

        private void handlePromote(HttpExchange exchange) throws IOException {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + GITLAB_TOKEN).equals(auth)) {
                sendJson(exchange, 401, Map.of("error", "unauthorized"));
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("error", "method not allowed"));
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            JsonNode payload = mapper.readTree(body);
            String artifactRef = payload.path("artifactRef").asText("");
            String releaseTag = payload.path("releaseTag").asText("");
            sendJson(exchange, 200, Map.of(
                    "promotedArtifactRef", "prod-" + artifactRef,
                    "deploymentReceipt", "receipt-" + releaseTag));
        }

        private void handle(HttpExchange exchange) throws IOException {
            String token = exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN");
            if (!GITLAB_TOKEN.equals(token)) {
                sendJson(exchange, 401, Map.of("message", "unauthorized"));
                return;
            }
            String method = exchange.getRequestMethod();
            String rawPath = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            if (!rawPath.startsWith("/api/v4/projects/")) {
                sendJson(exchange, 404, Map.of("message", "not found"));
                return;
            }
            String rest = rawPath.substring("/api/v4/projects/".length());
            int slash = rest.indexOf('/');
            if (slash < 0) {
                sendJson(exchange, 404, Map.of("message", "not found"));
                return;
            }
            String pid = decode(rest.substring(0, slash));
            String sub = rest.substring(slash);

            if ("GET".equals(method) && sub.equals("/repository/branches")) {
                String search = parseQuery(query).getOrDefault("search", "");
                var branches = branchesByPid.getOrDefault(pid, Map.of()).entrySet().stream()
                        .filter(entry -> entry.getKey().contains(search))
                        .map(entry -> Map.of("name", entry.getKey(), "commit", Map.of("id", entry.getValue())))
                        .toList();
                sendJson(exchange, 200, branches);
                return;
            }
            if ("GET".equals(method) && sub.startsWith("/repository/branches/")) {
                String branch = decode(sub.substring("/repository/branches/".length()));
                String head = branchesByPid.getOrDefault(pid, Map.of()).get(normalize(branch));
                if (head == null) {
                    sendJson(exchange, 404, Map.of("message", "404 Branch Not Found"));
                } else {
                    sendJson(exchange, 200, Map.of("name", branch, "commit", Map.of("id", head)));
                }
                return;
            }
            if ("DELETE".equals(method) && sub.startsWith("/repository/branches/")) {
                String branch = decode(sub.substring("/repository/branches/".length()));
                deletedBranches.add(pid + ":" + branch);
                branchesByPid.getOrDefault(pid, Map.of()).remove(normalize(branch));
                sendJson(exchange, 204, Map.of());
                return;
            }
            if ("GET".equals(method) && sub.startsWith("/repository/commits/")) {
                String sha = decode(sub.substring("/repository/commits/".length()));
                String tree = commitTreesByPid.getOrDefault(pid, Map.of()).get(sha);
                if (tree == null) {
                    sendJson(exchange, 404, Map.of("message", "404 Commit Not Found"));
                } else {
                    sendJson(exchange, 200, Map.of("id", sha, "tree_id", tree));
                }
                return;
            }
            if ("POST".equals(method) && sub.equals("/repository/tags")) {
                JsonNode req = mapper.readTree(body);
                createdTags.add(pid + ":" + req.path("tag_name").asText());
                sendJson(exchange, 201, Map.of("name", req.path("tag_name").asText(),
                        "commit", Map.of("id", req.path("ref").asText())));
                return;
            }
            if ("GET".equals(method) && sub.equals("/merge_requests")) {
                Map<String, String> params = parseQuery(query);
                String src = normalize(params.get("source_branch"));
                String tgt = normalize(params.get("target_branch"));
                String stFilter = params.getOrDefault("state", "opened");
                ArrayNode arr = mapper.createArrayNode();
                for (MrState mr : mrsByPid.getOrDefault(pid, Map.of()).values()) {
                    if ((stFilter.isEmpty() || stFilter.equalsIgnoreCase(mr.state))
                            && (src == null || src.equals(mr.sourceBranch))
                            && (tgt == null || tgt.equals(mr.targetBranch))) {
                        arr.add(toMrJson(mr));
                    }
                }
                sendText(exchange, 200, arr.toString());
                return;
            }
            if ("GET".equals(method) && sub.startsWith("/merge_requests/")) {
                long iid = Long.parseLong(sub.substring("/merge_requests/".length()));
                MrState mr = mrsByPid.getOrDefault(pid, Map.of()).get(iid);
                if (mr == null) {
                    sendJson(exchange, 404, Map.of("message", "MR not found"));
                } else {
                    sendText(exchange, 200, toMrJson(mr).toString());
                }
                return;
            }
            if ("PUT".equals(method) && sub.endsWith("/merge") && sub.startsWith("/merge_requests/")) {
                String idStr = sub.substring("/merge_requests/".length(), sub.length() - "/merge".length());
                long iid = Long.parseLong(idStr);
                MrState mr = mrsByPid.getOrDefault(pid, Map.of()).get(iid);
                if (mr == null) {
                    sendJson(exchange, 404, Map.of("message", "MR not found"));
                    return;
                }
                String mergeCommit = "m" + String.format("%039x", iid);
                String targetHead = branchesByPid.getOrDefault(pid, Map.of()).get(mr.targetBranch);
                String treeSha = commitTreesByPid.getOrDefault(pid, Map.of())
                        .getOrDefault(targetHead, "tree_" + iid);
                mr.state = "merged";
                mr.mergeCommitSha = mergeCommit;
                mr.mergeTreeSha = treeSha;
                setBranchHead(pid, mr.targetBranch, mergeCommit);
                setCommitTree(pid, mergeCommit, treeSha);
                sendText(exchange, 200, toMrJson(mr).toString());
                return;
            }
            if ("POST".equals(method) && sub.endsWith("/notes") && sub.startsWith("/merge_requests/")) {
                sendJson(exchange, 201, Map.of("id", 1));
                return;
            }
            if ("PUT".equals(method) && sub.startsWith("/merge_requests/")) {
                long iid = Long.parseLong(sub.substring("/merge_requests/".length()));
                MrState mr = mrsByPid.getOrDefault(pid, Map.of()).get(iid);
                if (mr == null) {
                    sendJson(exchange, 404, Map.of("message", "MR not found"));
                    return;
                }
                JsonNode req = mapper.readTree(body);
                if ("close".equalsIgnoreCase(req.path("state_event").asText())) {
                    mr.state = "closed";
                }
                sendText(exchange, 200, toMrJson(mr).toString());
                return;
            }
            sendJson(exchange, 404, Map.of("message", "unhandled " + method + " " + sub));
        }

        private ObjectNode toMrJson(MrState mr) {
            ObjectNode node = mapper.createObjectNode();
            node.put("iid", mr.iid);
            node.put("web_url", "https://gitlab.example.com/mr/" + mr.iid);
            node.put("state", mr.state);
            node.put("source_branch", mr.sourceBranch);
            node.put("target_branch", mr.targetBranch);
            node.put("sha", mr.sha);
            node.put("has_conflicts", false);
            node.put("detailed_merge_status", "mergeable");
            if (mr.mergeCommitSha != null) {
                node.put("merge_commit_sha", mr.mergeCommitSha);
            }
            if (mr.mergeTreeSha != null) {
                node.put("merge_tree_sha", mr.mergeTreeSha);
            }
            return node;
        }

        private void sendJson(HttpExchange exchange, int status, Object obj) throws IOException {
            sendText(exchange, status, mapper.writeValueAsString(obj));
        }

        private void sendText(HttpExchange exchange, int status, String text) throws IOException {
            if (status == 204) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        private static String normalize(String branch) {
            if (branch == null) {
                return null;
            }
            String s = branch.trim();
            return s.startsWith("refs/heads/") ? s.substring("refs/heads/".length()) : s;
        }

        private static String decode(String raw) {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        }

        private static Map<String, String> parseQuery(String query) {
            Map<String, String> map = new LinkedHashMap<>();
            if (query == null || query.isBlank()) {
                return map;
            }
            for (String part : query.split("&")) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    map.put(decode(part.substring(0, eq)), decode(part.substring(eq + 1)));
                }
            }
            return map;
        }
    }
}
