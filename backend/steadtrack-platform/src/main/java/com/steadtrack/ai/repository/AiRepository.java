// SPDX-License-Identifier: MIT
package com.steadtrack.ai.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.ConfigSource;
import com.steadtrack.ai.domain.AiModels.ExecutorEnrollCode;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.ItemOverride;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckCheck;
import com.steadtrack.ai.domain.AiModels.PrecheckOutcome;
import com.steadtrack.ai.domain.AiModels.PrecheckResult;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfig;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.ProjectWorkspace;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.StageOverride;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TargetNodePinSource;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * AI 自动化数据访问（PostgreSQL）。
 *
 * <p>队列与配置均直接落库；JSONB 字段使用 Jackson 序列化，队列领取/回收使用
 * {@code FOR UPDATE SKIP LOCKED} 与 {@code FOR UPDATE} 行锁。所有时间按数据库时钟
 * （Asia/Shanghai 由连接参数/全局 Jackson 控制）。</p>
 */
@Repository
public class AiRepository {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<PrecheckCheck>> CHECKS_TYPE =
            new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE =
            new TypeReference<>() {};
    private static final String CODING_SHA_EXPR =
            "COALESCE(NULLIF(TRIM(result->>'commitSha'), ''), "
                    + "NULLIF(TRIM(result->>'headSha'), ''), "
                    + "NULLIF(TRIM(result->>'commit'), ''))";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AiRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // JSON 工具
    // ------------------------------------------------------------------

