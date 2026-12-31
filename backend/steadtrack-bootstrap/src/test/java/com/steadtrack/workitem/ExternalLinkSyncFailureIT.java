package com.steadtrack.workitem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import com.steadtrack.workitem.service.ExternalLinkSyncService;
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
 * 外链同步失败隔离集成测试（STEADTRACK-33）：同步抛异常时创建、修改描述、恢复工作项
 * 仍必须成功保存，且不产生半成品自动外链。
 */
class ExternalLinkSyncFailureIT extends ApiTestSupport {

    /** 与其它 IT 的 key 前缀区分。 */
    private static final AtomicInteger SEQ = new AtomicInteger();

    @MockitoBean
    private ExternalLinkSyncService syncService;

    @Test
    void syncFailureDoesNotBlockCreatePatchOrRestore() {
        String token = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        String key = nextKey();
        createProject(token, key);

        when(syncService.syncFromDescription(anyLong(), nullable(String.class), anyLong()))
                .thenThrow(new IllegalStateException("docmost sync failed: token=should-not-leak"));

        Map<String, Object> createPayload = new HashMap<>();
        createPayload.put("type", "TASK");
        createPayload.put("title", "同步失败仍保存");
        createPayload.put("description", "初始描述，无外链语法");
        ResponseEntity<String> createdResponse = exchange(
                "/api/v1/projects/" + key + "/work-items", HttpMethod.POST,
                itemEntity(createPayload, token, null));
        assertThat(createdResponse.getStatusCode()).as(createdResponse.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(createdResponse.getBody()).doesNotContain("should-not-leak");
        JsonNode created = body(createdResponse).path("data");
        String itemKey = created.path("itemKey").asText();
        long version = created.path("version").asLong();
        long itemId = jdbcTemplate.queryForObject(
                "SELECT id FROM work_item WHERE item_key = ?", Long.class, itemKey);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT description FROM work_item WHERE id = ?", String.class, itemId))
                .isEqualTo("初始描述，无外链语法");
        assertNoLinks(itemId);
        verify(syncService, times(1)).syncFromDescription(itemId, "初始描述，无外链语法",
                body(createdResponse).path("data").path("reporterId").asLong());

        // 只改标题不触发描述同步
        ResponseEntity<String> titlePatch = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.PATCH, itemEntity(Map.of("title", "只改标题"), token,
                        etag(version)));
        assertThat(titlePatch.getStatusCode()).as(titlePatch.getBody())
                .isEqualTo(HttpStatus.OK);
        version = body(titlePatch).path("data").path("version").asLong();
        verify(syncService, times(1)).syncFromDescription(anyLong(), nullable(String.class),
                anyLong());

        // 描述变化触发同步，异常被吞掉，工作项仍保存成功
        ResponseEntity<String> descPatch = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.PATCH, itemEntity(Map.of("description", "更新后的描述，仍无外链"),
                        token, etag(version)));
        assertThat(descPatch.getStatusCode()).as(descPatch.getBody())
                .isEqualTo(HttpStatus.OK);
        version = body(descPatch).path("data").path("version").asLong();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT description FROM work_item WHERE id = ?", String.class, itemId))
                .isEqualTo("更新后的描述，仍无外链");
        assertNoLinks(itemId);
        verify(syncService, times(1)).syncFromDescription(itemId, "更新后的描述，仍无外链",
                body(descPatch).path("data").path("reporterId").asLong());

        // 删除后恢复：恢复仍成功且同步失败不影响恢复
        ResponseEntity<String> deleted = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.DELETE, emptyEntity(token));
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        // PATCH 与恢复同步参数相同，单独统计恢复请求产生的调用。
        clearInvocations(syncService);
        ResponseEntity<String> restored = exchange("/api/v1/work-items/" + itemKey + "/restore",
                HttpMethod.POST, emptyEntity(token));
        assertThat(restored.getStatusCode()).as(restored.getBody())
                .isEqualTo(HttpStatus.OK);
        Long active = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_item WHERE id = ? AND deleted_at IS NULL",
                Long.class, itemId);
        assertThat(active).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT description FROM work_item WHERE id = ?", String.class, itemId))
                .isEqualTo("更新后的描述，仍无外链");
        assertNoLinks(itemId);
        verify(syncService, times(2)).syncFromDescription(itemId, "更新后的描述，仍无外链",
                body(restored).path("data").path("reporterId").asLong());
    }

    private void assertNoLinks(long itemId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_link WHERE item_id = ?", Long.class, itemId);
        assertThat(count).isZero();
    }

    private void createProject(String token, String key) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "同步失败测试 " + key);
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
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

    private static String etag(long version) {
        return "\"" + version + "\"";
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "F" + letter(n / 676 % 26) + letter(n / 26 % 26) + letter(n % 26);
    }

    private static char letter(int index) {
        return (char) ('A' + index);
    }
}
