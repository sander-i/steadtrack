package com.steadtrack.stats;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.project.api.StatsProjectPort;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.service.RebuildOutcome;
import com.steadtrack.stats.service.StatsRebuildService;
import com.steadtrack.support.ApiTestSupport;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * P5 统计集成测试公共设施：建项目/状态/受控时间工作项与事件、重建调用。
 */
abstract class StatsTestSupport extends ApiTestSupport {

    protected static final String PASSWORD = "Secret@12345";
    protected static final String KEY_PREFIX = "S";

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final AtomicInteger ITEM_SEQ = new AtomicInteger(200_000);

    @Autowired
    protected StatsProjectPort statsProjectPort;

    @Autowired
    protected StatsRebuildService statsRebuildService;

    private String cachedAdminToken;
    private Long cachedAdminId;

    protected String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    protected long adminId() {
        if (cachedAdminId == null) {
            ResponseEntity<String> me = exchange("/api/v1/me", HttpMethod.GET,
                    emptyEntity(adminToken()));
            assertThat(me.getStatusCode()).as(me.getBody()).isEqualTo(HttpStatus.OK);
            cachedAdminId = body(me).path("data").path("id").asLong();
        }
        return cachedAdminId;
    }

    protected static String nextKey() {
        int n = SEQ.incrementAndGet();
        return KEY_PREFIX + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }

    protected static String uniqueUsername() {
        return "s" + nextKey().toLowerCase(Locale.ROOT);
    }

    protected long createUser(String username) {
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

    protected long createProject(String key) {
        return createProject(key, null);
    }

    protected long createProject(String key, Long ownerId) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "统计项目 " + key);
        if (ownerId != null) {
            payload.put("ownerId", ownerId);
        }
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, adminToken()));
        assertThat(response.getStatusCode())
                .as("create project %s: %s", key, response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    protected JsonNode states(String token, String key) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/states",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    protected static long stateId(JsonNode states, String category) {
        for (JsonNode state : states) {
            if (category.equals(state.path("category").asText())) {
                return state.path("id").asLong();
            }
        }
        throw new AssertionError("未找到 category=" + category + " 的状态: " + states);
    }

    /**
     * 直接写入工作项（受控时间）；返回 item ID。
     */
    protected long insertItem(long projectId, String projectKey, String type, long stateId,
            long reporterId, String createdAt, String deletedAt, LocalDate dueDate) {
        long seq = ITEM_SEQ.incrementAndGet();
        String itemKey = projectKey + "-" + seq;
        String severity = "BUG".equals(type) ? "major" : null;
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO work_item
                    (project_id, seq, item_key, type, title, state_id, severity, reporter_id,
                     due_date, created_at, updated_at, deleted_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz, ?::timestamptz)
                RETURNING id
                """, Long.class, projectId, seq, itemKey, type, "统计项 " + itemKey, stateId,
                severity, reporterId, dueDate, createdAt, createdAt, deletedAt);
        assertThat(id).isNotNull();
        return id;
    }

    /**
     * 写入状态事件（{@code at} 受控；{@code oldStateId=null} 表示初始状态事件）。
     */
    protected long insertStateEvent(long itemId, Long oldStateId, Long newStateId, String at) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO work_item_event (item_id, field, old_value, new_value, actor_id, at)
                VALUES (?, 'state_id', ?, ?, ?, ?::timestamptz)
                RETURNING id
                """, Long.class, itemId,
                oldStateId == null ? null : String.valueOf(oldStateId),
                String.valueOf(newStateId), adminId(), at);
        assertThat(id).isNotNull();
        return id;
    }

    /**
     * 新建一个同类别但不同名称的状态（验证同类别合并）。
     */
    protected long insertState(long projectId, String name, String category, int sort) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO workflow_state (project_id, name, category, sort)
                VALUES (?, ?, ?, ?)
                RETURNING id
                """, Long.class, projectId, name, category, sort);
        assertThat(id).isNotNull();
        return id;
    }

    protected ProjectRef projectRef(String key) {
        ProjectRef ref = statsProjectPort.findByKey(key);
        assertThat(ref).as("project %s", key).isNotNull();
        return ref;
    }

    protected RebuildOutcome rebuild(String projectKey, YearMonth from, YearMonth to) {
        return statsRebuildService.rebuildProject(projectRef(projectKey), from, to);
    }

    protected JsonNode getData(String token, String url) {
        ResponseEntity<String> response = exchange(url, HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(url + " -> " + response.getBody())
                .isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    /**
     * 区间行（按 entered_at 升序）。
     */
    protected List<IntervalRow> intervals(long projectId) {
        return jdbcTemplate.query("""
                SELECT item_id, item_type, category, entered_at, left_at, duration_seconds,
                       is_reopen
                  FROM fact_state_interval
                 WHERE project_id = ?
                 ORDER BY item_id, entered_at, id
                """, (rs, i) -> new IntervalRow(
                rs.getLong("item_id"),
                rs.getString("item_type"),
                rs.getString("category"),
                rs.getObject("entered_at", OffsetDateTime.class),
                rs.getObject("left_at", OffsetDateTime.class),
                rs.getObject("duration_seconds", Long.class),
                rs.getBoolean("is_reopen")), projectId);
    }

    protected record IntervalRow(long itemId, String itemType, String category,
            OffsetDateTime enteredAt, OffsetDateTime leftAt, Long durationSeconds,
            boolean reopen) {
    }
}