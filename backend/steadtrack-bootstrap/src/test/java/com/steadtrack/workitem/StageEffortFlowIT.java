package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.support.ApiTestSupport;
import com.steadtrack.workitem.dto.StageEffortAiWritebackCommand;
import com.steadtrack.workitem.dto.StageEffortAiWritebackResult;
import com.steadtrack.workitem.service.StageEffortService;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * STEADTRACK-32 集成测试：阶段任务分配、阶段工时、汇总回写、权限、并发与 AI 回写幂等。
 *
 * <p>覆盖 FR-STAGE-01 ~ 12 及错误码 8001 ~ 8009、If-Match 4004/4005/8006、
 * 软删 4002、归档 3003、批量原子 8007、直接 PATCH 预估 8009。</p>
 */
class StageEffortFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";
    private static final String STAGE_DEVELOPMENT = "DEVELOPMENT";
    private static final String STAGE_SELF_TEST = "SELF_TEST";
    private static final String STAGE_REVIEW = "REQUIREMENT_REVIEW";
    private static final OffsetDateTime T0 = OffsetDateTime.parse("2026-12-18T10:00:00Z");

    /** key 只能大写字母；用 S 前缀避免与其他 IT 类冲突。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private StageEffortService stageEffortService;

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // 1. 汇总与回写主流程：多阶段多人、开发含自测去重、item.estimate_hours
    // ------------------------------------------------------------------

    @Test
    void summaryAndWritebackFlow() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String devName = uniqueUsername();
        long devId = createUser(devName);
        invite(token, key, devId, "MEMBER");
        String peerName = uniqueUsername();
        long peerId = createUser(peerName);
        invite(token, key, peerId, "MEMBER");

        // 遗留 estimate_hours=8.0；首次阶段预估变更前保留
        Map<String, Object> requirement = new HashMap<>();
        requirement.put("type", "REQUIREMENT");
        requirement.put("title", "阶段工时主流程");
        requirement.put("estimateHours", new BigDecimal("8.0"));
        JsonNode item = createItem(token, key, requirement);
        String itemKey = item.path("itemKey").asText();
        assertHours(item.path("estimateHours"), "8.0");

        // 批量指派：去重、初始工时为空、source=MANUAL、version=0
        JsonNode assigned = assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId), String.valueOf(peerId), String.valueOf(devId)));
        assertThat(assigned).hasSize(2);
        Set<Long> assignedIds = new HashSet<>();
        for (JsonNode record : assigned) {
            assignedIds.add(record.path("userId").asLong());
            assertThat(record.path("assigneeType").asText()).isEqualTo("HUMAN");
            assertThat(record.path("source").asText()).isEqualTo("MANUAL");
            assertThat(record.path("version").asLong()).isZero();
            assertHours(record.path("baseEstimatedHours"), null);
            assertHours(record.path("bufferHours"), null);
            assertHours(record.path("estimatedHours"), null);
            assertHours(record.path("actualHours"), null);
        }
        assertThat(assignedIds).containsExactlyInAnyOrder(devId, peerId);

        // 重复指派幂等跳过：不新增行/事件
        JsonNode repeat = assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(peerId)));
        assertThat(repeat).hasSize(2);
        assertThat(eventsContaining(token, itemKey, "stage_effort", "操作=指派")).isEqualTo(2);

        // 仅指派未填工时：不计入合计、不伪造 0；遗留预估暂保留
        JsonNode beforeHours = effortsData(token, itemKey);
        assertThat(beforeHours.path("stages")).hasSize(7);
        assertThat(stageCodes(beforeHours)).containsExactly(
                "REQUIREMENT_REVIEW", "REQUIREMENT_ANALYSIS", "DEVELOPMENT", "SELF_TEST",
                "INTEGRATION_TEST", "QUALITY_CHECK", "PRODUCT_ACCEPTANCE");
        assertHours(beforeHours.path("totals").path("estimatedHours"), null);
        assertHours(beforeHours.path("totals").path("actualHours"), null);
        assertThat(beforeHours.path("totals").path("missingEstimateCount").asInt()).isEqualTo(2);
        assertThat(beforeHours.path("totals").path("missingActualCount").asInt()).isEqualTo(2);
        assertThat(getItemData(token, itemKey).path("version").asLong()).isZero();
        assertHours(getItemData(token, itemKey).path("estimateHours"), "8.0");

        // 开发：dev 基础 4 + 缓冲 1.2 = 5.2，实际 2；遗留预估被回写为 5.2
        JsonNode devRecord = putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1.2", "2", "开发");
        assertThat(devRecord.path("estimatedHours").decimalValue()).isEqualByComparingTo("5.2");
        assertThat(devRecord.path("actualHours").decimalValue()).isEqualByComparingTo("2");
        assertThat(devRecord.path("note").asText()).isEqualTo("开发");
        assertThat(devRecord.path("version").asLong()).isEqualTo(1L);
        assertThat(devRecord.path("editable").asBoolean()).isTrue();
        JsonNode itemAfterDev = getItemData(token, itemKey);
        assertHours(itemAfterDev.path("estimateHours"), "5.2");
        assertThat(itemAfterDev.path("version").asLong()).isEqualTo(1L);

        // 仅改实际/备注：不回写、不升 work_item.version、不写 rollup
        putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"1\"",
                "4", "1.2", "3.5", null);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "5.2");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(1L);
        assertThat(eventsByField(token, itemKey, "stage_effort_rollup")).hasSize(1);

        // 自测：同一成员 dev 跨阶段；2 + 0.5 = 2.5
        assignOk(token, itemKey, STAGE_SELF_TEST, List.of(String.valueOf(devId)));
        JsonNode selfRecord = putHumanOk(token, itemKey, STAGE_SELF_TEST, devId, "\"0\"",
                "2", "0.5", "1", null);
        assertThat(selfRecord.path("estimatedHours").decimalValue()).isEqualByComparingTo("2.5");
        assertHours(getItemData(token, itemKey).path("estimateHours"), "7.7");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(2L);

        // 需求评审：peer 1 + 0.3 = 1.3，实际未填
        assignOk(token, itemKey, STAGE_REVIEW, List.of(String.valueOf(peerId)));
        putHumanOk(token, itemKey, STAGE_REVIEW, peerId, "\"0\"", "1", "0.3", null, null);

        // 产品验收：只指派不填工时
        assignOk(token, itemKey, "PRODUCT_ACCEPTANCE", List.of(String.valueOf(peerId)));
        JsonNode itemFinal = getItemData(token, itemKey);
        assertHours(itemFinal.path("estimateHours"), "9.0");
        assertThat(itemFinal.path("version").asLong()).isEqualTo(3L);

        JsonNode data = effortsData(token, itemKey);
        JsonNode devStage = stage(data, STAGE_DEVELOPMENT);
        assertThat(devStage.path("label").asText()).isEqualTo("开发");
        assertThat(devStage.path("rollupIncludes")).hasSize(1);
        assertThat(devStage.path("rollupIncludes").get(0).asText()).isEqualTo("SELF_TEST");
        assertThat(devStage.path("rolledInto").isNull()).isTrue();
        assertThat(devStage.path("records")).hasSize(2);
        assertThat(recordHuman(devStage, devId).path("estimatedHours").decimalValue())
                .isEqualByComparingTo("5.2");
        assertThat(recordHuman(devStage, peerId).path("estimatedHours").isNull()).isTrue();
        assertHours(devStage.path("totals").path("estimatedHours"), "5.2");
        assertHours(devStage.path("totals").path("actualHours"), "3.5");
        assertThat(devStage.path("totals").path("missingEstimateCount").asInt()).isEqualTo(1);
        assertThat(devStage.path("totals").path("missingActualCount").asInt()).isEqualTo(1);
        assertHours(devStage.path("humanTotals").path("estimatedHours"), "5.2");
        assertHours(devStage.path("aiTotals").path("estimatedHours"), null);
        // 开发统计工时 = 开发 + 自测
        assertHours(devStage.path("effectiveTotals").path("estimatedHours"), "7.7");
        assertHours(devStage.path("effectiveTotals").path("actualHours"), "4.5");
        assertThat(devStage.path("effectiveTotals").path("missingEstimateCount").asInt())
                .isEqualTo(1);

        JsonNode selfStage = stage(data, STAGE_SELF_TEST);
        assertThat(selfStage.path("rolledInto").asText()).isEqualTo("DEVELOPMENT");
        assertThat(selfStage.path("rollupIncludes").isNull()).isTrue();
        assertThat(selfStage.path("effectiveTotals").isNull()).isTrue();
        assertHours(selfStage.path("totals").path("estimatedHours"), "2.5");
        assertHours(selfStage.path("totals").path("actualHours"), "1");

        JsonNode reviewStage = stage(data, STAGE_REVIEW);
        assertThat(reviewStage.path("label").asText()).isEqualTo("需求评审");
        assertThat(reviewStage.path("rollupIncludes").isNull()).isTrue();
        assertHours(reviewStage.path("totals").path("estimatedHours"), "1.3");
        assertThat(reviewStage.path("totals").path("actualHours").isNull()).isTrue();

        // 需求总计：自测只经开发统计计入一次（9.0，而非 11.5）
        JsonNode totals = data.path("totals");
        assertHours(totals.path("estimatedHours"), "9.0");
        assertHours(totals.path("actualHours"), "4.5");
        assertThat(totals.path("missingEstimateCount").asInt()).isEqualTo(2);
        assertThat(totals.path("missingActualCount").asInt()).isEqualTo(3);
        assertHours(totals.path("developmentEffectiveTotals").path("estimatedHours"), "7.7");
        assertHours(totals.path("developmentEffectiveTotals").path("actualHours"), "4.5");
        assertThat(totals.path("developmentEffectiveTotals").path("missingEstimateCount")
                .asInt()).isEqualTo(1);
        assertHours(totals.path("humanTotals").path("estimatedHours"), "9.0");
        assertHours(totals.path("humanTotals").path("actualHours"), "4.5");
        assertHours(totals.path("aiTotals").path("estimatedHours"), null);

        // 回写事件链：8 -> 5.2 -> 7.7 -> 9（新→旧）
        List<JsonNode> rollups = eventsByField(token, itemKey, "stage_effort_rollup");
        assertThat(rollups).hasSize(3);
        assertThat(rollups.get(0).path("newValue").asText()).isEqualTo("9");
        assertThat(rollups.get(0).path("oldValue").asText()).isEqualTo("7.7");
        assertThat(rollups.get(1).path("newValue").asText()).isEqualTo("7.7");
        assertThat(rollups.get(1).path("oldValue").asText()).isEqualTo("5.2");
        assertThat(rollups.get(2).path("newValue").asText()).isEqualTo("5.2");
        assertThat(rollups.get(2).path("oldValue").asText()).isEqualTo("8");
        assertThat(rollups.get(0).path("actorId").asLong()).isEqualTo(adminId());
    }

    // ------------------------------------------------------------------
    // 2. 校验矩阵、If-Match/版本冲突、清空回写、移除与重新指派
    // ------------------------------------------------------------------

    @Test
    void validationIfMatchAndRemoval() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long devId = createUser(uniqueUsername());
        invite(token, key, devId, "MEMBER");
        long peerId = createUser(uniqueUsername());
        invite(token, key, peerId, "MEMBER");
        String itemKey = createItem(token, key,
                Map.of("type", "REQUIREMENT", "title", "校验与移除")).path("itemKey").asText();
        JsonNode assigned = assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId)));
        long firstRecordId = assigned.get(0).path("id").asLong();

        // 非法阶段 8002
        assertError(postAssign(token, itemKey, "BAD_STAGE", List.of(String.valueOf(devId))),
                HttpStatus.BAD_REQUEST, 8002);
        assertError(putHuman(token, itemKey, "BAD_STAGE", devId, "\"0\"",
                "4", "1", null, null), HttpStatus.BAD_REQUEST, 8002);
        assertError(deleteHuman(token, itemKey, "BAD_STAGE", devId),
                HttpStatus.BAD_REQUEST, 8002);

        // 空请求体 / userIds 为空 1001
        assertError(exchange("/api/v1/work-items/" + itemKey
                        + "/stage-efforts/" + STAGE_DEVELOPMENT + "/assignments",
                HttpMethod.POST, jsonEntity(Map.of(), token)),
                HttpStatus.BAD_REQUEST, 1001);
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT, List.of()),
                HttpStatus.BAD_REQUEST, 1001);

        // If-Match 缺失 4004/428、格式非法 4005/400、未指派 8008/409
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, null,
                "4", "1", null, null), HttpStatus.PRECONDITION_REQUIRED, 4004);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "abc",
                "4", "1", null, null), HttpStatus.BAD_REQUEST, 4005);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, peerId, "\"0\"",
                "4", "1", null, null), HttpStatus.CONFLICT, 8008);

        // 工时数值非法 8003
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "10", "1.99", null, null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", null, null, null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                null, "1", null, null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "0", "1", null, null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4.001", "1", null, null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "8000", "2000", null, null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1", "10000", null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1", "-1", null), HttpStatus.BAD_REQUEST, 8003);
        assertError(putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1", null, "x".repeat(513)), HttpStatus.BAD_REQUEST, 1001);

        // 全部失败后记录保持初始状态：未升版本、未回写、无 rollup
        JsonNode unchanged = recordHuman(stage(effortsData(token, itemKey), STAGE_DEVELOPMENT),
                devId);
        assertThat(unchanged.path("version").asLong()).isZero();
        assertThat(unchanged.path("estimatedHours").isNull()).isTrue();
        assertThat(unchanged.path("actualHours").isNull()).isTrue();
        assertThat(unchanged.path("note").isNull()).isTrue();
        assertHours(getItemData(token, itemKey).path("estimateHours"), null);
        assertThat(eventsByField(token, itemKey, "stage_effort_rollup")).isEmpty();

        // 20% 边界：10 + 2 合法；首轮回写 12，ETag 与 version 一致
        ResponseEntity<String> boundary = putHuman(token, itemKey, STAGE_DEVELOPMENT, devId,
                "\"0\"", "10", "2", null, null);
        assertThat(boundary.getStatusCode()).as(boundary.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(boundary.getHeaders().getETag()).isEqualTo("\"1\"");
        JsonNode boundaryRecord = body(boundary).path("data");
        assertThat(boundaryRecord.path("estimatedHours").decimalValue())
                .isEqualByComparingTo("12");
        assertThat(boundaryRecord.path("version").asLong()).isEqualTo(1L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "12");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(1L);

        // 旧 If-Match：8006/409 + 冲突上下文 payload
        ResponseEntity<String> stale = putHuman(token, itemKey, STAGE_DEVELOPMENT, devId,
                "\"0\"", "4", "1", null, null);
        assertError(stale, HttpStatus.CONFLICT, 8006);
        JsonNode conflict = body(stale).path("data");
        assertThat(conflict.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(conflict.path("stage").asText()).isEqualTo(STAGE_DEVELOPMENT);
        assertThat(conflict.path("userId").asLong()).isEqualTo(devId);
        assertThat(conflict.path("yourVersion").asLong()).isZero();
        assertThat(conflict.path("currentVersion").asLong()).isEqualTo(1L);
        assertThat(conflict.path("lastModifiedAt").asText()).isNotBlank();

        // 正确版本更新：4 + 1 = 5，实际 3，备注去空白
        JsonNode updated = putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"1\"",
                "4", "1", "3", " 备注 ");
        assertThat(updated.path("estimatedHours").decimalValue()).isEqualByComparingTo("5");
        assertThat(updated.path("actualHours").decimalValue()).isEqualByComparingTo("3");
        assertThat(updated.path("note").asText()).isEqualTo("备注");
        assertThat(updated.path("version").asLong()).isEqualTo(2L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "5");
        List<JsonNode> rollups = eventsByField(token, itemKey, "stage_effort_rollup");
        assertThat(rollups).hasSize(2);
        assertThat(rollups.get(0).path("oldValue").asText()).isEqualTo("12");
        assertThat(rollups.get(0).path("newValue").asText()).isEqualTo("5");

        // 清空基础/缓冲（实际仍可保留）：回写 NULL、rollup newValue 为 null
        JsonNode cleared = putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"2\"",
                null, null, "2.5", "仅实际");
        assertThat(cleared.path("estimatedHours").isNull()).isTrue();
        assertThat(cleared.path("actualHours").decimalValue()).isEqualByComparingTo("2.5");
        assertThat(cleared.path("version").asLong()).isEqualTo(3L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), null);
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(3L);
        rollups = eventsByField(token, itemKey, "stage_effort_rollup");
        assertThat(rollups).hasSize(3);
        assertThat(rollups.get(0).path("oldValue").asText()).isEqualTo("5");
        assertThat(rollups.get(0).path("newValue").isNull()).isTrue();

        // 清空后仅改实际：不再回写
        putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"3\"",
                null, null, "2.5", null);
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(3L);
        assertThat(eventsByField(token, itemKey, "stage_effort_rollup")).hasSize(3);

        // 移除（旧预估为空）：软删、不回写；重复移除幂等 204
        assertThat(deleteHuman(token, itemKey, STAGE_DEVELOPMENT, devId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ? AND removed_at IS NULL",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isZero();
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ? AND removed_at IS NOT NULL "
                + "AND removed_by IS NOT NULL",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isEqualTo(1L);
        assertThat(eventsByField(token, itemKey, "stage_effort_rollup")).hasSize(3);
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(3L);
        assertThat(deleteHuman(token, itemKey, STAGE_DEVELOPMENT, devId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(eventsContaining(token, itemKey, "stage_effort", "操作=移除")).isEqualTo(1);
        // 未指派目标移除幂等 204
        assertThat(deleteHuman(token, itemKey, STAGE_DEVELOPMENT, peerId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        // 重新指派生成新记录；旧预估非空时移除触发回写 NULL
        JsonNode reassigned = assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId)));
        assertThat(reassigned).hasSize(1);
        assertThat(reassigned.get(0).path("id").asLong()).isNotEqualTo(firstRecordId);
        assertThat(reassigned.get(0).path("version").asLong()).isZero();
        putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"", "4", "1", null, null);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "5");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(4L);
        assertThat(eventsByField(token, itemKey, "stage_effort_rollup")).hasSize(4);

        assertThat(deleteHuman(token, itemKey, STAGE_DEVELOPMENT, devId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertHours(getItemData(token, itemKey).path("estimateHours"), null);
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(5L);
        rollups = eventsByField(token, itemKey, "stage_effort_rollup");
        assertThat(rollups).hasSize(5);
        assertThat(rollups.get(0).path("oldValue").asText()).isEqualTo("5");
        assertThat(rollups.get(0).path("newValue").isNull()).isTrue();
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ?",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isEqualTo(2L);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ? AND removed_at IS NULL",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isZero();
    }

    // ------------------------------------------------------------------
    // 3. 权限矩阵：管理员 / 项目负责人 / 需求负责人 / 被指派成员 / 只读成员 / 外部
    // ------------------------------------------------------------------

    @Test
    void permissionMatrix() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String adminRoleName = uniqueUsername();
        long adminRoleId = createUser(adminRoleName);
        invite(token, key, adminRoleId, "ADMIN");
        String adminRoleToken = loginAccessToken(adminRoleName, PASSWORD);

        String requesterName = uniqueUsername();
        long requesterId = createUser(requesterName);
        invite(token, key, requesterId, "MEMBER");
        String requesterToken = loginAccessToken(requesterName, PASSWORD);

        long devId = createUser(uniqueUsername());
        invite(token, key, devId, "MEMBER");
        long peerId = createUser(uniqueUsername());
        invite(token, key, peerId, "MEMBER");
        long viewerId = createUser(uniqueUsername());
        invite(token, key, viewerId, "VIEWER");
        String viewerToken = loginAccessToken(usernameOf(viewerId), PASSWORD);
        String devToken = loginAccessToken(usernameOf(devId), PASSWORD);
        String peerToken = loginAccessToken(usernameOf(peerId), PASSWORD);
        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);

        // 需求负责人（item.assigneeId）可管理阶段指派
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "REQUIREMENT");
        payload.put("title", "权限矩阵");
        payload.put("assigneeId", requesterId);
        String itemKey = createItem(ownerToken, key, payload).path("itemKey").asText();

        // 项目 OWNER 可指派
        assertThat(assignOk(ownerToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId)))).hasSize(1);
        // 需求负责人可指派其他成员（即使只是 MEMBER）
        assertThat(assignOk(requesterToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(peerId)))).hasSize(2);

        // 读取权限：外部 3010；VIEWER/普通成员只读，editable 按角色/本人计算
        assertError(effortsResponse(outsiderToken, itemKey), HttpStatus.FORBIDDEN, 3010);
        ResponseEntity<String> viewerGet = effortsResponse(viewerToken, itemKey);
        assertThat(viewerGet.getStatusCode()).as(viewerGet.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode viewerStage = stage(body(viewerGet).path("data"), STAGE_DEVELOPMENT);
        assertThat(recordHuman(viewerStage, devId).path("editable").asBoolean()).isFalse();
        assertThat(recordHuman(viewerStage, peerId).path("editable").asBoolean()).isFalse();

        JsonNode peerView = stage(effortsData(peerToken, itemKey), STAGE_DEVELOPMENT);
        assertThat(recordHuman(peerView, peerId).path("editable").asBoolean()).isTrue();
        assertThat(recordHuman(peerView, devId).path("editable").asBoolean()).isFalse();
        JsonNode devView = stage(effortsData(devToken, itemKey), STAGE_DEVELOPMENT);
        assertThat(recordHuman(devView, devId).path("editable").asBoolean()).isTrue();
        assertThat(recordHuman(devView, peerId).path("editable").asBoolean()).isFalse();

        // 非管理角色不可指派（VIEWER/MEMBER 8004；外部 3010）
        assertError(postAssign(viewerToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId))), HttpStatus.FORBIDDEN, 8004);
        assertError(postAssign(peerToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId))), HttpStatus.FORBIDDEN, 8004);
        assertError(postAssign(devToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(peerId))), HttpStatus.FORBIDDEN, 8004);
        assertError(postAssign(outsiderToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId))), HttpStatus.FORBIDDEN, 3010);

        // 非管理角色不可改他人/移除（8004）；外部 3010
        assertError(putHuman(viewerToken, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1", null, null), HttpStatus.FORBIDDEN, 8004);
        assertError(putHuman(peerToken, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1", null, null), HttpStatus.FORBIDDEN, 8004);
        assertError(putHuman(outsiderToken, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1", null, null), HttpStatus.FORBIDDEN, 3010);
        assertError(deleteHuman(peerToken, itemKey, STAGE_DEVELOPMENT, devId),
                HttpStatus.FORBIDDEN, 8004);
        assertError(deleteHuman(viewerToken, itemKey, STAGE_DEVELOPMENT, devId),
                HttpStatus.FORBIDDEN, 8004);

        // 被指派成员可自编辑，不可改他人、不可自移除
        JsonNode selfEdit = putHumanOk(devToken, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1", "2", "self");
        assertThat(selfEdit.path("editable").asBoolean()).isTrue();
        assertThat(selfEdit.path("estimatedHours").decimalValue()).isEqualByComparingTo("5");
        assertHours(getItemData(token, itemKey).path("estimateHours"), "5");
        assertError(putHuman(devToken, itemKey, STAGE_DEVELOPMENT, peerId, "\"0\"",
                "2", "0.4", null, null), HttpStatus.FORBIDDEN, 8004);
        assertError(deleteHuman(devToken, itemKey, STAGE_DEVELOPMENT, devId),
                HttpStatus.FORBIDDEN, 8004);

        // 项目 ADMIN（MANAGE_PROJECT）可改他人
        JsonNode adminRoleEdit = putHumanOk(adminRoleToken, itemKey, STAGE_DEVELOPMENT, devId,
                "\"1\"", "5", "1", null, null);
        assertThat(adminRoleEdit.path("estimatedHours").decimalValue()).isEqualByComparingTo("6");
        assertThat(adminRoleEdit.path("version").asLong()).isEqualTo(2L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "6");

        // 项目 OWNER 可改他人
        putHumanOk(ownerToken, itemKey, STAGE_DEVELOPMENT, devId, "\"2\"",
                "6", "1.2", null, null);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "7.2");

        // 需求负责人可改他人、可移除他人
        JsonNode requesterEdit = putHumanOk(requesterToken, itemKey, STAGE_DEVELOPMENT, peerId,
                "\"0\"", "2", "0.4", null, null);
        assertThat(requesterEdit.path("estimatedHours").decimalValue())
                .isEqualByComparingTo("2.4");
        assertHours(getItemData(token, itemKey).path("estimateHours"), "9.6");
        assertThat(deleteHuman(requesterToken, itemKey, STAGE_DEVELOPMENT, peerId)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "7.2");

        // 系统管理员可改任意记录
        JsonNode systemAdminEdit = putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId,
                "\"3\"", "7", "1.4", "3", null);
        assertThat(systemAdminEdit.path("estimatedHours").decimalValue())
                .isEqualByComparingTo("8.4");
        assertThat(systemAdminEdit.path("version").asLong()).isEqualTo(4L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "8.4");

        // 需求负责人可移除其他成员；移除后回写 NULL
        assertThat(deleteHuman(requesterToken, itemKey, STAGE_DEVELOPMENT, devId)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertHours(getItemData(token, itemKey).path("estimateHours"), null);

        // VIEWER 仍可读、editable=false
        JsonNode afterRemove = stage(effortsData(viewerToken, itemKey), STAGE_DEVELOPMENT);
        assertThat(afterRemove.path("records")).isEmpty();
        assertHours(afterRemove.path("totals").path("estimatedHours"), null);
    }

    // ------------------------------------------------------------------
    // 4. 批量原子校验 8007、软删除后重新指派唯一性
    // ------------------------------------------------------------------

    @Test
    void batchAtomicityAndSoftDeleteReassign() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long devId = createUser(uniqueUsername());
        invite(token, key, devId, "MEMBER");
        long peerId = createUser(uniqueUsername());
        invite(token, key, peerId, "MEMBER");
        long outsiderId = createUser(uniqueUsername());
        long disabledId = createUser(uniqueUsername());
        invite(token, key, disabledId, "MEMBER");
        disableUser(disabledId);
        String itemKey = createItem(token, key,
                Map.of("type", "REQUIREMENT", "title", "批量原子")).path("itemKey").asText();

        String assignUrl = "/api/v1/work-items/" + itemKey
                + "/stage-efforts/" + STAGE_DEVELOPMENT + "/assignments";
        // 空体 / 缺 userIds / 空数组 → 1001
        assertError(exchange(assignUrl, HttpMethod.POST, jsonEntity(Map.of(), token)),
                HttpStatus.BAD_REQUEST, 1001);
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT, List.of()),
                HttpStatus.BAD_REQUEST, 1001);

        // 任一成员非法：整批 8007，无部分写入、无事件
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId), "999999999")), HttpStatus.BAD_REQUEST, 8007);
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId), String.valueOf(outsiderId))),
                HttpStatus.BAD_REQUEST, 8007);
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId), String.valueOf(disabledId))),
                HttpStatus.BAD_REQUEST, 8007);
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId), "abc")), HttpStatus.BAD_REQUEST, 8007);
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT,
                List.of("0")), HttpStatus.BAD_REQUEST, 8007);
        assertError(postAssign(token, itemKey, STAGE_DEVELOPMENT,
                List.of("-1")), HttpStatus.BAD_REQUEST, 8007);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment WHERE item_id = ?",
                itemIdOf(itemKey))).isZero();
        assertThat(stage(effortsData(token, itemKey), STAGE_DEVELOPMENT).path("records"))
                .isEmpty();
        assertThat(eventsContaining(token, itemKey, "stage_effort", "操作=指派")).isZero();

        // 合法批量：去重后写入 2 行
        JsonNode assigned = assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId), String.valueOf(peerId),
                        String.valueOf(devId), String.valueOf(peerId)));
        assertThat(assigned).hasSize(2);
        long devRecordId = recordHuman(stage(effortsData(token, itemKey), STAGE_DEVELOPMENT),
                devId).path("id").asLong();
        assertThat(stage(effortsData(token, itemKey), STAGE_DEVELOPMENT).path("records"))
                .hasSize(2);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND removed_at IS NULL", itemIdOf(itemKey))).isEqualTo(2L);
        assertThat(eventsContaining(token, itemKey, "stage_effort", "操作=指派")).isEqualTo(2);

        // 重复指派幂等跳过
        assertThat(assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(peerId)))).hasSize(2);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND removed_at IS NULL", itemIdOf(itemKey))).isEqualTo(2L);
        assertThat(eventsContaining(token, itemKey, "stage_effort", "操作=指派")).isEqualTo(2);

        // 填 dev 预估后移除：软删保留历史，不计入合计，回写 NULL
        putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"", "4", "1.2", null, null);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "5.2");
        assertThat(deleteHuman(token, itemKey, STAGE_DEVELOPMENT, devId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ? AND removed_at IS NOT NULL "
                + "AND removed_by IS NOT NULL",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isEqualTo(1L);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ? AND removed_at IS NULL",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isZero();
        assertHours(getItemData(token, itemKey).path("estimateHours"), null);
        JsonNode afterRemove = stage(effortsData(token, itemKey), STAGE_DEVELOPMENT);
        assertThat(afterRemove.path("records")).hasSize(1);
        assertThat(recordHuman(afterRemove, peerId).path("userId").asLong()).isEqualTo(peerId);

        // 重新指派：生成新的有效记录（新 id、version=0、初始为空），旧行仍保留
        JsonNode reassigned = assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId)));
        assertThat(reassigned).hasSize(2);
        JsonNode newDevRecord = recordHuman(
                stage(effortsData(token, itemKey), STAGE_DEVELOPMENT), devId);
        assertThat(newDevRecord.path("id").asLong()).isNotEqualTo(devRecordId);
        assertThat(newDevRecord.path("version").asLong()).isZero();
        assertThat(newDevRecord.path("estimatedHours").isNull()).isTrue();
        assertThat(newDevRecord.path("actualHours").isNull()).isTrue();
        assertThat(newDevRecord.path("source").asText()).isEqualTo("MANUAL");
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ?",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isEqualTo(2L);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND stage = ? AND user_id = ? AND removed_at IS NULL",
                itemIdOf(itemKey), STAGE_DEVELOPMENT, devId)).isEqualTo(1L);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND removed_at IS NULL", itemIdOf(itemKey))).isEqualTo(2L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), null);

        // 再次重复指派仍幂等，唯一部分索引不冲突
        assertThat(assignOk(token, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(devId)))).hasSize(2);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND removed_at IS NULL", itemIdOf(itemKey))).isEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // 5. 类型规则 8001 与 REQUIREMENT 直接 PATCH 预估 8009
    // ------------------------------------------------------------------

    @Test
    void directEstimatePatchAndTypeRules() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        String reqKey = createItem(token, key, Map.of(
                "type", "REQUIREMENT", "title", "直接改预估",
                "estimateHours", new BigDecimal("3"))).path("itemKey").asText();
        assertHours(getItemData(token, reqKey).path("estimateHours"), "3");

        // REQUIREMENT PATCH 出现 estimateHours（含显式 null）→ 400/8009，不升版本
        assertError(patchItem(token, reqKey, "\"0\"",
                Map.of("estimateHours", new BigDecimal("4.5"))),
                HttpStatus.BAD_REQUEST, 8009);
        Map<String, Object> explicitNull = new HashMap<>();
        explicitNull.put("estimateHours", null);
        assertError(patchItem(token, reqKey, "\"0\"", explicitNull),
                HttpStatus.BAD_REQUEST, 8009);
        JsonNode afterRejected = getItemData(token, reqKey);
        assertHours(afterRejected.path("estimateHours"), "3");
        assertThat(afterRejected.path("version").asLong()).isZero();

        // 不含 estimateHours 的普通修改不受影响
        ResponseEntity<String> titlePatch = patchItem(token, reqKey, "\"0\"",
                Map.of("title", "改了标题"));
        assertThat(titlePatch.getStatusCode()).as(titlePatch.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode afterTitle = getItemData(token, reqKey);
        assertThat(afterTitle.path("title").asText()).isEqualTo("改了标题");
        assertHours(afterTitle.path("estimateHours"), "3");
        assertThat(afterTitle.path("version").asLong()).isEqualTo(1L);

        // TASK / BUG 预估工时保持原有手工编辑（含清空 null）
        String taskKey = createItem(token, key,
                Map.of("type", "TASK", "title", "任务手工预估")).path("itemKey").asText();
        ResponseEntity<String> taskEstimate = patchItem(token, taskKey, "\"0\"",
                Map.of("estimateHours", new BigDecimal("2.5")));
        assertThat(taskEstimate.getStatusCode()).as(taskEstimate.getBody())
                .isEqualTo(HttpStatus.OK);
        assertHours(getItemData(token, taskKey).path("estimateHours"), "2.5");
        ResponseEntity<String> taskClear = patchItem(token, taskKey, "\"1\"", explicitNull);
        assertThat(taskClear.getStatusCode()).as(taskClear.getBody())
                .isEqualTo(HttpStatus.OK);
        assertHours(getItemData(token, taskKey).path("estimateHours"), null);

        String bugKey = createItem(token, key, Map.of(
                "type", "BUG", "title", "缺陷手工预估", "severity", "major"))
                .path("itemKey").asText();
        ResponseEntity<String> bugEstimate = patchItem(token, bugKey, "\"0\"",
                Map.of("estimateHours", new BigDecimal("1.5")));
        assertThat(bugEstimate.getStatusCode()).as(bugEstimate.getBody())
                .isEqualTo(HttpStatus.OK);
        assertHours(getItemData(token, bugKey).path("estimateHours"), "1.5");

        // TASK / BUG 阶段工时接口一律 8001
        assertError(effortsResponse(token, taskKey), HttpStatus.BAD_REQUEST, 8001);
        assertError(postAssign(token, taskKey, STAGE_DEVELOPMENT, List.of("1")),
                HttpStatus.BAD_REQUEST, 8001);
        assertError(putHuman(token, taskKey, STAGE_DEVELOPMENT, 1L, "\"0\"",
                "4", "1", null, null), HttpStatus.BAD_REQUEST, 8001);
        assertError(deleteHuman(token, taskKey, STAGE_DEVELOPMENT, 1L),
                HttpStatus.BAD_REQUEST, 8001);
        assertError(effortsResponse(token, bugKey), HttpStatus.BAD_REQUEST, 8001);
        assertError(postAssign(token, bugKey, STAGE_DEVELOPMENT, List.of("1")),
                HttpStatus.BAD_REQUEST, 8001);
    }

    // ------------------------------------------------------------------
    // 6. 软删只读 / 恢复可编辑 / 归档只读
    // ------------------------------------------------------------------

    @Test
    void deletedAndArchivedReadOnly() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);
        long devId = createUser(uniqueUsername());
        invite(token, key, devId, "MEMBER");
        String devToken = loginAccessToken(usernameOf(devId), PASSWORD);
        long peerId = createUser(uniqueUsername());
        invite(token, key, peerId, "MEMBER");

        String itemKey = createItem(ownerToken, key,
                Map.of("type", "REQUIREMENT", "title", "删归档只读")).path("itemKey").asText();
        assignOk(ownerToken, itemKey, STAGE_DEVELOPMENT, List.of(String.valueOf(devId)));
        putHumanOk(ownerToken, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                "4", "1.2", null, null);
        assertHours(getItemData(ownerToken, itemKey).path("estimateHours"), "5.2");

        // 软删需求：阶段工时仍可读但只读
        assertThat(deleteItem(ownerToken, itemKey, null).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        JsonNode deletedView = effortsData(ownerToken, itemKey);
        JsonNode deletedDev = recordHuman(stage(deletedView, STAGE_DEVELOPMENT), devId);
        assertThat(deletedDev.path("editable").asBoolean()).isFalse();
        assertThat(deletedDev.path("estimatedHours").decimalValue()).isEqualByComparingTo("5.2");
        assertHours(deletedView.path("totals").path("estimatedHours"), "5.2");
        // 普通成员读也保持只读
        JsonNode memberView = stage(effortsData(devToken, itemKey), STAGE_DEVELOPMENT);
        assertThat(recordHuman(memberView, devId).path("editable").asBoolean()).isFalse();

        // 软删后所有写操作 4002；AI 回写同样拒绝
        assertError(postAssign(ownerToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(peerId))), HttpStatus.NOT_FOUND, 4002);
        assertError(putHuman(ownerToken, itemKey, STAGE_DEVELOPMENT, devId, "\"1\"",
                "6", "1.2", null, null), HttpStatus.NOT_FOUND, 4002);
        assertError(deleteHuman(ownerToken, itemKey, STAGE_DEVELOPMENT, devId),
                HttpStatus.NOT_FOUND, 4002);
        assertBusinessError(() -> stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9301L, "a1", "CODING", null, "4", "1.2", 3600L, "runner", T0)),
                ErrorCode.WORK_ITEM_DELETED);
        assertHours(getItemData(ownerToken, itemKey).path("estimateHours"), "5.2");

        // 恢复后可编辑
        ResponseEntity<String> restored = restoreItem(ownerToken, itemKey);
        assertThat(restored.getStatusCode()).as(restored.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode restoredStage = stage(effortsData(ownerToken, itemKey), STAGE_DEVELOPMENT);
        assertThat(recordHuman(restoredStage, devId).path("editable").asBoolean()).isTrue();
        JsonNode renewed = putHumanOk(ownerToken, itemKey, STAGE_DEVELOPMENT, devId, "\"1\"",
                "6", "1.8", "4", null);
        assertThat(renewed.path("estimatedHours").decimalValue()).isEqualByComparingTo("7.8");
        assertThat(renewed.path("version").asLong()).isEqualTo(2L);
        assertHours(getItemData(ownerToken, itemKey).path("estimateHours"), "7.8");

        // 归档项目：只读可查，写操作 3003
        archiveProject(token, key);
        JsonNode archivedView = effortsData(ownerToken, itemKey);
        JsonNode archivedDev = recordHuman(stage(archivedView, STAGE_DEVELOPMENT), devId);
        assertThat(archivedDev.path("editable").asBoolean()).isFalse();
        assertHours(archivedView.path("totals").path("estimatedHours"), "7.8");
        assertError(postAssign(ownerToken, itemKey, STAGE_DEVELOPMENT,
                List.of(String.valueOf(peerId))), HttpStatus.CONFLICT, 3003);
        assertError(putHuman(ownerToken, itemKey, STAGE_DEVELOPMENT, devId, "\"2\"",
                "8", "2", null, null), HttpStatus.CONFLICT, 3003);
        assertError(deleteHuman(ownerToken, itemKey, STAGE_DEVELOPMENT, devId),
                HttpStatus.CONFLICT, 3003);
        assertBusinessError(() -> stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9302L, "a1", "CODING", null, "4", "1.2", 3600L, "runner", T0)),
                ErrorCode.PROJECT_ARCHIVED);
    }

    // ------------------------------------------------------------------
    // 7. AI 回写：与人工混合、重复回调幂等、无效预估、实际累加、审计
    // ------------------------------------------------------------------

    @Test
    void aiWritebackMixedWithHumanAndIdempotency() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long devId = createUser(uniqueUsername());
        invite(token, key, devId, "MEMBER");
        JsonNode item = createItem(token, key,
                Map.of("type", "REQUIREMENT", "title", "AI 混合回写"));
        String itemKey = item.path("itemKey").asText();
        long itemId = item.path("id").asLong();
        assignOk(token, itemKey, STAGE_DEVELOPMENT, List.of(String.valueOf(devId)));
        putHumanOk(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"", "6", "1.2", "4", null);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "7.2");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(1L);

        // AI CODING → DEVELOPMENT：基础 4 + 缓冲 1.2 = 5.2，实际 7200s = 2h
        StageEffortAiWritebackResult first = stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9001L, "a1", "CODING", null, "4", "1.2", 7200L,
                "runner-it", T0));
        assertThat(first.itemKey()).isEqualTo(itemKey);
        assertThat(first.stage()).isEqualTo(STAGE_DEVELOPMENT);
        assertThat(first.aiJobId()).isEqualTo(9001L);
        assertThat(first.attemptKey()).isEqualTo("a1");
        assertThat(first.applied()).isTrue();
        assertThat(first.invalidEstimate()).isFalse();
        assertThat(first.overEstimate()).isFalse();
        assertThat(first.message()).isEqualTo("APPLIED");

        // 数据库：单条 AI 聚合行，userId 为空、无 ai_job 外键、attempt 1 条
        Map<String, Object> aiRow = jdbcTemplate.queryForMap(
                "SELECT source, user_id, executor_name, ai_job_id, base_estimated_hours, "
                        + "buffer_hours, estimated_hours, actual_hours "
                        + "FROM work_item_stage_assignment WHERE item_id = ? AND stage = ? "
                        + "AND assignee_type = 'AI' AND removed_at IS NULL",
                itemId, STAGE_DEVELOPMENT);
        assertThat(aiRow.get("source")).isEqualTo("AI_AUTO");
        assertThat(aiRow.get("user_id")).isNull();
        assertThat(aiRow.get("executor_name")).isEqualTo("runner-it");
        assertThat(((Number) aiRow.get("ai_job_id")).longValue()).isEqualTo(9001L);
        assertThat((BigDecimal) aiRow.get("base_estimated_hours"))
                .isEqualByComparingTo("4");
        assertThat((BigDecimal) aiRow.get("buffer_hours")).isEqualByComparingTo("1.2");
        assertThat((BigDecimal) aiRow.get("estimated_hours")).isEqualByComparingTo("5.2");
        assertThat((BigDecimal) aiRow.get("actual_hours")).isEqualByComparingTo("2");
        assertThat(attemptCount(itemId, STAGE_DEVELOPMENT)).isEqualTo(1L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "12.4");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(2L);

        // 页面/接口展示：AI 在前 + 人工在后，合计混合
        JsonNode devStage = stage(effortsData(token, itemKey), STAGE_DEVELOPMENT);
        assertThat(devStage.path("records")).hasSize(2);
        JsonNode aiRecord = devStage.path("records").get(0);
        assertThat(aiRecord.path("assigneeType").asText()).isEqualTo("AI");
        assertThat(aiRecord.path("userId").isNull()).isTrue();
        assertThat(aiRecord.path("executorName").asText()).isEqualTo("runner-it");
        assertThat(aiRecord.path("source").asText()).isEqualTo("AI_AUTO");
        assertThat(aiRecord.path("aiJobId").asLong()).isEqualTo(9001L);
        assertThat(aiRecord.path("editable").asBoolean()).isFalse();
        assertThat(aiRecord.path("estimatedHours").decimalValue()).isEqualByComparingTo("5.2");
        assertThat(aiRecord.path("actualHours").decimalValue()).isEqualByComparingTo("2");
        JsonNode humanRecord = devStage.path("records").get(1);
        assertThat(humanRecord.path("assigneeType").asText()).isEqualTo("HUMAN");
        assertThat(humanRecord.path("userId").asLong()).isEqualTo(devId);
        assertThat(humanRecord.path("editable").asBoolean()).isTrue();
        assertThat(humanRecord.path("estimatedHours").decimalValue())
                .isEqualByComparingTo("7.2");
        assertHours(devStage.path("totals").path("estimatedHours"), "12.4");
        assertHours(devStage.path("totals").path("actualHours"), "6");
        assertHours(devStage.path("humanTotals").path("estimatedHours"), "7.2");
        assertHours(devStage.path("humanTotals").path("actualHours"), "4");
        assertHours(devStage.path("aiTotals").path("estimatedHours"), "5.2");
        assertHours(devStage.path("aiTotals").path("actualHours"), "2");
        JsonNode totals = effortsData(token, itemKey).path("totals");
        assertHours(totals.path("estimatedHours"), "12.4");
        assertHours(totals.path("actualHours"), "6");
        // effectiveTotals 仅属于阶段，需求级使用 developmentEffectiveTotals。
        assertThat(totals.has("effectiveTotals")).isFalse();
        assertHours(devStage.path("effectiveTotals").path("estimatedHours"), "12.4");
        assertHours(devStage.path("effectiveTotals").path("actualHours"), "6");
        assertHours(totals.path("developmentEffectiveTotals").path("estimatedHours"), "12.4");
        assertHours(totals.path("humanTotals").path("estimatedHours"), "7.2");
        assertHours(totals.path("aiTotals").path("estimatedHours"), "5.2");
        assertThat(totals.path("missingEstimateCount").asInt()).isZero();
        assertThat(totals.path("missingActualCount").asInt()).isZero();

        List<JsonNode> rollups = eventsByField(token, itemKey, "stage_effort_rollup");
        assertThat(rollups).hasSize(2);
        assertThat(rollups.get(0).path("oldValue").asText()).isEqualTo("7.2");
        assertThat(rollups.get(0).path("newValue").asText()).isEqualTo("12.4");
        assertThat(rollups.get(0).path("actorId").asLong()).isZero();
        assertThat(rollups.get(1).path("oldValue").isNull()).isTrue();
        assertThat(rollups.get(1).path("newValue").asText()).isEqualTo("7.2");

        // 重复回调同一 attempt：完全幂等，不累加、不重复审计、不回写
        StageEffortAiWritebackResult duplicate = stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9001L, "a1", "CODING", null, "4", "1.2", 7200L,
                "runner-it", T0));
        assertThat(duplicate.applied()).isFalse();
        assertThat(duplicate.invalidEstimate()).isFalse();
        assertThat(duplicate.message()).isEqualTo("UNCHANGED");
        assertThat(attemptCount(itemId, STAGE_DEVELOPMENT)).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject("SELECT actual_hours FROM "
                        + "work_item_stage_assignment WHERE item_id = ? AND stage = ? "
                        + "AND assignee_type = 'AI' AND removed_at IS NULL",
                BigDecimal.class, itemId, STAGE_DEVELOPMENT)).isEqualByComparingTo("2");
        assertHours(getItemData(token, itemKey).path("estimateHours"), "12.4");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(2L);
        assertThat(eventsByField(token, itemKey, "stage_effort_rollup")).hasSize(2);

        // 无效预估回调（新 attempt，按 itemId 定位）：不覆盖有效预估，仍累计实际并审计
        StageEffortAiWritebackResult invalid = stageEffortService.writebackAi(aiCommand(
                null, itemId, 9001L, "a2", "CODING", null, "4", "0.5", 3600L,
                "runner-it", T0.plusMinutes(1)));
        assertThat(invalid.stage()).isEqualTo(STAGE_DEVELOPMENT);
        assertThat(invalid.invalidEstimate()).isTrue();
        assertThat(invalid.overEstimate()).isFalse();
        assertThat(invalid.applied()).isTrue();
        assertThat(invalid.message()).isEqualTo("INVALID_ESTIMATE");
        assertThat(attemptCount(itemId, STAGE_DEVELOPMENT)).isEqualTo(2L);
        JsonNode afterInvalid = stage(effortsData(token, itemKey), STAGE_DEVELOPMENT);
        JsonNode aiAfterInvalid = recordAi(afterInvalid);
        assertThat(aiAfterInvalid.path("estimatedHours").decimalValue())
                .isEqualByComparingTo("5.2");
        assertThat(aiAfterInvalid.path("baseEstimatedHours").decimalValue())
                .isEqualByComparingTo("4");
        assertThat(aiAfterInvalid.path("actualHours").decimalValue()).isEqualByComparingTo("3");
        assertHours(afterInvalid.path("totals").path("estimatedHours"), "12.4");
        assertHours(afterInvalid.path("totals").path("actualHours"), "7");
        JsonNode totalsAfterInvalid = effortsData(token, itemKey).path("totals");
        assertHours(totalsAfterInvalid.path("estimatedHours"), "12.4");
        assertHours(totalsAfterInvalid.path("actualHours"), "7");
        assertHours(getItemData(token, itemKey).path("estimateHours"), "12.4");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(2L);
        assertThat(eventsByField(token, itemKey, "stage_effort_rollup")).hasSize(2);
        assertThat(eventsContaining(token, itemKey, "stage_effort", "事件=预估无效"))
                .isEqualTo(1);
        JsonNode overAudit = null;
        for (JsonNode event : eventsData(token, itemKey, 1, 100).path("list")) {
            if ("stage_effort".equals(event.path("field").asText())
                    && event.path("newValue").asText().contains("事件=预估无效")) {
                overAudit = event;
            }
        }
        assertThat(overAudit).isNotNull();
        assertThat(overAudit.path("actorId").asLong()).isZero();
        assertThat(overAudit.path("newValue").asText())
                .contains("aiJobId=9001", "attempt=a2", "上报基础预估=4", "上报缓冲=0.5",
                        "原因=");

        // 重复无效回调：不重复审计、不再变更
        int eventsBeforeDuplicate = eventsData(token, itemKey, 1, 100).path("total").asInt();
        StageEffortAiWritebackResult duplicateInvalid = stageEffortService.writebackAi(
                aiCommand(null, itemId, 9001L, "a2", "CODING", null, "4", "0.5", 3600L,
                        "runner-it", T0.plusMinutes(1)));
        assertThat(duplicateInvalid.invalidEstimate()).isTrue();
        assertThat(duplicateInvalid.applied()).isFalse();
        assertThat(duplicateInvalid.message()).isEqualTo("UNCHANGED");
        assertThat(attemptCount(itemId, STAGE_DEVELOPMENT)).isEqualTo(2L);
        assertThat(eventsData(token, itemKey, 1, 100).path("total").asInt())
                .isEqualTo(eventsBeforeDuplicate);
        assertThat(eventsContaining(token, itemKey, "stage_effort", "事件=预估无效"))
                .isEqualTo(1);

        // AI 记录不可手工修改/移除：固定 8005/403
        String aiUrl = "/api/v1/work-items/" + itemKey + "/stage-efforts/"
                + STAGE_DEVELOPMENT + "/ai";
        assertError(exchange(aiUrl, HttpMethod.PUT, emptyEntity(token)),
                HttpStatus.FORBIDDEN, 8005);
        assertError(exchange(aiUrl, HttpMethod.DELETE, emptyEntity(token)),
                HttpStatus.FORBIDDEN, 8005);
    }

    // ------------------------------------------------------------------
    // 8. AI 默认映射、显式阶段覆盖、RELEASE 忽略、超预估保留并审计、非需求 8001
    // ------------------------------------------------------------------

    @Test
    void aiMappingsAndOverEstimate() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        JsonNode req = createItem(token, key,
                Map.of("type", "REQUIREMENT", "title", "AI 映射"));
        String itemKey = req.path("itemKey").asText();
        long itemId = req.path("id").asLong();
        String bugKey = createItem(token, key, Map.of(
                "type", "BUG", "title", "AI 不支持", "severity", "major"))
                .path("itemKey").asText();

        // TESTING → QUALITY_CHECK（2.5h 预估，实际 1h）
        StageEffortAiWritebackResult testing = stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9101L, "a1", "TESTING", null, "2", "0.5", 3600L,
                "qa-bot", T0));
        assertThat(testing.stage()).isEqualTo("QUALITY_CHECK");
        assertThat(testing.applied()).isTrue();
        assertThat(testing.overEstimate()).isFalse();

        // ACCEPTANCE → PRODUCT_ACCEPTANCE；实际 3h > 预估 1.2h：保留并写超预估审计
        StageEffortAiWritebackResult acceptance = stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9102L, "a1", "ACCEPTANCE", null, "1", "0.2", 10800L,
                "accept-bot", T0));
        assertThat(acceptance.stage()).isEqualTo("PRODUCT_ACCEPTANCE");
        assertThat(acceptance.applied()).isTrue();
        assertThat(acceptance.overEstimate()).isTrue();
        assertThat(acceptance.invalidEstimate()).isFalse();

        // RELEASE 不计入阶段工时：忽略、不落 attempt/记录
        StageEffortAiWritebackResult release = stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9103L, "a1", "RELEASE", null, "2", "0.4", 3600L,
                "rel-bot", T0));
        assertThat(release.stage()).isNull();
        assertThat(release.applied()).isFalse();
        assertThat(release.message()).startsWith("SKIPPED");
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_ai_attempt "
                + "WHERE ai_job_id = ?", 9103L)).isZero();

        // 显式 effortStage 覆盖任务类型（RELEASE 也可显式映射到阶段）
        StageEffortAiWritebackResult override = stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9104L, "a1", "RELEASE", "DEVELOPMENT", "3", "0.9", 3600L,
                "codex", T0));
        assertThat(override.stage()).isEqualTo(STAGE_DEVELOPMENT);
        assertThat(override.applied()).isTrue();

        // 显式阶段非法 8002；非 REQUIREMENT 8001
        assertBusinessError(() -> stageEffortService.writebackAi(aiCommand(
                itemKey, null, 9105L, "a1", "CODING", "NOT_A_STAGE", "4", "1.2", 3600L,
                "runner", T0)), ErrorCode.STAGE_EFFORT_STAGE_INVALID);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_ai_attempt "
                + "WHERE ai_job_id = ?", 9105L)).isZero();
        assertBusinessError(() -> stageEffortService.writebackAi(aiCommand(
                bugKey, null, 9106L, "a1", "CODING", null, "4", "1.2", 3600L,
                "runner", T0)), ErrorCode.STAGE_EFFORT_TYPE_UNSUPPORTED);

        JsonNode data = effortsData(token, itemKey);
        JsonNode qa = recordAi(stage(data, "QUALITY_CHECK"));
        assertThat(qa.path("estimatedHours").decimalValue()).isEqualByComparingTo("2.5");
        assertThat(qa.path("actualHours").decimalValue()).isEqualByComparingTo("1");
        assertThat(qa.path("executorName").asText()).isEqualTo("qa-bot");
        assertThat(qa.path("editable").asBoolean()).isFalse();

        JsonNode acc = recordAi(stage(data, "PRODUCT_ACCEPTANCE"));
        assertThat(acc.path("estimatedHours").decimalValue()).isEqualByComparingTo("1.2");
        assertThat(acc.path("actualHours").decimalValue()).isEqualByComparingTo("3");
        assertThat(acc.path("executorName").asText()).isEqualTo("accept-bot");

        JsonNode dev = recordAi(stage(data, STAGE_DEVELOPMENT));
        assertThat(dev.path("estimatedHours").decimalValue()).isEqualByComparingTo("3.9");
        assertThat(dev.path("actualHours").decimalValue()).isEqualByComparingTo("1");
        assertThat(dev.path("executorName").asText()).isEqualTo("codex");

        JsonNode totals = data.path("totals");
        assertHours(totals.path("estimatedHours"), "7.6");
        assertHours(totals.path("actualHours"), "5");
        assertHours(totals.path("humanTotals").path("estimatedHours"), null);
        assertHours(totals.path("aiTotals").path("estimatedHours"), "7.6");
        assertHours(totals.path("aiTotals").path("actualHours"), "5");
        assertThat(attemptCount(itemId, STAGE_DEVELOPMENT)).isEqualTo(1L);
        assertThat(attemptCount(itemId, "QUALITY_CHECK")).isEqualTo(1L);
        assertThat(attemptCount(itemId, "PRODUCT_ACCEPTANCE")).isEqualTo(1L);
        assertThat(dbCount("SELECT count(*) FROM work_item_stage_assignment "
                + "WHERE item_id = ? AND removed_at IS NULL", itemId)).isEqualTo(3L);
        assertHours(getItemData(token, itemKey).path("estimateHours"), "7.6");
        assertThat(getItemData(token, itemKey).path("version").asLong()).isEqualTo(3L);

        assertThat(eventsContaining(token, itemKey, "stage_effort", "事件=超出预估"))
                .isEqualTo(1);
        JsonNode overEvent = null;
        for (JsonNode event : eventsData(token, itemKey, 1, 100).path("list")) {
            if ("stage_effort".equals(event.path("field").asText())
                    && event.path("newValue").asText().contains("事件=超出预估")) {
                overEvent = event;
            }
        }
        assertThat(overEvent).isNotNull();
        assertThat(overEvent.path("actorId").asLong()).isZero();
        assertThat(overEvent.path("newValue").asText())
                .contains("aiJobId=9102", "总预估=1.2", "实际=3", "超出=1.8");
    }

    // ------------------------------------------------------------------
    // 9. 并发：人工更新与 AI 回写串行一致（work_item 行锁）
    // ------------------------------------------------------------------

    @Test
    void concurrentHumanAndAiWritebackSerializesConsistently() throws Exception {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        long devId = createUser(uniqueUsername());
        invite(token, key, devId, "MEMBER");
        String itemKey = createItem(token, key,
                Map.of("type", "REQUIREMENT", "title", "并发回写")).path("itemKey").asText();
        long itemId = itemIdOf(itemKey);
        assignOk(token, itemKey, STAGE_DEVELOPMENT, List.of(String.valueOf(devId)));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<ResponseEntity<String>> humanFuture = pool.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return putHuman(token, itemKey, STAGE_DEVELOPMENT, devId, "\"0\"",
                        "6", "1.5", "5", "并发人工");
            });
            Future<StageEffortAiWritebackResult> aiFuture = pool.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return stageEffortService.writebackAi(aiCommand(
                        null, itemId, 9201L, "a1", "CODING", null, "4", "1.2", 7200L,
                        "runner-concurrent", OffsetDateTime.now()));
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            ResponseEntity<String> humanResponse = humanFuture.get(60, TimeUnit.SECONDS);
            assertThat(humanResponse.getStatusCode()).as(humanResponse.getBody())
                    .isEqualTo(HttpStatus.OK);
            assertThat(body(humanResponse).path("data").path("estimatedHours").decimalValue())
                    .isEqualByComparingTo("7.5");
            StageEffortAiWritebackResult aiResult = aiFuture.get(60, TimeUnit.SECONDS);
            assertThat(aiResult.applied()).isTrue();
            assertThat(aiResult.stage()).isEqualTo(STAGE_DEVELOPMENT);
        } finally {
            pool.shutdownNow();
        }

        // 串行结果：7.5 + 5.2 = 12.7，实际 5 + 2 = 7；work_item 版本连续 +2
        JsonNode item = getItemData(token, itemKey);
        assertHours(item.path("estimateHours"), "12.7");
        assertThat(item.path("version").asLong()).isEqualTo(2L);
        BigDecimal dbEstimate = jdbcTemplate.queryForObject(
                "SELECT estimate_hours FROM work_item WHERE id = ?", BigDecimal.class, itemId);
        assertThat(dbEstimate).isEqualByComparingTo("12.7");

        List<Map<String, Object>> dbRollups = jdbcTemplate.queryForList(
                "SELECT old_value, new_value FROM work_item_event "
                        + "WHERE item_id = ? AND field = 'stage_effort_rollup' ORDER BY id ASC",
                itemId);
        assertThat(dbRollups).hasSize(2);
        assertThat(dbRollups.get(0).get("old_value")).isNull();
        String firstNew = String.valueOf(dbRollups.get(0).get("new_value"));
        assertThat(firstNew).isIn("7.5", "5.2");
        assertThat(dbRollups.get(1).get("old_value")).isEqualTo(firstNew);
        assertThat(dbRollups.get(1).get("new_value")).isEqualTo("12.7");

        JsonNode devStage = stage(effortsData(token, itemKey), STAGE_DEVELOPMENT);
        assertThat(devStage.path("records")).hasSize(2);
        JsonNode aiRecord = recordAi(devStage);
        assertThat(aiRecord.path("estimatedHours").decimalValue()).isEqualByComparingTo("5.2");
        assertThat(aiRecord.path("actualHours").decimalValue()).isEqualByComparingTo("2");
        JsonNode humanRecord = recordHuman(devStage, devId);
        assertThat(humanRecord.path("estimatedHours").decimalValue()).isEqualByComparingTo("7.5");
        assertThat(humanRecord.path("actualHours").decimalValue()).isEqualByComparingTo("5");
        assertHours(devStage.path("totals").path("estimatedHours"), "12.7");
        assertHours(devStage.path("totals").path("actualHours"), "7");
        JsonNode totals = effortsData(token, itemKey).path("totals");
        assertHours(totals.path("estimatedHours"), "12.7");
        assertHours(totals.path("actualHours"), "7");
        assertHours(totals.path("humanTotals").path("estimatedHours"), "7.5");
        assertHours(totals.path("aiTotals").path("estimatedHours"), "5.2");
        List<JsonNode> apiRollups = eventsByField(token, itemKey, "stage_effort_rollup");
        assertThat(apiRollups).hasSize(2);
        assertThat(apiRollups.get(0).path("newValue").asText()).isEqualTo("12.7");
        assertThat(apiRollups.get(0).path("oldValue").asText()).isIn("5.2", "7.5");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private long adminId() {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM app_user WHERE username = ?", Long.class, ADMIN_USERNAME);
        return id == null ? 0L : id;
    }

    private String usernameOf(long userId) {
        String username = jdbcTemplate.queryForObject(
                "SELECT username FROM app_user WHERE id = ?", String.class, userId);
        assertThat(username).isNotNull();
        return username;
    }

    private long itemIdOf(String itemKey) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM work_item WHERE item_key = ?", Long.class, itemKey);
        return id == null ? 0L : id;
    }

    private long attemptCount(long itemId, String stage) {
        return dbCount("SELECT count(*) FROM work_item_stage_ai_attempt "
                + "WHERE item_id = ? AND stage = ?", itemId, stage);
    }

    private long dbCount(String sql, Object... args) {
        Long count = jdbcTemplate.queryForObject(sql, Long.class, args);
        return count == null ? 0L : count;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "STAGE" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "s" + nextKey().toLowerCase(Locale.ROOT);
    }

    private static BigDecimal dec(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private long createUser(String username) {
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "password", PASSWORD,
                        "systemAdmin", false), adminToken()));
        assertThat(response.getStatusCode())
                .as("create user %s: %s", username, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private void createProject(String key, Long ownerId, String token) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "项目 " + key);
        if (ownerId != null) {
            payload.put("ownerId", ownerId);
        }
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, token));
        assertThat(response.getStatusCode())
                .as("create project %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode())
                .as("invite %s: %s", userId, response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private void disableUser(long userId) {
        ResponseEntity<String> response = exchange("/api/v1/users/" + userId, HttpMethod.PATCH,
                jsonEntity(Map.of("status", "DISABLED"), adminToken()));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void archiveProject(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/archive",
                HttpMethod.POST, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    private JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.POST, jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> patchItem(String token, String itemKey, String ifMatch,
            Map<String, Object> payload) {
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.PATCH,
                humanEntity(token, ifMatch, payload));
    }

    private JsonNode getItemData(String token, String itemKey) {
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> deleteItem(String token, String itemKey, String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.DELETE,
                new HttpEntity<>(headers));
    }

    private ResponseEntity<String> restoreItem(String token, String itemKey) {
        return exchange("/api/v1/work-items/" + itemKey + "/restore", HttpMethod.POST,
                emptyEntity(token));
    }

    private JsonNode eventsData(String token, String itemKey, int page, int size) {
        ResponseEntity<String> response = exchange(
                "/api/v1/work-items/" + itemKey + "/events?page=" + page + "&size=" + size,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private List<JsonNode> eventsByField(String token, String itemKey, String field) {
        List<JsonNode> result = new ArrayList<>();
        for (JsonNode event : eventsData(token, itemKey, 1, 100).path("list")) {
            if (field.equals(event.path("field").asText())) {
                result.add(event);
            }
        }
        return result;
    }

    private long eventsContaining(String token, String itemKey, String field, String text) {
        long count = 0;
        for (JsonNode event : eventsData(token, itemKey, 1, 100).path("list")) {
            if (field.equals(event.path("field").asText())
                    && event.path("newValue").asText().contains(text)) {
                count++;
            }
        }
        return count;
    }

    private ResponseEntity<String> effortsResponse(String token, String itemKey) {
        return exchange("/api/v1/work-items/" + itemKey + "/stage-efforts",
                HttpMethod.GET, emptyEntity(token));
    }

    private JsonNode effortsData(String token, String itemKey) {
        ResponseEntity<String> response = effortsResponse(token, itemKey);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> postAssign(String token, String itemKey, String stage,
            List<String> userIds) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("userIds", userIds);
        return exchange("/api/v1/work-items/" + itemKey + "/stage-efforts/" + stage
                + "/assignments", HttpMethod.POST, jsonEntity(payload, token));
    }

    private JsonNode assignOk(String token, String itemKey, String stage, List<String> userIds) {
        ResponseEntity<String> response = postAssign(token, itemKey, stage, userIds);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private HttpEntity<String> humanEntity(String token, String ifMatch,
            Map<String, Object> payload) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Map<String, Object> humanPayload(String base, String buffer, String actual,
            String note) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("baseEstimatedHours", dec(base));
        payload.put("bufferHours", dec(buffer));
        payload.put("actualHours", dec(actual));
        payload.put("note", note);
        return payload;
    }

    private ResponseEntity<String> putHuman(String token, String itemKey, String stage,
            long userId, String ifMatch, String base, String buffer, String actual,
            String note) {
        return exchange("/api/v1/work-items/" + itemKey + "/stage-efforts/" + stage
                        + "/human/" + userId,
                HttpMethod.PUT, humanEntity(token, ifMatch,
                        humanPayload(base, buffer, actual, note)));
    }

    private JsonNode putHumanOk(String token, String itemKey, String stage, long userId,
            String ifMatch, String base, String buffer, String actual, String note) {
        ResponseEntity<String> response = putHuman(token, itemKey, stage, userId, ifMatch,
                base, buffer, actual, note);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> deleteHuman(String token, String itemKey, String stage,
            long userId) {
        return exchange("/api/v1/work-items/" + itemKey + "/stage-efforts/" + stage
                + "/human/" + userId, HttpMethod.DELETE, emptyEntity(token));
    }

    private static List<String> stageCodes(JsonNode data) {
        List<String> codes = new ArrayList<>();
        for (JsonNode s : data.path("stages")) {
            codes.add(s.path("stage").asText());
        }
        return codes;
    }

    private static JsonNode stage(JsonNode data, String code) {
        for (JsonNode s : data.path("stages")) {
            if (code.equals(s.path("stage").asText())) {
                return s;
            }
        }
        throw new AssertionError("未找到阶段 " + code + ": " + data);
    }

    private static JsonNode recordHuman(JsonNode stage, long userId) {
        for (JsonNode record : stage.path("records")) {
            if ("HUMAN".equals(record.path("assigneeType").asText())
                    && record.path("userId").asLong() == userId) {
                return record;
            }
        }
        throw new AssertionError("阶段 " + stage.path("stage").asText()
                + " 未找到人工记录 userId=" + userId + ": " + stage);
    }

    private static JsonNode recordAi(JsonNode stage) {
        for (JsonNode record : stage.path("records")) {
            if ("AI".equals(record.path("assigneeType").asText())) {
                return record;
            }
        }
        throw new AssertionError("阶段 " + stage.path("stage").asText()
                + " 未找到 AI 记录: " + stage);
    }

    private static void assertHours(JsonNode node, String expected) {
        if (expected == null) {
            assertThat(node.isNull()).as("期望未填工时(null)，实际=%s", node).isTrue();
        } else {
            assertThat(node.isNumber()).as("期望数值工时 %s，实际=%s", expected, node).isTrue();
            assertThat(node.decimalValue()).isEqualByComparingTo(expected);
        }
    }

    private void assertError(ResponseEntity<String> response, HttpStatus status, int code) {
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(status);
        assertThat(body(response).path("code").asInt()).as(response.getBody()).isEqualTo(code);
    }

    private static void assertBusinessError(ThrowableAssert.ThrowingCallable call,
            ErrorCode expected) {
        try {
            call.call();
        } catch (BusinessException ex) {
            assertThat(ex.getErrorCode()).isEqualTo(expected);
            return;
        } catch (Throwable ex) {
            throw new AssertionError("期望业务异常 " + expected + "，实际抛出 " + ex, ex);
        }
        throw new AssertionError("期望业务异常 " + expected + "，但调用成功");
    }

    private static StageEffortAiWritebackCommand aiCommand(String itemKey, Long itemId,
            long jobId, String attemptKey, String taskType, String effortStage, String base,
            String buffer, Long actualSeconds, String executor, OffsetDateTime reportedAt) {
        return new StageEffortAiWritebackCommand(itemId, itemKey, jobId, attemptKey, taskType,
                effortStage, dec(base), dec(buffer), actualSeconds, null, executor, reportedAt);
    }
}
