package com.steadtrack.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 迁移冒烟测试：空库启动后 Flyway 应用全部迁移，健康检查可用。
 *
 * <p>覆盖 V1–V6 + V8–V12 + V15–V35 共 32 条迁移：V7 保留给「事件分区预案」（架构设计 §8.5），
 * V13–V14 为历史保留缺号。Flyway 允许版本号不连续，因此这里显式列出全部 32 条期望版本，
 * 不用 {@code hasSize} 掩盖缺号。</p>
 */
class MigrationSmokeIT extends PostgresTestBase {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void healthEndpointIsUp() {
        ResponseEntity<String> response =
                restTemplate.getForEntity("/actuator/health", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

    @Test
    void flywayAppliedAllMigrationsSuccessfully() {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select version, success from flyway_schema_history "
                        + "where version is not null order by installed_rank");

        assertThat(history).hasSize(32);
        assertThat(history).allSatisfy(row -> assertThat(row.get("success")).isEqualTo(true));
        // V7、V13–V14 为保留跳号；显式列出 V1~V6, V8~V12, V15~V35 共 32 条迁移以固定版本序列。
        assertThat(history).extracting(row -> row.get("version"))
                .containsExactly("1", "2", "3", "4", "5", "6",
                        "8", "9", "10", "11", "12",
                        "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "25",
                        "26", "27", "28", "29", "30", "31", "32", "33", "34", "35");
    }
}