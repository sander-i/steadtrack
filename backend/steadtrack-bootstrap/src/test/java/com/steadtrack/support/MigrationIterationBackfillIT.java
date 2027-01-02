package com.steadtrack.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * V33 迁移回填与约束测试：独立 schema 先迁移到 V32，写入旧数据，再迁移到 V33 验证回填。
 */
class MigrationIterationBackfillIT extends PostgresTestBase {

    private static final String SCHEMA = "v33_backfill";
    private static final String HASH =
            "$2a$10$JirQAzj0liXHg7K7U6Rob.sx3GSgNGu3VMa4439dAxI1/wj.9oJe.";

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(dataSource)
                .schemas(SCHEMA)
                .defaultSchema(SCHEMA)
                .locations("classpath:db/migration")
                .placeholders(Map.of("admin_password_hash", HASH))
                .target(target)
                .load();
    }

    @Test
    void v33BackfillsStagesLinksStageSettingsAndEnforcesConstraints() {
        jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        flyway("32").migrate();

        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".app_user "
                + "(username, username_lower, password_hash, display_name) VALUES (?,?,?,?)",
                "miguser", "miguser", HASH, "Mig User");
        Long userId = jdbcTemplate.queryForObject(
                "SELECT id FROM " + SCHEMA + ".app_user WHERE username = 'miguser'", Long.class);
        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".project (key, name, owner_id) "
                + "VALUES ('MIGT', 'Mig Project', ?)", userId);
        Long projectId = jdbcTemplate.queryForObject(
                "SELECT id FROM " + SCHEMA + ".project WHERE key = 'MIGT'", Long.class);
        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".workflow_state "
                + "(project_id, name, category) VALUES (?, 'Todo', 'todo')", projectId);
        Long stateId = jdbcTemplate.queryForObject("SELECT id FROM " + SCHEMA
                + ".workflow_state WHERE project_id = ?", Long.class, projectId);

        List<Long> iterationIds = new java.util.ArrayList<>();
        for (String[] pair : new String[][] {
                {"PLANNED_IT", "PLANNED"}, {"ACTIVE_IT", "ACTIVE"}, {"COMPLETED_IT", "COMPLETED"}}) {
            jdbcTemplate.update("INSERT INTO " + SCHEMA + ".iteration (project_id, name, status) "
                    + "VALUES (?, ?, ?)", projectId, pair[0], pair[1]);
            iterationIds.add(jdbcTemplate.queryForObject("SELECT id FROM " + SCHEMA
                    + ".iteration WHERE project_id = ? AND name = ?", Long.class,
                    projectId, pair[0]));
        }
        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".work_item "
                + "(project_id, seq, item_key, type, title, state_id, reporter_id, iteration_id) "
                + "VALUES (?, 1, 'MIGT-1', 'TASK', 'one', ?, ?, ?)",
                projectId, stateId, userId, iterationIds.get(0));
        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".work_item "
                + "(project_id, seq, item_key, type, title, state_id, reporter_id, iteration_id) "
                + "VALUES (?, 2, 'MIGT-2', 'TASK', 'two', ?, ?, ?)",
                projectId, stateId, userId, iterationIds.get(1));
        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".work_item "
                + "(project_id, seq, item_key, type, title, state_id, reporter_id) "
                + "VALUES (?, 3, 'MIGT-3', 'TASK', 'three', ?, ?)", projectId, stateId, userId);

        flyway("33").migrate();

        Map<String, String> statuses = new java.util.HashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "SELECT name, status, base_branch, base_sha FROM " + SCHEMA + ".iteration")) {
            statuses.put((String) row.get("name"), (String) row.get("status"));
            assertThat(row.get("base_branch")).isNull();
            assertThat(row.get("base_sha")).isNull();
        }
        assertThat(statuses).containsEntry("PLANNED_IT", "DEV")
                .containsEntry("ACTIVE_IT", "DEV")
                .containsEntry("COMPLETED_IT", "RELEASED");

        Integer linked = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + SCHEMA + ".iteration_work_item", Integer.class);
        assertThat(linked).isEqualTo(2);
        Integer stageRows = jdbcTemplate.queryForObject("SELECT count(*) FROM " + SCHEMA
                + ".project_iteration_stage_setting WHERE project_id = ? AND enabled = true",
                Integer.class, projectId);
        assertThat(stageRows).isEqualTo(7);

        // 旧单 ACTIVE 唯一索引已移除，可同时存在多个同阶段迭代
        Integer activeIndex = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = ? "
                        + "AND indexname = 'uk_iteration_one_active'", Integer.class, SCHEMA);
        assertThat(activeIndex).isZero();
        jdbcTemplate.update("INSERT INTO " + SCHEMA + ".iteration (project_id, name, status) "
                + "VALUES (?, 'SECOND_DEV', 'DEV')", projectId);

        // 旧状态值被 CHECK 拒绝
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE " + SCHEMA
                + ".iteration SET status = 'ACTIVE' WHERE name = 'PLANNED_IT'"))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 关联表唯一约束：重复挂载被拒绝
        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO " + SCHEMA
                + ".iteration_work_item (project_id, iteration_id, work_item_id) VALUES (?,?,?)",
                projectId, iterationIds.get(0), 1L))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 阶段设置 CHECK 拒绝未知阶段
        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO " + SCHEMA
                + ".project_iteration_stage_setting (project_id, stage_code) VALUES (?, 'UNKNOWN')",
                projectId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // work_item.iteration_id 列保留（标废弃）
        Integer legacyColumn = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = ? "
                        + "AND table_name = 'work_item' AND column_name = 'iteration_id'",
                Integer.class, SCHEMA);
        assertThat(legacyColumn).isEqualTo(1);
    }
}