    public String toJson(Object value) {
        if (value == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("AI JSON 序列化失败", ex);
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> map = objectMapper.readValue(json, MAP_TYPE);
            return map == null ? new LinkedHashMap<>() : map;
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private Map<String, String> readStringMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, String> map = objectMapper.readValue(json, STRING_MAP_TYPE);
            return map == null ? new LinkedHashMap<>() : map;
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private List<PrecheckCheck> readChecks(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<PrecheckCheck> list = objectMapper.readValue(json, CHECKS_TYPE);
            return list == null ? List.of() : list;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static OffsetDateTime offset(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.withOffsetSameInstant(ZoneOffset.ofHours(8));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static Boolean nullableBoolean(ResultSet rs, String column) throws SQLException {
        boolean value = rs.getBoolean(column);
        return rs.wasNull() ? null : value;
    }

    // ------------------------------------------------------------------
    // 全局配置（单行，id=1）
    // ------------------------------------------------------------------

    public GlobalConfig findGlobalConfig() {
        List<GlobalConfig> list = jdbc.query(
                "SELECT * FROM ai_global_config WHERE id = 1",
                (rs, n) -> mapGlobalConfig(rs));
        return list.stream().findFirst().orElseGet(GlobalConfig::defaults);
    }

    private GlobalConfig mapGlobalConfig(ResultSet rs) throws SQLException {
        String cronExpression = rs.getString("cron_expression");
        Stage defaultStage = Stage.parse(rs.getString("default_stage"));
        if (defaultStage == Stage.RELEASE) {
            defaultStage = null;
        }
        String defaultCategory = rs.getString("default_change_category");
        return new GlobalConfig(
                rs.getLong("id"),
                parseStages(rs.getString("stages"), ProjectConfig.DEFAULT_STAGES),
                rs.getBoolean("auto_advance"),
                rs.getBoolean("release_require_approval"),
                rs.getInt("max_concurrency"),
                rs.getInt("stage_timeout_seconds"),
                rs.getInt("max_retries"),
                PrecheckRules.fromMap(readMap(rs.getString("precheck_rules"))),
                rs.getBoolean("cron_enabled"),
                cronExpression == null || cronExpression.isBlank()
                        ? AiModels.DEFAULT_CRON_EXPRESSION : cronExpression,
                defaultStage == null ? AiModels.DEFAULT_STAGE : defaultStage,
                defaultCategory == null || defaultCategory.isBlank()
                        ? AiModels.DEFAULT_CHANGE_CATEGORY : defaultCategory,
                rs.getLong("version"),
                nullableLong(rs, "updated_by"),
                offset(rs, "updated_at"),
                new RuntimeConfig(
                        nullableInt(rs, "runtime_lease_seconds"),
                        nullableInt(rs, "runtime_heartbeat_interval_seconds"),
                        nullableInt(rs, "runtime_executor_heartbeat_timeout_seconds"),
                        nullableLong(rs, "runtime_poll_interval_ms"),
                        nullableInt(rs, "runtime_max_global_concurrency"),
                        nullableBoolean(rs, "runtime_schedule_enabled"),
                        nullableLong(rs, "runtime_schedule_tick_ms"),
                        nullableInt(rs, "runtime_schedule_max_slots_per_project"),
                        rs.getString("executor_mode")));
    }

    /** 按版本更新单行全局配置；返回是否成功。 */
    public boolean updateGlobalConfig(GlobalConfig config, long expectedVersion) {
        String stagesJson = toJson(config.stages().stream().map(Enum::name).toList());
        String rulesJson = toJson(config.precheckRules().toMap());
        RuntimeConfig runtime = config.runtimeConfig() == null
                ? RuntimeConfig.empty() : config.runtimeConfig();
        int updated = jdbc.update(
                "UPDATE ai_global_config SET stages = ?::jsonb, auto_advance = ?, "
                        + "release_require_approval = ?, max_concurrency = ?, "
                        + "stage_timeout_seconds = ?, max_retries = ?, precheck_rules = ?::jsonb, "
                        + "cron_enabled = ?, cron_expression = ?, default_stage = ?, "
                        + "default_change_category = ?, "
                        + "runtime_lease_seconds = ?::integer, "
                        + "runtime_heartbeat_interval_seconds = ?::integer, "
                        + "runtime_executor_heartbeat_timeout_seconds = ?::integer, "
                        + "runtime_poll_interval_ms = ?::bigint, "
                        + "runtime_max_global_concurrency = ?::integer, "
                        + "runtime_schedule_enabled = ?::boolean, "
                        + "runtime_schedule_tick_ms = ?::bigint, "
                        + "runtime_schedule_max_slots_per_project = ?::integer, "
                        + "executor_mode = ?::varchar, "
                        + "version = version + 1, updated_by = ?, "
                        + "updated_at = now() WHERE id = 1 AND version = ?",
                stagesJson, config.autoAdvance(), config.releaseRequireApproval(),
                config.maxConcurrency(), config.stageTimeoutSeconds(), config.maxRetries(),
                rulesJson, config.cronEnabled(), config.cronExpression(),
                config.defaultStage().name(), config.defaultChangeCategory(),
                runtime.leaseSeconds(), runtime.heartbeatIntervalSeconds(),
                runtime.executorHeartbeatTimeoutSeconds(), runtime.pollIntervalMs(),
                runtime.maxGlobalConcurrency(), runtime.scheduleEnabled(),
                runtime.scheduleTickMs(), runtime.scheduleMaxSlotsPerProject(),
                runtime.executorMode(), config.updatedBy(), expectedVersion);
        return updated == 1;
    }

    // ------------------------------------------------------------------
    // 项目配置
    // ------------------------------------------------------------------

    public Optional<ProjectConfig> findProjectConfig(long projectId) {
        List<ProjectConfig> list = jdbc.query(
                "SELECT * FROM ai_project_config WHERE project_id = ?",
                (rs, n) -> mapProjectConfig(rs), projectId);
        return list.stream().findFirst();
    }

    private List<Stage> parseStages(String stagesJson, List<Stage> fallback) {
        if (stagesJson == null || stagesJson.isBlank()) {
            return fallback;
        }
        List<Stage> stages = new ArrayList<>();
        try {
            List<String> raw = objectMapper.readValue(stagesJson, new TypeReference<>() {});
            if (raw != null) {
                for (String value : raw) {
                    Stage stage = Stage.parse(value);
                    if (stage != null && stage != Stage.RELEASE && !stages.contains(stage)) {
                        stages.add(stage);
                    }
                }
            }
        } catch (Exception ignored) {
            // 数据库 CHECK 约束保证数组合法；解析异常时回退默认阶段。
            return fallback;
        }
        return stages.isEmpty() ? fallback : stages;
    }

    private ProjectConfig mapProjectConfig(ResultSet rs) throws SQLException {
        List<Stage> stages = parseStages(rs.getString("stages"), ProjectConfig.DEFAULT_STAGES);
        PrecheckRules rules = PrecheckRules.fromMap(readMap(rs.getString("precheck_rules")));
        ProjectConfigMode mode = ProjectConfigMode.parse(rs.getString("config_mode"));
        String cronExpression = rs.getString("cron_expression");
        Stage defaultStage = Stage.parse(rs.getString("default_stage"));
        if (defaultStage == Stage.RELEASE) {
            defaultStage = null;
        }
        String defaultCategory = rs.getString("default_change_category");
        return new ProjectConfig(
                rs.getLong("project_id"),
                rs.getBoolean("enabled"),
                stages,
                rs.getBoolean("auto_advance"),
                rs.getBoolean("release_require_approval"),
                rs.getInt("max_concurrency"),
                rs.getInt("stage_timeout_seconds"),
                rs.getInt("max_retries"),
                rules,
                rs.getLong("version"),
                nullableLong(rs, "updated_by"),
                offset(rs, "updated_at"),
                mode == null ? ProjectConfigMode.CUSTOM : mode,
                rs.getBoolean("cron_enabled"),
                cronExpression == null || cronExpression.isBlank()
                        ? AiModels.DEFAULT_CRON_EXPRESSION : cronExpression,
                defaultStage == null ? AiModels.DEFAULT_STAGE : defaultStage,
                defaultCategory == null || defaultCategory.isBlank()
                        ? AiModels.DEFAULT_CHANGE_CATEGORY : defaultCategory);
    }

    /**
     * 插入或按版本更新项目配置。
     *
     * <p>{@code expectedVersion=0} 时先尝试更新 version=0 的已存在行（兼容 V16 迁移行），
     * 否则再插入；这样旧客户端首次保存已迁移项目也能成功。</p>
     */
    public boolean upsertProjectConfig(ProjectConfig config, long expectedVersion) {
        String stagesJson = toJson(config.stages().stream().map(Enum::name).toList());
        String rulesJson = toJson(config.precheckRules().toMap());
        if (expectedVersion == 0) {
            if (updateProjectConfigRow(config, stagesJson, rulesJson, 0L) == 1) {
                return true;
            }
            int inserted = jdbc.update(
                    "INSERT INTO ai_project_config(project_id, enabled, config_mode, stages, "
                            + "auto_advance, release_require_approval, max_concurrency, "
                            + "stage_timeout_seconds, max_retries, precheck_rules, cron_enabled, "
                            + "cron_expression, default_stage, default_change_category, version, "
                            + "updated_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, "
                            + "1, ?, now(), now()) ON CONFLICT (project_id) DO NOTHING",
                    config.projectId(), config.enabled(), config.configMode().name(), stagesJson,
                    config.autoAdvance(), config.releaseRequireApproval(),
                    config.maxConcurrency(), config.stageTimeoutSeconds(), config.maxRetries(),
                    rulesJson, config.cronEnabled(), config.cronExpression(),
                    config.defaultStage().name(), config.defaultChangeCategory(),
                    config.updatedBy());
            return inserted == 1;
        }
        return updateProjectConfigRow(config, stagesJson, rulesJson, expectedVersion) == 1;
    }

    private int updateProjectConfigRow(ProjectConfig config, String stagesJson,
            String rulesJson, long expectedVersion) {
        return jdbc.update(
                "UPDATE ai_project_config SET enabled = ?, config_mode = ?, stages = ?::jsonb, "
                        + "auto_advance = ?, release_require_approval = ?, max_concurrency = ?, "
                        + "stage_timeout_seconds = ?, max_retries = ?, precheck_rules = ?::jsonb, "
                        + "cron_enabled = ?, cron_expression = ?, default_stage = ?, "
                        + "default_change_category = ?, version = version + 1, updated_by = ?, "
                        + "updated_at = now() WHERE project_id = ? AND version = ?",
                config.enabled(), config.configMode().name(), stagesJson, config.autoAdvance(),
                config.releaseRequireApproval(), config.maxConcurrency(),
                config.stageTimeoutSeconds(), config.maxRetries(), rulesJson,
                config.cronEnabled(), config.cronExpression(), config.defaultStage().name(),
                config.defaultChangeCategory(), config.updatedBy(), config.projectId(),
                expectedVersion);
    }

    /** 全局配置页：当前用户可见项目及其已保存配置（无行返回 null config）。 */
    public List<ProjectConfigRow> listProjectConfigRows(boolean admin, long userId) {
        String sql = "SELECT p.id AS project_row_id, p.key AS project_key, p.name AS project_name, "
                + "c.project_id, c.enabled, c.stages, c.auto_advance, c.release_require_approval, "
                + "c.max_concurrency, c.stage_timeout_seconds, c.max_retries, c.precheck_rules, "
                + "c.version, c.updated_by, c.updated_at, c.config_mode, c.cron_enabled, "
                + "c.cron_expression, c.default_stage, c.default_change_category, "
                + "u.display_name AS updated_by_name "
                + "FROM project p "
                + "LEFT JOIN ai_project_config c ON c.project_id = p.id "
                + "LEFT JOIN app_user u ON u.id = c.updated_by "
                + "WHERE p.deleted_at IS NULL "
                + "AND (? OR EXISTS (SELECT 1 FROM project_member pm "
                + "    WHERE pm.project_id = p.id AND pm.user_id = ?)) "
                + "ORDER BY p.key";
        return jdbc.query(sql, (rs, n) -> {
            ProjectConfig config = rs.getObject("project_id") == null
                    ? null : mapProjectConfig(rs);
            return new ProjectConfigRow(
                    rs.getLong("project_row_id"),
                    rs.getString("project_key"),
                    rs.getString("project_name"),
                    config,
                    rs.getString("updated_by_name"));
        }, admin, userId);
    }

    // ------------------------------------------------------------------
    // 项目工作区（STEADTRACK-38）
    // ------------------------------------------------------------------

    public Optional<ProjectWorkspace> findProjectWorkspace(long projectId) {
        return jdbc.query(
                        "SELECT * FROM project_workspace WHERE project_id = ?",
                        (rs, n) -> mapProjectWorkspace(rs), projectId)
                .stream().findFirst();
    }

    private ProjectWorkspace mapProjectWorkspace(ResultSet rs) throws SQLException {
        return new ProjectWorkspace(
                rs.getLong("id"),
                rs.getLong("project_id"),
                rs.getString("name"),
                rs.getString("workspace_path"),
                rs.getString("repository_url"),
                rs.getString("gitlab_project_id"),
                rs.getString("default_branch"),
                rs.getString("preview_url_template"),
                rs.getLong("version"),
                nullableLong(rs, "updated_by"),
                offset(rs, "updated_at"));
    }

    /**
     * 插入或按版本更新项目工作区；{@code expectedVersion=0} 时兼容已存在 version=0 的行。
     */
    public boolean upsertProjectWorkspace(ProjectWorkspace workspace, long expectedVersion) {
        if (expectedVersion == 0) {
            if (updateProjectWorkspaceRow(workspace, 0L) == 1) {
                return true;
            }
            int inserted = jdbc.update(
                    "INSERT INTO project_workspace(project_id, name, workspace_path, "
                            + "repository_url, gitlab_project_id, default_branch, "
                            + "preview_url_template, version, updated_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, now(), now()) "
                            + "ON CONFLICT (project_id) DO NOTHING",
                    workspace.projectId(), workspace.name(), workspace.workspacePath(),
                    workspace.repositoryUrl(), workspace.gitlabProjectId(),
                    workspace.defaultBranch(), workspace.previewUrlTemplate(),
                    workspace.updatedBy());
            return inserted == 1;
        }
        return updateProjectWorkspaceRow(workspace, expectedVersion) == 1;
    }

    private int updateProjectWorkspaceRow(ProjectWorkspace workspace, long expectedVersion) {
        return jdbc.update(
                "UPDATE project_workspace SET name = ?, workspace_path = ?, repository_url = ?, "
                        + "gitlab_project_id = ?, default_branch = ?, preview_url_template = ?, "
                        + "version = version + 1, updated_by = ?, updated_at = now() "
                        + "WHERE project_id = ? AND version = ?",
                workspace.name(), workspace.workspacePath(), workspace.repositoryUrl(),
                workspace.gitlabProjectId(), workspace.defaultBranch(),
                workspace.previewUrlTemplate(), workspace.updatedBy(), workspace.projectId(),
                expectedVersion);
    }

    /** 全局配置页：所有未删除项目及其工作区（无记录 workspace 为 null）。 */
    public List<ProjectWorkspaceRow> listProjectWorkspaceRows() {
        String sql = "SELECT p.id AS ws_project_row_id, p.key AS ws_project_key, "
                + "p.name AS ws_project_name, w.id AS ws_id, w.project_id AS ws_project_id, "
                + "w.name AS ws_name, w.workspace_path, w.repository_url, w.gitlab_project_id, "
                + "w.default_branch, w.preview_url_template, w.version AS ws_version, "
                + "w.updated_by AS ws_updated_by, w.updated_at AS ws_updated_at, "
                + "u.display_name AS ws_updated_by_name "
                + "FROM project p "
                + "LEFT JOIN project_workspace w ON w.project_id = p.id "
                + "LEFT JOIN app_user u ON u.id = w.updated_by "
                + "WHERE p.deleted_at IS NULL ORDER BY p.key";
        return jdbc.query(sql, (rs, n) -> {
            Long workspaceProjectId = nullableLong(rs, "ws_project_id");
            ProjectWorkspace workspace = workspaceProjectId == null
                    ? null
                    : new ProjectWorkspace(
                            rs.getLong("ws_id"),
                            workspaceProjectId,
                            rs.getString("ws_name"),
                            rs.getString("workspace_path"),
                            rs.getString("repository_url"),
                            rs.getString("gitlab_project_id"),
                            rs.getString("default_branch"),
                            rs.getString("preview_url_template"),
                            rs.getLong("ws_version"),
                            nullableLong(rs, "ws_updated_by"),
                            offset(rs, "ws_updated_at"));
            return new ProjectWorkspaceRow(
                    rs.getLong("ws_project_row_id"),
                    rs.getString("ws_project_key"),
                    rs.getString("ws_project_name"),
                    workspace,
                    rs.getString("ws_updated_by_name"));
        });
    }

    // ------------------------------------------------------------------
    // 需求级覆盖
    // ------------------------------------------------------------------

    public Optional<ItemOverride> findItemOverride(long itemId) {
        List<ItemOverride> list = jdbc.query(
                "SELECT * FROM ai_item_config WHERE item_id = ?",
                (rs, n) -> mapItemOverride(rs), itemId);
        return list.stream().findFirst();
    }

    private ItemOverride mapItemOverride(ResultSet rs) throws SQLException {
        Boolean enabled = (Boolean) rs.getObject("enabled");
        Map<String, StageOverride> stages = new LinkedHashMap<>();
        String stagesJson = rs.getString("stages");
        if (stagesJson != null && !stagesJson.isBlank()) {
            for (Map.Entry<String, String> entry : readStringMap(stagesJson).entrySet()) {
                stages.put(entry.getKey(), StageOverride.parse(entry.getValue()));
            }
        }
        return new ItemOverride(
                rs.getLong("item_id"),
                rs.getLong("project_id"),
                enabled,
                stages,
                rs.getString("reason"),
                rs.getLong("version"),
                nullableLong(rs, "updated_by"),
                offset(rs, "updated_at"),
                rs.getBoolean("bug_safe_confirmed"));
    }

    /** 插入或按版本更新需求级覆盖；expectedVersion=0 时兼容已存在 version=0 的迁移行。 */
    public boolean upsertItemOverride(ItemOverride override, long expectedVersion) {
        String stagesJson = toJson(override.stages() == null ? Map.of() : override.stages());
        if (expectedVersion == 0) {
            if (updateItemOverrideRow(override, stagesJson, 0L) == 1) {
                return true;
            }
            int inserted = jdbc.update(
                    "INSERT INTO ai_item_config(item_id, project_id, enabled, stages, reason, "
                            + "bug_safe_confirmed, version, updated_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?::jsonb, ?, ?, 1, ?, now(), now()) "
                            + "ON CONFLICT (item_id) DO NOTHING",
                    override.itemId(), override.projectId(), override.enabled(), stagesJson,
                    override.reason(), override.bugSafeConfirmed(), override.updatedBy());
            return inserted == 1;
        }
        return updateItemOverrideRow(override, stagesJson, expectedVersion) == 1;
    }

    private int updateItemOverrideRow(ItemOverride override, String stagesJson,
            long expectedVersion) {
        return jdbc.update(
                "UPDATE ai_item_config SET enabled = ?, stages = ?::jsonb, reason = ?, "
                        + "bug_safe_confirmed = ?, version = version + 1, updated_by = ?, "
                        + "updated_at = now() WHERE item_id = ? AND version = ?",
                override.enabled(), stagesJson, override.reason(), override.bugSafeConfirmed(),
                override.updatedBy(), override.itemId(), expectedVersion);
    }

    // ------------------------------------------------------------------
    // 预检记录
    // ------------------------------------------------------------------

    public long insertPrecheck(long itemId, long projectId, PrecheckResult result,
            String ruleVersion, List<PrecheckCheck> checks, Map<String, Object> snapshot,
            long createdBy) {
        Long id = jdbc.queryForObject(
                "INSERT INTO ai_precheck_record(item_id, project_id, result, rule_version, checks, "
                        + "input_snapshot, created_by, created_at) "
                        + "VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, now()) RETURNING id",
                Long.class, itemId, projectId, result.name(), ruleVersion, toJson(checks),
                toJson(snapshot), createdBy);
        return id == null ? 0L : id;
    }

    public Optional<PrecheckOutcome> findLatestPrecheck(long itemId) {
        List<PrecheckOutcome> list = jdbc.query(
                "SELECT * FROM ai_precheck_record WHERE item_id = ? "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1",
                (rs, n) -> mapPrecheck(rs), itemId);
        return list.stream().findFirst();
    }

    private PrecheckOutcome mapPrecheck(ResultSet rs) throws SQLException {
        return new PrecheckOutcome(
                rs.getLong("id"),
                PrecheckResult.valueOf(rs.getString("result")),
                readChecks(rs.getString("checks")),
                rs.getString("rule_version"),
                readMap(rs.getString("input_snapshot")),
                (String) readMap(rs.getString("input_snapshot")).get("stage"),
                (String) readMap(rs.getString("input_snapshot")).get("changeCategory"),
                (Boolean) readMap(rs.getString("input_snapshot")).get("bugSafeConfirmed"),
                offset(rs, "created_at"));
    }

    // ------------------------------------------------------------------
    // 任务
    // ------------------------------------------------------------------

    private Job mapJob(ResultSet rs) throws SQLException {
        String stageRaw = rs.getString("stage");
        return new Job(
                rs.getLong("id"),
                rs.getLong("project_id"),
                rs.getLong("item_id"),
                Stage.parse(stageRaw),
                JobStatus.valueOf(rs.getString("status")),
                rs.getInt("attempt"),
                rs.getString("idempotency_key"),
                readMap(rs.getString("payload")),
                readMap(rs.getString("result")),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getString("lease_owner"),
                offset(rs, "lease_expires_at"),
                offset(rs, "heartbeat_at"),
                offset(rs, "next_attempt_at"),
                rs.getBoolean("cancel_requested"),
                rs.getString("cancellation_reason"),
                offset(rs, "started_at"),
                offset(rs, "finished_at"),
                rs.getLong("created_by"),
                offset(rs, "created_at"),
                offset(rs, "updated_at"),
                TriggerMode.parse(rs.getString("trigger_mode")),
                ProjectConfigMode.parse(rs.getString("config_source")),
                rs.getBoolean("scheduled_start"),
                rs.getString("target_node_name"),
                nullableLong(rs, "merge_set_id"),
                rs.getString("target_node_pin_source"),
                nullableLong(rs, "target_node_pin_by"),
                offset(rs, "target_node_pin_at"),
                offset(rs, "target_node_pin_expires_at"),
                rs.getString("target_node_pin_reason"),
                rs.getString("target_agent"),
                rs.getString("thinking_level"),
                rs.getString("terminal_kind"),
                rs.getString("terminal_request_hash"),
                offset(rs, "terminal_at"),
                rs.getString("retry_affinity_node"),
                rs.getInt("retry_affinity_count"),
                rs.getString("assigned_node_name"),
                offset(rs, "assigned_at"));
    }

    /** 读取数据库当前时间，避免多实例时钟漂移。 */
    public OffsetDateTime databaseNow() {
        OffsetDateTime now = jdbc.queryForObject(
                "SELECT now() AS db_now", (rs, n) -> offset(rs, "db_now"));
        return now == null ? OffsetDateTime.now(ZoneId.of("Asia/Shanghai")) : now;
    }

    public Job insertJob(long projectId, long itemId, Stage stage, JobStatus status, int attempt,
            String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
            long createdBy) {
        return insertJob(projectId, itemId, stage, status, attempt, idempotencyKey, payload,
                result, createdBy, TriggerMode.MANUAL, null, false);
    }

    public Job insertJob(long projectId, long itemId, Stage stage, JobStatus status, int attempt,
            String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
            long createdBy, TriggerMode triggerMode, ProjectConfigMode configSource,
            boolean scheduledStart) {
        return insertJobWithPin(projectId, itemId, stage, status, attempt, idempotencyKey, payload,
                result, createdBy, triggerMode, configSource, scheduledStart, TargetNodePin.none());
    }

    public Job insertJob(long projectId, long itemId, Stage stage, JobStatus status, int attempt,
            String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
            long createdBy, TriggerMode triggerMode, ProjectConfigMode configSource,
            boolean scheduledStart, String targetNodeName) {
        TargetNodePin pin = normalizePin(targetNodeName, null);
        return insertJobWithPin(projectId, itemId, stage, status, attempt, idempotencyKey, payload,
                result, createdBy, triggerMode, configSource, scheduledStart, pin);
    }

    /** 事务内插入任务，同步写入显式节点硬绑定元数据（为空时无绑定）。 */
    public Job insertJobWithPin(long projectId, long itemId, Stage stage, JobStatus status, int attempt,
            String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
            long createdBy, TriggerMode triggerMode, ProjectConfigMode configSource,
            boolean scheduledStart, TargetNodePin pin) {
        TargetNodePin effective = pin == null ? TargetNodePin.none() : pin;
        String normalizedTarget = effective.isPresent() ? effective.nodeName().trim() : null;
        return jdbc.queryForObject(
                "INSERT INTO ai_job(project_id, item_id, stage, status, attempt, idempotency_key, "
                        + "payload, result, created_by, trigger_mode, config_source, "
                        + "scheduled_start, target_node_name, target_node_pin_source, "
                        + "target_node_pin_by, target_node_pin_at, target_node_pin_expires_at, "
                        + "target_node_pin_reason, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now()) "
                        + "RETURNING *",
                (rs, n) -> mapJob(rs),
                projectId, itemId, stage.name(), status.name(), attempt, idempotencyKey,
                toJson(payload), toJson(result == null ? Map.of() : result), createdBy,
                (triggerMode == null ? TriggerMode.MANUAL : triggerMode).name(),
                configSource == null ? null : configSource.name(), scheduledStart,
                normalizedTarget,
                normalizedTarget == null ? null : effective.sourceName(),
                normalizedTarget == null ? null : effective.pinnedBy(),
                normalizedTarget == null ? null : toTimestamp(effective.pinnedAt()),
                normalizedTarget == null ? null : toTimestamp(effective.expiresAt()),
                normalizedTarget == null ? null : truncate(effective.reason(), 500));
    }

    public Optional<Job> findJob(long id) {
        return jdbc.query("SELECT * FROM ai_job WHERE id = ?", (rs, n) -> mapJob(rs), id)
                .stream().findFirst();
    }

    public Optional<Job> findJobByIdempotencyKey(String key) {
        return jdbc.query("SELECT * FROM ai_job WHERE idempotency_key = ?",
                        (rs, n) -> mapJob(rs), key)
                .stream().findFirst();
    }

    public Optional<Job> findActiveJobForItem(long itemId) {
        return jdbc.query(
                        "SELECT * FROM ai_job WHERE item_id = ? "
                                + "AND status IN ('QUEUED','RUNNING','WAITING_APPROVAL') "
                                + "ORDER BY id DESC LIMIT 1",
                        (rs, n) -> mapJob(rs), itemId)
                .stream().findFirst();
    }

    public List<Job> listJobsByItem(long itemId, int limit, int offset) {
        return jdbc.query(
                "SELECT * FROM ai_job WHERE item_id = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapJob(rs), itemId, limit, offset);
    }

    public long countJobsByItem(long itemId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM ai_job WHERE item_id = ?", Long.class, itemId);
        return count == null ? 0L : count;
    }

    public Map<Stage, Job> findLatestJobByStage(long itemId) {
        List<Job> jobs = jdbc.query(
                "SELECT DISTINCT ON (stage) * FROM ai_job WHERE item_id = ? "
                        + "ORDER BY stage, id DESC",
                (rs, n) -> mapJob(rs), itemId);
        Map<Stage, Job> result = new LinkedHashMap<>();
        for (Job job : jobs) {
            if (job.stage() != null) {
                result.put(job.stage(), job);
            }
        }
        return result;
    }

    public Job lockJob(long id) {
        return jdbc.query("SELECT * FROM ai_job WHERE id = ? FOR UPDATE",
                        (rs, n) -> mapJob(rs), id)
                .stream().findFirst().orElse(null);
    }

    /** 全局领取锁，保证多实例下并发数判断与领取原子化。 */
    public void lockClaim() {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext('steadtrack_ai_claim'))");
    }

    /** 同一工作项触发锁：幂等键复用与活动任务校验在同一事务内串行化。 */
    public void lockItem(long itemId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext('steadtrack_ai_item_' || ?))",
                itemId);
    }

    /** 事务内选取并锁定一个可领取任务（FOR UPDATE SKIP LOCKED）。 */
    public Optional<Job> findClaimableJob(int maxGlobalConcurrency) {
        return findClaimableJob(maxGlobalConcurrency, null);
    }

    /** 按全局/项目并发及目标节点过滤可领取任务（target_node_name 为空表示任意在线节点可领）。 */
    public Optional<Job> findClaimableJob(int maxGlobalConcurrency, String nodeName) {
        return findClaimableJob(maxGlobalConcurrency, nodeName, 0, List.of(), List.of());
    }

    /**
     * 按全局并发、项目并发、节点级并发、目标节点以及阶段/项目亲和性白名单过滤可领取任务。
     *
     * <p>{@code nodeMaxConcurrency > 0} 且 {@code nodeName} 非空时，在 SQL 层再次强制校验
     * {@code active_jobs < nodeMaxConcurrency}，避免并发竞争导致单机过载。</p>
     */
    public Optional<Job> findClaimableJob(int maxGlobalConcurrency, String nodeName,
            int nodeMaxConcurrency, List<String> allowedStages, List<String> projectTags) {
        String normalizedNode = (nodeName == null || nodeName.isBlank()) ? null : nodeName.trim();
        StringBuilder sql = new StringBuilder(
                // 必须与 mapJob 读取的列保持一致，否则领取时 ResultSet 缺列导致 SQL 异常、任务池停摆
                "SELECT " + JOB_COLUMNS + " "
                        + "FROM ai_job j "
                        + "JOIN project p ON p.id = j.project_id AND p.deleted_at IS NULL "
                        + "WHERE j.status = 'QUEUED' "
                        + "AND (j.next_attempt_at IS NULL OR j.next_attempt_at <= now()) "
                        + "AND (j.target_node_name IS NULL OR j.target_node_name = ?) "
                        + "AND (SELECT count(*) FROM ai_job r WHERE r.status = 'RUNNING') < ? ");
        List<Object> args = new ArrayList<>();
        args.add(normalizedNode);
        args.add(maxGlobalConcurrency);
        if (normalizedNode != null && nodeMaxConcurrency > 0) {
            sql.append("AND ((SELECT count(*) FROM ai_job r "
                    + "WHERE r.status = 'RUNNING' AND r.lease_owner = ?) "
                    + "+ (SELECT count(*) FROM ai_merge_set_run mr "
                    + "WHERE mr.status = 'RUNNING' AND mr.lease_owner = ?)) < ? ");
            args.add(normalizedNode);
            args.add(normalizedNode);
            args.add(nodeMaxConcurrency);
        }
        if (allowedStages != null && !allowedStages.isEmpty()) {
            sql.append("AND j.stage IN (")
                    .append(allowedStages.stream().map(s -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            args.addAll(allowedStages);
        }
        if (projectTags != null && !projectTags.isEmpty()) {
            sql.append("AND UPPER(p.key) IN (")
                    .append(projectTags.stream().map(s -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            args.addAll(projectTags);
        }
        sql.append("AND (SELECT count(*) FROM ai_job r WHERE r.status = 'RUNNING' "
                + "     AND r.project_id = j.project_id) "
                + "    < GREATEST(1, COALESCE(("
                + "       SELECT CASE WHEN c.config_mode = 'CUSTOM' "
                + "                   THEN c.max_concurrency ELSE g.max_concurrency END "
                + "       FROM ai_global_config g "
                + "       LEFT JOIN ai_project_config c "
                + "         ON c.project_id = j.project_id WHERE g.id = 1), 1)) "
                + "ORDER BY j.created_at, j.id "
                + "FOR UPDATE OF j SKIP LOCKED LIMIT 1");
        return jdbc.query(sql.toString(), (rs, n) -> mapJob(rs), args.toArray())
                .stream().findFirst();
    }

    public Job markRunning(long id, String leaseOwner, int leaseSeconds) {
        return jdbc.queryForObject(
                "UPDATE ai_job SET status = 'RUNNING', lease_owner = ?, "
                        + "lease_expires_at = now() + (? * interval '1 second'), "
                        + "heartbeat_at = now(), started_at = COALESCE(started_at, now()), "
                        + "next_attempt_at = NULL, updated_at = now() "
                        + "WHERE id = ? RETURNING *",
                (rs, n) -> mapJob(rs), leaseOwner, leaseSeconds, id);
    }

    public int renewJobLease(long id, int leaseSeconds) {
        return jdbc.update(
                "UPDATE ai_job SET lease_expires_at = now() + (? * interval '1 second'), "
                        + "heartbeat_at = now(), updated_at = now() WHERE id = ?",
                leaseSeconds, id);
    }

    public int renewLeasesForOwner(String nodeName, int leaseSeconds) {
        return jdbc.update(
                "UPDATE ai_job SET lease_expires_at = now() + (? * interval '1 second'), "
                        + "heartbeat_at = now(), updated_at = now() "
                        + "WHERE status = 'RUNNING' AND lease_owner = ?",
                leaseSeconds, nodeName);
    }

    /**
     * 查询执行器节点名下待感知的取消任务 ID：包含仍在 RUNNING 且已请求取消的任务，
     * 以及近期因节点转移已原子取消但原执行器尚未上报确认退出的任务。
     */
    public List<Long> findCancelRequestedJobIdsForOwner(String owner) {
        return jdbc.queryForList(
                "SELECT id FROM ai_job WHERE lease_owner = ? AND cancel_requested = true "
                        + "AND (status = 'RUNNING' "
                        + "OR (status = 'CANCELED' "
                        + "AND (payload->>'transferredToJobId') IS NOT NULL "
                        + "AND NOT COALESCE((result->>'executorCancelAcked')::boolean, false) "
                        + "AND finished_at >= now() - interval '30 minutes')) "
                        + "ORDER BY id",
                Long.class, owner);
    }

    public int markSucceeded(long id, Map<String, Object> result) {
        return jdbc.update(
                "UPDATE ai_job SET status = 'SUCCEEDED', result = ?::jsonb, error_code = NULL, "
                        + "error_message = NULL, lease_expires_at = NULL, next_attempt_at = NULL, "
                        + "finished_at = now(), updated_at = now() WHERE id = ?",
                toJson(result == null ? Map.of() : result), id);
    }

    public int markWaitingApproval(long id, Map<String, Object> result) {
        return jdbc.update(
                "UPDATE ai_job SET status = 'WAITING_APPROVAL', result = ?::jsonb, "
                        + "lease_expires_at = NULL, next_attempt_at = NULL, updated_at = now() "
                        + "WHERE id = ?",
                toJson(result == null ? Map.of() : result), id);
    }

    public int markWaitingHuman(long id, Map<String, Object> result, String errorCode,
            String errorMessage) {
        return jdbc.update(
                "UPDATE ai_job SET status = 'WAITING_HUMAN', result = ?::jsonb, error_code = ?, "
                        + "error_message = ?, lease_expires_at = NULL, next_attempt_at = NULL, "
                        + "finished_at = now(), updated_at = now() WHERE id = ?",
                toJson(result == null ? Map.of() : result), errorCode, errorMessage, id);
    }

    public int markFailed(long id, Map<String, Object> result, String errorCode,
            String errorMessage) {
        return jdbc.update(
                "UPDATE ai_job SET status = 'FAILED', result = COALESCE(?::jsonb, result), "
                        + "error_code = ?, error_message = ?, lease_expires_at = NULL, "
                        + "next_attempt_at = NULL, finished_at = now(), updated_at = now() "
                        + "WHERE id = ?",
                result == null ? null : toJson(result), errorCode, errorMessage, id);
    }

    public int markCanceled(long id, Map<String, Object> result, String reason) {
        return jdbc.update(
                "UPDATE ai_job SET status = 'CANCELED', result = COALESCE(?::jsonb, result), "
                        + "error_code = COALESCE(error_code, 'AI_JOB_CANCELED'), "
                        + "cancellation_reason = COALESCE(?, cancellation_reason), "
                        + "cancel_requested = true, lease_expires_at = NULL, next_attempt_at = NULL, "
                        + "finished_at = now(), updated_at = now() WHERE id = ?",
                result == null ? null : toJson(result), reason, id);
    }

    /**
     * 自动重试/租约回收重新入队：属于新的 attempt，清空 started_at，
     * 并同步更新或清空 target_node_name 及其绑定元数据（避免 payload 已清但行上仍锁死）。
     */
    public int markQueuedForRetry(long id, Map<String, Object> payload, int attempt,
            OffsetDateTime nextAttemptAt) {
        return markQueuedForRetryWithPin(id, payload, attempt, nextAttemptAt, TargetNodePin.none());
    }

    /** 自动重试/租约回收重新入队，并原子同步显式人工节点绑定元数据。 */
    public int markQueuedForRetryWithPin(long id, Map<String, Object> payload, int attempt,
            OffsetDateTime nextAttemptAt, TargetNodePin pin) {
        TargetNodePin effective = pin == null ? TargetNodePin.none() : pin;
        String normalizedTarget = effective.isPresent() ? effective.nodeName().trim() : null;
        return jdbc.update(
                "UPDATE ai_job SET status = 'QUEUED', payload = ?::jsonb, attempt = ?, "
                        + "target_node_name = ?, target_node_pin_source = ?, "
                        + "target_node_pin_by = ?, target_node_pin_at = ?, "
                        + "target_node_pin_expires_at = ?, target_node_pin_reason = ?, "
                        + "lease_owner = NULL, lease_expires_at = NULL, heartbeat_at = NULL, "
                        + "next_attempt_at = ?, cancel_requested = false, error_code = NULL, "
                        + "error_message = NULL, finished_at = NULL, started_at = NULL, "
                        + "updated_at = now() "
                        + "WHERE id = ?",
                toJson(payload), attempt,
                normalizedTarget,
                normalizedTarget == null ? null : effective.sourceName(),
                normalizedTarget == null ? null : effective.pinnedBy(),
                normalizedTarget == null ? null : toTimestamp(effective.pinnedAt()),
                normalizedTarget == null ? null : toTimestamp(effective.expiresAt()),
                normalizedTarget == null ? null : truncate(effective.reason(), 500),
                Timestamp.from(nextAttemptAt.toInstant()), id);
    }

    public int markQueuedForApproval(long id, Map<String, Object> payload) {
        Object target = payload == null ? null : payload.get("targetNode");
        String targetNodeName = target == null ? null : String.valueOf(target);
        return markQueuedForApproval(id, payload, targetNodeName);
    }

    /** 发布审批通过后重新入队，并同步写入保留的目标执行节点（为空时放开节点限制）。 */
    public int markQueuedForApproval(long id, Map<String, Object> payload, String targetNodeName) {
        return markQueuedForApprovalWithPin(id, payload, normalizePin(targetNodeName, null));
    }

    /** 发布审批通过后重新入队，并原子同步显式人工节点绑定元数据。 */
    public int markQueuedForApprovalWithPin(long id, Map<String, Object> payload, TargetNodePin pin) {
        TargetNodePin effective = pin == null ? TargetNodePin.none() : pin;
        String normalizedTarget = effective.isPresent() ? effective.nodeName().trim() : null;
        return jdbc.update(
                "UPDATE ai_job SET status = 'QUEUED', payload = ?::jsonb, "
                        + "target_node_name = ?, target_node_pin_source = ?, "
                        + "target_node_pin_by = ?, target_node_pin_at = ?, "
                        + "target_node_pin_expires_at = ?, target_node_pin_reason = ?, "
                        + "lease_owner = NULL, lease_expires_at = NULL, heartbeat_at = NULL, "
                        + "next_attempt_at = NULL, cancel_requested = false, "
                        + "cancellation_reason = NULL, finished_at = NULL, updated_at = now() "
                        + "WHERE id = ?",
                toJson(payload),
                normalizedTarget,
                normalizedTarget == null ? null : effective.sourceName(),
                normalizedTarget == null ? null : effective.pinnedBy(),
                normalizedTarget == null ? null : toTimestamp(effective.pinnedAt()),
                normalizedTarget == null ? null : toTimestamp(effective.expiresAt()),
                normalizedTarget == null ? null : truncate(effective.reason(), 500),
                id);
    }

    /** 更新待派发任务的指定执行节点与 payload（targetNodeName 为空时解除绑定，对齐 STEADTRACK-44 / STEADTRACK-82）。 */
    public int updateTargetNode(long id, String targetNodeName, Map<String, Object> payload) {
        return updateTargetNodePin(id, normalizePin(targetNodeName, null), payload);
    }

    /** 原子同步更新任务的硬绑定列、绑定元数据与 payload JSON。 */
    public int updateTargetNodePin(long id, TargetNodePin pin, Map<String, Object> payload) {
        TargetNodePin effective = pin == null ? TargetNodePin.none() : pin;
        String normalizedTarget = effective.isPresent() ? effective.nodeName().trim() : null;
        return jdbc.update(
                "UPDATE ai_job SET target_node_name = ?, target_node_pin_source = ?, "
                        + "target_node_pin_by = ?, target_node_pin_at = ?, "
                        + "target_node_pin_expires_at = ?, target_node_pin_reason = ?, "
                        + "payload = ?::jsonb, updated_at = now() WHERE id = ?",
                normalizedTarget,
                normalizedTarget == null ? null : effective.sourceName(),
                normalizedTarget == null ? null : effective.pinnedBy(),
                normalizedTarget == null ? null : toTimestamp(effective.pinnedAt()),
                normalizedTarget == null ? null : toTimestamp(effective.expiresAt()),
                normalizedTarget == null ? null : truncate(effective.reason(), 500),
                toJson(payload == null ? Map.of() : payload), id);
    }

    /** 查询所有排队中且存在硬绑定或残留 payload.targetNode 的任务（供 reconciler 扫描）。 */
    public List<Job> findQueuedJobsWithTargetPin() {
        return jdbc.query(
                "SELECT * FROM ai_job WHERE status = 'QUEUED' "
                        + "AND (target_node_name IS NOT NULL OR jsonb_exists(payload, 'targetNode')) "
                        + "ORDER BY id",
                (rs, n) -> mapJob(rs));
    }

    /** 查询指定节点名下所有排队中且被硬绑定或 payload.targetNode 指向的任务。 */
    public List<Job> findQueuedJobsWithTargetPinForNode(String nodeName) {
        if (nodeName == null || nodeName.isBlank()) {
            return List.of();
        }
        String trimmed = nodeName.trim();
        return jdbc.query(
                "SELECT * FROM ai_job WHERE status = 'QUEUED' "
                        + "AND (target_node_name = ? OR payload->>'targetNode' = ?) "
                        + "ORDER BY id",
                (rs, n) -> mapJob(rs), trimmed, trimmed);
    }

    /**
     * 原子释放排队中任务的失效节点硬绑定及 payload 残留字段。
     *
     * <p>使用 {@code status = 'QUEUED'} 及存在绑定条件保护，确保绝不触碰 RUNNING 任务且多实例幂等。</p>
     */
    public int releaseQueuedTargetNodePin(long id, String releaseNotice) {
        Map<String, Object> patch = new LinkedHashMap<>();
        if (releaseNotice != null && !releaseNotice.isBlank()) {
            patch.put("targetNodeFallbackReason", truncate(releaseNotice, 500));
        }
        return jdbc.update(
                "UPDATE ai_job SET target_node_name = NULL, "
                        + "target_node_pin_source = NULL, target_node_pin_by = NULL, "
                        + "target_node_pin_at = NULL, target_node_pin_expires_at = NULL, "
                        + "target_node_pin_reason = NULL, "
                        + "payload = ((payload - 'targetNode' - 'assignedBy' - 'assignedAt' "
                        + "           - 'assignReason') || ?::jsonb), "
                        + "updated_at = now() "
                        + "WHERE id = ? AND status = 'QUEUED' "
                        + "AND (target_node_name IS NOT NULL OR jsonb_exists(payload, 'targetNode') "
                        + "     OR target_node_pin_source IS NOT NULL)",
                toJson(patch), id);
    }

    private static TargetNodePin normalizePin(String targetNodeName, TargetNodePinSource source) {
        if (targetNodeName == null || targetNodeName.isBlank()) {
            return TargetNodePin.none();
        }
        return new TargetNodePin(targetNodeName.trim(), source, null, null, null, null);
    }

    private static Timestamp toTimestamp(OffsetDateTime dt) {
        return dt == null ? null : Timestamp.from(dt.toInstant());
    }

    public int setCancelRequested(long id, String reason) {
        return jdbc.update(
                "UPDATE ai_job SET cancel_requested = true, cancellation_reason = ?, "
                        + "updated_at = now() WHERE id = ?",
                reason, id);
    }

    public int updateResult(long id, Map<String, Object> result) {
        return jdbc.update(
                "UPDATE ai_job SET result = ?::jsonb, updated_at = now() WHERE id = ?",
                toJson(result == null ? Map.of() : result), id);
    }

    public int updatePayload(long id, Map<String, Object> payload) {
        return jdbc.update(
                "UPDATE ai_job SET payload = ?::jsonb, updated_at = now() WHERE id = ?",
                toJson(payload == null ? Map.of() : payload), id);
    }

    /** 更新任务关联的合并集 ID（置空表示解除关联）。 */
    public int updateJobMergeSetId(long id, Long mergeSetId) {
        return jdbc.update(
                "UPDATE ai_job SET merge_set_id = ?, updated_at = now() WHERE id = ?",
                mergeSetId, id);
    }

    /** 读取该工作项最新成功 CODING 结果的提交 SHA（commitSha > headSha > commit）。 */
    public Optional<String> findLatestSucceededCodingSha(long itemId) {
        return jdbc.query(
                "SELECT " + CODING_SHA_EXPR + " AS sha "
                        + "FROM ai_job WHERE item_id = ? AND stage = 'CODING' "
                        + "AND status = 'SUCCEEDED' ORDER BY id DESC LIMIT 1",
                (rs, n) -> rs.getString("sha"), itemId).stream()
                .filter(s -> s != null && !s.isBlank()).findFirst();
    }

    /** 读取该工作项最新成功 CODING 任务 ID（与 {@link #findLatestSucceededCodingSha} 同过滤条件）。 */
    public Optional<Long> findLatestSucceededCodingJobId(long itemId) {
        return jdbc.queryForList(
                "SELECT id FROM ai_job WHERE item_id = ? AND stage = 'CODING' "
                        + "AND status = 'SUCCEEDED' AND " + CODING_SHA_EXPR + " IS NOT NULL "
                        + "ORDER BY id DESC LIMIT 1",
                Long.class, itemId).stream().findFirst();
    }

    /** 按工作项查询 RELEASE 任务（新到旧）。 */
    public List<Job> listReleaseJobsByItem(long itemId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbc.query(
                "SELECT * FROM ai_job WHERE item_id = ? AND stage = 'RELEASE' "
                        + "ORDER BY id DESC LIMIT ?",
                (rs, n) -> mapJob(rs), itemId, safeLimit);
    }

    /** 合并集合并完成叶子任务：幂等标记 RELEASE 任务成功并写入合并结果。 */
    public int markReleaseSucceededViaMergeSet(long id, Map<String, Object> result) {
        return jdbc.update(
                "UPDATE ai_job SET status = 'SUCCEEDED', result = ?::jsonb, error_code = NULL, "
                        + "error_message = NULL, lease_expires_at = NULL, next_attempt_at = NULL, "
                        + "finished_at = COALESCE(finished_at, now()), updated_at = now() "
                        + "WHERE id = ? AND stage = 'RELEASE' AND status <> 'SUCCEEDED'",
                toJson(result == null ? Map.of() : result), id);
    }

    public List<Job> findExpiredRunningLeases() {
        return jdbc.query(
                "SELECT * FROM ai_job WHERE status = 'RUNNING' AND lease_expires_at IS NOT NULL "
                        + "AND lease_expires_at < now() ORDER BY id LIMIT 50",
                (rs, n) -> mapJob(rs));
    }

    /** 查询可能已超时的 RUNNING 任务（扣除 payload 中已结算的审批等待秒数，具体阈值在服务层复验）。 */
    public List<Job> findTimedOutRunning() {
        return jdbc.query(
                "SELECT j.* FROM ai_job j "
                        + "WHERE j.status = 'RUNNING' AND j.started_at IS NOT NULL "
                        + "AND j.started_at + ((COALESCE(("
                        + "    SELECT CASE WHEN c.config_mode = 'CUSTOM' "
                        + "                THEN c.stage_timeout_seconds "
                        + "                ELSE g.stage_timeout_seconds END "
                        + "    FROM ai_global_config g "
                        + "    LEFT JOIN ai_project_config c "
                        + "      ON c.project_id = j.project_id WHERE g.id = 1), 7200) "
                        + "    + CASE WHEN (j.payload->>'approvalWaitedSeconds') ~ '^[0-9]+$' "
                        + "           THEN LEAST((j.payload->>'approvalWaitedSeconds')::bigint, 315360000) "
                        + "           ELSE 0 END) "
                        + "    * interval '1 second') < now() ORDER BY j.id LIMIT 50",
                (rs, n) -> mapJob(rs));
    }

    // ------------------------------------------------------------------
    // 任务事件 / 审计（只追加）
    // ------------------------------------------------------------------

    private JobEvent mapEvent(ResultSet rs) throws SQLException {
        return new JobEvent(
                rs.getLong("id"),
                nullableLong(rs, "job_id"),
                nullableLong(rs, "project_id"),
                rs.getInt("seq"),
                rs.getString("event_type"),
                rs.getString("message"),
                readMap(rs.getString("data")),
                offset(rs, "created_at"),
                rs.getString("source") == null ? "PLATFORM" : rs.getString("source"),
                nullableInt(rs, "executor_seq"));
    }

    /**
     * 追加任务事件或配置审计事件。
     *
     * <p>任务事件在锁住任务行后计算 seq，保证单调唯一；配置审计事件 job_id 为空。</p>
     */
    public JobEvent appendEvent(Long jobId, Long projectId, String eventType, String message,
            Map<String, Object> data) {
        int seq = 1;
        if (jobId != null) {
            Integer existing = jdbc.queryForObject(
                    "SELECT 1 FROM ai_job WHERE id = ? FOR UPDATE", Integer.class, jobId);
            if (existing == null) {
                throw new IllegalStateException("AI 任务不存在: " + jobId);
            }
            Integer maxSeq = jdbc.queryForObject(
                    "SELECT COALESCE(MAX(seq), 0) FROM ai_job_event WHERE job_id = ?",
                    Integer.class, jobId);
            seq = (maxSeq == null ? 0 : maxSeq) + 1;
        }
        return jdbc.queryForObject(
                "INSERT INTO ai_job_event(job_id, project_id, seq, event_type, message, data, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, now()) RETURNING *",
                (rs, n) -> mapEvent(rs),
                jobId, projectId, seq, truncate(eventType, 48), truncate(message, 4000),
                toJson(data == null ? Map.of() : data));
    }

    public List<JobEvent> listEventsByJob(long jobId, int limit) {
        // 长任务事件可能超过 limit：取最新 limit 条，再按 seq 升序返回给前端时间线。
        return jdbc.query(
                "SELECT * FROM ("
                        + "SELECT * FROM ai_job_event WHERE job_id = ? ORDER BY seq DESC, id DESC LIMIT ?"
                        + ") recent ORDER BY seq, id",
                (rs, n) -> mapEvent(rs), jobId, limit);
    }

    public int countEventsByJob(long jobId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM ai_job_event WHERE job_id = ?", Integer.class, jobId);
        return count == null ? 0 : count;
    }

    public Optional<JobEvent> latestEventByJob(long jobId) {
        // HEARTBEAT 只是存活打点，不应覆盖任务摘要。
        return jdbc.query(
                        "SELECT * FROM ai_job_event WHERE job_id = ? AND event_type <> 'HEARTBEAT' "
                                + "ORDER BY seq DESC, id DESC LIMIT 1",
                        (rs, n) -> mapEvent(rs), jobId)
                .stream().findFirst();
    }

    public List<JobEvent> listRecentProjectEvents(long projectId, boolean onlyConfig, int limit) {
        String sql = "SELECT * FROM ai_job_event WHERE project_id = ? "
                + (onlyConfig
                        ? "AND job_id IS NULL AND event_type IN "
                                + "('CONFIG_UPDATED','ITEM_CONFIG_UPDATED',"
                                + "'PROJECT_WORKSPACE_UPDATED') "
                        : "")
                + "ORDER BY created_at DESC, id DESC LIMIT ?";
        return jdbc.query(sql, (rs, n) -> mapEvent(rs), projectId, limit);
    }

    public int purgeExpired(int retentionDays, int configAuditRetentionDays) {
        int jobs = jdbc.update(
                "DELETE FROM ai_job WHERE status IN ('SUCCEEDED','FAILED','CANCELED','WAITING_HUMAN') "
                        + "AND finished_at IS NOT NULL "
                        + "AND finished_at < now() - (? * interval '1 day')",
                retentionDays);
        int configEvents = jdbc.update(
                "DELETE FROM ai_job_event WHERE job_id IS NULL AND created_at < now() "
                        + "- (? * interval '1 day')",
                configAuditRetentionDays);
        return jobs + configEvents;
    }

    // ------------------------------------------------------------------
    // 执行器节点
    // ------------------------------------------------------------------

    private static final String EXECUTOR_NODE_COLUMNS =
            "id, name, status, capabilities, last_heartbeat_at, active_jobs, "
                    + "manual_override, manual_override_by, manual_override_at, "
                    + "manual_override_reason, max_concurrency, schedule_window, "
                    + "schedule_timezone, night_auto_advance, drain_mode, runtime_config, "
                    + "config_version, applied_config_version, applied_config, allow_release_runs, "
                    + "api_protocol, agent_class, last_claim_at";

    private ExecutorNode mapNode(ResultSet rs) throws SQLException {
        int maxConcurrency = Math.max(1, rs.getInt("max_concurrency"));
        String scheduleTimezone = rs.getString("schedule_timezone");
        long configVersion = Math.max(1L, rs.getLong("config_version"));
        return new ExecutorNode(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("status"),
                readMap(rs.getString("capabilities")),
                offset(rs, "last_heartbeat_at"),
                rs.getInt("active_jobs"),
                "ONLINE".equals(rs.getString("status")),
                rs.getString("manual_override"),
                nullableLong(rs, "manual_override_by"),
                offset(rs, "manual_override_at"),
                rs.getString("manual_override_reason"),
                maxConcurrency,
                rs.getString("schedule_window"),
                scheduleTimezone == null || scheduleTimezone.isBlank()
                        ? "Asia/Shanghai" : scheduleTimezone,
                rs.getBoolean("night_auto_advance"),
                rs.getBoolean("drain_mode"),
                readMap(rs.getString("runtime_config")),
                configVersion,
                nullableLong(rs, "applied_config_version"),
                readMap(rs.getString("applied_config")),
                rs.getBoolean("allow_release_runs"),
                rs.getString("api_protocol") == null ? "LEGACY" : rs.getString("api_protocol"),
                rs.getString("agent_class"),
                offset(rs, "last_claim_at"));
    }

    public Optional<ExecutorNode> findNodeById(long id) {
        return jdbc.query("SELECT " + EXECUTOR_NODE_COLUMNS + " FROM ai_executor_node WHERE id = ?",
                        (rs, n) -> mapNode(rs), id)
                .stream().findFirst();
    }

    public Optional<ExecutorNode> findNodeByName(String name) {
        return jdbc.query(
                        "SELECT " + EXECUTOR_NODE_COLUMNS + " FROM ai_executor_node WHERE name = ?",
                        (rs, n) -> mapNode(rs), name)
                .stream().findFirst();
    }

    /** 新增执行器节点：初始状态 OFFLINE，等待心跳或手动覆盖上线。 */
    public ExecutorNode insertExecutorNode(String name, String tokenHash,
            Map<String, Object> capabilities) {
        return insertExecutorNode(name, tokenHash, capabilities, 1, null, "Asia/Shanghai",
                false, false, Map.of(), true);
    }

    /** 新增执行器节点（含平台化并发、执行窗口、夜间自动推进、排空与运行策略）。 */
    public ExecutorNode insertExecutorNode(String name, String tokenHash,
            Map<String, Object> capabilities, int maxConcurrency, String scheduleWindow,
            String scheduleTimezone, boolean nightAutoAdvance, boolean drainMode,
            Map<String, Object> runtimeConfig) {
        return insertExecutorNode(name, tokenHash, capabilities, maxConcurrency, scheduleWindow,
                scheduleTimezone, nightAutoAdvance, drainMode, runtimeConfig, true);
    }

    /** 新增执行器节点（含平台化策略与 {@code allow_release_runs} 开关）。 */
    public ExecutorNode insertExecutorNode(String name, String tokenHash,
            Map<String, Object> capabilities, int maxConcurrency, String scheduleWindow,
            String scheduleTimezone, boolean nightAutoAdvance, boolean drainMode,
            Map<String, Object> runtimeConfig, boolean allowReleaseRuns) {
        return jdbc.queryForObject(
                "INSERT INTO ai_executor_node(name, token_hash, status, capabilities, "
                        + "active_jobs, max_concurrency, schedule_window, schedule_timezone, "
                        + "night_auto_advance, drain_mode, runtime_config, allow_release_runs, "
                        + "config_version, created_at, updated_at) "
                        + "VALUES (?, ?, 'OFFLINE', ?::jsonb, 0, ?, ?, ?, ?, ?, ?::jsonb, ?, 1, "
                        + "now(), now()) RETURNING " + EXECUTOR_NODE_COLUMNS,
                (rs, n) -> mapNode(rs), name, tokenHash,
                toJson(capabilities == null ? Map.of() : capabilities),
                maxConcurrency, scheduleWindow,
                scheduleTimezone == null || scheduleTimezone.isBlank()
                        ? "Asia/Shanghai" : scheduleTimezone,
                nightAutoAdvance, drainMode,
                toJson(runtimeConfig == null ? Map.of() : runtimeConfig),
                allowReleaseRuns);
    }

    /**
     * 更新执行器节点；参数为 null 表示保持原值。status 非法值由数据库 CHECK 兜底；
     * clearManualOverride=true 时同时清空手动覆盖字段（用于 enabled=false 禁用）。
     */
    public Optional<ExecutorNode> updateExecutorNode(long id, String name, String tokenHash,
            Map<String, Object> capabilities, String status, boolean clearManualOverride) {
        return updateExecutorNode(id, name, tokenHash, capabilities, status, clearManualOverride,
                null, false, null, null, null, null, null, false, null);
    }

    /** 兼容联合迭代发布引入 {@code allowReleaseRuns} 之前的 14 参更新方法。 */
    public Optional<ExecutorNode> updateExecutorNode(long id, String name, String tokenHash,
            Map<String, Object> capabilities, String status, boolean clearManualOverride,
            Integer maxConcurrency, boolean updateScheduleWindow, String scheduleWindow,
            String scheduleTimezone, Boolean nightAutoAdvance, Boolean drainMode,
            Map<String, Object> runtimeConfig, boolean bumpConfigVersion) {
        return updateExecutorNode(id, name, tokenHash, capabilities, status, clearManualOverride,
                maxConcurrency, updateScheduleWindow, scheduleWindow, scheduleTimezone,
                nightAutoAdvance, drainMode, runtimeConfig, bumpConfigVersion, null);
    }

    /**
     * 更新执行器节点（含平台化并发、执行窗口、夜间自动推进、排空、运行策略与 {@code allow_release_runs}）。
     *
     * <p>{@code bumpConfigVersion=true} 时将 {@code config_version} 递增 +1，
     * 触发执行器在下次心跳感知并热加载最新期望配置。</p>
     */
    public Optional<ExecutorNode> updateExecutorNode(long id, String name, String tokenHash,
            Map<String, Object> capabilities, String status, boolean clearManualOverride,
            Integer maxConcurrency, boolean updateScheduleWindow, String scheduleWindow,
            String scheduleTimezone, Boolean nightAutoAdvance, Boolean drainMode,
            Map<String, Object> runtimeConfig, boolean bumpConfigVersion,
            Boolean allowReleaseRuns) {
        String capabilitiesJson = capabilities == null ? null : toJson(capabilities);
        String runtimeConfigJson = runtimeConfig == null ? null : toJson(runtimeConfig);
        return jdbc.query(
                        "UPDATE ai_executor_node SET "
                                + "name = COALESCE(?::varchar, name), "
                                + "token_hash = COALESCE(?::char(64), token_hash), "
                                + "capabilities = COALESCE(?::jsonb, capabilities), "
                                + "status = COALESCE(?::varchar, status), "
                                + "manual_override = CASE WHEN ? THEN NULL ELSE manual_override END, "
                                + "manual_override_by = CASE WHEN ? THEN NULL ELSE manual_override_by END, "
                                + "manual_override_at = CASE WHEN ? THEN NULL ELSE manual_override_at END, "
                                + "manual_override_reason = CASE WHEN ? THEN NULL "
                                + "    ELSE manual_override_reason END, "
                                + "max_concurrency = COALESCE(?::integer, max_concurrency), "
                                + "schedule_window = CASE WHEN ? THEN ?::varchar ELSE schedule_window END, "
                                + "schedule_timezone = COALESCE(?::varchar, schedule_timezone), "
                                + "night_auto_advance = COALESCE(?::boolean, night_auto_advance), "
                                + "drain_mode = COALESCE(?::boolean, drain_mode), "
                                + "runtime_config = COALESCE(?::jsonb, runtime_config), "
                                + "allow_release_runs = COALESCE(?::boolean, allow_release_runs), "
                                + "config_version = CASE WHEN ? THEN config_version + 1 "
                                + "    ELSE config_version END, "
                                + "updated_at = now() WHERE id = ? RETURNING "
                                + EXECUTOR_NODE_COLUMNS,
                        (rs, n) -> mapNode(rs),
                        name, tokenHash, capabilitiesJson, status,
                        clearManualOverride, clearManualOverride, clearManualOverride,
                        clearManualOverride,
                        maxConcurrency, updateScheduleWindow, scheduleWindow, scheduleTimezone,
                        nightAutoAdvance, drainMode, runtimeConfigJson, allowReleaseRuns,
                        bumpConfigVersion, id)
                .stream().findFirst();
    }

    public int deleteExecutorNode(long id) {
        return jdbc.update("DELETE FROM ai_executor_node WHERE id = ?", id);
    }

    /** 节点名下处于 RUNNING 的任务与发布运行总数；用于并发槽位控制与阻止误删活动节点。 */
    public long countRunningJobsByOwner(String ownerName) {
        Long count = jdbc.queryForObject(
                "SELECT (SELECT count(*) FROM ai_job WHERE status = 'RUNNING' AND lease_owner = ?) "
                        + "+ (SELECT count(*) FROM ai_merge_set_run "
                        + "WHERE status = 'RUNNING' AND lease_owner = ?) "
                        + "+ (SELECT count(*) FROM joint_iteration_run "
                        + "WHERE status = 'RUNNING' AND lease_owner = ?)",
                Long.class, ownerName, ownerName, ownerName);
        return count == null ? 0L : count;
    }

    public Optional<NodeAuthRow> findNodeByTokenHash(String tokenHash) {
        return jdbc.query(
                        "SELECT id, name, status, api_protocol, previous_token_hash, "
                                + "previous_token_expires_at FROM ai_executor_node "
                                + "WHERE token_hash = ?",
                        (rs, n) -> mapAuthRow(rs),
                        tokenHash)
                .stream().findFirst();
    }

    private static NodeAuthRow mapAuthRow(ResultSet rs) throws SQLException {
        return new NodeAuthRow(rs.getLong("id"), rs.getString("name"), rs.getString("status"),
                rs.getString("api_protocol") == null ? "LEGACY" : rs.getString("api_protocol"),
                rs.getString("previous_token_hash"), offset(rs, "previous_token_expires_at"));
    }

    /** 旧 token 宽限期匹配（previous_token_hash）。 */
    public Optional<NodeAuthRow> findNodeByPreviousTokenHash(String tokenHash) {
        return jdbc.query(
                        "SELECT id, name, status, api_protocol, previous_token_hash, "
                                + "previous_token_expires_at FROM ai_executor_node "
                                + "WHERE previous_token_hash = ?",
                        (rs, n) -> mapAuthRow(rs), tokenHash)
                .stream().findFirst();
    }

    /** 已删除节点 token 墓碑：返回被删除节点名（用于 401 NODE_UNKNOWN 文案）。 */
    public Optional<String> findDeletedNodeNameByTokenHash(String tokenHash) {
        return jdbc.queryForList(
                        "SELECT node_name FROM ai_executor_deleted_token WHERE token_hash = ?",
                        String.class, tokenHash)
                .stream().findFirst();
    }

    /**
     * 启动引导注册节点：若相同 token_hash 已注册（例如管理员在控制台对节点改名后重启），
     * 直接幂等返回已存在节点，避免命中 token_hash 唯一约束抛出 DuplicateKeyException。
     */
    public ExecutorNode upsertBootstrapNode(String name, String tokenHash) {
        Optional<ExecutorNode> byToken = jdbc.query(
                        "SELECT " + EXECUTOR_NODE_COLUMNS
                                + " FROM ai_executor_node WHERE token_hash = ?",
                        (rs, n) -> mapNode(rs), tokenHash)
                .stream().findFirst();
        if (byToken.isPresent()) {
            return byToken.get();
        }
        return jdbc.queryForObject(
                "INSERT INTO ai_executor_node(name, token_hash, status, created_at, updated_at) "
                        + "VALUES (?, ?, 'OFFLINE', now(), now()) "
                        + "ON CONFLICT (name) DO UPDATE SET token_hash = EXCLUDED.token_hash, "
                        + "updated_at = now() RETURNING " + EXECUTOR_NODE_COLUMNS,
                (rs, n) -> mapNode(rs), name, tokenHash);
    }

    public ExecutorNode heartbeatNode(long id, String capabilitiesJson, boolean markOnline) {
        return heartbeatNode(id, capabilitiesJson, markOnline, null, null);
    }

    /** 记录节点心跳，并可选保存节点上报的已生效配置版本号与脱敏配置摘要。 */
    public ExecutorNode heartbeatNode(long id, String capabilitiesJson, boolean markOnline,
            Long appliedConfigVersion, String appliedConfigJson) {
        return jdbc.queryForObject(
                "UPDATE ai_executor_node SET last_heartbeat_at = now(), "
                        + "status = CASE WHEN status = 'DISABLED' THEN 'DISABLED' "
                        + "    WHEN ? THEN 'ONLINE' ELSE status END, "
                        + "capabilities = COALESCE(?::jsonb, capabilities), "
                        + "applied_config_version = COALESCE(?::bigint, applied_config_version), "
                        + "applied_config = COALESCE(?::jsonb, applied_config), "
                        + "updated_at = now() "
                        + "WHERE id = ? RETURNING " + EXECUTOR_NODE_COLUMNS,
                (rs, n) -> mapNode(rs), markOnline, capabilitiesJson, appliedConfigVersion,
                appliedConfigJson, id);
    }

    /** 管理员手动强制节点上线/下线；仅在有该节点时返回更新后的记录。 */
    public Optional<ExecutorNode> updateNodeManualOverride(long id, String status, long actorId,
            String reason) {
        return jdbc.query(
                        "UPDATE ai_executor_node SET manual_override = ?, manual_override_by = ?, "
                                + "manual_override_at = now(), manual_override_reason = ?, "
                                + "updated_at = now() WHERE id = ? RETURNING "
                                + EXECUTOR_NODE_COLUMNS,
                        (rs, n) -> mapNode(rs), status, actorId, reason, id)
                .stream().findFirst();
    }

    /** 取消手动覆盖，节点恢复按心跳自检决定有效上下线。 */
    public Optional<ExecutorNode> clearNodeManualOverride(long id) {
        return jdbc.query(
                        "UPDATE ai_executor_node SET manual_override = NULL, "
                                + "manual_override_by = NULL, manual_override_at = NULL, "
                                + "manual_override_reason = NULL, updated_at = now() "
                                + "WHERE id = ? RETURNING " + EXECUTOR_NODE_COLUMNS,
                        (rs, n) -> mapNode(rs), id)
                .stream().findFirst();
    }

    public List<ExecutorNode> listExecutorNodes() {
        return jdbc.query("SELECT " + EXECUTOR_NODE_COLUMNS
                + " FROM ai_executor_node ORDER BY name", (rs, n) -> mapNode(rs));
    }

    /** 可用执行器数量：DISABLED 不计；手动覆盖优先于心跳自检。 */
    public int countAvailableExecutors(int timeoutSeconds) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM ai_executor_node WHERE status <> 'DISABLED' "
                        + "AND (manual_override = 'ONLINE' OR (manual_override IS NULL "
                        + "AND status = 'ONLINE' AND last_heartbeat_at IS NOT NULL "
                        + "AND last_heartbeat_at > now() - (? * interval '1 second')))",
                Integer.class, timeoutSeconds);
        return count == null ? 0 : count;
    }

    public int sweepOfflineExecutors(int timeoutSeconds) {
        return jdbc.update(
                "UPDATE ai_executor_node SET status = 'OFFLINE', updated_at = now() "
                        + "WHERE status = 'ONLINE' AND (last_heartbeat_at IS NULL "
                        + "OR last_heartbeat_at < now() - (? * interval '1 second'))",
                timeoutSeconds);
    }

    public int recomputeActiveJobs() {
        String activeExpr = "((SELECT count(*) FROM ai_job j WHERE j.status = 'RUNNING' "
                + "AND j.lease_owner = n.name) "
                + "+ (SELECT count(*) FROM ai_merge_set_run r WHERE r.status = 'RUNNING' "
                + "AND r.lease_owner = n.name) "
                + "+ (SELECT count(*) FROM joint_iteration_run jr WHERE jr.status = 'RUNNING' "
                + "AND jr.lease_owner = n.name))";
        return jdbc.update(
                "UPDATE ai_executor_node n SET active_jobs = " + activeExpr
                        + " WHERE n.active_jobs <> " + activeExpr);
    }

    // ------------------------------------------------------------------
    // 执行器自助接入码（STEADTRACK-40）
    // ------------------------------------------------------------------

    private ExecutorEnrollCode mapEnrollCode(ResultSet rs) throws SQLException {
        return new ExecutorEnrollCode(
                rs.getLong("id"),
                rs.getString("code_prefix"),
                rs.getString("default_node_name"),
                rs.getString("status"),
                rs.getInt("max_uses"),
                rs.getInt("used_count"),
                offset(rs, "expires_at"),
                nullableLong(rs, "created_by"),
                nullableLong(rs, "used_by_node_id"),
                rs.getString("used_by_node_name"),
                offset(rs, "used_at"),
                offset(rs, "created_at"));
    }

    /** 插入新的随机接入码（仅存 SHA-256 哈希与脱敏前缀）。 */
    public ExecutorEnrollCode insertEnrollCode(String codeHash, String codePrefix,
            String defaultNodeName, int maxUses, OffsetDateTime expiresAt, long createdBy) {
        return jdbc.queryForObject(
                "INSERT INTO ai_executor_enroll_code("
                        + "code_hash, code_prefix, default_node_name, status, max_uses, "
                        + "used_count, expires_at, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'ACTIVE', ?, 0, ?, ?, now(), now()) "
                        + "RETURNING id, code_prefix, default_node_name, status, max_uses, "
                        + "used_count, expires_at, created_by, used_by_node_id, "
                        + "NULL::varchar AS used_by_node_name, used_at, created_at",
                (rs, n) -> mapEnrollCode(rs),
                codeHash, codePrefix, defaultNodeName, maxUses,
                Timestamp.from(expiresAt.toInstant()), createdBy);
    }

    /** 按 SHA-256 哈希锁定查询接入码，防止并发超额兑换。 */
    public Optional<ExecutorEnrollCode> findEnrollCodeByHashForUpdate(String codeHash) {
        return jdbc.query(
                        "SELECT c.id, c.code_prefix, c.default_node_name, c.status, c.max_uses, "
                                + "c.used_count, c.expires_at, c.created_by, c.used_by_node_id, "
                                + "n.name AS used_by_node_name, c.used_at, c.created_at "
                                + "FROM ai_executor_enroll_code c "
                                + "LEFT JOIN ai_executor_node n ON n.id = c.used_by_node_id "
                                + "WHERE c.code_hash = ? FOR UPDATE OF c",
                        (rs, n) -> mapEnrollCode(rs), codeHash)
                .stream().findFirst();
    }

    /** 列出最近 50 条接入码记录（实时将过期未使用的 ACTIVE 投影为 EXPIRED）。 */
    public List<ExecutorEnrollCode> listEnrollCodes(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbc.query(
                "SELECT c.id, c.code_prefix, c.default_node_name, "
                        + "CASE WHEN c.status = 'ACTIVE' AND c.expires_at <= now() "
                        + "    THEN 'EXPIRED' ELSE c.status END AS status, "
                        + "c.max_uses, c.used_count, c.expires_at, c.created_by, "
                        + "c.used_by_node_id, n.name AS used_by_node_name, c.used_at, c.created_at "
                        + "FROM ai_executor_enroll_code c "
                        + "LEFT JOIN ai_executor_node n ON n.id = c.used_by_node_id "
                        + "ORDER BY c.created_at DESC, c.id DESC LIMIT ?",
                (rs, n) -> mapEnrollCode(rs), safeLimit);
    }

    public Optional<ExecutorEnrollCode> findEnrollCodeById(long id) {
        return jdbc.query(
                        "SELECT c.id, c.code_prefix, c.default_node_name, "
                                + "CASE WHEN c.status = 'ACTIVE' AND c.expires_at <= now() "
                                + "    THEN 'EXPIRED' ELSE c.status END AS status, "
                                + "c.max_uses, c.used_count, c.expires_at, c.created_by, "
                                + "c.used_by_node_id, n.name AS used_by_node_name, c.used_at, c.created_at "
                                + "FROM ai_executor_enroll_code c "
                                + "LEFT JOIN ai_executor_node n ON n.id = c.used_by_node_id "
                                + "WHERE c.id = ?",
                        (rs, n) -> mapEnrollCode(rs), id)
                .stream().findFirst();
    }

    /** 记录接入码已兑换一次，达到上限后置 USED。 */
    public Optional<ExecutorEnrollCode> markEnrollCodeUsed(long id, long nodeId) {
        return jdbc.query(
                        "UPDATE ai_executor_enroll_code SET "
                                + "used_count = used_count + 1, "
                                + "status = CASE WHEN used_count + 1 >= max_uses "
                                + "    THEN 'USED' ELSE status END, "
                                + "used_by_node_id = ?, "
                                + "used_at = now(), "
                                + "updated_at = now() "
                                + "WHERE id = ? AND status = 'ACTIVE' AND used_count < max_uses "
                                + "RETURNING id, code_prefix, default_node_name, status, max_uses, "
                                + "used_count, expires_at, created_by, used_by_node_id, "
                                + "NULL::varchar AS used_by_node_name, used_at, created_at",
                        (rs, n) -> mapEnrollCode(rs), nodeId, id)
                .stream().findFirst();
    }

    /** 将过期的 ACTIVE 接入码标记为 EXPIRED。 */
    public void markEnrollCodeExpired(long id) {
        jdbc.update(
                "UPDATE ai_executor_enroll_code SET status = 'EXPIRED', updated_at = now() "
                        + "WHERE id = ? AND status = 'ACTIVE' AND expires_at <= now()",
                id);
    }

    /** 管理员撤销接入码（仅 ACTIVE 可撤销）。 */
    public Optional<ExecutorEnrollCode> revokeEnrollCode(long id) {
        return jdbc.query(
                        "UPDATE ai_executor_enroll_code SET status = 'REVOKED', updated_at = now() "
                                + "WHERE id = ? AND status = 'ACTIVE' "
                                + "RETURNING id, code_prefix, default_node_name, status, max_uses, "
                                + "used_count, expires_at, created_by, used_by_node_id, "
                                + "NULL::varchar AS used_by_node_name, used_at, created_at",
                        (rs, n) -> mapEnrollCode(rs), id)
                .stream().findFirst();
    }

    // ------------------------------------------------------------------
    // 工作项辅助查询
    // ------------------------------------------------------------------

    public long countChildren(long parentId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM work_item WHERE parent_id = ? AND deleted_at IS NULL",
                Long.class, parentId);
        return count == null ? 0L : count;
    }

    public Optional<Long> findOpenChildByLabel(long parentId, String label) {
        return jdbc.query(
                        "SELECT w.id FROM work_item w "
                                + "LEFT JOIN workflow_state s ON s.id = w.state_id "
                                + "WHERE w.parent_id = ? AND w.deleted_at IS NULL "
                                + "AND ? = ANY(w.labels) "
                                + "AND COALESCE(s.category, '') NOT IN ('done', 'canceled') "
                                + "ORDER BY w.id DESC LIMIT 1",
                        (rs, n) -> rs.getLong("id"), parentId, label)
                .stream().findFirst();
    }

    public Optional<Long> findPendingReleaseStateId(long projectId) {
        return jdbc.query(
                        "SELECT id FROM workflow_state WHERE project_id = ? AND active = true "
                                + "AND (name LIKE '%待发布%' OR name LIKE '%发布审核%') "
                                + "ORDER BY CASE WHEN name = '待发布审核' THEN 0 ELSE 1 END, sort, id "
                                + "LIMIT 1",
                        (rs, n) -> rs.getLong("id"), projectId)
                .stream().findFirst();
    }

    public List<Long> findAncestorProjectIds(long itemId) {
        return jdbc.queryForList(
                "WITH RECURSIVE anc AS ("
                        + "  SELECT id, parent_id, project_id, ARRAY[id] AS path "
                        + "  FROM work_item WHERE id = ? "
                        + "  UNION ALL "
                        + "  SELECT w.id, w.parent_id, w.project_id, a.path || w.id "
                        + "  FROM work_item w JOIN anc a ON w.id = a.parent_id "
                        + "  WHERE NOT (w.id = ANY(a.path)) AND array_length(a.path, 1) < 50"
                        + ") SELECT DISTINCT project_id FROM anc",
                Long.class, itemId);
    }

    public List<Long> findDescendantProjectIds(long itemId) {
        return jdbc.queryForList(
                "WITH RECURSIVE descn AS ("
                        + "  SELECT id, project_id, ARRAY[id] AS path "
                        + "  FROM work_item WHERE parent_id = ? "
                        + "  UNION ALL "
                        + "  SELECT w.id, w.project_id, d.path || w.id "
                        + "  FROM work_item w JOIN descn d ON w.parent_id = d.id "
                        + "  WHERE NOT (w.id = ANY(d.path)) AND array_length(d.path, 1) < 50"
                        + ") SELECT DISTINCT project_id FROM descn",
                Long.class, itemId);
    }

    public Map<String, Long> findProjectIdsByItemKeys(Collection<String> itemKeys) {
        if (itemKeys == null || itemKeys.isEmpty()) {
            return Map.of();
        }
        String placeholders = itemKeys.stream().map(k -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>(itemKeys);
        Map<String, Long> result = new LinkedHashMap<>();
        jdbc.query("SELECT item_key, project_id FROM work_item WHERE item_key IN (" + placeholders + ")",
                rs -> {
                    result.put(rs.getString("item_key"), rs.getLong("project_id"));
                }, args.toArray());
        return result;
    }

    public Map<Long, String> findStateNames(Collection<Long> stateIds) {
        if (stateIds == null || stateIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = stateIds.stream().map(k -> "?").collect(Collectors.joining(","));
        Map<Long, String> result = new LinkedHashMap<>();
        jdbc.query("SELECT id, name FROM workflow_state WHERE id IN (" + placeholders + ")",
                rs -> {
                    result.put(rs.getLong("id"), rs.getString("name"));
                }, stateIds.toArray());
        return result;
    }

    // ------------------------------------------------------------------
    // 跨项目任务池
    // ------------------------------------------------------------------

    private static final String POOL_FROM = " FROM ai_job j "
            + "LEFT JOIN ai_job_archive a ON a.job_id = j.id "
            + "JOIN project p ON p.id = j.project_id AND p.deleted_at IS NULL "
            + "JOIN work_item w ON w.id = j.item_id ";

    private PoolFilter buildPoolFilter(boolean admin, long userId, List<JobStatus> statuses,
            String projectKey, String itemType, Stage stage, String keyword) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        where.append(" AND a.job_id IS NULL");
        where.append(" AND NOT (j.status IN ('FAILED','CANCELED') AND EXISTS ("
                + "SELECT 1 FROM ai_job newer WHERE newer.item_id = j.item_id "
                + "AND newer.stage = j.stage AND newer.id > j.id))");
        List<Object> args = new ArrayList<>();
        if (!admin) {
            where.append(" AND EXISTS (SELECT 1 FROM project_member pm "
                    + "WHERE pm.project_id = j.project_id AND pm.user_id = ?)");
            args.add(userId);
        }
        if (projectKey != null && !projectKey.isBlank()) {
            where.append(" AND p.key = ?");
            args.add(projectKey);
        }
        if (itemType != null && !itemType.isBlank()) {
            where.append(" AND w.type = ?");
            args.add(itemType);
        }
        if (stage != null) {
            where.append(" AND j.stage = ?");
            args.add(stage.name());
        }
        if (statuses != null && !statuses.isEmpty()) {
            where.append(" AND j.status IN (")
                    .append(statuses.stream().map(s -> "?").collect(Collectors.joining(",")))
                    .append(")");
            for (JobStatus status : statuses) {
                args.add(status.name());
            }
        }
        if (keyword != null && !keyword.isBlank()) {
            String pattern = "%" + escapeLike(keyword.trim().toLowerCase(Locale.ROOT)) + "%";
            where.append(" AND (lower(w.item_key) LIKE ? ESCAPE '\\' "
                    + "OR lower(w.title) LIKE ? ESCAPE '\\' "
                    + "OR lower(p.key) LIKE ? ESCAPE '\\' "
                    + "OR lower(p.name) LIKE ? ESCAPE '\\')");
            args.add(pattern);
            args.add(pattern);
            args.add(pattern);
            args.add(pattern);
        }
        return new PoolFilter(where.toString(), args);
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public List<PoolJobRow> listPoolJobs(boolean admin, long userId, List<JobStatus> statuses,
            String projectKey, String itemType, Stage stage, String keyword, int limit, int offset) {
        PoolFilter filter = buildPoolFilter(admin, userId, statuses, projectKey, itemType, stage,
                keyword);
        List<Object> args = new ArrayList<>(filter.args());
        args.add(limit);
        args.add(offset);
        String sql = "SELECT j.*, p.key AS pool_project_key, p.name AS pool_project_name, "
                + "w.item_key AS pool_item_key, w.type AS pool_item_type, "
                + "w.title AS pool_item_title" + POOL_FROM + filter.where()
                + " ORDER BY j.created_at DESC, j.id DESC LIMIT ? OFFSET ?";
        return jdbc.query(sql, (rs, n) -> new PoolJobRow(
                mapJob(rs),
                rs.getString("pool_project_key"),
                rs.getString("pool_project_name"),
                rs.getString("pool_item_key"),
                rs.getString("pool_item_type"),
                rs.getString("pool_item_title")), args.toArray());
    }

    public long countPoolJobs(boolean admin, long userId, List<JobStatus> statuses,
            String projectKey, String itemType, Stage stage, String keyword) {
        PoolFilter filter = buildPoolFilter(admin, userId, statuses, projectKey, itemType, stage,
                keyword);
        Long count = jdbc.queryForObject("SELECT count(*)" + POOL_FROM + filter.where(),
                Long.class, filter.args().toArray());
        return count == null ? 0L : count;
    }

    /** 统计任务池各视图及细分状态数量，口径与 {@code AiJobService#parsePoolView} 保持严格一致。 */
    public PoolSummary summarizePoolJobs(boolean admin, long userId, String projectKey,
            String itemType, Stage stage, String keyword) {
        PoolFilter filter = buildPoolFilter(admin, userId, null, projectKey, itemType, stage,
                keyword);
        String sql = "SELECT count(*) AS total, "
                + "count(*) FILTER (WHERE j.status IN ('PRECHECKING','QUEUED')) AS pending, "
                + "count(*) FILTER (WHERE j.status IN "
                + "    ('RUNNING','WAITING_APPROVAL','WAITING_HUMAN')) AS processing, "
                + "count(*) FILTER (WHERE j.status IN ('SUCCEEDED','CANCELED')) AS completed, "
                + "count(*) FILTER (WHERE j.status = 'FAILED') AS exception, "
                + "count(*) FILTER (WHERE j.status IN ("
                + "    'PRECHECKING','QUEUED','RUNNING','WAITING_APPROVAL','WAITING_HUMAN')) "
                + "AS active, "
                + "count(*) FILTER (WHERE j.status = 'WAITING_APPROVAL') AS waiting_approval"
                + POOL_FROM + filter.where();
        return jdbc.queryForObject(sql, (rs, n) -> new PoolSummary(
                rs.getLong("pending"), rs.getLong("processing"), rs.getLong("completed"),
                rs.getLong("exception"), rs.getLong("total"),
                rs.getLong("active"), rs.getLong("waiting_approval")), filter.args().toArray());
    }

    /** 归档历史异常任务：只记录归档元数据，不改变 ai_job.status 与执行历史。 */
    public void archiveJob(long jobId, long actorId, String reason) {
        jdbc.update("INSERT INTO ai_job_archive (job_id, reason, archived_by, archived_at) "
                + "VALUES (?, ?, ?, now()) "
                + "ON CONFLICT (job_id) DO UPDATE SET reason = EXCLUDED.reason, "
                + "archived_by = EXCLUDED.archived_by, archived_at = now()",
                jobId, reason, actorId);
    }

    /** 取消归档（恢复任务池展示），可逆操作。 */
    public int unarchiveJob(long jobId) {
        return jdbc.update("DELETE FROM ai_job_archive WHERE job_id = ?", jobId);
    }

    // ------------------------------------------------------------------
    // Cron 调度
    // ------------------------------------------------------------------

    /** 候选工作项：未删除、非终态、REQUIREMENT/BUG、且从未存在任何历史 AI 任务。 */
    public List<ScheduleCandidate> findScheduleCandidates(long projectId) {
        return jdbc.query(
                "SELECT w.id AS item_id, w.item_key, w.type, w.title, "
                        + "COALESCE(ic.bug_safe_confirmed, false) AS bug_safe_confirmed "
                        + "FROM work_item w "
                        + "LEFT JOIN workflow_state s ON s.id = w.state_id "
                        + "LEFT JOIN ai_item_config ic ON ic.item_id = w.id "
                        + "WHERE w.project_id = ? AND w.deleted_at IS NULL "
                        + "AND w.type IN ('REQUIREMENT', 'BUG') "
                        + "AND COALESCE(s.category, '') NOT IN ('done', 'canceled', 'cancelled') "
                        + "AND NOT EXISTS (SELECT 1 FROM ai_job j WHERE j.item_id = w.id) "
                        + "ORDER BY w.id",
                (rs, n) -> new ScheduleCandidate(
                        rs.getLong("item_id"),
                        rs.getString("item_key"),
                        rs.getString("type"),
                        rs.getString("title"),
                        rs.getBoolean("bug_safe_confirmed")),
                projectId);
    }

    /** 领取项目秒级调度槽位；已存在（其他实例/重启/同秒）返回空。 */
    public Optional<Long> claimScheduleRun(long projectId, Instant slot, String cronExpression,
            ProjectConfigMode configSource) {
        OffsetDateTime slotAt = OffsetDateTime.ofInstant(slot, ZoneOffset.ofHours(8));
        return jdbc.query(
                        "INSERT INTO ai_schedule_run(project_id, scheduled_slot, cron_expression, "
                                + "config_source, status, started_at, created_at) "
                                + "VALUES (?, ?, ?, ?, 'CLAIMED', now(), now()) "
                                + "ON CONFLICT (project_id, scheduled_slot) "
                                + "DO NOTHING RETURNING id",
                        (rs, n) -> rs.getLong("id"),
                        projectId, slotAt, truncate(cronExpression, 64),
                        configSource.name())
                .stream().findFirst();
    }

    public void updateScheduleRunCounts(long runId, int candidateCount, int triggeredCount,
            int skippedCount, int failedCount) {
        jdbc.update(
                "UPDATE ai_schedule_run SET candidate_count = ?, triggered_count = ?, "
                        + "skipped_count = ?, failed_count = ? WHERE id = ?",
                candidateCount, triggeredCount, skippedCount, failedCount, runId);
    }

    public void finishScheduleRun(long runId, String status, int candidateCount,
            int triggeredCount, int skippedCount, int failedCount, String errorMessage) {
        jdbc.update(
                "UPDATE ai_schedule_run SET status = ?, candidate_count = ?, triggered_count = ?, "
                        + "skipped_count = ?, failed_count = ?, error_message = ?, "
                        + "finished_at = now() WHERE id = ?",
                status, candidateCount, triggeredCount, skippedCount, failedCount,
                truncate(errorMessage, 500), runId);
    }

    // ------------------------------------------------------------------
    // 异常任务与 BUG 修复单关联（STEADTRACK-73）
    // ------------------------------------------------------------------

    private static final String JOB_COLUMNS = "j.id, j.project_id, j.item_id, j.stage, j.status, "
            + "j.attempt, j.idempotency_key, j.payload, j.result, j.error_code, j.error_message, "
            + "j.lease_owner, j.lease_expires_at, j.heartbeat_at, j.next_attempt_at, "
            + "j.cancel_requested, j.cancellation_reason, j.started_at, j.finished_at, "
            + "j.created_by, j.created_at, j.updated_at, j.trigger_mode, j.config_source, "
            + "j.scheduled_start, j.target_node_name, j.merge_set_id, "
            + "j.target_node_pin_source, j.target_node_pin_by, j.target_node_pin_at, "
            + "j.target_node_pin_expires_at, j.target_node_pin_reason, "
            + "j.target_agent, j.thinking_level, j.terminal_kind, j.terminal_request_hash, "
            + "j.terminal_at, j.retry_affinity_node, j.retry_affinity_count, "
            + "j.assigned_node_name, j.assigned_at";

    /** 事务内按幂等键加锁，防止相同 Idempotency-Key 并发重复创建 BUG。 */
    public void lockBugIdempotencyKey(String idempotencyKey) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext('steadtrack_ai_bug_idem_' || ?))",
                idempotencyKey);
    }

    /** 批量查询多个 AI 任务关联的未删除 BUG 修复单摘要（避免 N+1 查询）。 */
    public Map<Long, List<LinkedBugRow>> findLinkedBugsByJobIds(Collection<Long> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = jobIds.stream().map(id -> "?").collect(Collectors.joining(","));
        String sql = "SELECT l.job_id, w.id AS bug_item_id, w.item_key, p.key AS project_key, "
                + "w.title, COALESCE(s.name, '') AS state_name, "
                + "COALESCE(s.category, '') AS state_category "
                + "FROM ai_job_bug_link l "
                + "JOIN work_item w ON w.id = l.bug_item_id AND w.deleted_at IS NULL "
                + "JOIN project p ON p.id = w.project_id AND p.deleted_at IS NULL "
                + "LEFT JOIN workflow_state s ON s.id = w.state_id "
                + "WHERE l.job_id IN (" + placeholders + ") "
                + "ORDER BY l.created_at DESC, l.id DESC";
        Map<Long, List<LinkedBugRow>> grouped = new LinkedHashMap<>();
        jdbc.query(sql, rs -> {
            long jobId = rs.getLong("job_id");
            LinkedBugRow row = new LinkedBugRow(
                    jobId,
                    rs.getLong("bug_item_id"),
                    rs.getString("item_key"),
                    rs.getString("project_key"),
                    rs.getString("title"),
                    rs.getString("state_name"),
                    rs.getString("state_category"));
            grouped.computeIfAbsent(jobId, key -> new ArrayList<>()).add(row);
        }, jobIds.toArray());
        return grouped;
    }

    /**
     * 查询同项目、同阶段、同错误码的异常候选任务（FAILED / WAITING_HUMAN），
     * 供服务层执行确定性归一化指纹精确匹配。
     */
    public List<PoolJobRow> findSimilarErrorCandidates(long projectId, Stage stage,
            String errorCode, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        String normalizedCode = errorCode == null || errorCode.isBlank()
                ? "UNKNOWN"
                : errorCode.trim().toUpperCase(Locale.ROOT);
        boolean unknownCode = "UNKNOWN".equals(normalizedCode);
        String codeCondition = unknownCode
                ? "AND (NULLIF(TRIM(COALESCE(j.error_code, '')), '') IS NULL "
                        + "OR UPPER(TRIM(j.error_code)) = 'UNKNOWN') "
                : "AND UPPER(TRIM(COALESCE(j.error_code, ''))) = ? ";
        String sql = "SELECT " + JOB_COLUMNS + ", p.key AS pool_project_key, "
                + "p.name AS pool_project_name, w.item_key AS pool_item_key, "
                + "w.type AS pool_item_type, w.title AS pool_item_title "
                + "FROM ai_job j "
                + "JOIN project p ON p.id = j.project_id AND p.deleted_at IS NULL "
                + "JOIN work_item w ON w.id = j.item_id "
                + "WHERE j.project_id = ? AND j.stage = ? "
                + "AND j.status IN ('FAILED', 'WAITING_HUMAN') "
                + codeCondition
                + "ORDER BY COALESCE(j.finished_at, j.updated_at, j.created_at) DESC, j.id DESC "
                + "LIMIT ?";
        List<Object> args = new ArrayList<>();
        args.add(projectId);
        args.add(stage.name());
        if (!unknownCode) {
            args.add(normalizedCode);
        }
        args.add(safeLimit);
        return jdbc.query(sql, (rs, n) -> mapPoolJobRow(rs), args.toArray());
    }

    /** 按任务 ID 集合批量查询任务及其项目/工作项摘要。 */
    public List<PoolJobRow> findPoolJobsByIds(Collection<Long> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return List.of();
        }
        String placeholders = jobIds.stream().map(id -> "?").collect(Collectors.joining(","));
        String sql = "SELECT " + JOB_COLUMNS + ", p.key AS pool_project_key, "
                + "p.name AS pool_project_name, w.item_key AS pool_item_key, "
                + "w.type AS pool_item_type, w.title AS pool_item_title "
                + "FROM ai_job j "
                + "JOIN project p ON p.id = j.project_id AND p.deleted_at IS NULL "
                + "JOIN work_item w ON w.id = j.item_id "
                + "WHERE j.id IN (" + placeholders + ")";
        return jdbc.query(sql, (rs, n) -> mapPoolJobRow(rs), jobIds.toArray());
    }

    /** 查询关联到指定 BUG 工作项的所有 AI 异常任务。 */
    public List<PoolJobRow> findLinkedJobsByBugItemId(long bugItemId) {
        String sql = "SELECT " + JOB_COLUMNS + ", p.key AS pool_project_key, "
                + "p.name AS pool_project_name, w.item_key AS pool_item_key, "
                + "w.type AS pool_item_type, w.title AS pool_item_title "
                + "FROM ai_job_bug_link l "
                + "JOIN ai_job j ON j.id = l.job_id "
                + "JOIN project p ON p.id = j.project_id AND p.deleted_at IS NULL "
                + "JOIN work_item w ON w.id = j.item_id "
                + "WHERE l.bug_item_id = ? "
                + "ORDER BY COALESCE(j.finished_at, j.updated_at, j.created_at) DESC, j.id DESC";
        return jdbc.query(sql, (rs, n) -> mapPoolJobRow(rs), bugItemId);
    }

    /** 查询指定 BUG 工作项关联的全部任务 ID。 */
    public List<Long> findLinkedJobIdsByBugItemId(long bugItemId) {
        return jdbc.queryForList(
                "SELECT job_id FROM ai_job_bug_link WHERE bug_item_id = ? ORDER BY id",
                Long.class, bugItemId);
    }

    /** 插入任务与 BUG 关联；若已存在则幂等忽略，返回是否新建记录。 */
    public boolean insertJobBugLink(long jobId, long bugItemId, String errorFingerprint,
            long createdBy) {
        int inserted = jdbc.update(
                "INSERT INTO ai_job_bug_link(job_id, bug_item_id, error_fingerprint, created_by, "
                        + "created_at) VALUES (?, ?, ?, ?, now()) "
                        + "ON CONFLICT (job_id, bug_item_id) DO NOTHING",
                jobId, bugItemId, truncate(errorFingerprint, 64), createdBy);
        return inserted == 1;
    }

    /** 查询幂等键对应的提单记录。 */
    public Optional<BugSubmissionRow> findBugSubmissionByIdempotencyKey(String idempotencyKey) {
        return jdbc.query(
                        "SELECT idempotency_key, project_id, source_job_id, bug_item_id, "
                                + "error_fingerprint, created_by, created_at "
                                + "FROM ai_job_bug_submission WHERE idempotency_key = ?",
                        (rs, n) -> new BugSubmissionRow(
                                rs.getString("idempotency_key"),
                                rs.getLong("project_id"),
                                rs.getLong("source_job_id"),
                                rs.getLong("bug_item_id"),
                                rs.getString("error_fingerprint"),
                                rs.getLong("created_by"),
                                offset(rs, "created_at")),
                        idempotencyKey)
                .stream().findFirst();
    }

    /** 记录 create-bug 幂等提交映射。 */
    public void insertBugSubmission(String idempotencyKey, long projectId, long sourceJobId,
            long bugItemId, String errorFingerprint, long createdBy) {
        jdbc.update(
                "INSERT INTO ai_job_bug_submission(idempotency_key, project_id, source_job_id, "
                        + "bug_item_id, error_fingerprint, created_by, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, now()) "
                        + "ON CONFLICT (idempotency_key) DO NOTHING",
                truncate(idempotencyKey, 128), projectId, sourceJobId, bugItemId,
                truncate(errorFingerprint, 64), createdBy);
    }

    /** 批量查询哪些工作项当前存在进行中的 AI 活动任务。 */
    public java.util.Set<Long> findItemIdsWithActiveJob(Collection<Long> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) {
            return java.util.Set.of();
        }
        String placeholders = itemIds.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Long> found = jdbc.queryForList(
                "SELECT DISTINCT item_id FROM ai_job WHERE item_id IN (" + placeholders + ") "
                        + "AND status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL')",
                Long.class, itemIds.toArray());
        return new java.util.LinkedHashSet<>(found);
    }

