package com.steadtrack.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.notification.service.NotificationCleanupJob;
import com.steadtrack.support.ApiTestSupport;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * 站内通知集成测试（设计 §6.2，用例 ①–⑭）。
 *
 * <p>测试基础设施是 {@code @SpringBootTest(RANDOM_PORT) + TestRestTemplate}，每个 HTTP
 * 请求是独立事务并已提交；{@code NotificationEventListener} 的 {@code AFTER_COMMIT}
 * 同步执行，因此<b>请求返回时通知已落库</b>，无需等待或轮询（类上没有
 * {@code @Transactional}，不会把事件推迟到测试结束）。</p>
 *
 * <p>批量用例通过真实 HTTP 调用 {@code /api/v1/work-items/batch} 触发，验证的是
 * 事件发布 → 监听 → 落库的完整链路，而不是直接调服务方法。</p>
 */
class NotificationFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";

    /** 与其它 IT 的 key 前缀区分。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private NotificationCleanupJob cleanupJob;

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // ① 指派产生通知
    // ------------------------------------------------------------------

    @Test
    void assignedNotifiesNewAssigneeOnly() {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, "指派对象").path("itemKey").asText();

        long itemId = itemId(itemKey);
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        JsonNode bobList = notifications(f.bobToken, "");
        assertThat(bobList.path("total").asLong()).isEqualTo(1L);
        JsonNode n = bobList.path("list").get(0);
        assertThat(n.path("type").asText()).isEqualTo("ASSIGNED");
        assertThat(n.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(n.path("projectKey").asText()).isEqualTo(f.key);
        assertThat(n.path("title").asText()).contains(itemKey).contains("指派给你");
        assertThat(n.path("read").asBoolean()).isFalse();
        assertThat(n.path("id").isTextual()).isTrue();
        assertThat(n.path("actorId").isTextual()).isTrue();
        // 通知表无 item 外键，itemId 仅用于确认工作项已真实落库。
        assertThat(itemId).isPositive();
        // 自己的操作不通知自己：owner 指派给 bob，owner 自己没有通知。
        assertThat(notifications(f.ownerToken, "").path("total").asLong()).isZero();
    }

    // ------------------------------------------------------------------
    // ①-b 创建时直接指派：同样产生 ASSIGNED 通知并写 assignee_id 事件
    // ------------------------------------------------------------------

    @Test
    void createWithAssigneeNotifiesAssigneeAndWritesEvent() {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key,
                Map.of("title", "创建即指派", "assigneeId", f.bobId)).path("itemKey").asText();
        long createdItemId = itemId(itemKey);

        // 事件顺序：created → state_id → assignee_id（state_id 紧跟 created）。
        assertThat(eventFields(createdItemId))
                .containsExactly("created", "state_id", "assignee_id");
        Map<String, Object> assigneeEvent = eventByField(createdItemId, "assignee_id");
        assertThat(assigneeEvent.get("old_value")).isNull();
        assertThat(assigneeEvent.get("new_value")).isEqualTo(String.valueOf(f.bobId));

        // 被指派人收到 ASSIGNED；操作人（报告人）自己不收。
        List<JsonNode> assigned = byType(notifications(f.bobToken, ""), "ASSIGNED");
        assertThat(assigned).hasSize(1);
        JsonNode n = assigned.get(0);
        assertThat(n.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(n.path("type").asText()).isEqualTo("ASSIGNED");
        assertThat(n.path("title").asText()).contains(itemKey).contains("指派给你");
        // 事件的操作人与通知的操作人一致（都是创建者）。
        assertThat(assigneeEvent.get("actor_id"))
                .isEqualTo(Long.parseLong(n.path("actorId").asText()));
        assertThat(allNotifications(f.ownerToken)).isEmpty();
    }

    @Test
    void createWithSelfAssigneeWritesEventButProducesNoNotification() {
        Fixture f = fixture();
        // bob 创建并指派给自己：事件必须写，通知因「操作人即收件人」被过滤。
        String itemKey = createItem(f.bobToken, f.key,
                Map.of("title", "自己指派自己", "assigneeId", f.bobId))
                .path("itemKey").asText();

        assertThat(eventFields(itemId(itemKey)))
                .containsExactly("created", "state_id", "assignee_id");
        assertThat(allNotifications(f.bobToken)).isEmpty();
    }

    @Test
    void createWithoutAssigneeWritesNoAssigneeEventOrNotification() {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, Map.of("title", "创建不指派"))
                .path("itemKey").asText();

        assertThat(eventFields(itemId(itemKey))).containsExactly("created", "state_id");
        assertThat(allNotifications(f.ownerToken)).isEmpty();
        assertThat(allNotifications(f.bobToken)).isEmpty();
    }

    // ------------------------------------------------------------------
    // ② 状态变更通知负责人 + 报告人
    // ------------------------------------------------------------------

    @Test
    void stateChangedNotifiesAssigneeAndReporterNotActor() {
        Fixture f = fixture();
        // owner 创建（即报告人），指派给 bob（负责人）；carol 是第三人。
        String itemKey = createItem(f.ownerToken, f.key, "状态对象").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));
        long doneStateId = stateId(states(f.ownerToken, f.key), "done");

        // 由 carol（ADMIN）改状态，保证负责人与报告人都不是操作人。
        patch(f.carolToken, itemKey, Map.of("stateId", doneStateId));

        List<JsonNode> bobState = byType(notifications(f.bobToken, "type=STATE_CHANGED"), "STATE_CHANGED");
        List<JsonNode> ownerState = byType(notifications(f.ownerToken, "type=STATE_CHANGED"),
                "STATE_CHANGED");
        List<JsonNode> carolAll = allNotifications(f.carolToken);
        assertThat(bobState).hasSize(1);
        assertThat(ownerState).hasSize(1);
        assertThat(bobState.get(0).path("title").asText()).contains("状态改为");
        assertThat(carolAll).isEmpty();
    }

    // ------------------------------------------------------------------
    // ③ 评论通知负责人 + 报告人，作者不收
    // ------------------------------------------------------------------

    @Test
    void commentNotifiesResponsibleButNotAuthor() {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, "评论对象").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        // carol 评论：负责人 bob + 报告人 owner 各收一条，carol 不收。
        ResponseEntity<String> posted = postComment(f.carolToken, itemKey, "普通评论，没有提及");
        assertThat(posted.getStatusCode()).as(posted.getBody()).isEqualTo(HttpStatus.OK);
        long commentId = body(posted).path("data").path("id").asLong();

        List<JsonNode> bobComments = byType(notifications(f.bobToken, ""), "COMMENTED");
        List<JsonNode> ownerComments = byType(notifications(f.ownerToken, ""), "COMMENTED");
        assertThat(bobComments).hasSize(1);
        assertThat(ownerComments).hasSize(1);
        assertThat(bobComments.get(0).path("link").asText())
                .endsWith("#comment-" + commentId);
        assertThat(allNotifications(f.carolToken)).isEmpty();
    }

    // ------------------------------------------------------------------
    // ④ @提醒产生 MENTIONED 且不重复 COMMENTED
    // ------------------------------------------------------------------

    @Test
    void mentionProducesMentionedOnly() {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, "提及对象").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        // owner 评论并 @bob：bob 只收 MENTIONED（不是 COMMENTED + MENTIONED）。
        ResponseEntity<String> posted = postComment(f.ownerToken, itemKey, "@" + f.bobName + " 请确认");
        assertThat(posted.getStatusCode()).as(posted.getBody()).isEqualTo(HttpStatus.OK);

        List<JsonNode> bobAll = allNotifications(f.bobToken);
        assertThat(bobAll).filteredOn(n -> "MENTIONED".equals(n.path("type").asText()))
                .hasSize(1);
        assertThat(bobAll).filteredOn(n -> "COMMENTED".equals(n.path("type").asText()))
                .isEmpty();
        // 评论作者自己不收（即使是报告人/负责人）。
        assertThat(allNotifications(f.ownerToken)).isEmpty();
    }

    // ------------------------------------------------------------------
    // ⑤ @非成员不产生通知
    // ------------------------------------------------------------------

    @Test
    void mentionOfNonMemberProducesNothing() {
        Fixture f = fixture();
        // outsider 是系统用户但不是项目成员。
        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);

        String itemKey = createItem(f.ownerToken, f.key, "非成员提及").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        postComment(f.ownerToken, itemKey, "@" + outsiderName + " 帮忙看下");

        // 非成员收不到任何通知（既无 MENTIONED，也无 COMMENTED）。
        assertThat(allNotifications(outsiderToken)).isEmpty();
        // bob 是负责人，会收到普通的 COMMENTED；但 @ 的解析结果里不应出现
        // 非成员，因此不该有任何 MENTIONED。
        List<JsonNode> bobAll = allNotifications(f.bobToken);
        assertThat(bobAll).filteredOn(n -> "MENTIONED".equals(n.path("type").asText()))
                .isEmpty();
        assertThat(bobAll).filteredOn(n -> "COMMENTED".equals(n.path("type").asText()))
                .hasSize(1);
    }

    // ------------------------------------------------------------------
    // ⑥ 未读数正确
    // ------------------------------------------------------------------

    @Test
    void unreadCountTracksUnreadNotifications() {
        Fixture f = fixture();
        assertThat(unreadCount(f.bobToken)).isZero();

        String first = createItem(f.ownerToken, f.key, "未读一").path("itemKey").asText();
        String second = createItem(f.ownerToken, f.key, "未读二").path("itemKey").asText();
        patch(f.ownerToken, first, Map.of("assigneeId", f.bobId));
        patch(f.ownerToken, second, Map.of("assigneeId", f.bobId));
        assertThat(unreadCount(f.bobToken)).isEqualTo(2);

        // 标记一条已读 → 未读 -1（幂等细节见用例⑦）。
        long firstNotificationId = notifications(f.bobToken, "status=unread").path("list").get(0)
                .path("id").asLong();
        assertThat(markRead(f.bobToken, firstNotificationId).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(unreadCount(f.bobToken)).isEqualTo(1);

        // status=unread 过滤只返回未读；status=all 返回全部。
        assertThat(notifications(f.bobToken, "status=unread").path("total").asLong()).isEqualTo(1L);
        assertThat(notifications(f.bobToken, "status=all").path("total").asLong()).isEqualTo(2L);

        // 全部已读：返回 updated，未读归零。
        ResponseEntity<String> allRead = markAllRead(f.bobToken, null);
        assertThat(allRead.getStatusCode()).as(allRead.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(allRead).path("data").path("updated").asInt()).isEqualTo(1);
        assertThat(unreadCount(f.bobToken)).isZero();
    }

    // ------------------------------------------------------------------
    // ⑦ 标记已读幂等
    // ------------------------------------------------------------------

    @Test
    void markReadIsIdempotent() {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, "幂等对象").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        long id = notifications(f.bobToken, "").path("list").get(0).path("id").asLong();
        ResponseEntity<String> first = markRead(f.bobToken, id);
        assertThat(first.getStatusCode()).as(first.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(first).path("data").path("read").asBoolean()).isTrue();
        String readAt = body(first).path("data").path("readAt").asText();
        assertThat(readAt).isNotBlank();

        // 重复调用仍 200，readAt 不被覆盖，未读数保持 0。
        ResponseEntity<String> second = markRead(f.bobToken, id);
        assertThat(second.getStatusCode()).as(second.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(second).path("data").path("readAt").asText()).isEqualTo(readAt);
        assertThat(unreadCount(f.bobToken)).isZero();
    }

    // ------------------------------------------------------------------
    // ⑧ 非本人 403 / 不存在 404
    // ------------------------------------------------------------------

    @Test
    void markReadRejectsMissingAndOtherUsersNotifications() {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, "越权对象").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        long bobNotificationId = notifications(f.bobToken, "").path("list").get(0)
                .path("id").asLong();

        // 不存在 → 404 / 6001。
        assertCode(markRead(f.bobToken, 999_999_999L), HttpStatus.NOT_FOUND, 6001);
        // 非本人（owner 操作 bob 的通知）→ 403 / 6002。
        assertCode(markRead(f.ownerToken, bobNotificationId), HttpStatus.FORBIDDEN, 6002);
        // 非本人删除同样 403 / 6002；不存在删除幂等 204。
        assertCode(deleteNotification(f.ownerToken, bobNotificationId),
                HttpStatus.FORBIDDEN, 6002);
        assertThat(deleteNotification(f.bobToken, 999_999_999L).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        // 本人删除 → 204，记录消失。
        assertThat(deleteNotification(f.bobToken, bobNotificationId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(notifications(f.bobToken, "").path("total").asLong()).isZero();
    }

    // ------------------------------------------------------------------
    // ⑨ 偏好关闭后不产生
    // ------------------------------------------------------------------

    @Test
    void disabledPreferenceSuppressesNotification() {
        Fixture f = fixture();
        // bob 关闭 ASSIGNED。
        ResponseEntity<String> put = exchange("/api/v1/me/preferences", HttpMethod.PUT,
                jsonEntity(Map.of("extra", Map.of("notifications", Map.of("ASSIGNED", false))),
                        f.bobToken));
        assertThat(put.getStatusCode()).as(put.getBody()).isEqualTo(HttpStatus.OK);

        String itemKey = createItem(f.ownerToken, f.key, "偏好关闭").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        assertThat(allNotifications(f.bobToken)).isEmpty();
        assertThat(unreadCount(f.bobToken)).isZero();
    }

    // ------------------------------------------------------------------
    // ⑩ 保留期清理
    // ------------------------------------------------------------------

    @Test
    void cleanupPurgesExpiredReadAndUnreadNotifications() {
        Fixture f = fixture();
        String first = createItem(f.ownerToken, f.key, "清理一").path("itemKey").asText();
        String second = createItem(f.ownerToken, f.key, "清理二").path("itemKey").asText();
        String third = createItem(f.ownerToken, f.key, "清理三").path("itemKey").asText();
        patch(f.ownerToken, first, Map.of("assigneeId", f.bobId));
        patch(f.ownerToken, second, Map.of("assigneeId", f.bobId));
        patch(f.ownerToken, third, Map.of("assigneeId", f.bobId));

        List<JsonNode> all = allNotifications(f.bobToken);
        assertThat(all).hasSize(3);
        long oldRead = all.get(0).path("id").asLong();
        long oldUnread = all.get(1).path("id").asLong();
        long recent = all.get(2).path("id").asLong();

        // 一条：已读且 read_at 超过 90 天；一条：未读且 created_at 超过 180 天；一条：正常。
        jdbcTemplate.update("UPDATE notification SET read_at = now() - interval '100 days' "
                + "WHERE id = ?", oldRead);
        jdbcTemplate.update("UPDATE notification SET created_at = now() - interval '200 days' "
                + "WHERE id = ?", oldUnread);

        cleanupJob.purgeExpiredNotifications();

        List<Long> remaining = new ArrayList<>();
        for (JsonNode n : allNotifications(f.bobToken)) {
            remaining.add(n.path("id").asLong());
        }
        assertThat(remaining).containsExactly(recent);
        assertThat(remaining).doesNotContain(oldRead, oldUnread);
    }

    // ------------------------------------------------------------------
    // ⑪ 批量指派 3 项给同一人 → 1 条汇总
    // ------------------------------------------------------------------

    @Test
    void batchAssignToSameUserMergesIntoOneNotification() {
        Fixture f = fixture();
        List<String> keys = List.of(
                createItem(f.ownerToken, f.key, "批量指派一").path("itemKey").asText(),
                createItem(f.ownerToken, f.key, "批量指派二").path("itemKey").asText(),
                createItem(f.ownerToken, f.key, "批量指派三").path("itemKey").asText());

        ResponseEntity<String> batch = batch(f.ownerToken, f.key, keys,
                Map.of("assigneeId", f.bobId));
        assertThat(batch.getStatusCode()).as(batch.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(batch).path("data").path("success")).hasSize(3);

        List<JsonNode> assigned = byType(notifications(f.bobToken, ""), "ASSIGNED");
        assertThat(assigned).hasSize(1);
        JsonNode n = assigned.get(0);
        assertThat(n.path("title").asText()).contains("3 个工作项").contains("指派给你");
        assertThat(n.path("body").asText()).contains(keys.get(0)).contains(keys.get(2));
        // 每个工作项都已真的指派给 bob。
        for (String key : keys) {
            assertThat(getItem(f.ownerToken, key).path("assigneeId").asText())
                    .isEqualTo(String.valueOf(f.bobId));
        }
    }

    // ------------------------------------------------------------------
    // ⑫ 批量指派给两人 → 各 1 条，key 列表各自正确
    // ------------------------------------------------------------------

    @Test
    void batchAssignToTwoUsersProducesOnePerUserWithOwnKeys() {
        Fixture f = fixture();
        String b1 = createItem(f.ownerToken, f.key, "分派B一").path("itemKey").asText();
        String b2 = createItem(f.ownerToken, f.key, "分派B二").path("itemKey").asText();
        String c1 = createItem(f.ownerToken, f.key, "分派C一").path("itemKey").asText();

        batch(f.ownerToken, f.key, List.of(b1, b2), Map.of("assigneeId", f.bobId));
        batch(f.ownerToken, f.key, List.of(c1), Map.of("assigneeId", f.carolId));

        List<JsonNode> bobAssigned = byType(notifications(f.bobToken, ""), "ASSIGNED");
        List<JsonNode> carolAssigned = byType(notifications(f.carolToken, ""), "ASSIGNED");
        assertThat(bobAssigned).hasSize(1);
        assertThat(carolAssigned).hasSize(1);
        assertThat(bobAssigned.get(0).path("title").asText()).contains("2 个工作项");
        assertThat(bobAssigned.get(0).path("body").asText()).contains(b1).contains(b2);
        assertThat(bobAssigned.get(0).path("body").asText()).doesNotContain(c1);
        // carol 只涉及 1 项：标题是单项文案，正文含该项 key。
        assertThat(carolAssigned.get(0).path("title").asText()).contains(c1).contains("指派给你");
        assertThat(carolAssigned.get(0).path("body").asText()).contains(c1).doesNotContain(b1);
    }

    // ------------------------------------------------------------------
    // ⑬ 批量改状态 → 1 条 STATE_CHANGED
    // ------------------------------------------------------------------

    @Test
    void batchStateChangeMergesIntoOneNotification() {
        Fixture f = fixture();
        List<String> keys = List.of(
                createItem(f.ownerToken, f.key, "批量状态一").path("itemKey").asText(),
                createItem(f.ownerToken, f.key, "批量状态二").path("itemKey").asText(),
                createItem(f.ownerToken, f.key, "批量状态三").path("itemKey").asText());
        for (String key : keys) {
            patch(f.ownerToken, key, Map.of("assigneeId", f.bobId));
        }
        long doneStateId = stateId(states(f.ownerToken, f.key), "done");

        // 由 carol 执行，避免「操作人自己排除」把负责人/报告人都过滤掉。
        ResponseEntity<String> batch = batch(f.carolToken, f.key, keys,
                Map.of("stateId", doneStateId));
        assertThat(batch.getStatusCode()).as(batch.getBody()).isEqualTo(HttpStatus.OK);

        // 负责人 bob：1 条合并通知。
        List<JsonNode> bobState = byType(notifications(f.bobToken, ""), "STATE_CHANGED");
        assertThat(bobState).hasSize(1);
        assertThat(bobState.get(0).path("title").asText()).contains("3 个工作项");
        // 报告人 owner：同样 1 条。
        List<JsonNode> ownerState = byType(notifications(f.ownerToken, ""), "STATE_CHANGED");
        assertThat(ownerState).hasSize(1);
        assertThat(ownerState.get(0).path("title").asText()).contains("3 个工作项");
        // 操作人 carol 不收。
        assertThat(allNotifications(f.carolToken)).isEmpty();
    }

    // ------------------------------------------------------------------
    // ⑭ 批量改优先级 → 0 条通知
    // ------------------------------------------------------------------
    @Test
    void batchPriorityChangeProducesNoNotification() {
        Fixture f = fixture();
        List<String> keys = List.of(
                createItem(f.ownerToken, f.key, "批量优先级一").path("itemKey").asText(),
                createItem(f.ownerToken, f.key, "批量优先级二").path("itemKey").asText());
        for (String key : keys) {
            patch(f.ownerToken, key, Map.of("assigneeId", f.bobId));
        }
        int before = allNotifications(f.bobToken).size();

        ResponseEntity<String> batch = batch(f.ownerToken, f.key, keys,
                Map.of("priority", "P0"));
        assertThat(batch.getStatusCode()).as(batch.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(batch).path("data").path("success")).hasSize(2);

        assertThat(allNotifications(f.bobToken)).hasSize(before);
        assertThat(allNotifications(f.ownerToken)).isEmpty();
        assertThat(getItem(f.ownerToken, keys.get(0)).path("priority").asText())
                .isEqualTo("P0");
    }

    // ------------------------------------------------------------------
    // 补充：同一批量同时改状态与负责人 → 两个类型各 1 条
    // ------------------------------------------------------------------

    @Test
    void batchStateAndAssigneeProduceTwoNotificationTypes() {
        Fixture f = fixture();
        List<String> keys = List.of(
                createItem(f.ownerToken, f.key, "混合变更一").path("itemKey").asText(),
                createItem(f.ownerToken, f.key, "混合变更二").path("itemKey").asText());
        long doneStateId = stateId(states(f.ownerToken, f.key), "done");

        // carol 同时改状态与负责人：bob 是新负责人，也是状态变更的收件人之一。
        ResponseEntity<String> batch = batch(f.carolToken, f.key, keys,
                Map.of("stateId", doneStateId, "assigneeId", f.bobId));
        assertThat(batch.getStatusCode()).as(batch.getBody()).isEqualTo(HttpStatus.OK);

        List<JsonNode> bobAll = allNotifications(f.bobToken);
        // 两种类型分别合并：1 条 ASSIGNED + 1 条 STATE_CHANGED，而不是混成一条。
        assertThat(byType(notifications(f.bobToken, ""), "ASSIGNED")).hasSize(1);
        assertThat(byType(notifications(f.bobToken, ""), "STATE_CHANGED")).hasSize(1);
        assertThat(bobAll).hasSize(2);
        // 报告人 owner 只收状态变更那一条。
        assertThat(allNotifications(f.ownerToken)).hasSize(1);
        assertThat(byType(notifications(f.ownerToken, ""), "STATE_CHANGED")).hasSize(1);
        // 操作人 carol 不收任何通知。
        assertThat(allNotifications(f.carolToken)).isEmpty();
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /**
     * 每个用例独立项目：owner（OWNER，报告人）、bob / carol（ADMIN，可批量操作）。
     *
     * <p>carol 用 ADMIN 而非 MEMBER，是因为批量接口要求 EDIT_ANY。</p>
     */
    private Fixture fixture() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String bobName = uniqueUsername();
        long bobId = createUser(bobName);
        invite(token, key, bobId, "MEMBER");
        String bobToken = loginAccessToken(bobName, PASSWORD);

        String carolName = uniqueUsername();
        long carolId = createUser(carolName);
        invite(token, key, carolId, "ADMIN");
        String carolToken = loginAccessToken(carolName, PASSWORD);

        return new Fixture(key, ownerToken, bobId, bobName, bobToken, carolId, carolToken);
    }

    private record Fixture(String key, String ownerToken, long bobId, String bobName,
            String bobToken, long carolId, String carolToken) {
    }

    private JsonNode createItem(String token, String key, String title) {
        return createItem(token, key, Map.of("title", title));
    }

    /**
     * 创建并允许覆盖默认字段（如 {@code assigneeId}）。
     */
    private JsonNode createItem(String token, String key, Map<String, Object> overrides) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "TASK");
        payload.put("priority", "P2");
        payload.putAll(overrides);
        ResponseEntity<String> response = exchange(
                "/api/v1/projects/" + key + "/work-items", HttpMethod.POST,
                itemEntity(payload, token, null));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    /** 按 id 升序返回事件的字段名（即插入顺序）。 */
    private List<String> eventFields(long itemId) {
        return jdbcTemplate.queryForList(
                "SELECT field FROM work_item_event WHERE item_id = ? ORDER BY id",
                String.class, itemId);
    }

    private Map<String, Object> eventByField(long itemId, String field) {
        return jdbcTemplate.queryForMap(
                "SELECT old_value, new_value, actor_id FROM work_item_event "
                        + "WHERE item_id = ? AND field = ? ORDER BY id DESC LIMIT 1",
                itemId, field);
    }

    private JsonNode states(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/states",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "N" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "n" + nextKey().toLowerCase(Locale.ROOT);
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

    private void createProject(String key, long ownerId, String token) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "通知项目 " + key);
        payload.put("ownerId", ownerId);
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

    private static long stateId(JsonNode states, String category) {
        for (JsonNode state : states) {
            if (category.equals(state.path("category").asText())) {
                return state.path("id").asLong();
            }
        }
        throw new AssertionError("未找到 category=" + category + " 的状态: " + states);
    }

    private HttpEntity<String> itemEntity(Object payload, String token, String ifMatch) {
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

    /**
     * 用当前版本作为 If-Match 发 PATCH（无需手工维护版本号）。
     */
    private ResponseEntity<String> patch(String token, String itemKey, Object payload) {
        JsonNode current = getItem(token, itemKey);
        String version = current.path("version").asText();
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.PATCH, itemEntity(payload, token, "\"" + version + "\""));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return response;
    }

    private JsonNode getItem(String token, String itemKey) {
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private long itemId(String itemKey) {
        return Long.parseLong(getItem(adminToken(), itemKey).path("id").asText());
    }

    private ResponseEntity<String> postComment(String token, String itemKey, String commentBody) {
        return exchange("/api/v1/work-items/" + itemKey + "/comments", HttpMethod.POST,
                itemEntity(Map.of("body", commentBody), token, null));
    }

    private ResponseEntity<String> batch(String token, String key, List<String> itemKeys,
            Map<String, Object> changes) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectKey", key);
        payload.put("itemKeys", itemKeys);
        payload.put("changes", changes);
        return exchange("/api/v1/work-items/batch", HttpMethod.POST,
                itemEntity(payload, token, null));
    }

    // ------------------------------------------------------------------
    // 通知接口
    // ------------------------------------------------------------------

    private JsonNode notifications(String token, String query) {
        String url = "/api/v1/notifications" + (query == null || query.isEmpty() ? "" : "?" + query);
        ResponseEntity<String> response = exchange(url, HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private List<JsonNode> allNotifications(String token) {
        List<JsonNode> result = new ArrayList<>();
        notifications(token, "size=100").path("list").forEach(result::add);
        return result;
    }

    private static List<JsonNode> byType(JsonNode page, String type) {
        List<JsonNode> result = new ArrayList<>();
        page.path("list").forEach(node -> {
            if (type.equals(node.path("type").asText())) {
                result.add(node);
            }
        });
        return result;
    }

    private long unreadCount(String token) {
        ResponseEntity<String> response = exchange("/api/v1/notifications/unread-count",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("unread").asLong();
    }

    private ResponseEntity<String> markRead(String token, long id) {
        return exchange("/api/v1/notifications/" + id + "/read", HttpMethod.POST,
                emptyEntity(token));
    }

    private ResponseEntity<String> markAllRead(String token, String project) {
        String url = "/api/v1/notifications/read-all"
                + (project == null ? "" : "?project=" + project);
        return exchange(url, HttpMethod.POST, emptyEntity(token));
    }

    private ResponseEntity<String> deleteNotification(String token, long id) {
        return exchange("/api/v1/notifications/" + id, HttpMethod.DELETE, emptyEntity(token));
    }

    private static void assertCode(ResponseEntity<String> response, HttpStatus status, int code) {
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(status);
        assertThat(bodyCode(response)).as(response.getBody()).isEqualTo(code);
    }

    private static int bodyCode(ResponseEntity<String> response) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(response.getBody()).path("code").asInt();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
