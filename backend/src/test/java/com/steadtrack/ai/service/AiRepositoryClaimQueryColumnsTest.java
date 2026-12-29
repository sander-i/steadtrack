package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.repository.AiRepository;
import java.lang.reflect.Field;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * 回归：领取 SQL 必须选取 mapJob 读取的全部列。
 *
 * <p>V27 增加 pin/merge_set 列后，findClaimableJob 仍用旧的手写列清单，导致
 * {@code The column name merge_set_id was not found in this ResultSet}，任务池整体停摆。</p>
 */
class AiRepositoryClaimQueryColumnsTest {

    @Test
    @SuppressWarnings("unchecked")
    void findClaimableJobSelectsAllColumnsRequiredByJobMapper() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AiRepository repository = new AiRepository(jdbc, new ObjectMapper());
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.query(sqlCaptor.capture(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        repository.findClaimableJob(3, "win-gemini");

        Field columnsField = AiRepository.class.getDeclaredField("JOB_COLUMNS");
        columnsField.setAccessible(true);
        String jobColumns = (String) columnsField.get(null);

        String sql = sqlCaptor.getValue();
        assertThat(sql).contains(jobColumns);
        assertThat(sql).contains("FOR UPDATE OF j SKIP LOCKED");
    }
}