    /** 原子追加工作项标签（若未包含则追加并递增 version）。 */
    public int appendWorkItemLabel(long itemId, String label) {
        if (label == null || label.isBlank()) {
            return 0;
        }
        String safeLabel = label.trim();
        return jdbc.update(
                "UPDATE work_item SET labels = array_append(COALESCE(labels, ARRAY[]::text[]), ?), "
                        + "version = version + 1, updated_at = now() "
                        + "WHERE id = ? AND deleted_at IS NULL "
                        + "AND NOT (? = ANY(COALESCE(labels, ARRAY[]::text[])))",
                safeLabel, itemId, safeLabel);
    }

    private PoolJobRow mapPoolJobRow(ResultSet rs) throws SQLException {
        return new PoolJobRow(
                mapJob(rs),
                rs.getString("pool_project_key"),
                rs.getString("pool_project_name"),
                rs.getString("pool_item_key"),
                rs.getString("pool_item_type"),
                rs.getString("pool_item_title"));
    }

    // ------------------------------------------------------------------
    // 内部记录
    // ------------------------------------------------------------------

    public record LinkedBugRow(
            long jobId,
            long itemId,
            String itemKey,
            String projectKey,
            String title,
            String stateName,
            String stateCategory) {
    }

    public record BugSubmissionRow(
            String idempotencyKey,
            long projectId,
            long sourceJobId,
            long bugItemId,
            String errorFingerprint,
            long createdBy,
            OffsetDateTime createdAt) {
    }

