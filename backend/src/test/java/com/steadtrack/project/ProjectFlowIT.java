package com.steadtrack.project;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * P2 集成测试：项目、成员、状态配置、四角色权限（FR-PROJ-01 ~ 04）。
 */
class ProjectFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";

    /** 保证 key / 用户名在同一测试 JVM 内唯一（key 只能大写字母）。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    private String cachedAdminToken;

    // ------------------------------------------------------------------
    // FR-PROJ-01：创建、默认状态、owner 成员、列表
    // ------------------------------------------------------------------

    @Test
    void createProjectInsertsDefaultStatesAndOwnerMembership() {
        String token = adminToken();
        long adminId = currentUserId(token);
        String key = nextKey();

        JsonNode created = createProject(key, null, token);
        JsonNode data = created.path("data");
        assertThat(created.path("code").asInt()).isZero();
        assertThat(data.path("key").asText()).isEqualTo(key);
        assertThat(data.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(data.path("ownerId").isTextual()).isTrue();
        assertThat(data.path("ownerId").asLong()).isEqualTo(adminId);
        assertThat(data.path("ownerName").asText()).isEqualTo("系统管理员");
        assertThat(data.path("ownerAvatarUrl").isNull()
                || data.path("ownerAvatarUrl").isTextual()).isTrue();
        // 计数字段必须是 JSON 数字
        assertThat(data.path("memberCount").isNumber()).isTrue();
        assertThat(data.path("itemCount").isNumber()).isTrue();
        assertThat(data.path("doneItemCount").isNumber()).isTrue();
        assertThat(data.path("memberCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(data.path("itemCount").asInt()).isZero();
        assertThat(data.path("doneItemCount").asInt()).isZero();

        // 创建者自动成为项目负责人成员
        ResponseEntity<String> members = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.GET, emptyEntity(token));
        assertThat(members.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode memberList = body(members).path("data");
        assertThat(memberList.isArray()).isTrue();
        assertThat(memberList).hasSize(1);
        assertThat(memberList.get(0).path("role").asText()).isEqualTo("OWNER");
        assertThat(memberList.get(0).path("username").asText()).isEqualTo(ADMIN_USERNAME);
        assertThat(memberList.get(0).path("displayName").asText()).isNotBlank();
        // id 按全局规则序列化为字符串
        assertThat(memberList.get(0).path("userId").isTextual()).isTrue();
        assertThat(memberList.get(0).path("userId").asLong()).isEqualTo(adminId);
        assertThat(memberList.get(0).path("joinedAt").asText()).isNotBlank();

        // 自动创建 4 个默认状态：todo/doing/done/canceled，sort 10/20/30/40
        JsonNode states = states(token, key);
        assertThat(states).hasSize(4);
        Map<String, Integer> sortByCategory = new HashMap<>();
        for (JsonNode state : states) {
            sortByCategory.put(state.path("category").asText(), state.path("sort").asInt());
            // sort / itemCount 必须序列化为 JSON 数字
            assertThat(state.path("sort").isNumber()).isTrue();
            assertThat(state.path("itemCount").isNumber()).isTrue();
        }
        assertThat(sortByCategory).containsEntry("todo", 10)
                .containsEntry("doing", 20)
                .containsEntry("done", 30)
                .containsEntry("canceled", 40);

        // 分页 total 必须是 JSON 数字
        ResponseEntity<String> list = exchange("/api/v1/projects?keyword=" + key,
                HttpMethod.GET, emptyEntity(token));
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode page = body(list).path("data");
        assertThat(page.path("total").isNumber()).isTrue();
        assertThat(page.path("total").asLong()).isEqualTo(1L);
        assertThat(page.path("list").get(0).path("key").asText()).isEqualTo(key);
    }

    // ------------------------------------------------------------------
    // FR-PROJ-01：校验与创建权限
    // ------------------------------------------------------------------

    @Test
    void createProjectValidatesKeyUniquenessAndAdminRole() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        ResponseEntity<String> duplicate = postProject(key, null, token);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(duplicate).path("code").asInt()).isEqualTo(3002);

        assertThat(postProject("pay", null, token).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(postProject("pay", null, token)).path("code").asInt()).isEqualTo(3004);
        assertThat(body(postProject("P", null, token)).path("code").asInt()).isEqualTo(3004);
        assertThat(body(postProject("TOOLONGKEY12", null, token)).path("code").asInt())
                .isEqualTo(3004);

        String username = uniqueUsername();
        createUser(username);
        String userToken = loginAccessToken(username, PASSWORD);
        ResponseEntity<String> forbidden = postProject(nextKey(), null, userToken);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(forbidden).path("code").asInt()).isEqualTo(2009);
    }

    // ------------------------------------------------------------------
    // FR-PROJ-02：成员生命周期与权限即时失效
    // ------------------------------------------------------------------

    @Test
    void memberLifecycleAndRemovalRevokesPermissionImmediately() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        createProject(key, ownerId, token);

        String ownerToken = loginAccessToken(ownerName, PASSWORD);
        String memberName = uniqueUsername();
        long memberId = createUser(memberName);

        // 负责人可以邀请成员
        ResponseEntity<String> invited = invite(ownerToken, key, memberId, "MEMBER");
        assertThat(invited.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(invited).path("data").path("role").asText()).isEqualTo("MEMBER");
        assertThat(body(invited).path("data").path("username").asText()).isEqualTo(memberName);

        // 重复邀请 / 用户不存在 / 非法角色
        ResponseEntity<String> duplicate = invite(ownerToken, key, memberId, "MEMBER");
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(duplicate).path("code").asInt()).isEqualTo(3013);
        ResponseEntity<String> missingUser = invite(ownerToken, key, 9_999_999_999L, "MEMBER");
        assertThat(missingUser.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(missingUser).path("code").asInt()).isEqualTo(2020);
        ResponseEntity<String> badRole = invite(ownerToken, key, memberId, "BOSS");
        assertThat(badRole.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badRole).path("code").asInt()).isEqualTo(3021);

        String memberToken = loginAccessToken(memberName, PASSWORD);
        assertThat(exchange("/api/v1/projects/" + key, HttpMethod.GET, emptyEntity(memberToken))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(myRole(memberToken, key).path("data").path("role").asText())
                .isEqualTo("MEMBER");

        // 成员无 MANAGE_PROJECT：3011（是成员但角色不足）
        ResponseEntity<String> memberPatch = exchange("/api/v1/projects/" + key,
                HttpMethod.PATCH, jsonEntity(Map.of("name", "改名"), memberToken));
        assertThat(memberPatch.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(memberPatch).path("code").asInt()).isEqualTo(3011);

        // 负责人改成员角色
        ResponseEntity<String> changed = exchange("/api/v1/projects/" + key + "/members/" + memberId,
                HttpMethod.PATCH, jsonEntity(Map.of("role", "VIEWER"), ownerToken));
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(changed).path("data").path("role").asText()).isEqualTo("VIEWER");
        assertThat(myRole(memberToken, key).path("data").path("role").asText())
                .isEqualTo("VIEWER");

        // 移除后立即失去项目权限
        ResponseEntity<String> removed = exchange(
                "/api/v1/projects/" + key + "/members/" + memberId,
                HttpMethod.DELETE, emptyEntity(ownerToken));
        assertThat(removed.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<String> detailAfterRemoval = exchange("/api/v1/projects/" + key,
                HttpMethod.GET, emptyEntity(memberToken));
        assertThat(detailAfterRemoval.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(detailAfterRemoval).path("code").asInt()).isEqualTo(3010);

        ResponseEntity<String> patchAfterRemoval = exchange("/api/v1/projects/" + key,
                HttpMethod.PATCH, jsonEntity(Map.of("name", "改名"), memberToken));
        assertThat(patchAfterRemoval.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(patchAfterRemoval).path("code").asInt()).isEqualTo(3010);

        // 移除幂等
        assertThat(exchange("/api/v1/projects/" + key + "/members/" + memberId,
                HttpMethod.DELETE, emptyEntity(ownerToken)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        // 不能移除负责人 / 不能改负责人角色
        ResponseEntity<String> removeOwner = exchange(
                "/api/v1/projects/" + key + "/members/" + ownerId,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(removeOwner.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(removeOwner).path("code").asInt()).isEqualTo(3012);
        ResponseEntity<String> changeOwnerRole = exchange(
                "/api/v1/projects/" + key + "/members/" + ownerId,
                HttpMethod.PATCH, jsonEntity(Map.of("role", "MEMBER"), token));
        assertThat(changeOwnerRole.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(changeOwnerRole).path("code").asInt()).isEqualTo(3012);
    }

    // ------------------------------------------------------------------
    // FR-PROJ-03：状态配置规则
    // ------------------------------------------------------------------

    @Test
    void workflowStateRulesEnforceCategoryDoneAndReferences() {
        String token = adminToken();
        long adminId = currentUserId(token);
        String key = nextKey();
        long projectId = createProject(key, null, token).path("data").path("id").asLong();

        JsonNode initial = states(token, key);
        assertThat(categories(initial))
                .containsExactlyInAnyOrder("todo", "doing", "done", "canceled");
        long doneId = stateId(initial, "done");

        // 唯一 done 类别不可删（3022）
        ResponseEntity<String> deleteDone = exchange(
                "/api/v1/projects/" + key + "/states/" + doneId,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(deleteDone.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(deleteDone).path("code").asInt()).isEqualTo(3022);

        // 非法 category（3021）
        ResponseEntity<String> invalid = postState(token, key, "评审中", "review", 25);
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(invalid).path("code").asInt()).isEqualTo(3021);

        // 新建合法状态
        ResponseEntity<String> created = postState(token, key, "评审中", "doing", 25);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode createdState = body(created).path("data");
        long newStateId = createdState.path("id").asLong();
        assertThat(createdState.path("category").asText()).isEqualTo("doing");
        assertThat(createdState.path("sort").isNumber()).isTrue();
        assertThat(createdState.path("sort").asInt()).isEqualTo(25);
        assertThat(createdState.path("active").asBoolean()).isTrue();

        // 名称项目内唯一（1010）
        ResponseEntity<String> duplicateName = postState(token, key, "评审中", "doing", 26);
        assertThat(duplicateName.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(duplicateName).path("code").asInt()).isEqualTo(1010);

        // category 创建后不可改（3024）
        ResponseEntity<String> categoryChange = exchange(
                "/api/v1/projects/" + key + "/states/" + newStateId,
                HttpMethod.PATCH, jsonEntity(Map.of("category", "done"), token));
        assertThat(categoryChange.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(categoryChange).path("code").asInt()).isEqualTo(3024);

        // 更新名称 / 排序 / 停用
        Map<String, Object> update = new HashMap<>();
        update.put("name", "代码评审");
        update.put("sort", 26);
        update.put("active", false);
        ResponseEntity<String> updated = exchange(
                "/api/v1/projects/" + key + "/states/" + newStateId,
                HttpMethod.PATCH, jsonEntity(update, token));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode updatedState = body(updated).path("data");
        assertThat(updatedState.path("name").asText()).isEqualTo("代码评审");
        assertThat(updatedState.path("sort").asInt()).isEqualTo(26);
        assertThat(updatedState.path("active").asBoolean()).isFalse();

        // 被 work_item 引用不可删（3023）：直接插入一行做前置构造
        jdbcTemplate.update("""
                INSERT INTO work_item (project_id, seq, item_key, type, title, state_id, reporter_id)
                VALUES (?, ?, ?, 'TASK', ?, ?, ?)
                """, projectId, 1L, key + "-1", "引用状态测试", newStateId, adminId);
        try {
            ResponseEntity<String> inUse = exchange(
                    "/api/v1/projects/" + key + "/states/" + newStateId,
                    HttpMethod.DELETE, emptyEntity(token));
            assertThat(inUse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(body(inUse).path("code").asInt()).isEqualTo(3023);

            // 状态列表 itemCount 反映引用数（一条聚合 SQL）
            JsonNode statesWithUsage = states(token, key);
            boolean found = false;
            for (JsonNode state : statesWithUsage) {
                if (state.path("id").asLong() == newStateId) {
                    assertThat(state.path("itemCount").isNumber()).isTrue();
                    assertThat(state.path("itemCount").asInt()).isEqualTo(1);
                    found = true;
                }
            }
            assertThat(found).isTrue();

            // 项目详情计数：itemCount=1，尚未进入 done 类别
            JsonNode project = body(exchange("/api/v1/projects/" + key, HttpMethod.GET,
                    emptyEntity(token))).path("data");
            assertThat(project.path("itemCount").isNumber()).isTrue();
            assertThat(project.path("itemCount").asInt()).isEqualTo(1);
            assertThat(project.path("doneItemCount").asInt()).isZero();

            // 移到 done 类别后 doneItemCount=1
            jdbcTemplate.update("UPDATE work_item SET state_id = ? WHERE item_key = ?",
                    doneId, key + "-1");
            JsonNode afterDone = body(exchange("/api/v1/projects/" + key, HttpMethod.GET,
                    emptyEntity(token))).path("data");
            assertThat(afterDone.path("itemCount").asInt()).isEqualTo(1);
            assertThat(afterDone.path("doneItemCount").asInt()).isEqualTo(1);
        } finally {
            jdbcTemplate.update("DELETE FROM work_item WHERE item_key = ?", key + "-1");
        }

        // 清理引用后可删除
        ResponseEntity<String> deleted = exchange(
                "/api/v1/projects/" + key + "/states/" + newStateId,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(states(token, key).size()).isEqualTo(4);
    }

    // ------------------------------------------------------------------
    // FR-PROJ-04：归档
    // ------------------------------------------------------------------

    @Test
    void archiveHidesFromDefaultListAndBlocksWrites() {
        String token = adminToken();
        String key = nextKey();
        createProject(key, null, token);

        ResponseEntity<String> archived = exchange("/api/v1/projects/" + key + "/archive",
                HttpMethod.POST, emptyEntity(token));
        assertThat(archived.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // 默认列表（缺省 status）不出现
        JsonNode defaultPage = body(exchange("/api/v1/projects?keyword=" + key,
                HttpMethod.GET, emptyEntity(token))).path("data");
        assertThat(defaultPage.path("total").isNumber()).isTrue();
        assertThat(defaultPage.path("total").asLong()).isZero();
        assertThat(defaultPage.path("list")).isEmpty();

        // 显式 status=ARCHIVED 可查
        JsonNode archivedPage = body(exchange(
                "/api/v1/projects?status=ARCHIVED&keyword=" + key,
                HttpMethod.GET, emptyEntity(token))).path("data");
        assertThat(archivedPage.path("total").asLong()).isEqualTo(1L);
        assertThat(keys(archivedPage.path("list"))).containsExactly(key);

        // 详情仍可查
        ResponseEntity<String> detail = exchange("/api/v1/projects/" + key,
                HttpMethod.GET, emptyEntity(token));
        assertThat(detail.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(detail).path("data").path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(body(detail).path("data").path("archivedAt").asText()).isNotBlank();

        // 归档后所有写操作 3003
        ResponseEntity<String> patch = exchange("/api/v1/projects/" + key,
                HttpMethod.PATCH, jsonEntity(Map.of("name", "改名"), token));
        assertThat(patch.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(patch).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> archiveAgain = exchange("/api/v1/projects/" + key + "/archive",
                HttpMethod.POST, emptyEntity(token));
        assertThat(archiveAgain.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(archiveAgain).path("code").asInt()).isEqualTo(3003);

        ResponseEntity<String> stateWrite = postState(token, key, "归档后新增", "doing", 50);
        assertThat(stateWrite.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(stateWrite).path("code").asInt()).isEqualTo(3003);

        long userId = createUser(uniqueUsername());
        ResponseEntity<String> memberWrite = invite(token, key, userId, "MEMBER");
        assertThat(memberWrite.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(memberWrite).path("code").asInt()).isEqualTo(3003);

        // 读接口仍可用
        assertThat(states(token, key).size()).isEqualTo(4);
        assertThat(exchange("/api/v1/projects/" + key + "/members", HttpMethod.GET,
                emptyEntity(token)).getStatusCode()).isEqualTo(HttpStatus.OK);

        // status 取值非法 → 400
        ResponseEntity<String> badStatus = exchange("/api/v1/projects?status=BAD",
                HttpMethod.GET, emptyEntity(token));
        assertThat(badStatus.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(badStatus).path("code").asInt()).isEqualTo(1001);
    }

    // ------------------------------------------------------------------
    // my-role：系统管理员 / 四角色 / 非成员
    // ------------------------------------------------------------------

    @Test
    void myRoleReturnsAdminOwnerMemberViewerAndRejectsOutsider() {
        String token = adminToken();
        String key = nextKey();

        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        String memberName = uniqueUsername();
        long memberId = createUser(memberName);
        String viewerName = uniqueUsername();
        long viewerId = createUser(viewerName);
        String outsiderName = uniqueUsername();
        createUser(outsiderName);

        createProject(key, ownerId, token);
        assertThat(invite(token, key, memberId, "MEMBER").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(invite(token, key, viewerId, "VIEWER").getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // 系统管理员即使不是成员也返回 ADMIN
        assertThat(myRole(token, key).path("data").path("role").asText()).isEqualTo("ADMIN");
        assertThat(myRole(loginAccessToken(ownerName, PASSWORD), key)
                .path("data").path("role").asText()).isEqualTo("OWNER");
        assertThat(myRole(loginAccessToken(memberName, PASSWORD), key)
                .path("data").path("role").asText()).isEqualTo("MEMBER");
        assertThat(myRole(loginAccessToken(viewerName, PASSWORD), key)
                .path("data").path("role").asText()).isEqualTo("VIEWER");

        // 非成员 403 3010
        ResponseEntity<String> outsider = exchange("/api/v1/projects/" + key + "/my-role",
                HttpMethod.GET, emptyEntity(loginAccessToken(outsiderName, PASSWORD)));
        assertThat(outsider.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(outsider).path("code").asInt()).isEqualTo(3010);
    }

    // ------------------------------------------------------------------
    // 负责人变更：成员角色同步
    // ------------------------------------------------------------------

    @Test
    void ownerTransferSyncsMemberRoles() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName);
        String nextOwnerName = uniqueUsername();
        long nextOwnerId = createUser(nextOwnerName);

        createProject(key, ownerId, token);
        assertThat(invite(token, key, nextOwnerId, "MEMBER").getStatusCode())
                .isEqualTo(HttpStatus.OK);

        Map<String, Object> patch = new HashMap<>();
        patch.put("name", "转移后的项目");
        patch.put("description", "");
        patch.put("ownerId", nextOwnerId);
        ResponseEntity<String> updated = exchange("/api/v1/projects/" + key,
                HttpMethod.PATCH, jsonEntity(patch, token));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(updated).path("data");
        assertThat(data.path("name").asText()).isEqualTo("转移后的项目");
        assertThat(data.path("description").isNull()).isTrue();
        assertThat(data.path("ownerId").isTextual()).isTrue();
        assertThat(data.path("ownerId").asLong()).isEqualTo(nextOwnerId);
        assertThat(data.path("ownerName").asText()).isEqualTo(nextOwnerName);

        // 新负责人 OWNER，旧负责人降为 MEMBER
        assertThat(myRole(loginAccessToken(nextOwnerName, PASSWORD), key)
                .path("data").path("role").asText()).isEqualTo("OWNER");
        assertThat(myRole(loginAccessToken(ownerName, PASSWORD), key)
                .path("data").path("role").asText()).isEqualTo("MEMBER");

        // 新负责人不可移除；旧负责人已可移除
        ResponseEntity<String> removeNewOwner = exchange(
                "/api/v1/projects/" + key + "/members/" + nextOwnerId,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(removeNewOwner.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(removeNewOwner).path("code").asInt()).isEqualTo(3012);

        ResponseEntity<String> removeOldOwner = exchange(
                "/api/v1/projects/" + key + "/members/" + ownerId,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(removeOldOwner.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    // ------------------------------------------------------------------
    // 列表按成员身份过滤
    // ------------------------------------------------------------------

    @Test
    void nonAdminProjectListOnlyContainsOwnProjects() {
        String token = adminToken();
        String group = "scope" + nextKey();

        String userOneName = uniqueUsername();
        long userOneId = createUser(userOneName);
        String userTwoName = uniqueUsername();
        long userTwoId = createUser(userTwoName);

        String keyOne = nextKey();
        createProject(keyOne, userOneId, token);
        exchange("/api/v1/projects/" + keyOne, HttpMethod.PATCH,
                jsonEntity(Map.of("name", group + "-A"), token));

        String keyTwo = nextKey();
        createProject(keyTwo, userTwoId, token);
        exchange("/api/v1/projects/" + keyTwo, HttpMethod.PATCH,
                jsonEntity(Map.of("name", group + "-B"), token));

        JsonNode ownPage = body(exchange("/api/v1/projects?keyword=" + group + "&size=100",
                HttpMethod.GET, emptyEntity(loginAccessToken(userOneName, PASSWORD))))
                .path("data");
        assertThat(ownPage.path("total").asLong()).isEqualTo(1L);
        assertThat(keys(ownPage.path("list"))).containsExactly(keyOne);

        JsonNode adminPage = body(exchange("/api/v1/projects?keyword=" + group + "&size=100",
                HttpMethod.GET, emptyEntity(token))).path("data");
        assertThat(adminPage.path("total").asLong()).isEqualTo(2L);
        assertThat(keys(adminPage.path("list"))).containsExactlyInAnyOrder(keyOne, keyTwo);

        // 非成员查看详情 403 3010
        ResponseEntity<String> otherProject = exchange("/api/v1/projects/" + keyTwo,
                HttpMethod.GET, emptyEntity(loginAccessToken(userOneName, PASSWORD)));
        assertThat(otherProject.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(otherProject).path("code").asInt()).isEqualTo(3010);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private ResponseEntity<String> postState(String token, String key, String name,
            String category, int sort) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("name", name);
        payload.put("category", category);
        payload.put("sort", sort);
        return exchange("/api/v1/projects/" + key + "/states", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private long currentUserId(String token) {
        ResponseEntity<String> me = exchange("/api/v1/me", HttpMethod.GET, emptyEntity(token));
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        return body(me).path("data").path("id").asLong();
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "T" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    private static String uniqueUsername() {
        return "u" + nextKey().toLowerCase(Locale.ROOT);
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
        ResponseEntity<String> response = postProject(key, ownerId, token);
        assertThat(response.getStatusCode())
                .as("create project %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response);
    }

    private ResponseEntity<String> postProject(String key, Long ownerId, String token) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "项目 " + key);
        payload.put("description", "P2 集成测试");
        if (ownerId != null) {
            payload.put("ownerId", ownerId);
        }
        return exchange("/api/v1/projects", HttpMethod.POST, jsonEntity(payload, token));
    }

    private ResponseEntity<String> invite(String token, String key, long userId, String role) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("userId", userId);
        payload.put("role", role);
        return exchange("/api/v1/projects/" + key + "/members", HttpMethod.POST,
                jsonEntity(payload, token));
    }

    private JsonNode myRole(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/my-role",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode())
                .as("my-role %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response);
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

    private static List<String> keys(JsonNode pageList) {
        List<String> result = new ArrayList<>();
        pageList.forEach(node -> result.add(node.path("key").asText()));
        return result;
    }

    private static Set<String> categories(JsonNode states) {
        Set<String> result = new java.util.LinkedHashSet<>();
        states.forEach(node -> result.add(node.path("category").asText()));
        return result;
    }
}
