package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.repository.AiRepository;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * STEADTRACK-105：重试/租约回收入队 SQL 必须清空 started_at，审批恢复入队 SQL 必须保留原 started_at。
 */
class AiRepositoryRetryRequeueTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    @Test
    void markQueuedForRetryResetsStartedAtAndSyncsTargetNodePinColumns() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AiRepository realRepo = new AiRepository(jdbc, new ObjectMapper());
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.update(sqlCaptor.capture(), any(Object[].class))).thenReturn(1);

        int updated = realRepo.markQueuedForRetry(123L, Map.of("attempt", 12), 12,
                OffsetDateTime.now(SHANGHAI).plusSeconds(30));

        assertThat(updated).isEqualTo(1);
        String sql = sqlCaptor.getValue();
        assertThat(sql).contains("started_at = NULL");
        assertThat(sql).contains("target_node_name = ?");
        assertThat(sql).contains("target_node_pin_source = ?");
        assertThat(sql).contains("target_node_pin_expires_at = ?");
        assertThat(sql).contains("status = 'QUEUED'");
        assertThat(sql).contains("attempt = ?");
        assertThat(sql).contains("finished_at = NULL");
        long placeholderCount = sql.chars().filter(ch -> ch == '?').count();
        assertThat(placeholderCount).isEqualTo(10L);
    }

    @Test
    void markQueuedForApprovalKeepsOriginalStartedAtAndSyncsPinColumns() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AiRepository realRepo = new AiRepository(jdbc, new ObjectMapper());
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.update(sqlCaptor.capture(), any(Object[].class))).thenReturn(1);

        int updated = realRepo.markQueuedForApproval(120L,
                Map.of("mergeApproved", true, "targetNode", "win-gemini"), "win-gemini");

        assertThat(updated).isEqualTo(1);
        String sql = sqlCaptor.getValue();
        assertThat(sql).doesNotContain("started_at =");
        assertThat(sql).contains("target_node_name = ?");
        assertThat(sql).contains("target_node_pin_source = ?");
        assertThat(sql).contains("finished_at = NULL");
        long placeholderCount = sql.chars().filter(ch -> ch == '?').count();
        assertThat(placeholderCount).isEqualTo(8L);
    }

    @Test
    void pinReconcilerSqlUsesJsonbExistsInsteadOfBareQuestionMarkOperator() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AiRepository realRepo = new AiRepository(jdbc, new ObjectMapper());
        ArgumentCaptor<String> updateSqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.update(updateSqlCaptor.capture(), any(Object[].class))).thenReturn(1);

        realRepo.releaseQueuedTargetNodePin(145L, "legacy released");
        String updateSql = updateSqlCaptor.getValue();
        assertThat(updateSql).contains("jsonb_exists(payload, 'targetNode')")
                .doesNotContain("payload ? 'targetNode'");
        assertThat(updateSql.chars().filter(ch -> ch == '?').count()).isEqualTo(2L);
    }
}
