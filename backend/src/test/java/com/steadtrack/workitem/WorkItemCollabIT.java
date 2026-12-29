package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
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
 * P4 集成测试：筛选/排序/分页、父子关系与进度、评论、批量操作、看板、用户偏好
 * （FR-ITEM-05/06/08/09/10、FR-BOARD-01~03、FR-LIST-01）。
 */
class WorkItemCollabIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 与其它 IT 的 key 前缀区分。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // a. 组合筛选 + 多值 OR + 排序 + 分页
    // ------------------------------------------------------------------

    @Test
    void filtersCombineAndMultiValuesUseOrSemantics() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");

        LocalDate today = LocalDate.now(ZONE);
        String past = today.minusDays(3).toString();
        String future = today.plusDays(10).toString();

        Map<String, Object> a = payload("BUG", "登录失败", "P0", "major");
        a.put("labels", List.of("backend", "urgent"));
        a.put("dueDate", past);
        a.put("module", "core");
        a.put("assigneeId", memberId);
        String aKey = createItem(token, key, a).path("itemKey").asText();

        Map<String, Object> b = payload("BUG", "列表崩溃", "P2", "minor");
        b.put("labels", List.of("frontend"));
        String bKey = createItem(token, key, b).path("itemKey").asText();

        Map<String, Object> c = payload("TASK", "登录优化", "P0");
        c.put("labels", List.of("backend"));
        c.put("dueDate", future);
        c.put("module", "core");
        String cKey = createItem(token, key, c).path("itemKey").asText();

        Map<String, Object> d = payload("REQUIREMENT", "支付需求", "P3");
        d.put("labels", List.of());
        d.put("dueDate", past);
        d.put("module", "other");
        String dKey = createItem(token, key, d).path("itemKey").asText();

        setCreatedAt(aKey, "2026-11-01T10:00:00+08:00");
        setCreatedAt(bKey, "2026-12-01T10:00:00+08:00");
        setCreatedAt(cKey, "2026-12-02T10:00:00+08:00");
        setCreatedAt(dKey, "2026-12-03T10:00:00+08:00");

        assertKeys(list(token, key, "type=BUG&type=TASK"), aKey, bKey, cKey);
        assertKeys(list(token, key, "type=BUG,TASK&priority=P0"), aKey, cKey);
        assertKeys(list(token, key, "label=urgent"), aKey);
        // 多标签是 OR：命中任一即匹配
        assertKeys(list(token, key, "label=frontend&label=backend"), aKey, bKey, cKey);
        assertKeys(list(token, key, "overdue=true"), aKey, dKey);
        assertKeys(list(token, key, "overdue=false"), bKey, cKey);
        assertKeys(list(token, key, "createdFrom=2026-12-01&createdTo=2026-12-02"),
                bKey, cKey);
        assertKeys(list(token, key, "dueFrom=" + today.plusDays(5) + "&dueTo="
                + today.plusDays(30)), cKey);
        assertKeys(list(token, key, "dueTo=" + today.minusDays(1)), aKey, dKey);
        assertKeys(list(token, key, "q=登录"), aKey, cKey);
        assertKeys(list(token, key, "q=" + dKey), dKey);

        assertKeys(list(token, key, "assignee=none"), bKey, cKey, dKey);
        assertKeys(list(token, key, "assignee=" + memberId), aKey);
        assertKeys(list(token, key, "assignee=none&assignee=" + memberId),
                aKey, bKey, cKey, dKey);
        assertKeys(list(token, key, "module=none"), bKey);
        assertKeys(list(token, key, "module=core"), aKey, cKey);
        assertKeys(list(token, key, "module=none&module=other"), bKey, dKey);

        long todoStateId = stateId(states(token, key), "todo");
        long doneStateId = stateId(states(token, key), "done");
        assertKeys(list(token, key, "state=" + todoStateId), aKey, bKey, cKey, dKey);
        assertKeys(list(token, key, "state=" + doneStateId));

        // 组合：类型 + 优先级 + 标签 + 逾期 + 日期区间
        assertKeys(list(token, key, "type=BUG&priority=P0&label=backend&overdue=true"
                + "&dueFrom=" + today.minusDays(10) + "&dueTo=" + today), aKey);
    }

    @Test
    void sortsByFourFieldsAndPaginatesStably() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        LocalDate today = LocalDate.now(ZONE);

        String i1 = createItem(token, key, withDue(payload("TASK", "P3-晚", "P3"), today.plusDays(20)))
                .path("itemKey").asText();
        String i2 = createItem(token, key, withDue(payload("TASK", "P1-中", "P1"), today.plusDays(5)))
                .path("itemKey").asText();
        String i3 = createItem(token, key, withDue(payload("TASK", "P0-无", "P0"), null))
                .path("itemKey").asText();
        String i4 = createItem(token, key, withDue(payload("TASK", "P2-中", "P2"), today.plusDays(10)))
                .path("itemKey").asText();
        String i5 = createItem(token, key, withDue(payload("TASK", "P0-早", "P0"), today.plusDays(1)))
                .path("itemKey").asText();

        // 时间戳固定，避免同毫秒导致断言不稳定
        setTimestamps(i1, "2026-11-01T10:00:00+08:00", "2026-11-01T10:00:00+08:00");
        setTimestamps(i2, "2026-11-02T10:00:00+08:00", "2026-11-02T10:00:00+08:00");
        setTimestamps(i3, "2026-11-03T10:00:00+08:00", "2026-11-03T10:00:00+08:00");
        setTimestamps(i4, "2026-11-04T10:00:00+08:00", "2026-11-04T10:00:00+08:00");
        setTimestamps(i5, "2026-11-05T10:00:00+08:00", "2026-11-05T10:00:00+08:00");

        assertThat(priorities(list(token, key, "sort=priority,asc")))
                .containsExactly("P0", "P0", "P1", "P2", "P3");
        assertThat(priorities(list(token, key, "sort=priority,desc")))
                .containsExactly("P3", "P2", "P1", "P0", "P0");
        assertThat(itemKeys(list(token, key, "sort=dueDate,asc")))
                .containsExactly(i5, i2, i4, i1, i3);
        assertThat(itemKeys(list(token, key, "sort=dueDate,desc")))
                .containsExactly(i1, i4, i2, i5, i3);
        assertThat(itemKeys(list(token, key, "sort=createdAt,desc")))
                .containsExactly(i5, i4, i3, i2, i1);
        assertThat(itemKeys(list(token, key, "sort=updatedAt,desc")))
                .containsExactly(i5, i4, i3, i2, i1);

        // 25 条分页：无重复、无遗漏
        String pageKey = nextKey();
        createProject(pageKey, null, token);
        Set<String> all = new HashSet<>();
        for (int i = 0; i < 25; i++) {
            all.add(createItem(token, pageKey,
                    payload("TASK", "分页-" + i, "P2")).path("itemKey").asText());
        }
        JsonNode page1 = list(token, pageKey, "page=1&size=10");
        JsonNode page2 = list(token, pageKey, "page=2&size=10");
        JsonNode page3 = list(token, pageKey, "page=3&size=10");
        assertThat(page1.path("total").asLong()).isEqualTo(25L);
        assertThat(page1.path("list")).hasSize(10);
        assertThat(page2.path("list")).hasSize(10);
        assertThat(page3.path("list")).hasSize(5);
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode page : List.of(page1, page2, page3)) {
            for (String itemKey : itemKeys(page)) {
                assertThat(seen.add(itemKey)).as("分页不应重复 %s", itemKey).isTrue();
            }
        }
        assertThat(seen).isEqualTo(all);

        // 非法参数统一 1001
        assertListError(token, key, "type=FOO", 1001);
        assertListError(token, key, "state=abc", 1001);
        assertListError(token, key, "priority=P9", 1001);
        assertListError(token, key, "overdue=maybe", 1001);
        assertListError(token, key, "sort=title,asc", 1001);
        assertListError(token, key, "page=0", 1001);
        assertListError(token, key, "size=101", 1001);
        assertListError(token, key, "createdFrom=2026-13-01", 1001);
    }

    // ------------------------------------------------------------------
    // b. 父子关系与进度
    // ------------------------------------------------------------------

    @Test
    void parentChildProgressAttachDetachAndCycleRules() {
        String token = adminToken();
        String key = nextKey();
        JsonNode project = createProject(key, null, token);
        long ownerId = project.path("ownerId").asLong();
        long doneStateId = stateId(states(token, key), "done");
        long todoStateId = stateId(states(token, key), "todo");

        String r1 = createItem(token, key, payload("REQUIREMENT", "需求一", "P1"))
                .path("itemKey").asText();
        String r2 = createItem(token, key, payload("REQUIREMENT", "需求二", "P2"))
                .path("itemKey").asText();
        String p2 = createItem(token, key, payload("REQUIREMENT", "需求三", "P2"))
                .path("itemKey").asText();
        String t1 = createItem(token, key, payload("TASK", "任务一", "P2"))
                .path("itemKey").asText();
        String t2 = createItem(token, key, payload("BUG", "缺陷一", "P1", "critical"))
                .path("itemKey").asText();
        String t3 = createItem(token, key, payload("TASK", "任务三", "P3"))
                .path("itemKey").asText();

        patchItem(token, t1, "\"0\"", Map.of("stateId", doneStateId));
        patchItem(token, t2, "\"0\"", Map.of("stateId", doneStateId));

        attach(token, r1, t1);
        attach(token, r1, t2);
        JsonNode children = body(attach(token, r1, t3)).path("data");
        assertThat(children.path("parentKey").asText()).isEqualTo(r1);
        assertThat(children.path("parentType").asText()).isEqualTo("REQUIREMENT");
        assertThat(children.path("progress").path("done").asInt()).isEqualTo(2);
        assertThat(children.path("progress").path("total").asInt()).isEqualTo(3);
        assertThat(children.path("progress").path("percent").asInt()).isEqualTo(67);
        assertThat(children.path("list")).hasSize(3);
        JsonNode bugChild = null;
        JsonNode taskChild = null;
        for (JsonNode node : children.path("list")) {
            if (t2.equals(node.path("itemKey").asText())) {
                bugChild = node;
            }
            if (t1.equals(node.path("itemKey").asText())) {
                taskChild = node;
            }
        }
        assertThat(bugChild).isNotNull();
        assertThat(bugChild.path("severity").asText()).isEqualTo("critical");
        assertThat(taskChild).isNotNull();
        assertThat(taskChild.path("severity").isNull()).isTrue();

        JsonNode parentView = getItem(token, r1);
        assertThat(parentView.path("childDone").asInt()).isEqualTo(2);
        assertThat(parentView.path("childTotal").asInt()).isEqualTo(3);
        assertThat(parentView.path("childPercent").asInt()).isEqualTo(67);
        assertThat(parentView.path("commentCount").asInt()).isZero();

        // 子项自身字段
        JsonNode t1View = getItem(token, t1);
        long r1Id = Long.parseLong(getItem(token, r1).path("id").asText());
        assertThat(t1View.path("parentId").asText()).isEqualTo(String.valueOf(r1Id));
        assertThat(t1View.path("parentKey").asText()).isEqualTo(r1);
        assertThat(t1View.path("parentTitle").asText()).isEqualTo("需求一");

        // 非 REQUIREMENT 父项 → 4007（400）
        ResponseEntity<String> badParent = attach(token, t3, t1);
        assertCode(badParent, HttpStatus.BAD_REQUEST, 4007);

        // 循环引用 → 4008（400）：r2 挂到 r1 下后，再把 r1 挂到 r2 下
        attach(token, r1, r2);
        assertCode(attach(token, r2, r1), HttpStatus.BAD_REQUEST, 4008);

        // STEADTRACK-18：已有子项的需求可以再挂到他人下（多级层级，不再限两层）
        String reverseParent = createItem(token, key, payload("REQUIREMENT", "反向父项", "P2"))
                .path("itemKey").asText();
        String reverseChild = createItem(token, key,
                payload("REQUIREMENT", "反向子项", "P2")).path("itemKey").asText();
        String reverseGrandchild = createItem(token, key,
                payload("TASK", "反向孙项", "P2")).path("itemKey").asText();
        attach(token, reverseChild, reverseGrandchild);
        ResponseEntity<String> reverseAttach = attach(token, reverseParent, reverseChild);
        assertThat(reverseAttach.getStatusCode()).as(reverseAttach.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(body(reverseAttach).path("data").path("depth").asInt()).isEqualTo(1);
        long reverseParentId = Long.parseLong(getItem(token, reverseParent).path("id").asText());
        String reverseChildVersion = getItem(token, reverseChild).path("version").asText();
        assertThat(patchItem(token, reverseChild, "\"" + reverseChildVersion + "\"",
                Map.of("parentId", reverseParentId)).getStatusCode()).isEqualTo(HttpStatus.OK);

        // 改挂：r1 下的 t3 挂到 p2；写 parent_id 事件 old→new
        long oldParentId = Long.parseLong(getItem(token, t3).path("parentId").asText());
        long newParentId = Long.parseLong(getItem(token, p2).path("id").asText());
        attach(token, p2, t3);
        JsonNode reattached = getItem(token, t3);
        assertThat(reattached.path("parentKey").asText()).isEqualTo(p2);
        JsonNode reattachEvent = lastEventForField(token, t3, "parent_id");
        assertThat(reattachEvent).isNotNull();
        assertThat(reattachEvent.path("oldValue").asText())
                .isEqualTo(String.valueOf(oldParentId));
        assertThat(reattachEvent.path("newValue").asText())
                .isEqualTo(String.valueOf(newParentId));

        // 解除：parent_id 置 NULL + 事件 old→null；重复解除幂等 204
        assertThat(detach(token, p2, t3).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(getItem(token, t3).path("parentId").isNull()).isTrue();
        JsonNode detachEvent = lastEventForField(token, t3, "parent_id");
        assertThat(detachEvent.path("oldValue").asText())
                .isEqualTo(String.valueOf(newParentId));
        assertThat(detachEvent.path("newValue").isNull()).isTrue();
        long eventsAfterDetach = eventsData(token, t3, 1, 100).path("total").asLong();
        assertThat(detach(token, p2, t3).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(eventsData(token, t3, 1, 100).path("total").asLong())
                .isEqualTo(eventsAfterDetach);

        // PATCH parentId：挂载 / 脱离 / 非法
        JsonNode t1Now = getItem(token, t1);
        String t1Version = t1Now.path("version").asText();
        ResponseEntity<String> patched = patchItem(token, t1, "\"" + t1Version + "\"",
                Map.of("parentId", newParentId));
        assertThat(patched.getStatusCode()).as(patched.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(patched).path("data").path("parentKey").asText()).isEqualTo(p2);

        String t1Version2 = body(patched).path("data").path("version").asText();
        ResponseEntity<String> cleared = patchItem(token, t1, "\"" + t1Version2 + "\"",
                nullParent());
        assertThat(cleared.getStatusCode()).as(cleared.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(body(cleared).path("data").path("parentId").isNull()).isTrue();

        String t1Version3 = body(cleared).path("data").path("version").asText();
        // 自引用：需求挂到自己身上 → 4008（类型仍为 REQUIREMENT，先命中循环校验）
        assertCode(patchItem(token, r1, "\"0\"", Map.of("parentId", r1Id)),
                HttpStatus.BAD_REQUEST, 4008);
        assertCode(patchItem(token, t1, "\"" + t1Version3 + "\"",
                Map.of("parentId", 999_999_999L)), HttpStatus.NOT_FOUND, 4001);
        long t2Id = Long.parseLong(getItem(token, t2).path("id").asText());
        assertCode(patchItem(token, t1, "\"" + t1Version3 + "\"",
                Map.of("parentId", t2Id)), HttpStatus.BAD_REQUEST, 4007);

        // 单个父项最多 50 个子项 → 4009
        String p3 = createItem(token, key, payload("REQUIREMENT", "需求四", "P2"))
                .path("itemKey").asText();
        long p3Id = Long.parseLong(getItem(token, p3).path("id").asText());
        jdbcTemplate.update("""
                INSERT INTO work_item (project_id, seq, item_key, type, title, state_id,
                                       reporter_id, parent_id)
                SELECT ?::bigint, (1000 + g)::bigint,
                       ?::text || '-' || (1000 + g)::text,
                       'TASK', '批量子项-' || g, ?::bigint, ?::bigint, ?::bigint
                  FROM generate_series(1, 50) AS g
                """, project.path("id").asLong(), key, todoStateId, ownerId, p3Id);
        String overflow = createItem(token, key, payload("TASK", "第51个", "P2"))
                .path("itemKey").asText();
        assertCode(attach(token, p3, overflow), HttpStatus.BAD_REQUEST, 4009);

        // 权限：非父项 reporter/assignee 的 MEMBER → 3011；VIEWER → 3011
        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");
        String memberToken = loginAccessToken(memberName, PASSWORD);
        assertCode(attach(memberToken, r1, t3), HttpStatus.FORBIDDEN, 3011);

        String viewerName = uniqueUsername();
        long viewerId = createUser(viewerName);
        invite(token, key, viewerId, "VIEWER");
        String viewerToken = loginAccessToken(viewerName, PASSWORD);
        assertCode(attach(viewerToken, r1, t3), HttpStatus.FORBIDDEN, 3011);

        // EDIT_OWN 且是父项 reporter：成员可挂自己的需求
        String ownParent = createItem(memberToken, key, payload("REQUIREMENT", "成员需求", "P2"))
                .path("itemKey").asText();
        String ownChild = createItem(memberToken, key, payload("TASK", "成员任务", "P2"))
                .path("itemKey").asText();
        ResponseEntity<String> ownAttach = attach(memberToken, ownParent, ownChild);
        assertThat(ownAttach.getStatusCode()).as(ownAttach.getBody()).isEqualTo(HttpStatus.OK);
    }

    /**
     * STEADTRACK-18：需求可挂需求形成多级层级；默认最大 5 层（根=1）；
     * 子任务可挂任意层级需求；超限返回 4007 且消息注明最大层数。
     */
    @Test
    void multiLevelHierarchyHonorsDepthLimitAndParentChain() {
        String token = adminToken();
        String key = nextKey();
        JsonNode project = createProject(key, null, token);
        long projectId = project.path("id").asLong();
        long doneStateId = stateId(states(token, key), "done");

        String l1 = createItem(token, key, payload("REQUIREMENT", "L1", "P2"))
                .path("itemKey").asText();
        String l2 = createItem(token, key, payload("REQUIREMENT", "L2", "P2"))
                .path("itemKey").asText();
        String l3 = createItem(token, key, payload("REQUIREMENT", "L3", "P2"))
                .path("itemKey").asText();
        String l4 = createItem(token, key, payload("REQUIREMENT", "L4", "P2"))
                .path("itemKey").asText();
        String l5 = createItem(token, key, payload("REQUIREMENT", "L5", "P2"))
                .path("itemKey").asText();

        assertThat(attach(token, l1, l2).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attach(token, l2, l3).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attach(token, l3, l4).getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode l4Children = body(attach(token, l4, l5)).path("data");
        assertThat(l4Children.path("depth").asInt()).isEqualTo(4);
        assertThat(l4Children.path("maxDepth").asInt()).isEqualTo(5);

        // 详情父链：根 → 直接父
        JsonNode l5View = getItem(token, l5);
        JsonNode chain = l5View.path("parentChain");
        assertThat(chain).hasSize(4);
        assertThat(chain.get(0).path("itemKey").asText()).isEqualTo(l1);
        assertThat(chain.get(3).path("itemKey").asText()).isEqualTo(l4);

        // 第 6 层：任何类型挂到第 5 层 → 4007 + 明确消息
        String l6 = createItem(token, key, payload("REQUIREMENT", "L6", "P2"))
                .path("itemKey").asText();
        ResponseEntity<String> tooDeep = attach(token, l5, l6);
        assertCode(tooDeep, HttpStatus.BAD_REQUEST, 4007);
        assertThat(body(tooDeep).path("message").asText()).contains("最多 5 层");

        // 子任务挂第 4 层（第 5 层）→ 成功
        String taskAt4 = createItem(token, key, payload("TASK", "第4层任务", "P2"))
                .path("itemKey").asText();
        assertThat(attach(token, l4, taskAt4).getStatusCode()).isEqualTo(HttpStatus.OK);
        String taskVersion = getItem(token, taskAt4).path("version").asText();
        patchItem(token, taskAt4, "\"" + taskVersion + "\"", Map.of("stateId", doneStateId));

        // 进度按整棵子树的叶子聚合：L1 下叶子 = L5 + taskAt4，done=1
        JsonNode l1View = getItem(token, l1);
        assertThat(l1View.path("childTotal").asInt()).isEqualTo(2);
        assertThat(l1View.path("childDone").asInt()).isEqualTo(1);
        assertThat(l1View.path("childPercent").asInt()).isEqualTo(50);

        // 子树高度计入：2 层子树挂到第 4 层 → 4+2=6 → 4007
        String subA = createItem(token, key, payload("REQUIREMENT", "子树A", "P2"))
                .path("itemKey").asText();
        String subB = createItem(token, key, payload("TASK", "子树B", "P2"))
                .path("itemKey").asText();
        attach(token, subA, subB);
        assertCode(attach(token, l4, subA), HttpStatus.BAD_REQUEST, 4007);

        // PATCH parentId 同样校验深度：独立需求挂到第 5 层 → 4007
        String lone = createItem(token, key, payload("REQUIREMENT", "独立需求", "P2"))
                .path("itemKey").asText();
        long l5Id = Long.parseLong(getItem(token, l5).path("id").asText());
        ResponseEntity<String> patchTooDeep = patchItem(token, lone, "\"0\"",
                Map.of("parentId", l5Id));
        assertCode(patchTooDeep, HttpStatus.BAD_REQUEST, 4007);

        // 改挂：L5 移到 L2 下（深度 3）→ 父链缩短
        assertThat(attach(token, l2, l5).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(getItem(token, l5).path("parentChain")).hasSize(2);

        // 跨项目父项仍拒绝（4001）
        String otherKey = nextKey();
        createProject(otherKey, null, token);
        String foreign = createItem(token, otherKey, payload("REQUIREMENT", "外部需求", "P2"))
                .path("itemKey").asText();
        assertCode(attach(token, l1, foreign), HttpStatus.NOT_FOUND, 4001);

        // 已删除父项不可挂（4002/4001 语义回归）
        String deletedParent = createItem(token, key, payload("REQUIREMENT", "将删除", "P2"))
                .path("itemKey").asText();
        long deletedParentId = Long.parseLong(getItem(token, deletedParent).path("id").asText());
        assertThat(jdbcTemplate.update(
                "UPDATE work_item SET deleted_at = now() WHERE id = ?", deletedParentId))
                .isEqualTo(1);
        String orphan = createItem(token, key, payload("TASK", "孤儿任务", "P2"))
                .path("itemKey").asText();
        assertCode(attach(token, deletedParent, orphan), HttpStatus.NOT_FOUND, 4002);

        assertThat(projectId).isPositive();
    }

    // ------------------------------------------------------------------
    // c. 评论
    // ------------------------------------------------------------------

    @Test
    void commentsSupportEditWindowSoftDeleteAndPlaceholders() {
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

        String itemKey = createItem(ownerToken, key, payload("TASK", "评论对象", "P2"))
                .path("itemKey").asText();

        ResponseEntity<String> created = postComment(memberToken, itemKey, "  第一条评论  ");
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode comment = body(created).path("data");
        long commentId = comment.path("id").asLong();
        assertThat(comment.path("id").isTextual()).isTrue();
        assertThat(comment.path("itemKey").asText()).isEqualTo(itemKey);
        assertThat(comment.path("body").asText()).isEqualTo("第一条评论");
        assertThat(comment.path("authorName").asText()).isEqualTo(memberName);
        assertThat(comment.path("authorId").isTextual()).isTrue();
        assertThat(comment.path("edited").asBoolean()).isFalse();
        assertThat(comment.path("deleted").asBoolean()).isFalse();
        assertThat(comment.path("editable").asBoolean()).isTrue();

        assertThat(getItem(memberToken, itemKey).path("commentCount").asInt()).isEqualTo(1);
        assertThat(comments(memberToken, itemKey, 1, 20).path("total").asLong()).isEqualTo(1L);

        // 5 分钟内编辑成功；edited_at 首次写入后保留
        ResponseEntity<String> edited = patchComment(memberToken, commentId, "第二条评论");
        assertThat(edited.getStatusCode()).as(edited.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode editedData = body(edited).path("data");
        assertThat(editedData.path("body").asText()).isEqualTo("第二条评论");
        assertThat(editedData.path("edited").asBoolean()).isTrue();
        String firstEditedAt = editedData.path("editedAt").asText();
        assertThat(firstEditedAt).isNotBlank();

        ResponseEntity<String> editedAgain = patchComment(memberToken, commentId, "第三条评论");
        assertThat(body(editedAgain).path("data").path("editedAt").asText())
                .isEqualTo(firstEditedAt);

        // 窗口外 → 4021（409）
        jdbcTemplate.update("UPDATE comment SET created_at = now() - interval '6 minutes' "
                + "WHERE id = ?", commentId);
        assertCode(patchComment(memberToken, commentId, "超时编辑"),
                HttpStatus.CONFLICT, 4021);

        // 非作者 → 4022（403）
        assertCode(patchComment(ownerToken, commentId, "他人编辑"),
                HttpStatus.FORBIDDEN, 4022);

        // 作者软删；列表返回占位；commentCount 递减；重复删除幂等
        assertThat(deleteComment(memberToken, commentId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        JsonNode placeholder = comments(memberToken, itemKey, 1, 20).path("list").get(0);
        assertThat(placeholder.path("deleted").asBoolean()).isTrue();
        assertThat(placeholder.path("body").asText()).isEmpty();
        assertThat(placeholder.path("deletedAt").isNull()).isFalse();
        assertThat(placeholder.path("editable").asBoolean()).isFalse();
        assertThat(getItem(memberToken, itemKey).path("commentCount").asInt()).isZero();
        assertThat(deleteComment(memberToken, commentId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        // 管理员可删他人评论；第 1 页倒序（最新在前）
        long secondId = body(postComment(memberToken, itemKey, "待管理员删除"))
                .path("data").path("id").asLong();
        assertThat(deleteComment(token, secondId).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        JsonNode page = comments(token, itemKey, 1, 20).path("list");
        JsonNode secondRow = page.get(0);
        assertThat(secondRow.path("id").asLong()).isEqualTo(secondId);
        assertThat(secondRow.path("deleted").asBoolean()).isTrue();
        assertThat(page.get(1).path("id").asLong()).isEqualTo(commentId);

        // 体校验
        assertCode(postComment(memberToken, itemKey, "   "),
                HttpStatus.BAD_REQUEST, 1001);
        assertCode(postComment(memberToken, itemKey, "x".repeat(10_001)),
                HttpStatus.BAD_REQUEST, 1001);

        // VIEWER 不可评论（3011）；非成员不可读（3010）
        String viewerName = uniqueUsername();
        long viewerId = createUser(viewerName);
        invite(token, key, viewerId, "VIEWER");
        String viewerToken = loginAccessToken(viewerName, PASSWORD);
        assertCode(postComment(viewerToken, itemKey, "只读"),
                HttpStatus.FORBIDDEN, 3011);

        String outsiderName = uniqueUsername();
        createUser(outsiderName);
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);
        assertCode(exchange("/api/v1/work-items/" + itemKey + "/comments",
                HttpMethod.GET, emptyEntity(outsiderToken)), HttpStatus.FORBIDDEN, 3010);

        // 工作项已删除：列表仍可读，创建评论 4002
        String deletedItem = createItem(ownerToken, key, payload("TASK", "已删项", "P2"))
                .path("itemKey").asText();
        postComment(memberToken, deletedItem, "删除前评论");
        assertThat(deleteItem(ownerToken, deletedItem, null).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(comments(memberToken, deletedItem, 1, 20).path("total").asLong())
                .isEqualTo(1L);
        assertCode(postComment(memberToken, deletedItem, "删除后评论"),
                HttpStatus.NOT_FOUND, 4002);

        // 归档项目：创建评论 3003
        String archivedKey = nextKey();
        createProject(archivedKey, null, token);
        String archivedItem = createItem(token, archivedKey, payload("TASK", "归档项", "P2"))
                .path("itemKey").asText();
        exchange("/api/v1/projects/" + archivedKey + "/archive", HttpMethod.POST,
                emptyEntity(token));
        assertCode(postComment(token, archivedItem, "归档后评论"),
                HttpStatus.CONFLICT, 3003);
    }

    // ------------------------------------------------------------------
    // d. 批量操作
    // ------------------------------------------------------------------

    @Test
    void batchAppliesChangesPerItemWithPartialFailureAndCas() throws Exception {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        invite(token, key, memberId, "MEMBER");

        long doneStateId = stateId(states(token, key), "done");
        String i1 = createItem(ownerToken, key, payload("TASK", "批量一", "P2"))
                .path("itemKey").asText();
        String i2 = createItem(ownerToken, key, payload("TASK", "批量二", "P2"))
                .path("itemKey").asText();
        String i3 = createItem(ownerToken, key, payload("TASK", "批量三", "P2"))
                .path("itemKey").asText();

        Map<String, Object> changes = new HashMap<>();
        changes.put("stateId", doneStateId);
        changes.put("assigneeId", memberId);
        changes.put("priority", "P1");
        ResponseEntity<String> response = batch(ownerToken, Map.of(
                "projectKey", key, "itemKeys", List.of(i1, i2, i3), "changes", changes));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode result = body(response).path("data");
        assertThat(body(response).path("code").asInt()).isZero();
        assertThat(result.path("success")).hasSize(3);
        assertThat(result.path("failed")).isEmpty();
        for (JsonNode success : result.path("success")) {
            assertThat(success.path("version").isTextual()).isTrue();
            assertThat(success.path("version").asLong()).isEqualTo(1L);
        }
        JsonNode detail = getItem(ownerToken, i1);
        assertThat(detail.path("stateCategory").asText()).isEqualTo("done");
        assertThat(detail.path("closedAt").isNull()).isFalse();
        assertThat(detail.path("priority").asText()).isEqualTo("P1");
        assertThat(detail.path("assigneeId").asText()).isEqualTo(String.valueOf(memberId));
        assertThat(lastEventForField(ownerToken, i1, "state_id").path("newValue").asText())
                .isEqualTo(String.valueOf(doneStateId));
        assertThat(lastEventForField(ownerToken, i1, "assignee_id").path("newValue").asText())
                .isEqualTo(String.valueOf(memberId));
        assertThat(lastEventForField(ownerToken, i1, "priority").path("newValue").asText())
                .isEqualTo("P1");

        // 显式 null 清空负责人
        Map<String, Object> clearAssignee = new HashMap<>();
        clearAssignee.put("assigneeId", null);
        ResponseEntity<String> cleared = batch(ownerToken, Map.of(
                "projectKey", key, "itemKeys", List.of(i1), "changes", clearAssignee));
        assertThat(body(cleared).path("code").asInt()).isZero();
        assertThat(getItem(ownerToken, i1).path("assigneeId").isNull()).isTrue();
        assertThat(lastEventForField(ownerToken, i1, "assignee_id").path("newValue").isNull())
                .isTrue();

        // 部分失败：跨项目 key → failed 4001，HTTP 200 + code 4031
        String otherKey = nextKey();
        createProject(otherKey, null, token);
        String otherItem = createItem(token, otherKey, payload("TASK", "他项目", "P2"))
                .path("itemKey").asText();
        ResponseEntity<String> partial = batch(ownerToken, Map.of(
                "projectKey", key, "itemKeys", List.of(i1, otherItem),
                "changes", Map.of("priority", "P0")));
        assertThat(partial.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(partial).path("code").asInt()).isEqualTo(4031);
        JsonNode partialData = body(partial).path("data");
        assertThat(partialData.path("success")).hasSize(1);
        assertThat(partialData.path("failed")).hasSize(1);
        assertThat(partialData.path("failed").get(0).path("itemKey").asText())
                .isEqualTo(otherItem);
        assertThat(partialData.path("failed").get(0).path("code").asInt()).isEqualTo(4001);

        // 全部失败也是 HTTP 200 + 4031
        ResponseEntity<String> allFailed = batch(ownerToken, Map.of(
                "projectKey", key, "itemKeys", List.of(otherItem),
                "changes", Map.of("priority", "P0")));
        assertThat(allFailed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(allFailed).path("code").asInt()).isEqualTo(4031);
        assertThat(body(allFailed).path("data").path("success")).isEmpty();

        // > 100 条 → 4030（400）
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(i1);
        }
        assertCode(batch(ownerToken, Map.of("projectKey", key, "itemKeys", tooMany,
                "changes", Map.of("priority", "P1"))), HttpStatus.BAD_REQUEST, 4030);

        // changes 校验（批处理前一次）：空、未知字段、null、非法枚举、跨项目状态、非成员负责人
        assertCode(batch(ownerToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", Map.of())), HttpStatus.BAD_REQUEST, 1001);
        assertCode(batch(ownerToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", Map.of("title", "改标题"))), HttpStatus.BAD_REQUEST, 1001);
        Map<String, Object> nullState = new HashMap<>();
        nullState.put("stateId", null);
        assertCode(batch(ownerToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", nullState)), HttpStatus.BAD_REQUEST, 1001);
        assertCode(batch(ownerToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", Map.of("priority", "P9"))), HttpStatus.BAD_REQUEST, 1001);
        long otherStateId = stateId(states(token, otherKey), "done");
        assertCode(batch(ownerToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", Map.of("stateId", otherStateId))), HttpStatus.BAD_REQUEST, 1001);
        String outsiderName = uniqueUsername();
        long outsiderId = createUser(outsiderName);
        assertCode(batch(ownerToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", Map.of("assigneeId", outsiderId))), HttpStatus.BAD_REQUEST, 1001);

        // 权限：非成员 3010；MEMBER（无 EDIT_ANY）3011
        String outsiderToken = loginAccessToken(outsiderName, PASSWORD);
        assertCode(batch(outsiderToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", Map.of("priority", "P1"))), HttpStatus.FORBIDDEN, 3010);
        String memberToken = loginAccessToken(memberName, PASSWORD);
        assertCode(batch(memberToken, Map.of("projectKey", key, "itemKeys", List.of(i1),
                "changes", Map.of("priority", "P1"))), HttpStatus.FORBIDDEN, 3011);

        // 归档项目 → 3003
        String archivedKey = nextKey();
        createProject(archivedKey, null, token);
        exchange("/api/v1/projects/" + archivedKey + "/archive", HttpMethod.POST,
                emptyEntity(token));
        assertCode(batch(token, Map.of("projectKey", archivedKey, "itemKeys", List.of(i1),
                "changes", Map.of("priority", "P1"))), HttpStatus.CONFLICT, 3003);

        // 并发 CAS：同一项两路并发，成功版本不重复；后到者 failed 4003
        String casItem = createItem(ownerToken, key, payload("TASK", "CAS", "P2"))
                .path("itemKey").asText();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (String priority : List.of("P0", "P3")) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return batch(ownerToken, Map.of("projectKey", key,
                            "itemKeys", List.of(casItem),
                            "changes", Map.of("priority", priority)));
                }));
            }
            start.countDown();
            List<Long> versions = new ArrayList<>();
            int failures = 0;
            for (Future<ResponseEntity<String>> future : futures) {
                ResponseEntity<String> casResponse = future.get(60, TimeUnit.SECONDS);
                assertThat(casResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
                JsonNode data = body(casResponse).path("data");
                for (JsonNode success : data.path("success")) {
                    versions.add(success.path("version").asLong());
                }
                for (JsonNode failure : data.path("failed")) {
                    assertThat(failure.path("code").asInt()).isEqualTo(4003);
                    failures++;
                }
            }
            assertThat(versions).hasSize(2 - failures);
            assertThat(new HashSet<>(versions)).hasSameSizeAs(versions);
            JsonNode finalItem = getItem(ownerToken, casItem);
            assertThat(finalItem.path("version").asLong())
                    .isEqualTo(versions.size());
            assertThat(finalItem.path("priority").asText()).isIn("P0", "P3");
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // e. 看板
    // ------------------------------------------------------------------

    @Test
    void boardGroupsSwimlanesSortsColumnsAndKeepsFilters() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);
        LocalDate today = LocalDate.now(ZONE);
        JsonNode stateList = states(token, key);
        long todoId = stateId(stateList, "todo");
        long doingId = stateId(stateList, "doing");
        long doneId = stateId(stateList, "done");

        String userA = uniqueUsername();
        long aId = createUser(userA);
        invite(token, key, aId, "MEMBER");
        String userB = uniqueUsername();
        long bId = createUser(userB);
        invite(token, key, bId, "MEMBER");
        String userC = uniqueUsername();
        long cId = createUser(userC);
        invite(token, key, cId, "MEMBER");

        Map<String, Object> i1 = payload("TASK", "A-core-P0", "P0");
        i1.put("assigneeId", aId);
        i1.put("module", "core");
        i1.put("estimateHours", 3.5);
        i1.put("dueDate", today.plusDays(10).toString());
        String i1Key = createItem(token, key, i1).path("itemKey").asText();

        Map<String, Object> i2 = payload("BUG", "A-core-P2", "P2", "major");
        i2.put("assigneeId", aId);
        i2.put("module", "core");
        i2.put("estimateHours", 1.5);
        i2.put("dueDate", today.plusDays(5).toString());
        String i2Key = createItem(token, key, i2).path("itemKey").asText();

        Map<String, Object> i3 = payload("TASK", "B-ui-P1", "P1");
        i3.put("assigneeId", bId);
        i3.put("module", "ui");
        i3.put("estimateHours", 2);
        i3.put("dueDate", today.plusDays(1).toString());
        String i3Key = createItem(token, key, i3).path("itemKey").asText();

        String i4Key = createItem(token, key, payload("TASK", "无负责人-无模块", "P3"))
                .path("itemKey").asText();
        String i5Key = createItem(token, key, payload("BUG", "无负责人-Bug", "P2", "minor"))
                .path("itemKey").asText();

        patchItem(token, i3Key, "\"0\"", Map.of("stateId", doneId));
        patchItem(token, i4Key, "\"0\"", Map.of("stateId", doingId));

        JsonNode board = board(token, key, "swimlane=assignee&sort=priority");
        assertThat(board.path("states")).hasSize(4);
        Map<String, JsonNode> lanes = lanesByKey(board);
        assertThat(lanes.keySet()).containsExactlyInAnyOrder(
                String.valueOf(aId), String.valueOf(bId), "none");
        // 无工作项的成员 C 不出现
        assertThat(lanes).doesNotContainKey(String.valueOf(cId));

        JsonNode laneA = lanes.get(String.valueOf(aId));
        assertThat(laneA.path("name").asText()).isEqualTo(userA);
        assertThat(laneA.path("total").asInt()).isEqualTo(2);
        assertThat(laneA.path("done").asInt()).isZero();
        assertThat(laneA.path("estimateHours").asDouble()).isEqualTo(5.0);
        JsonNode laneATodo = column(laneA, todoId);
        assertThat(columnItemKeys(laneATodo)).containsExactly(i1Key, i2Key);

        JsonNode laneB = lanes.get(String.valueOf(bId));
        assertThat(laneB.path("total").asInt()).isEqualTo(1);
        assertThat(laneB.path("done").asInt()).isEqualTo(1);

        JsonNode laneNone = lanes.get("none");
        assertThat(laneNone.path("name").asText()).isEqualTo("未指派");
        assertThat(laneNone.path("total").asInt()).isEqualTo(2);

        // 模块泳道
        JsonNode moduleBoard = board(token, key, "swimlane=module&sort=updatedAt");
        Map<String, JsonNode> moduleLanes = lanesByKey(moduleBoard);
        assertThat(moduleLanes.keySet()).containsExactlyInAnyOrder("core", "ui", "none");
        assertThat(moduleLanes.get("core").path("total").asInt()).isEqualTo(2);
        assertThat(moduleLanes.get("ui").path("total").asInt()).isEqualTo(1);
        assertThat(moduleLanes.get("none").path("name").asText()).isEqualTo("未指派模块");

        // 单泳道
        JsonNode single = board(token, key, "swimlane=none");
        assertThat(single.path("lanes")).hasSize(1);
        JsonNode onlyLane = single.path("lanes").get(0);
        assertThat(onlyLane.path("key").isNull()).isTrue();
        assertThat(onlyLane.path("name").asText()).isEqualTo("全部");
        assertThat(onlyLane.path("total").asInt()).isEqualTo(5);
        assertThat(onlyLane.path("done").asInt()).isEqualTo(1);

        // 筛选不丢：type=BUG
        JsonNode bugBoard = board(token, key, "swimlane=none&type=BUG");
        assertThat(bugBoard.path("lanes").get(0).path("total").asInt()).isEqualTo(2);
        // 状态筛选：只保留选中的状态列，列外数据不参与统计
        JsonNode stateBoard = board(token, key,
                "swimlane=none&state=" + todoId + "&state=" + doneId);
        assertThat(stateBoard.path("states")).hasSize(2);
        assertThat(stateIds(stateBoard)).containsExactly(todoId, doneId);
        assertThat(stateBoard.path("lanes").get(0).path("total").asInt()).isEqualTo(4);
        assertThat(stateBoard.path("lanes").get(0).path("done").asInt()).isEqualTo(1);
        // 按负责人筛选
        JsonNode aBoard = board(token, key, "swimlane=assignee&assignee=" + aId);
        assertThat(lanesByKey(aBoard).keySet()).containsExactly(String.valueOf(aId));

        // 列内 dueDate 升序，无值在后
        JsonNode dueBoard = board(token, key, "swimlane=assignee&sort=dueDate");
        assertThat(columnItemKeys(column(lanesByKey(dueBoard).get(String.valueOf(aId)), todoId)))
                .containsExactly(i2Key, i1Key);

        // 每列最多 200 条，超出 truncated=true
        String bulkKey = nextKey();
        JsonNode bulkProject = createProject(bulkKey, null, token);
        long bulkTodo = stateId(states(token, bulkKey), "todo");
        jdbcTemplate.update("""
                INSERT INTO work_item (project_id, seq, item_key, type, title, state_id, reporter_id)
                SELECT ?::bigint, (1000 + g)::bigint,
                       ?::text || '-' || (1000 + g)::text,
                       'TASK', '看板批量-' || g, ?::bigint, ?::bigint
                  FROM generate_series(1, 201) AS g
                """, bulkProject.path("id").asLong(), bulkKey, bulkTodo,
                bulkProject.path("ownerId").asLong());
        JsonNode bulkBoard = board(token, bulkKey, "swimlane=none");
        JsonNode bulkLane = bulkBoard.path("lanes").get(0);
        assertThat(bulkLane.path("total").asInt()).isEqualTo(201);
        JsonNode bulkColumn = column(bulkLane, bulkTodo);
        assertThat(bulkColumn.path("items")).hasSize(200);
        assertThat(bulkColumn.path("truncated").asBoolean()).isTrue();

        // 归档项目可读
        exchange("/api/v1/projects/" + key + "/archive", HttpMethod.POST, emptyEntity(token));
        ResponseEntity<String> archivedBoard = boardResponse(token, key, "swimlane=none");
        assertThat(archivedBoard.getStatusCode()).as(archivedBoard.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    // ------------------------------------------------------------------
    // f. 用户偏好
    // ------------------------------------------------------------------

    @Test
    void preferencesAreEmptyThenPartiallyOverwritten() {
        String token = adminToken();

        JsonNode empty = body(getPreferences(token)).path("data");
        assertThat(empty.path("listColumns").isObject()).isTrue();
        assertThat(empty.path("listColumns").size()).isZero();
        assertThat(empty.path("boardSettings").isObject()).isTrue();
        assertThat(empty.path("boardSettings").size()).isZero();
        assertThat(empty.path("updatedAt").isNull()).isTrue();

        // PUT listColumns：整体覆盖该键
        ResponseEntity<String> first = putPreferences(token, Map.of(
                "listColumns", Map.of("order", List.of("title", "state"),
                        "hidden", List.of("module"))));
        assertThat(first.getStatusCode()).as(first.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode firstData = body(first).path("data");
        assertThat(firstData.path("listColumns").path("order").get(0).asText())
                .isEqualTo("title");
        assertThat(firstData.path("boardSettings").size()).isZero();
        assertThat(firstData.path("updatedAt").isNull()).isFalse();

        // GET 回读
        JsonNode stored = body(getPreferences(token)).path("data");
        assertThat(stored.path("listColumns").path("hidden").get(0).asText())
                .isEqualTo("module");

        // 只传 boardSettings：listColumns 保持不变
        ResponseEntity<String> second = putPreferences(token, Map.of(
                "boardSettings", Map.of("swimlane", "assignee", "sort", "priority")));
        JsonNode secondData = body(second).path("data");
        assertThat(secondData.path("boardSettings").path("swimlane").asText())
                .isEqualTo("assignee");
        assertThat(secondData.path("listColumns").path("order").get(0).asText())
                .isEqualTo("title");

        // 整体覆盖第二个键
        ResponseEntity<String> third = putPreferences(token, Map.of(
                "listColumns", Map.of("hidden", List.of("dueDate"))));
        JsonNode thirdData = body(third).path("data");
        assertThat(thirdData.path("listColumns").has("order")).isFalse();
        assertThat(thirdData.path("listColumns").path("hidden").get(0).asText())
                .isEqualTo("dueDate");
        assertThat(thirdData.path("boardSettings").path("swimlane").asText())
                .isEqualTo("assignee");

        // 非法类型 / 显式 null / 超 8KB → 1001
        assertCode(putPreferences(token, Map.of("listColumns", List.of("title"))),
                HttpStatus.BAD_REQUEST, 1001);
        assertCode(putPreferences(token, Map.of("listColumns", "text")),
                HttpStatus.BAD_REQUEST, 1001);
        Map<String, Object> nullValue = new HashMap<>();
        nullValue.put("listColumns", null);
        assertCode(putPreferences(token, nullValue), HttpStatus.BAD_REQUEST, 1001);
        Map<String, Object> huge = new HashMap<>();
        huge.put("boardSettings", Map.of("blob", "x".repeat(9000)));
        assertCode(putPreferences(token, huge), HttpStatus.BAD_REQUEST, 1001);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private static Map<String, Object> payload(String type, String title, String priority) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", type);
        payload.put("title", title);
        payload.put("priority", priority);
        return payload;
    }

    private static Map<String, Object> payload(String type, String title, String priority,
            String severity) {
        Map<String, Object> payload = payload(type, title, priority);
        payload.put("severity", severity);
        return payload;
    }

    private static Map<String, Object> withDue(Map<String, Object> payload, LocalDate dueDate) {
        if (dueDate != null) {
            payload.put("dueDate", dueDate.toString());
        }
        return payload;
    }

    private Map<String, Object> nullParent() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("parentId", null);
        return payload;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "C" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "c" + nextKey().toLowerCase(Locale.ROOT);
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
        payload.put("name", "协作项目 " + key);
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
                        "name", name, "category", category, "sort", sort), token));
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

    private ResponseEntity<String> postItem(String token, String key, Object payload) {
        return exchange("/api/v1/projects/" + key + "/work-items", HttpMethod.POST,
                itemEntity(payload, token, null));
    }

    private JsonNode createItem(String token, String key, Map<String, Object> payload) {
        ResponseEntity<String> response = postItem(token, key, payload);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> patchItem(String token, String itemKey, String ifMatch,
            Object payload) {
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.PATCH,
                itemEntity(payload, token, ifMatch));
    }

    private JsonNode getItem(String token, String itemKey) {
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> deleteItem(String token, String itemKey, String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        return exchange("/api/v1/work-items/" + itemKey, HttpMethod.DELETE,
                new HttpEntity<>(headers));
    }

    private JsonNode list(String token, String key, String query) {
        ResponseEntity<String> response = exchange(
                "/api/v1/projects/" + key + "/work-items?" + query,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private void assertListError(String token, String key, String query, int code) {
        ResponseEntity<String> response = exchange(
                "/api/v1/projects/" + key + "/work-items?" + query,
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(query).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(response).path("code").asInt()).as(query).isEqualTo(code);
    }

    private static List<String> itemKeys(JsonNode pageOrList) {
        JsonNode list = pageOrList.has("list") ? pageOrList.path("list") : pageOrList;
        List<String> keys = new ArrayList<>();
        list.forEach(node -> keys.add(node.path("itemKey").asText()));
        return keys;
    }

    private static List<String> priorities(JsonNode page) {
        List<String> priorities = new ArrayList<>();
        page.path("list").forEach(node -> priorities.add(node.path("priority").asText()));
        return priorities;
    }

    private static void assertKeys(JsonNode page, String... expected) {
        assertThat(itemKeys(page)).containsExactlyInAnyOrder(expected);
    }

    private void setCreatedAt(String itemKey, String value) {
        jdbcTemplate.update("UPDATE work_item SET created_at = ?::timestamptz "
                + "WHERE item_key = ?", value, itemKey);
    }

    private void setTimestamps(String itemKey, String createdAt, String updatedAt) {
        jdbcTemplate.update("UPDATE work_item SET created_at = ?::timestamptz, "
                + "updated_at = ?::timestamptz WHERE item_key = ?",
                createdAt, updatedAt, itemKey);
    }

    private ResponseEntity<String> attach(String token, String parentKey, String childKey) {
        return exchange("/api/v1/work-items/" + parentKey + "/children", HttpMethod.POST,
                itemEntity(Map.of("childKey", childKey), token, null));
    }

    private ResponseEntity<String> detach(String token, String parentKey, String childKey) {
        return exchange("/api/v1/work-items/" + parentKey + "/children/" + childKey,
                HttpMethod.DELETE, emptyEntity(token));
    }

    private ResponseEntity<String> postComment(String token, String itemKey, String body) {
        return exchange("/api/v1/work-items/" + itemKey + "/comments", HttpMethod.POST,
                itemEntity(Map.of("body", body), token, null));
    }

    private JsonNode comments(String token, String itemKey, int page, int size) {
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey
                + "/comments?page=" + page + "&size=" + size, HttpMethod.GET,
                emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> patchComment(String token, long id, String body) {
        return exchange("/api/v1/comments/" + id, HttpMethod.PATCH,
                itemEntity(Map.of("body", body), token, null));
    }

    private ResponseEntity<String> deleteComment(String token, long id) {
        return exchange("/api/v1/comments/" + id, HttpMethod.DELETE, emptyEntity(token));
    }

    private ResponseEntity<String> batch(String token, Object payload) {
        return exchange("/api/v1/work-items/batch", HttpMethod.POST,
                itemEntity(payload, token, null));
    }

    private ResponseEntity<String> boardResponse(String token, String key, String query) {
        return exchange("/api/v1/projects/" + key + "/board?" + query, HttpMethod.GET,
                emptyEntity(token));
    }

    private JsonNode board(String token, String key, String query) {
        ResponseEntity<String> response = boardResponse(token, key, query);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private static Map<String, JsonNode> lanesByKey(JsonNode board) {
        Map<String, JsonNode> lanes = new HashMap<>();
        for (JsonNode lane : board.path("lanes")) {
            lanes.put(lane.path("key").asText(), lane);
        }
        return lanes;
    }

    private static List<Long> stateIds(JsonNode board) {
        List<Long> ids = new ArrayList<>();
        board.path("states").forEach(state -> ids.add(state.path("id").asLong()));
        return ids;
    }

    private static JsonNode column(JsonNode lane, long stateId) {
        for (JsonNode column : lane.path("columns")) {
            if (column.path("stateId").asLong() == stateId) {
                return column;
            }
        }
        throw new AssertionError("未找到状态列 " + stateId + ": " + lane);
    }

    private static List<String> columnItemKeys(JsonNode column) {
        List<String> keys = new ArrayList<>();
        column.path("items").forEach(node -> keys.add(node.path("itemKey").asText()));
        return keys;
    }

    private ResponseEntity<String> getPreferences(String token) {
        return exchange("/api/v1/me/preferences", HttpMethod.GET, emptyEntity(token));
    }

    private ResponseEntity<String> putPreferences(String token, Object payload) {
        return exchange("/api/v1/me/preferences", HttpMethod.PUT,
                itemEntity(payload, token, null));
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

    private static void assertCode(ResponseEntity<String> response, HttpStatus status,
            int code) {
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