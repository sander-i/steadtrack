package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.math.BigDecimal;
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
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * P3 集成测试：工作项创建/取号、详情、PATCH 乐观锁、状态流转、软删/恢复、事件分页
 * （FR-ITEM-01 ~ 04 / 07）。
 */
class WorkItemFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";

    /** key 只能大写字母；用 W 前缀避免与 ProjectFlowIT 的 key 冲突。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // a. 创建：自动编号、默认状态、初始事件
    // ------------------------------------------------------------------

    @Test
    void createsSequentialKeysWithDefaultStateAndInitialEvents() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        // 新建一个 sort 更小的 todo 状态，验证默认状态取 sort 最小者
        JsonNode priorityTodo = createState(token, key, "优先待办", "todo", 1);
        long expectedStateId = priorityTodo.path("id").asLong();

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "TASK");
        payload.put("title", "  第一个任务  ");
        payload.put("description", "描述");
        payload.put("priority", "P0");
        payload.put("labels", List.of(" 后端 ", "后端", "P3"));

        ResponseEntity<String> firstResponse = postItem(token, key, payload);
        assertThat(firstResponse.getStatusCode()).as(firstResponse.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode first = body(firstResponse).path("data");
        assertThat(first.path("itemKey").asText()).isEqualTo(key + "-1");
        assertThat(first.path("projectKey").asText()).isEqualTo(key);
        assertThat(first.path("seq").isTextual()).isTrue();
        assertThat(first.path("seq").asLong()).isEqualTo(1L);
        assertThat(first.path("title").asText()).isEqualTo("第一个任务");
        assertThat(first.path("version").isTextual()).isTrue();
        assertThat(first.path("version").asLong()).isZero();
        assertThat(Long.parseLong(first.path("stateId").asText())).isEqualTo(expectedStateId);
        assertThat(first.path("stateCategory").asText()).isEqualTo("todo");
        assertThat(first.path("stateName").asText()).isEqualTo("优先待办");
        assertThat(first.path("labels").isArray()).isTrue();
        assertThat(first.path("labels")).hasSize(2);
        assertThat(first.path("estimateHours").isNull()).isTrue();
        assertThat(firstResponse.getHeaders().getETag()).isEqualTo("\"0\"");

        JsonNode second = createItem(token, key, Map.of("type", "TASK", "title", "第二个任务"));
        assertThat(second.path("itemKey").asText()).isEqualTo(key + "-2");
        assertThat(second.path("priority").asText()).isEqualTo("P2");

        // 列表默认 updated_at DESC, id DESC；只含未删除项
        JsonNode listPage = listItems(token, key, 1, 20);
        assertThat(listPage.path("total").asLong()).isEqualTo(2L);
        assertThat(listPage.path("list").get(0).path("itemKey").asText()).isEqualTo(key + "-2");
        assertThat(listPage.path("list").get(1).path("itemKey").asText()).isEqualTo(key + "-1");

        JsonNode page = eventsData(token, key + "-1", 1, 20);
        assertThat(page.path("total").asLong()).isEqualTo(2L);
        JsonNode list = page.path("list");
        assertThat(list).hasSize(2);

        JsonNode stateEvent = list.get(0);
        assertThat(stateEvent.path("field").asText()).isEqualTo("state_id");
        assertThat(stateEvent.path("oldValue").isNull()).isTrue();
        assertThat(stateEvent.path("newValue").asText())
                .isEqualTo(String.valueOf(expectedStateId));

        JsonNode createdEvent = list.get(1);
        assertThat(createdEvent.path("field").asText()).isEqualTo("created");
        assertThat(createdEvent.path("oldValue").isNull()).isTrue();
        assertThat(createdEvent.path("newValue").asText()).isEqualTo(key + "-1");
        assertThat(createdEvent.path("id").isTextual()).isTrue();
        assertThat(createdEvent.path("actorId").isTextual()).isTrue();
        assertThat(createdEvent.path("actorName").asText()).isEqualTo("系统管理员");
        assertThat(createdEvent.path("at").asText()).isNotBlank();
    }

    // ------------------------------------------------------------------
    // b. 100 线程并发创建：无重号、总数正确
    // ------------------------------------------------------------------

    @Test
    void concurrentCreatesProduceUniqueSequentialKeys() throws Exception {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        int attempts = 100;
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < attempts; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return postItem(token, key,
                            Map.of("type", "TASK", "title", "并发-" + index));
                }));
            }
            start.countDown();

            Set<String> itemKeys = new HashSet<>();
            for (Future<ResponseEntity<String>> future : futures) {
                ResponseEntity<String> response = future.get(120, TimeUnit.SECONDS);
                assertThat(response.getStatusCode()).as(response.getBody())
                        .isEqualTo(HttpStatus.OK);
                JsonNode data = body(response).path("data");
                String itemKey = data.path("itemKey").asText();
                assertThat(itemKey).matches("^" + key + "-\\d+$");
                itemKeys.add(itemKey);
            }
            assertThat(itemKeys).hasSize(attempts);

            JsonNode page = listItems(token, key, 1, 100);
            assertThat(page.path("total").asLong()).isEqualTo(100L);
            assertThat(page.path("list")).hasSize(100);
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // c. 类型特有字段：非 BUG 拒绝三字段、BUG 必填 severity
    // ------------------------------------------------------------------

    @Test
    void bugFieldRulesMatchType() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        ResponseEntity<String> withSeverity = postItem(token, key,
                Map.of("type", "TASK", "title", "非Bug带severity", "severity", "major"));
        assertThat(withSeverity.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(withSeverity).path("code").asInt()).isEqualTo(4010);

        // 显式 null 也算「出现」
        Map<String, Object> explicitNull = new HashMap<>();
        explicitNull.put("type", "TASK");
        explicitNull.put("title", "显式null");
        explicitNull.put("severity", null);
        ResponseEntity<String> nullSeverity = postItem(token, key, explicitNull);
        assertThat(nullSeverity.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(nullSeverity).path("code").asInt()).isEqualTo(4010);

        ResponseEntity<String> withScope = postItem(token, key,
                Map.of("type", "REQUIREMENT", "title", "非Bug带scope",
                        "affectedScope", "影响范围"));
        assertThat(withScope.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(withScope).path("code").asInt()).isEqualTo(4010);

        ResponseEntity<String> missingSeverity = postItem(token, key,
                Map.of("type", "BUG", "title", "缺severity"));
        assertThat(missingSeverity.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(missingSeverity).path("code").asInt()).isEqualTo(1001);

        Map<String, Object> bug = new HashMap<>();
        bug.put("type", "BUG");
        bug.put("title", "登录失败");
        bug.put("severity", "critical");
        bug.put("affectedScope", "登录页");
        bug.put("fixVersion", "v1.2");
        ResponseEntity<String> bugResponse = postItem(token, key, bug);
        assertThat(bugResponse.getStatusCode()).as(bugResponse.getBody())
                .isEqualTo(HttpStatus.OK);
        JsonNode data = body(bugResponse).path("data");
        assertThat(data.path("severity").asText()).isEqualTo("critical");
        assertThat(data.path("affectedScope").asText()).isEqualTo("登录页");
        assertThat(data.path("fixVersion").asText()).isEqualTo("v1.2");

        // PATCH：BUG 显式 null severity → 1001；非 BUG 出现三字段（含 null）→ 4010
        Map<String, Object> nullBugSeverity = new HashMap<>();
        nullBugSeverity.put("severity", null);
        ResponseEntity<String> bugNull = patchItem(token, data.path("itemKey").asText(),
                "\"0\"", nullBugSeverity);
        assertThat(bugNull.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(bugNull).path("code").asInt()).isEqualTo(1001);

        String taskKey = createItem(token, key,
                Map.of("type", "TASK", "title", "非Bug编辑")).path("itemKey").asText();
        ResponseEntity<String> patchSeverity = patchItem(token, taskKey, "\"0\"",
                Map.of("severity", "minor"));
        assertThat(patchSeverity.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(patchSeverity).path("code").asInt()).isEqualTo(4010);

        Map<String, Object> patchScopeNull = new HashMap<>();
        patchScopeNull.put("affectedScope", null);
        ResponseEntity<String> patchNullScope = patchItem(token, taskKey, "\"0\"", patchScopeNull);
        assertThat(patchNullScope.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(patchNullScope).path("code").asInt()).isEqualTo(4010);
    }

    // ------------------------------------------------------------------
    // d. PATCH：If-Match 成功 / 旧版本 409 / 库中值未被覆盖
    // ------------------------------------------------------------------

    @Test
    void patchUsesIfMatchOptimisticLockAndWritesFieldEvents() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "原标题")).path("itemKey").asText();

        ResponseEntity<String> patched = patchItem(token, itemKey, "\"0\"",
                Map.of("title", "新标题"));
        assertThat(patched.getStatusCode()).as(patched.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(patched).path("data");
        assertThat(data.path("version").asLong()).isEqualTo(1L);
        assertThat(data.path("title").asText()).isEqualTo("新标题");
        assertThat(patched.getHeaders().getETag()).isEqualTo("\"1\"");

        JsonNode eventPage = eventsData(token, itemKey, 1, 20);
        JsonNode titleEvent = null;
        for (JsonNode event : eventPage.path("list")) {
            if ("title".equals(event.path("field").asText())) {
                titleEvent = event;
            }
        }
        assertThat(titleEvent).isNotNull();
        assertThat(titleEvent.path("oldValue").asText()).isEqualTo("原标题");
        assertThat(titleEvent.path("newValue").asText()).isEqualTo("新标题");

        // 旧版本再 PATCH → 409 4003 + 当前版本上下文，库中值不被覆盖
        ResponseEntity<String> stale = patchItem(token, itemKey, "\"0\"",
                Map.of("title", "覆盖尝试"));
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode staleBody = body(stale);
        assertThat(staleBody.path("code").asInt()).isEqualTo(4003);
        JsonNode payload = staleBody.path("data");
        assertThat(payload.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(payload.path("yourVersion").asLong()).isZero();
        assertThat(payload.path("currentVersion").asLong()).isEqualTo(1L);
        assertThat(payload.path("lastModifiedAt").asText()).isNotBlank();
        assertThat(getItemData(token, itemKey).path("title").asText()).isEqualTo("新标题");

        // 缺失 / 非法 If-Match
        ResponseEntity<String> missing = patchItem(token, itemKey, null,
                Map.of("title", "x"));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_REQUIRED);
        assertThat(body(missing).path("code").asInt()).isEqualTo(4004);

        ResponseEntity<String> invalid = patchItem(token, itemKey, "oops",
                Map.of("title", "x"));
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(invalid).path("code").asInt()).isEqualTo(4005);

        // 弱校验 + 空对象：不升版本
        ResponseEntity<String> weak = patchItem(token, itemKey, "W/\"1\"", Map.of());
        assertThat(weak.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(weak).path("data").path("version").asLong()).isEqualTo(1L);
        assertThat(body(weak).path("data").path("title").asText()).isEqualTo("新标题");

        // title 显式 null → 1001
        Map<String, Object> nullTitle = new HashMap<>();
        nullTitle.put("title", null);
        ResponseEntity<String> nullTitleResponse = patchItem(token, itemKey, "\"1\"", nullTitle);
        assertThat(nullTitleResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(nullTitleResponse).path("code").asInt()).isEqualTo(1001);
    }

    // ------------------------------------------------------------------
    // e. 状态流转：closed_at 与 state_id 事件
    // ------------------------------------------------------------------

    @Test
    void stateTransitionsMaintainClosedAtAndStateEvents() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        JsonNode states = states(token, key);
        long todoId = stateId(states, "todo");
        long doneId = stateId(states, "done");
        long doingId = stateId(states, "doing");
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "状态流转")).path("itemKey").asText();

        ResponseEntity<String> toDone = patchItem(token, itemKey, "\"0\"",
                Map.of("stateId", doneId));
        assertThat(toDone.getStatusCode()).as(toDone.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode doneData = body(toDone).path("data");
        assertThat(doneData.path("stateCategory").asText()).isEqualTo("done");
        assertThat(doneData.path("closedAt").isNull()).isFalse();
        assertThat(doneData.path("closedAt").asText()).isNotBlank();
        assertThat(doneData.path("version").asLong()).isEqualTo(1L);

        JsonNode stateEvent = lastEventForField(token, itemKey, "state_id");
        assertThat(stateEvent).isNotNull();
        assertThat(stateEvent.path("oldValue").asText()).isEqualTo(String.valueOf(todoId));
        assertThat(stateEvent.path("newValue").asText()).isEqualTo(String.valueOf(doneId));

        ResponseEntity<String> toDoing = patchItem(token, itemKey, "\"1\"",
                Map.of("stateId", doingId));
        assertThat(toDoing.getStatusCode()).as(toDoing.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode doingData = body(toDoing).path("data");
        assertThat(doingData.path("stateCategory").asText()).isEqualTo("doing");
        assertThat(doingData.path("closedAt").isNull()).isTrue();

        JsonNode secondStateEvent = lastEventForField(token, itemKey, "state_id");
        assertThat(secondStateEvent.path("oldValue").asText())
                .isEqualTo(String.valueOf(doneId));
        assertThat(secondStateEvent.path("newValue").asText())
                .isEqualTo(String.valueOf(doingId));

        // 跨项目状态 → 3020
        String otherKey = nextKey();
        createProject(otherKey, null, token);
        long otherState = stateId(states(token, otherKey), "doing");
        ResponseEntity<String> crossProject = patchItem(token, itemKey, "\"2\"",
                Map.of("stateId", otherState));
        assertThat(crossProject.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(crossProject).path("code").asInt()).isEqualTo(3020);

        // 停用状态 → 1001
        JsonNode custom = createState(token, key, "停用状态", "doing", 50);
        long customId = custom.path("id").asLong();
        exchange("/api/v1/projects/" + key + "/states/" + customId, HttpMethod.PATCH,
                jsonEntity(Map.of("active", false), token));
        ResponseEntity<String> inactive = patchItem(token, itemKey, "\"2\"",
                Map.of("stateId", customId));
        assertThat(inactive.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(inactive).path("code").asInt()).isEqualTo(1001);

        // done → done（不同 done 状态）：closed_at 保持不变
        JsonNode anotherDone = createState(token, key, "已完成-备用", "done", 60);
        long anotherDoneId = anotherDone.path("id").asLong();
        ResponseEntity<String> intoDone = patchItem(token, itemKey, "\"2\"",
                Map.of("stateId", anotherDoneId));
        assertThat(intoDone.getStatusCode()).as(intoDone.getBody()).isEqualTo(HttpStatus.OK);
        String closedAt = body(intoDone).path("data").path("closedAt").asText();
        assertThat(closedAt).isNotBlank();

        ResponseEntity<String> doneToDone = patchItem(token, itemKey, "\"3\"",
                Map.of("stateId", doneId));
        assertThat(doneToDone.getStatusCode()).as(doneToDone.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode doneToDoneData = body(doneToDone).path("data");
        assertThat(doneToDoneData.path("version").asLong()).isEqualTo(4L);
        assertThat(doneToDoneData.path("closedAt").asText()).isEqualTo(closedAt);
    }

    // ------------------------------------------------------------------
    // f. 软删 / 恢复 / 可见性 / deleted+restored 事件
    // ------------------------------------------------------------------

    @Test
    void softDeleteHidesFromListAndRestoreBringsBack() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");
        String memberToken = loginAccessToken(memberName, PASSWORD);

        String itemKey = createItem(ownerToken, key,
                Map.of("type", "TASK", "title", "待删除")).path("itemKey").asText();

        // 负责人（DELETE_ITEM）软删；If-Match 可选
        ResponseEntity<String> deleted = deleteItem(ownerToken, itemKey, null);
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(listItems(ownerToken, key, 1, 20).path("total").asLong()).isZero();

        // 普通成员 GET → 4002；管理员/负责人可读并带 deletedAt
        ResponseEntity<String> memberGet = getItemResponse(memberToken, itemKey);
        assertThat(memberGet.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(memberGet).path("code").asInt()).isEqualTo(4002);

        JsonNode ownerView = getItemData(ownerToken, itemKey);
        assertThat(ownerView.path("deletedAt").isNull()).isFalse();
        JsonNode adminView = getItemData(token, itemKey);
        assertThat(adminView.path("deletedAt").isNull()).isFalse();

        // 已删项再删 → 204 幂等，不写事件
        long eventsBeforeDeleteAgain = eventsData(token, itemKey, 1, 100).path("total").asLong();
        assertThat(deleteItem(ownerToken, itemKey, null).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(eventsData(token, itemKey, 1, 100).path("total").asLong())
                .isEqualTo(eventsBeforeDeleteAgain);

        // 恢复：deleted_at 清空、version+1、写 restored 事件
        ResponseEntity<String> restored = restoreItem(ownerToken, itemKey);
        assertThat(restored.getStatusCode()).as(restored.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode restoredData = body(restored).path("data");
        assertThat(restoredData.path("deletedAt").isNull()).isTrue();
        assertThat(restoredData.path("version").asLong()).isEqualTo(2L);
        assertThat(restored.getHeaders().getETag()).isEqualTo("\"2\"");
        assertThat(listItems(ownerToken, key, 1, 20).path("total").asLong()).isEqualTo(1L);

        // 未删除时恢复幂等：不升版本、不写事件
        long eventsAfterRestore = eventsData(token, itemKey, 1, 100).path("total").asLong();
        ResponseEntity<String> restoreAgain = restoreItem(ownerToken, itemKey);
        assertThat(restoreAgain.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(restoreAgain).path("data").path("version").asLong()).isEqualTo(2L);
        assertThat(eventsData(token, itemKey, 1, 100).path("total").asLong())
                .isEqualTo(eventsAfterRestore);

        // 事件含 deleted / restored
        Set<String> fields = new HashSet<>();
        eventsData(token, itemKey, 1, 100).path("list")
                .forEach(event -> fields.add(event.path("field").asText()));
        assertThat(fields).contains("created", "state_id", "deleted", "restored");

        // DELETE 携带旧 If-Match → 409 4003
        String secondKey = createItem(ownerToken, key,
                Map.of("type", "TASK", "title", "删除冲突")).path("itemKey").asText();
        ResponseEntity<String> staleDelete = deleteItem(ownerToken, secondKey, "\"9\"");
        assertThat(staleDelete.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(staleDelete).path("code").asInt()).isEqualTo(4003);
        assertThat(deleteItem(ownerToken, secondKey, "\"0\"").getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    // ------------------------------------------------------------------
    // g. 权限：非成员 3010、VIEWER 3011、归档 3003
    // ------------------------------------------------------------------

    @Test
    void permissionsAndArchivedProjectBlockWrites() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);

        String viewerName = uniqueUsername();
        long viewerId = createUser(viewerName);
        invite(token, key, viewerId, "VIEWER");
        String viewerToken = loginAccessToken(viewerName, PASSWORD);

        String itemKey = createItem(ownerToken, key,
                Map.of("type", "TASK", "title", "权限测试")).path("itemKey").asText();

        ResponseEntity<String> outsiderGet = getItemResponse(outsiderToken, itemKey);
        assertThat(outsiderGet.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsiderGet).path("code").asInt()).isEqualTo(3010);

        // itemKey 格式非法 → 4001
        ResponseEntity<String> badItemKey = exchange("/api/v1/work-items/not-a-key",
                HttpMethod.GET, emptyEntity(outsiderToken));
        assertThat(badItemKey.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(badItemKey).path("code").asInt()).isEqualTo(4001);

        ResponseEntity<String> outsiderPatch = patchItem(outsiderToken, itemKey, "\"0\"",
                Map.of("title", "入侵"));
        assertThat(outsiderPatch.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsiderPatch).path("code").asInt()).isEqualTo(3010);

        ResponseEntity<String> viewerPatch = patchItem(viewerToken, itemKey, "\"0\"",
                Map.of("title", "只读改"));
        assertThat(viewerPatch.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(viewerPatch).path("code").asInt()).isEqualTo(3011);

        // MEMBER 但不是创建人/负责人 → 3011
        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");
        String memberToken = loginAccessToken(memberName, PASSWORD);
        ResponseEntity<String> memberPatch = patchItem(memberToken, itemKey, "\"0\"",
                Map.of("title", "成员改"));
        assertThat(memberPatch.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberPatch).path("code").asInt()).isEqualTo(3011);

        // 归档后写操作 3003
        exchange("/api/v1/projects/" + key + "/archive", HttpMethod.POST, emptyEntity(token));
        ResponseEntity<String> createAfterArchive = postItem(ownerToken, key,
                Map.of("type", "TASK", "title", "归档后"));
        assertThat(createAfterArchive.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(createAfterArchive).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> patchAfterArchive = patchItem(ownerToken, itemKey, "\"0\"",
                Map.of("title", "归档后改"));
        assertThat(patchAfterArchive.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(patchAfterArchive).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> deleteAfterArchive = deleteItem(ownerToken, itemKey, null);
        assertThat(deleteAfterArchive.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(deleteAfterArchive).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> restoreAfterArchive = restoreItem(ownerToken, itemKey);
        assertThat(restoreAfterArchive.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(restoreAfterArchive).path("code").asInt()).isEqualTo(3003);
    }

    // ------------------------------------------------------------------
    // h. 事件分页与排序
    // ------------------------------------------------------------------

    @Test
    void eventPaginationOrdersByAtDescIdDesc() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String itemKey = createItem(token, key,
                Map.of("type", "TASK", "title", "事件-初始")).path("itemKey").asText();

        for (int i = 0; i < 5; i++) {
            ResponseEntity<String> response = patchItem(token, itemKey, "\"" + i + "\"",
                    Map.of("title", "事件-标题-" + i));
            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        }

        JsonNode page1 = eventsData(token, itemKey, 1, 3);
        JsonNode page2 = eventsData(token, itemKey, 2, 3);
        JsonNode page3 = eventsData(token, itemKey, 3, 3);
        assertThat(page1.path("total").asLong()).isEqualTo(7L);
        assertThat(page1.path("list")).hasSize(3);
        assertThat(page2.path("list")).hasSize(3);
        assertThat(page3.path("list")).hasSize(1);

        List<Long> ids = new ArrayList<>();
        for (JsonNode page : List.of(page1, page2, page3)) {
            page.path("list").forEach(event -> {
                ids.add(event.path("id").asLong());
                assertThat(event.path("actorName").asText()).isEqualTo("系统管理员");
                assertThat(event.path("at").asText()).isNotBlank();
            });
        }
        assertThat(ids).hasSize(7);
        for (int i = 1; i < ids.size(); i++) {
            assertThat(ids.get(i)).as("event ids should descend").isLessThan(ids.get(i - 1));
        }
        assertThat(page1.path("list").get(0).path("field").asText()).isEqualTo("title");
        assertThat(page1.path("list").get(0).path("newValue").asText())
                .isEqualTo("事件-标题-4");
    }

    // ------------------------------------------------------------------
    // 补充：项目缺少可用待办状态 → 409 + 3021（阶段计划指定）
    // ------------------------------------------------------------------

    @Test
    void createWithoutActiveTodoStateReturns409And3021() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        for (JsonNode state : states(token, key)) {
            if ("todo".equals(state.path("category").asText())) {
                exchange("/api/v1/projects/" + key + "/states/" + state.path("id").asText(),
                        HttpMethod.PATCH, jsonEntity(Map.of("active", false), token));
            }
        }

        ResponseEntity<String> response = postItem(token, key,
                Map.of("type", "TASK", "title", "没有待办状态"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(response).path("code").asInt()).isEqualTo(3021);
        assertThat(body(response).path("message").asText()).contains("待办状态");
    }

    // ------------------------------------------------------------------
    // 补充：PATCH 清空可空字段 + 合并后的最终值校验
    // ------------------------------------------------------------------

    @Test
    void patchClearsNullableFieldsAndValidatesMergedValues() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "TASK");
        payload.put("title", "字段测试");
        payload.put("description", "旧描述");
        payload.put("module", "core");
        payload.put("labels", List.of("a", "b"));
        payload.put("estimateHours", 3.5);
        payload.put("startDate", "2026-12-01");
        payload.put("dueDate", "2026-12-10");
        payload.put("assigneeId", memberId);
        JsonNode created = createItem(ownerToken, key, payload);
        String itemKey = created.path("itemKey").asText();
        assertThat(created.path("assigneeName").asText()).isEqualTo(memberName);
        assertThat(created.path("estimateHours").isNumber()).isTrue();

        Map<String, Object> clear = new HashMap<>();
        clear.put("description", null);
        clear.put("module", null);
        clear.put("labels", null);
        clear.put("estimateHours", null);
        clear.put("startDate", null);
        clear.put("dueDate", null);
        clear.put("assigneeId", null);
        ResponseEntity<String> cleared = patchItem(ownerToken, itemKey, "\"0\"", clear);
        assertThat(cleared.getStatusCode()).as(cleared.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode clearedData = body(cleared).path("data");
        assertThat(clearedData.path("version").asLong()).isEqualTo(1L);
        assertThat(clearedData.path("description").isNull()).isTrue();
        assertThat(clearedData.path("module").isNull()).isTrue();
        assertThat(clearedData.path("labels").isArray()).isTrue();
        assertThat(clearedData.path("labels")).isEmpty();
        assertThat(clearedData.path("estimateHours").isNull()).isTrue();
        assertThat(clearedData.path("startDate").isNull()).isTrue();
        assertThat(clearedData.path("dueDate").isNull()).isTrue();
        assertThat(clearedData.path("assigneeId").isNull()).isTrue();

        JsonNode labelsEvent = lastEventForField(ownerToken, itemKey, "labels");
        assertThat(labelsEvent).isNotNull();
        assertThat(labelsEvent.path("oldValue").asText()).isEqualTo("a,b");
        assertThat(labelsEvent.path("newValue").asText()).isEmpty();

        // 合并后的最终值校验：小数位、日期先后、负责人成员资格、枚举、标签/模块长度
        ResponseEntity<String> badEstimate = patchItem(ownerToken, itemKey, "\"1\"",
                Map.of("estimateHours", new BigDecimal("1.234")));
        assertThat(badEstimate.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badEstimate).path("code").asInt()).isEqualTo(1001);

        Map<String, Object> reversedDates = new HashMap<>();
        reversedDates.put("startDate", "2026-12-10");
        reversedDates.put("dueDate", "2026-12-01");
        ResponseEntity<String> badDates = patchItem(ownerToken, itemKey, "\"1\"", reversedDates);
        assertThat(badDates.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badDates).path("code").asInt()).isEqualTo(1001);

        String outsiderName = uniqueUsername();
        long outsiderId = createUser(outsiderName);
        ResponseEntity<String> badAssignee = patchItem(ownerToken, itemKey, "\"1\"",
                Map.of("assigneeId", outsiderId));
        assertThat(badAssignee.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badAssignee).path("code").asInt()).isEqualTo(1001);

        ResponseEntity<String> badPriority = patchItem(ownerToken, itemKey, "\"1\"",
                Map.of("priority", "P9"));
        assertThat(badPriority.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badPriority).path("code").asInt()).isEqualTo(1001);

        List<String> tooManyLabels = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            tooManyLabels.add("l" + i);
        }
        ResponseEntity<String> badLabels = patchItem(ownerToken, itemKey, "\"1\"",
                Map.of("labels", tooManyLabels));
        assertThat(badLabels.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badLabels).path("code").asInt()).isEqualTo(1001);

        ResponseEntity<String> badModule = patchItem(ownerToken, itemKey, "\"1\"",
                Map.of("module", "m".repeat(65)));
        assertThat(badModule.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badModule).path("code").asInt()).isEqualTo(1001);
    }

    // ------------------------------------------------------------------
    // i. M3-2：迭代/里程碑归属、跨项目 3017、事件、筛选
    // ------------------------------------------------------------------

    @Test
    void iterationAndMilestoneAssignmentEventsAndFilters() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        long iterationId = createIteration(token, key, "Sprint 1");
        long secondIterationId = createIteration(token, key, "Sprint 2");
        long milestoneId = createMilestone(token, key, "v1.0");

        // 创建时直接带归属
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "TASK");
        payload.put("title", "归属任务");
        payload.put("iterationId", iterationId);
        payload.put("milestoneId", milestoneId);
        JsonNode created = createItem(token, key, payload);
        String itemKey = created.path("itemKey").asText();
        assertThat(created.path("iterationId").asText()).isEqualTo(String.valueOf(iterationId));
        assertThat(created.path("iterationName").asText()).isEqualTo("Sprint 1");
        assertThat(created.path("milestoneId").asText()).isEqualTo(String.valueOf(milestoneId));
        assertThat(created.path("milestoneName").asText()).isEqualTo("v1.0");
        assertThat(created.path("worklogHours").decimalValue()).isEqualByComparingTo("0");

        // PATCH 改归属 → 事件 old→new
        ResponseEntity<String> moved = patchItem(token, itemKey, "\"0\"",
                Map.of("iterationId", secondIterationId));
        assertThat(moved.getStatusCode()).as(moved.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode movedData = body(moved).path("data");
        assertThat(movedData.path("iterationId").asText())
                .isEqualTo(String.valueOf(secondIterationId));
        assertThat(movedData.path("iterationName").asText()).isEqualTo("Sprint 2");
        JsonNode iterationEvent = lastEventForField(token, itemKey, "iteration_id");
        assertThat(iterationEvent).isNotNull();
        assertThat(iterationEvent.path("oldValue").asText())
                .isEqualTo(String.valueOf(iterationId));
        assertThat(iterationEvent.path("newValue").asText())
                .isEqualTo(String.valueOf(secondIterationId));

        // PATCH 清空（present + null）
        Map<String, Object> clear = new HashMap<>();
        clear.put("iterationId", null);
        clear.put("milestoneId", null);
        ResponseEntity<String> cleared = patchItem(token, itemKey, "\"1\"", clear);
        assertThat(cleared.getStatusCode()).as(cleared.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode clearedData = body(cleared).path("data");
        assertThat(clearedData.path("iterationId").isNull()).isTrue();
        assertThat(clearedData.path("iterationName").isNull()).isTrue();
        assertThat(clearedData.path("milestoneId").isNull()).isTrue();
        assertThat(clearedData.path("milestoneName").isNull()).isTrue();
        assertThat(lastEventForField(token, itemKey, "iteration_id").path("newValue").isNull())
                .isTrue();
        assertThat(lastEventForField(token, itemKey, "milestone_id").path("oldValue").asText())
                .isEqualTo(String.valueOf(milestoneId));

        // 跨项目 ID → 3017（创建与 PATCH 都校验）
        String otherKey = nextKey();
        createProject(otherKey, null, token);
        long foreignIteration = createIteration(token, otherKey, "Foreign Sprint");
        long foreignMilestone = createMilestone(token, otherKey, "Foreign Milestone");

        Map<String, Object> crossCreate = new HashMap<>();
        crossCreate.put("type", "TASK");
        crossCreate.put("title", "跨项目迭代");
        crossCreate.put("iterationId", foreignIteration);
        ResponseEntity<String> crossCreateResponse = postItem(token, key, crossCreate);
        assertThat(crossCreateResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(crossCreateResponse).path("code").asInt()).isEqualTo(3017);

        ResponseEntity<String> crossPatch = patchItem(token, itemKey, "\"2\"",
                Map.of("milestoneId", foreignMilestone));
        assertThat(crossPatch.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(crossPatch).path("code").asInt()).isEqualTo(3017);

        // 不存在的 ID 也按 3017 处理
        ResponseEntity<String> missing = patchItem(token, itemKey, "\"2\"",
                Map.of("iterationId", 999_999_999L));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(missing).path("code").asInt()).isEqualTo(3017);

        // 筛选：iteration=<id> 多值 OR、iteration=none
        String inFirst = createItem(token, key, withIteration("迭代一任务", iterationId))
                .path("itemKey").asText();
        String inSecond = createItem(token, key, withIteration("迭代二任务", secondIterationId))
                .path("itemKey").asText();
        String inMilestone = createItem(token, key, withMilestone("里程碑任务", milestoneId))
                .path("itemKey").asText();

        assertThat(itemKeys(listItemsWithQuery(token, key, "iteration=" + iterationId)))
                .containsExactly(inFirst);
        assertThat(itemKeys(listItemsWithQuery(token, key,
                "iteration=" + iterationId + "&iteration=" + secondIterationId)))
                .containsExactlyInAnyOrder(inFirst, inSecond);
        assertThat(itemKeys(listItemsWithQuery(token, key, "iteration=none")))
                .containsExactlyInAnyOrder(itemKey, inMilestone);
        assertThat(itemKeys(listItemsWithQuery(token, key, "milestone=" + milestoneId)))
                .containsExactly(inMilestone);
        assertThat(itemKeys(listItemsWithQuery(token, key, "milestone=none")))
                .containsExactlyInAnyOrder(itemKey, inFirst, inSecond);

        // 非法 ID → 1001
        ResponseEntity<String> badIteration = exchange(
                "/api/v1/projects/" + key + "/work-items?iteration=abc",
                HttpMethod.GET, emptyEntity(token));
        assertThat(badIteration.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badIteration).path("code").asInt()).isEqualTo(1001);

        // 引用后删除迭代 → 3016
        ResponseEntity<String> deleteReferenced = exchange(
                "/api/v1/projects/" + key + "/iterations/" + iterationId,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(deleteReferenced.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(deleteReferenced).path("code").asInt()).isEqualTo(3016);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private Map<String, Object> withIteration(String title, long iterationId) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "TASK");
        payload.put("title", title);
        payload.put("iterationId", iterationId);
        return payload;
    }

    private Map<String, Object> withMilestone(String title, long milestoneId) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "TASK");
        payload.put("title", title);
        payload.put("milestoneId", milestoneId);
        return payload;
    }

    private long createIteration(String token, String key, String name) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/iterations",
                HttpMethod.POST, jsonEntity(Map.of("name", name), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private long createMilestone(String token, String key, String name) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/milestones",
                HttpMethod.POST, jsonEntity(Map.of("name", name), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private JsonNode listItemsWithQuery(String token, String key, String query) {
        ResponseEntity<String> response = exchange(
                "/api/v1/projects/" + key + "/work-items?" + query,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private static List<String> itemKeys(JsonNode page) {
        List<String> keys = new ArrayList<>();
        page.path("list").forEach(node -> keys.add(node.path("itemKey").asText()));
        return keys;
    }

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "W" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "w" + nextKey().toLowerCase(Locale.ROOT);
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

    private JsonNode createProject(String key, Long ownerId, String token) {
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
        return body(response).path("data");
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode())
                .as("invite %s: %s", userId, response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    private JsonNode createState(String token, String key, String name, String category,
            int sort) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/states",
                HttpMethod.POST, jsonEntity(Map.of(
                        "name", name,
                        "category", category,
                        "sort", sort), token));
        assertThat(response.getStatusCode())
                .as("create state %s: %s", name, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode states(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/states",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode())
                .as("states %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private static long stateId(JsonNode states, String category) {
        for (JsonNode state : states) {
            if (category.equals(state.path("category").asText())) {
                return state.path("id").asLong();
            }
        }
        throw new AssertionError("未找到 category=" + category + " 的状态: " + states);
    }

    private HttpEntity<String> itemEntity(Map<String, Object> payload, String token,
            String ifMatch) {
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

    private ResponseEntity<String> postItem(String token, String key,
            Map<String, Object> payload) {
        return exchange("/api/v1/projects/" + key + "/work-items", HttpMethod.POST,
                itemEntity(payload, token, null));
    }

    private JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = postItem(token, key, payload);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> patchItem(String token, String itemKey, String ifMatch,
            Map<String, Object> payload) {
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.PATCH,
                itemEntity(payload, token, ifMatch));
    }

    private ResponseEntity<String> getItemResponse(String token, String itemKey) {
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.GET, emptyEntity(token));
    }

    private JsonNode getItemData(String token, String itemKey) {
        ResponseEntity<String> response = getItemResponse(token, itemKey);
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

    private JsonNode listItems(String token, String key, int page, int size) {
        ResponseEntity<String> response = exchange(
                "/api/v1/projects/" + key + "/work-items?page=" + page + "&size=" + size,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode eventsData(String token, String itemKey, int page, int size) {
        ResponseEntity<String> response = exchange(
                "/api/v1/work-items/" + itemKey + "/events?page=" + page + "&size=" + size,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private JsonNode lastEventForField(String token, String itemKey, String field) {
        for (JsonNode event : eventsData(token, itemKey, 1, 100).path("list")) {
            if (field.equals(event.path("field").asText())) {
                return event;
            }
        }
        return null;
    }
}