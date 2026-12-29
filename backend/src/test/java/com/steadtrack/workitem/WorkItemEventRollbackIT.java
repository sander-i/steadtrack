package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import com.steadtrack.workitem.service.WorkItemEventService;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 事务回滚验证：事件写入失败时，{@code work_item} 的更新必须整体回滚
 * （阶段计划 §6.5「事件与状态同事务回滚」）。
 */
class WorkItemEventRollbackIT extends ApiTestSupport {

    /** 与其它 IT 的 key 前缀区分。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    @MockitoBean
    private WorkItemEventService workItemEventService;

    @Test
    void patchRollsBackWhenEventWriteFails() {
        String token = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        String key = nextKey();

        JsonNode project = createProject(token, key);
        long projectId = project.path("id").asLong();
        long reporterId = project.path("ownerId").asLong();
        Long stateId = jdbcTemplate.queryForObject("""
                SELECT id FROM workflow_state
                 WHERE project_id = ? AND category = 'todo' AND active = true
                 ORDER BY sort, id LIMIT 1
                """, Long.class, projectId);
        assertThat(stateId).isNotNull();

        Long itemId = jdbcTemplate.queryForObject("""
                INSERT INTO work_item (project_id, seq, item_key, type, title, state_id, reporter_id)
                VALUES (?, 1, ?, 'TASK', '回滚前', ?, ?)
                RETURNING id
                """, Long.class, projectId, key + "-1", stateId, reporterId);
        assertThat(itemId).isNotNull();

        doThrow(new IllegalStateException("event write failed"))
                .when(workItemEventService)
                .append(anyLong(), anyString(), any(), any(), anyLong());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("If-Match", "\"0\"");
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + key + "-1",
                HttpMethod.PATCH, new HttpEntity<>("{\"title\":\"回滚后\"}", headers));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(body(response).path("code").asInt()).isEqualTo(1000);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT title, version FROM work_item WHERE id = ?", itemId);
        assertThat(row.get("title")).isEqualTo("回滚前");
        assertThat(((Number) row.get("version")).longValue()).isZero();
    }

    private JsonNode createProject(String token, String key) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "回滚测试 " + key);
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "R" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }
}