    public record ProjectConfigRow(
            long projectId,
            String projectKey,
            String projectName,
            ProjectConfig config,
            String updatedByName) {
    }

    public record ProjectWorkspaceRow(
            long projectId,
            String projectKey,
            String projectName,
            ProjectWorkspace workspace,
            String updatedByName) {
    }

    public record PoolJobRow(
            Job job,
            String projectKey,
            String projectName,
            String itemKey,
            String itemType,
            String itemTitle) {
    }

    public record PoolSummary(
            long pending,
            long processing,
            long completed,
            long exception,
            long total,
            long active,
            long waitingApproval) {

        /** 兼容既有 5 参构造（active 由 pending + processing 推导，waitingApproval 默认 0）。 */
        public PoolSummary(long pending, long processing, long completed, long exception,
                long total) {
            this(pending, processing, completed, exception, total,
                    pending + processing, 0L);
        }
    }

    // ------------------------------------------------------------------
    // regent 平台对接扩展（V34/V35）
    // ------------------------------------------------------------------

    /** 未删除节点总数（节点池配额口径）。 */
    public int countExecutorNodes() {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM ai_executor_node",
                Integer.class);
        return count == null ? 0 : count;
    }

    /** 新增 REGENT 节点（指定 api_protocol / agent_class）。 */
    public ExecutorNode insertExecutorNodeWithProtocol(String name, String tokenHash,
            Map<String, Object> capabilities, String apiProtocol, String agentClass) {
        return jdbc.queryForObject(
                "INSERT INTO ai_executor_node(name, token_hash, status, capabilities, "
                        + "active_jobs, max_concurrency, schedule_window, schedule_timezone, "
                        + "night_auto_advance, drain_mode, runtime_config, allow_release_runs, "
                        + "config_version, api_protocol, agent_class, created_at, updated_at) "
                        + "VALUES (?, ?, 'OFFLINE', ?::jsonb, 0, 1, NULL, 'Asia/Shanghai', "
                        + "false, false, '{}'::jsonb, true, 1, ?, ?, now(), now()) "
                        + "RETURNING " + EXECUTOR_NODE_COLUMNS,
                (rs, n) -> mapNode(rs), name, tokenHash,
                toJson(capabilities == null ? Map.of() : capabilities),
                apiProtocol == null ? "LEGACY" : apiProtocol, agentClass);
    }

    /** 新增节点（含完整平台化策略与 regent 方言/分类字段）。 */
    public ExecutorNode insertExecutorNodeFull(String name, String tokenHash,
            Map<String, Object> capabilities, int maxConcurrency, String scheduleWindow,
            String scheduleTimezone, boolean nightAutoAdvance, boolean drainMode,
            Map<String, Object> runtimeConfig, boolean allowReleaseRuns, String apiProtocol,
            String agentClass) {
        return jdbc.queryForObject(
                "INSERT INTO ai_executor_node(name, token_hash, status, capabilities, "
                        + "active_jobs, max_concurrency, schedule_window, schedule_timezone, "
                        + "night_auto_advance, drain_mode, runtime_config, allow_release_runs, "
                        + "config_version, api_protocol, agent_class, created_at, updated_at) "
                        + "VALUES (?, ?, 'OFFLINE', ?::jsonb, 0, ?, ?, ?, ?, ?, ?::jsonb, ?, 1, ?, ?, "
                        + "now(), now()) RETURNING " + EXECUTOR_NODE_COLUMNS,
                (rs, n) -> mapNode(rs), name, tokenHash,
                toJson(capabilities == null ? Map.of() : capabilities),
                maxConcurrency, scheduleWindow,
                scheduleTimezone == null || scheduleTimezone.isBlank()
                        ? "Asia/Shanghai" : scheduleTimezone,
                nightAutoAdvance, drainMode,
                toJson(runtimeConfig == null ? Map.of() : runtimeConfig),
                allowReleaseRuns, apiProtocol == null ? "LEGACY" : apiProtocol, agentClass);
    }

    /** 更新节点协议方言与分类（ai_config 管理端）。 */
    public Optional<ExecutorNode> updateExecutorNodeProtocol(long id, String apiProtocol,
            boolean updateAgentClass, String agentClass, boolean bumpConfigVersion) {
        return jdbc.query(
                        "UPDATE ai_executor_node SET "
                                + "api_protocol = COALESCE(?::varchar, api_protocol), "
                                + "agent_class = CASE WHEN ? THEN ?::varchar ELSE agent_class END, "
                                + "config_version = CASE WHEN ? THEN config_version + 1 "
                                + "    ELSE config_version END, "
                                + "updated_at = now() WHERE id = ? RETURNING "
                                + EXECUTOR_NODE_COLUMNS,
                        (rs, n) -> mapNode(rs), apiProtocol, updateAgentClass, agentClass,
                        bumpConfigVersion, id)
                .stream().findFirst();
    }

    /** 轮换 token：旧哈希进入宽限期（previous_token_hash / expires_at）。 */
    public void rotateNodeToken(long id, String newTokenHash, String previousHash,
            OffsetDateTime previousExpiresAt) {
        jdbc.update(
                "UPDATE ai_executor_node SET token_hash = ?, previous_token_hash = ?, "
                        + "previous_token_expires_at = ?, updated_at = now() WHERE id = ?",
                newTokenHash, previousHash,
                previousExpiresAt == null ? null : Timestamp.from(previousExpiresAt.toInstant()),
                id);
    }

    /** enroll 重复签发新 token（旧 token 进入宽限期）。 */
    public void refreshNodeToken(long id, String newTokenHash, String previousHash,
            OffsetDateTime previousExpiresAt) {
        rotateNodeToken(id, newTokenHash, previousHash, previousExpiresAt);
    }

    /** REGENT 心跳上报 status=OFFLINE：节点置离线但保留节点与 token。 */
    public void markNodeOffline(long id) {
        jdbc.update("UPDATE ai_executor_node SET status = 'OFFLINE', updated_at = now() "
                + "WHERE id = ? AND status <> 'DISABLED'", id);
    }

    public Optional<String> findNodeTokenHash(long id) {
        return jdbc.queryForList("SELECT token_hash FROM ai_executor_node WHERE id = ?",
                String.class, id).stream().findFirst();
    }

    /** 取消请求后立即清空租约过期时间（在途回执按 attempt 判定 STALE）。 */
    public void clearJobLeaseExpires(long jobId) {
        jdbc.update("UPDATE ai_job SET lease_expires_at = NULL, updated_at = now() WHERE id = ?",
                jobId);
    }

    public void touchNodeLastClaim(long id, Instant at) {
        jdbc.update("UPDATE ai_executor_node SET last_claim_at = ? WHERE id = ?",
                Timestamp.from(at), id);
    }

    /** 删除节点并写入 token 墓碑（返回被删除节点名）。 */
    public Optional<String> deleteExecutorNodeWithTombstone(long id) {
        Optional<ExecutorNode> node = findNodeById(id);
        if (node.isEmpty()) {
            return Optional.empty();
        }
        jdbc.update("INSERT INTO ai_executor_deleted_token(token_hash, node_name, deleted_at) "
                + "SELECT token_hash, name, now() FROM ai_executor_node WHERE id = ? "
                + "ON CONFLICT (token_hash) DO NOTHING", id);
        jdbc.update("INSERT INTO ai_executor_deleted_token(token_hash, node_name, deleted_at) "
                + "SELECT previous_token_hash, name, now() FROM ai_executor_node "
                + "WHERE id = ? AND previous_token_hash IS NOT NULL "
                + "ON CONFLICT (token_hash) DO NOTHING", id);
        jdbc.update("DELETE FROM ai_executor_node WHERE id = ?", id);
        return Optional.of(node.get().name());
    }

    public ExecutorNode heartbeatNodeWithMode(long id, String capabilitiesJson,
            boolean markOnline, Long appliedConfigVersion, String appliedConfigJson) {
        return jdbc.queryForObject(
                "UPDATE ai_executor_node SET last_heartbeat_at = now(), "
                        + "status = CASE WHEN status = 'DISABLED' THEN 'DISABLED' "
                        + "    WHEN ? THEN 'ONLINE' ELSE status END, "
                        + "capabilities = COALESCE(?::jsonb, capabilities), "
                        + "applied_config_version = COALESCE(?::bigint, applied_config_version), "
                        + "applied_config = COALESCE(?::jsonb, applied_config), "
                        + "updated_at = now() "
                        + "WHERE id = ? RETURNING " + EXECUTOR_NODE_COLUMNS,
                (rs, n) -> mapNode(rs), markOnline, capabilitiesJson, appliedConfigVersion,
                appliedConfigJson, id);
    }

    /** 节点 agent 注册表全量读取（nodeId 为空则读全部）。 */
    public List<AiModels.ExecutorNodeAgent> listNodeAgents(Long nodeId) {
        String sql = "SELECT * FROM ai_executor_node_agent"
                + (nodeId == null ? "" : " WHERE node_id = ?") + " ORDER BY node_id, agent_id";
        Object[] args = nodeId == null ? new Object[0] : new Object[] {nodeId};
        return jdbc.query(sql, (rs, n) -> mapNodeAgent(rs), args);
    }

    private AiModels.ExecutorNodeAgent mapNodeAgent(ResultSet rs) throws SQLException {
        return new AiModels.ExecutorNodeAgent(
                rs.getLong("id"),
                rs.getLong("node_id"),
                rs.getString("agent_id"),
                rs.getString("model"),
                nullableInt(rs, "context_window"),
                readStringList(rs.getString("thinking_levels")),
                rs.getString("default_thinking_level"),
                rs.getString("agent_class"),
                rs.getString("adapter"),
                rs.getString("transport"),
                readStringList(rs.getString("stages")),
                nullableInt(rs, "max_concurrency"),
                rs.getString("version"),
                rs.getString("status"),
                offset(rs, "last_seen_at"),
                readMap(rs.getString("raw")));
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> list = objectMapper.readValue(json, new TypeReference<>() {});
            return list == null ? List.of() : list;
        } catch (Exception ex) {
            return List.of();
        }
    }

    /** 同步节点上报的 agent 注册表：存在的 upsert 为 ACTIVE，本次缺失的标 STALE。 */
    public void syncNodeAgents(long nodeId, List<AiModels.AgentCapability> agents) {
        List<String> seen = new ArrayList<>();
        if (agents != null) {
            for (AiModels.AgentCapability agent : agents) {
                if (agent == null || agent.agentId() == null || agent.agentId().isBlank()) {
                    continue;
                }
                seen.add(agent.agentId());
                jdbc.update(
                        "INSERT INTO ai_executor_node_agent(node_id, agent_id, model, "
                                + "context_window, thinking_levels, default_thinking_level, "
                                + "agent_class, adapter, transport, stages, max_concurrency, "
                                + "version, status, last_seen_at, raw, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?, ?, "
                                + "'ACTIVE', now(), ?::jsonb, now(), now()) "
                                + "ON CONFLICT (node_id, agent_id) DO UPDATE SET "
                                + "model = EXCLUDED.model, "
                                + "context_window = EXCLUDED.context_window, "
                                + "thinking_levels = EXCLUDED.thinking_levels, "
                                + "default_thinking_level = EXCLUDED.default_thinking_level, "
                                + "agent_class = EXCLUDED.agent_class, "
                                + "adapter = EXCLUDED.adapter, "
                                + "transport = EXCLUDED.transport, "
                                + "stages = EXCLUDED.stages, "
                                + "max_concurrency = EXCLUDED.max_concurrency, "
                                + "version = EXCLUDED.version, "
                                + "status = 'ACTIVE', last_seen_at = now(), "
                                + "raw = EXCLUDED.raw, updated_at = now()",
                        nodeId, agent.agentId(), agent.model(), agent.contextWindow(),
                        agent.thinkingLevels() == null ? null : toJson(agent.thinkingLevels()),
                        agent.defaultThinkingLevel(), agent.agentClass(), agent.adapter(),
                        agent.transport(),
                        agent.stages() == null ? null : toJson(agent.stages()),
                        agent.maxConcurrency(), agent.version(),
                        toJson(agent.raw() == null ? Map.of() : agent.raw()));
            }
        }
        if (seen.isEmpty()) {
            jdbc.update("UPDATE ai_executor_node_agent SET status = 'STALE', updated_at = now() "
                    + "WHERE node_id = ? AND status = 'ACTIVE'", nodeId);
        } else {
            String placeholders = seen.stream().map(x -> "?").collect(Collectors.joining(","));
            List<Object> args = new ArrayList<>();
            args.add(nodeId);
            args.addAll(seen);
            jdbc.update("UPDATE ai_executor_node_agent SET status = 'STALE', updated_at = now() "
                    + "WHERE node_id = ? AND status = 'ACTIVE' AND agent_id NOT IN ("
                    + placeholders + ")", args.toArray());
        }
    }

    /** 接入码是否已绑定指定节点名（同码同名幂等 enroll）。 */
    public Optional<Long> findEnrollmentNodeIdByCode(long codeId, String nodeName) {
        return jdbc.queryForList(
                        "SELECT n.id FROM ai_executor_enroll_redemption r "
                                + "JOIN ai_executor_node n ON n.id = r.node_id "
                                + "WHERE r.code_id = ? AND n.name = ?",
                        Long.class, codeId, nodeName)
                .stream().findFirst();
    }

    public void insertEnrollRedemption(long codeId, long nodeId) {
        jdbc.update("INSERT INTO ai_executor_enroll_redemption(code_id, node_id, created_at) "
                + "VALUES (?, ?, now()) ON CONFLICT (code_id, node_id) DO NOTHING", codeId, nodeId);
    }

    /** 接入码绑定一个新的不同节点：used_count+1，达到上限置 USED。 */
    public Optional<ExecutorEnrollCode> incrementEnrollCodeUsed(long codeId, long nodeId) {
        return jdbc.query(
                        "UPDATE ai_executor_enroll_code SET "
                                + "used_count = used_count + 1, "
                                + "status = CASE WHEN used_count + 1 >= max_uses "
                                + "    THEN 'USED' ELSE status END, "
                                + "used_by_node_id = ?, used_at = now(), updated_at = now() "
                                + "WHERE id = ? AND status = 'ACTIVE' AND used_count < max_uses "
                                + "RETURNING id, code_prefix, default_node_name, status, max_uses, "
                                + "used_count, expires_at, created_by, used_by_node_id, "
                                + "NULL::varchar AS used_by_node_name, used_at, created_at",
                        (rs, n) -> mapEnrollCode(rs), nodeId, codeId)
                .stream().findFirst();
    }

    /** 接入码过期扫描含已用尽情况（查询时动态投影），此处只处理时间过期。 */
    public Optional<ExecutorEnrollCode> findEnrollCodeByHashForUpdateFull(String codeHash) {
        return findEnrollCodeByHashForUpdate(codeHash);
    }

    // ---- Idempotency-Key ----

    public Optional<IdempotencyRecord> findIdempotency(long nodeId, String scope, String key) {
        return jdbc.query(
                        "SELECT id, node_id, scope, idem_key, request_hash, http_status, "
                                + "response_body::text AS response_body, expires_at "
                                + "FROM ai_executor_idempotency WHERE node_id = ? AND scope = ? "
                                + "AND idem_key = ? AND expires_at > now()",
                        (rs, n) -> new IdempotencyRecord(rs.getLong("id"), rs.getLong("node_id"),
                                rs.getString("scope"), rs.getString("idem_key"),
                                rs.getString("request_hash"), rs.getInt("http_status"),
                                rs.getString("response_body"), offset(rs, "expires_at")),
                        nodeId, scope, key)
                .stream().findFirst();
    }

    public void saveIdempotency(long nodeId, String scope, String key, String requestHash,
            int httpStatus, String responseBody, OffsetDateTime expiresAt) {
        jdbc.update(
                "INSERT INTO ai_executor_idempotency(node_id, scope, idem_key, request_hash, "
                        + "http_status, response_body, created_at, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, now(), ?) "
                        + "ON CONFLICT (node_id, scope, idem_key) DO UPDATE SET "
                        + "request_hash = EXCLUDED.request_hash, "
                        + "http_status = EXCLUDED.http_status, "
                        + "response_body = EXCLUDED.response_body, "
                        + "expires_at = EXCLUDED.expires_at",
                nodeId, scope, key, requestHash, httpStatus, responseBody,
                Timestamp.from(expiresAt.toInstant()));
    }

    public int purgeExpiredIdempotency() {
        return jdbc.update("DELETE FROM ai_executor_idempotency WHERE expires_at <= now()");
    }

    // ---- REGENT 批量事件 ----

    /**
     * 写入执行器事件（source=EXECUTOR）：按 (job_id, executor_seq) 幂等，
     * 同时分配平台 seq 供时间线直接复用。返回空表示该事件已存在（去重）。
     */
    public Optional<JobEvent> appendExecutorEventIfAbsent(long jobId, long projectId,
            String eventType, String message, Map<String, Object> data, int executorSeq) {
        Integer exists = jdbc.queryForObject(
                "SELECT count(*) FROM ai_job_event WHERE job_id = ? AND executor_seq = ?",
                Integer.class, jobId, executorSeq);
        if (exists != null && exists > 0) {
            return Optional.empty();
        }
        Integer maxSeq = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seq), 0) FROM ai_job_event WHERE job_id = ?",
                Integer.class, jobId);
        int seq = (maxSeq == null ? 0 : maxSeq) + 1;
        return jdbc.query(
                        "INSERT INTO ai_job_event(job_id, project_id, seq, event_type, message, "
                                + "data, source, executor_seq, created_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?::jsonb, 'EXECUTOR', ?, now()) "
                                + "ON CONFLICT (job_id, executor_seq) WHERE executor_seq IS NOT NULL "
                                + "DO NOTHING RETURNING *",
                        (rs, n) -> mapEvent(rs), jobId, projectId, seq,
                        truncate(eventType, 48), truncate(message, 4000),
                        toJson(data == null ? Map.of() : data), executorSeq)
                .stream().findFirst();
    }

    /** 写入任务终态指纹（首次终态）。 */
    public void updateTerminalFingerprint(long jobId, String kind, String hash,
            OffsetDateTime at) {
        jdbc.update("UPDATE ai_job SET terminal_kind = ?, terminal_request_hash = ?, "
                        + "terminal_at = ? WHERE id = ?",
                kind, hash, Timestamp.from(at.toInstant()), jobId);
    }

    /** 自动重试亲和信息写入；clearAssigned=true 时清空软指派重算。 */
    public void updateRetryAffinity(long jobId, String affinityNode, int affinityCount,
            boolean clearAssigned) {
        jdbc.update("UPDATE ai_job SET retry_affinity_node = ?, retry_affinity_count = ?, "
                        + "assigned_node_name = CASE WHEN ? THEN NULL ELSE assigned_node_name END, "
                        + "assigned_at = CASE WHEN ? THEN NULL ELSE assigned_at END, "
                        + "updated_at = now() WHERE id = ?",
                affinityNode, affinityCount, clearAssigned, clearAssigned, jobId);
    }

    /** 任务目标/思考等级写入（T-13）。 */
    public void updateJobTarget(long jobId, String targetAgent, String thinkingLevel) {
        jdbc.update("UPDATE ai_job SET target_agent = ?, thinking_level = ?, updated_at = now() "
                + "WHERE id = ?", targetAgent, thinkingLevel, jobId);
    }

    public int assignJobNode(long jobId, String nodeName) {
        return jdbc.update("UPDATE ai_job SET assigned_node_name = ?, assigned_at = now(), "
                        + "updated_at = now() WHERE id = ? AND status = 'QUEUED'",
                nodeName, jobId);
    }

    public int clearAssignedJobNode(long jobId) {
        return jdbc.update("UPDATE ai_job SET assigned_node_name = NULL, assigned_at = NULL, "
                + "updated_at = now() WHERE id = ? AND status = 'QUEUED'", jobId);
    }

    public List<Job> listQueuedJobsForAssignment(int limit) {
        return jdbc.query("SELECT " + JOB_COLUMNS + " FROM ai_job j WHERE j.status = 'QUEUED' "
                        + "AND j.target_node_name IS NULL AND j.assigned_node_name IS NULL "
                        + "AND (j.next_attempt_at IS NULL OR j.next_attempt_at <= now()) "
                        + "ORDER BY j.created_at, j.id LIMIT ?",
                (rs, n) -> mapJob(rs), limit);
    }

    public List<Job> listQueuedJobsWithAssignment(int limit) {
        return jdbc.query("SELECT " + JOB_COLUMNS + " FROM ai_job j WHERE j.status = 'QUEUED' "
                        + "AND j.target_node_name IS NULL AND j.assigned_node_name IS NOT NULL "
                        + "ORDER BY j.created_at, j.id LIMIT ?",
                (rs, n) -> mapJob(rs), limit);
    }

    public Optional<OffsetDateTime> findLastAssignedAt(String nodeName) {
        return jdbc.queryForList(
                        "SELECT max(assigned_at) FROM ai_job WHERE assigned_node_name = ?",
                        OffsetDateTime.class, nodeName)
                .stream().filter(java.util.Objects::nonNull).findFirst();
    }

    /** 释放原亲和节点已离线的任务亲和（带 workspace 的任务保留亲和等待原节点）。 */
    public List<Long> releaseRetryAffinityForOfflineNodes(int timeoutSeconds) {
        return jdbc.queryForList(
                "UPDATE ai_job j SET retry_affinity_node = NULL, retry_affinity_count = 0, "
                        + "assigned_node_name = NULL, assigned_at = NULL, updated_at = now() "
                        + "WHERE j.status = 'QUEUED' AND j.retry_affinity_node IS NOT NULL "
                        + "AND COALESCE(NULLIF(j.payload->>'workspace', ''), '') = '' "
                        + "AND NOT EXISTS (SELECT 1 FROM ai_executor_node n "
                        + "    WHERE n.name = j.retry_affinity_node AND n.status = 'ONLINE' "
                        + "    AND n.last_heartbeat_at IS NOT NULL "
                        + "    AND n.last_heartbeat_at > now() - (? * interval '1 second')) "
                        + "RETURNING j.id",
                Long.class, timeoutSeconds);
    }

    public long countRunningJobsByLeaseOwner(String ownerName) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM ai_job WHERE status = 'RUNNING' AND lease_owner = ?",
                Long.class, ownerName);
        return count == null ? 0L : count;
    }

    /** 兼容旧接口：返回带全部过滤条件的可领取任务。 */
    public Optional<Job> findClaimableJob(ClaimCriteria c) {
        String normalizedNode = (c.nodeName() == null || c.nodeName().isBlank())
                ? null : c.nodeName().trim();
        StringBuilder sql = new StringBuilder(
                "SELECT " + JOB_COLUMNS + " "
                        + "FROM ai_job j "
                        + "JOIN project p ON p.id = j.project_id AND p.deleted_at IS NULL "
                        + "WHERE j.status = 'QUEUED' "
                        + "AND (j.next_attempt_at IS NULL OR j.next_attempt_at <= now()) "
                        + "AND (j.target_node_name IS NULL OR j.target_node_name = ?) "
                        + "AND (j.assigned_node_name IS NULL OR j.assigned_node_name = ?) "
                        + "AND (SELECT count(*) FROM ai_job r WHERE r.status = 'RUNNING') < ? ");
        List<Object> args = new ArrayList<>();
        args.add(normalizedNode);
        args.add(normalizedNode);
        args.add(c.maxGlobalConcurrency());
        if (normalizedNode != null && c.nodeMaxConcurrency() > 0) {
            sql.append("AND ((SELECT count(*) FROM ai_job r "
                    + "WHERE r.status = 'RUNNING' AND r.lease_owner = ?) "
                    + "+ (SELECT count(*) FROM ai_merge_set_run mr "
                    + "WHERE mr.status = 'RUNNING' AND mr.lease_owner = ?)) < ? ");
            args.add(normalizedNode);
            args.add(normalizedNode);
            args.add(c.nodeMaxConcurrency());
        }
        if (c.allowedStages() != null && !c.allowedStages().isEmpty()) {
            sql.append("AND j.stage IN (")
                    .append(c.allowedStages().stream().map(x -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            args.addAll(c.allowedStages());
        }
        if (c.projectTags() != null && !c.projectTags().isEmpty()) {
            sql.append("AND UPPER(p.key) IN (")
                    .append(c.projectTags().stream().map(x -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            args.addAll(c.projectTags());
        }
        if (c.regent() && normalizedNode != null) {
            // 重试亲和与 workspace 绑定：带 workspace 的任务永远只允许原节点领取，
            // 无 workspace 的任务在连续自动重试 3 次后才放开给其他节点。
            sql.append("AND (j.retry_affinity_node IS NULL OR j.retry_affinity_node = ? "
                    + "OR (COALESCE(NULLIF(j.payload->>'workspace', ''), '') = '' "
                    + "    AND j.retry_affinity_count >= 3)) ");
            args.add(normalizedNode);
            if (c.aggregateNode()) {
                sql.append("AND j.target_agent IS NOT NULL AND EXISTS ("
                        + "SELECT 1 FROM ai_executor_node_agent a WHERE a.node_id = "
                        + "(SELECT n.id FROM ai_executor_node n WHERE n.name = ? LIMIT 1) "
                        + "AND a.agent_id = j.target_agent AND a.status = 'ACTIVE') ");
                args.add(normalizedNode);
            } else if (c.nodeAgentId() != null && !c.nodeAgentId().isBlank()) {
                sql.append("AND (j.target_agent IS NULL OR j.target_agent = ?) ");
                args.add(c.nodeAgentId());
            } else {
                sql.append("AND j.target_agent IS NULL ");
            }
            if (c.supportedThinkingLevels() == null || c.supportedThinkingLevels().isEmpty()) {
                sql.append("AND j.thinking_level IS NULL ");
            } else {
                sql.append("AND (j.thinking_level IS NULL OR j.thinking_level IN (")
                        .append(c.supportedThinkingLevels().stream().map(x -> "?")
                                .collect(Collectors.joining(",")))
                        .append(")) ");
                args.addAll(c.supportedThinkingLevels());
            }
        } else {
            sql.append("AND j.target_agent IS NULL ");
        }
        sql.append("AND (SELECT count(*) FROM ai_job r WHERE r.status = 'RUNNING' "
                + "     AND r.project_id = j.project_id) "
                + "    < GREATEST(1, COALESCE(("
                + "       SELECT CASE WHEN c.config_mode = 'CUSTOM' "
                + "                   THEN c.max_concurrency ELSE g.max_concurrency END "
                + "       FROM ai_global_config g "
                + "       LEFT JOIN ai_project_config c "
                + "         ON c.project_id = j.project_id WHERE g.id = 1), 1)) "
                + "ORDER BY j.created_at, j.id "
                + "FOR UPDATE OF j SKIP LOCKED LIMIT 1");
        return jdbc.query(sql.toString(), (rs, n) -> mapJob(rs), args.toArray())
                .stream().findFirst();
    }

    private record PoolFilter(String where, List<Object> args) {
    }

    public record ScheduleCandidate(
            long itemId,
            String itemKey,
            String type,
            String title,
            boolean bugSafeConfirmed) {
    }

    public record NodeAuthRow(long id, String name, String status, String apiProtocol,
            String previousTokenHash, OffsetDateTime previousTokenExpiresAt) {

        public NodeAuthRow(long id, String name, String status) {
            this(id, name, status, "LEGACY", null, null);
        }
    }

    /** 幂等缓存记录。 */
    public record IdempotencyRecord(long id, long nodeId, String scope, String idemKey,
            String requestHash, int httpStatus, String responseBody, OffsetDateTime expiresAt) {
    }

    /** REGENT claim 过滤条件（T-16/T-17/T-18/T-23）。 */
    public record ClaimCriteria(
            int maxGlobalConcurrency,
            String nodeName,
            int nodeMaxConcurrency,
            java.util.List<String> allowedStages,
            java.util.List<String> projectTags,
            boolean regent,
            boolean aggregateNode,
            String nodeAgentId,
            java.util.List<String> supportedThinkingLevels) {

        public ClaimCriteria(int maxGlobalConcurrency, String nodeName, int nodeMaxConcurrency,
                java.util.List<String> allowedStages, java.util.List<String> projectTags) {
            this(maxGlobalConcurrency, nodeName, nodeMaxConcurrency, allowedStages, projectTags,
                    false, false, null, null);
        }
    }

    /** 仅用于测试断言或内部读取的原始 JSON 帮助。 */
    public static Map<String, Object> emptyMap() {
        return new LinkedHashMap<>();
    }

    public static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 兼容旧引用，避免未使用导入告警。 */
    public static ConfigSource source(boolean itemOverridden) {
        return itemOverridden ? ConfigSource.ITEM_OVERRIDE : ConfigSource.PROJECT_DEFAULT;
    }
}
