// SPDX-License-Identifier: MIT
package com.steadtrack.release.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.ConflictApprovalStatus;
import com.steadtrack.release.domain.ReleaseEnums.DeliveryCandidateStatus;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.PreviewStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.QueueDriftPolicy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.domain.ReleaseModels.ConflictResolution;
import com.steadtrack.release.domain.ReleaseModels.DeliveryCandidate;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectInfo;
import com.steadtrack.release.service.ManifestRevisionRules;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 联合迭代发布队列、快照、运行作业与执行器节点数据访问仓库。
 *
 * <p>严格遵守数据库访问规约：所有查询均显式声明列清单（禁止 {@code SELECT *}），
 * 所有更新与删除均携带明确 {@code WHERE} 条件；跨表锁定遵循固定锁序
 * （{@code joint_iteration -> joint_iteration_revision -> joint_iteration_run -> joint_iteration_release_snapshot}）。</p>
 */
@Repository
public class ReleaseQueueRepository {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Long>> LONG_LIST_TYPE = new TypeReference<>() {};

    private static final String JI_COLUMNS =
            "ji.id, ji.project_id, ji.iteration_id, ji.title, ji.description, ji.base_ref, "
                    + "ji.status, ji.current_revision, ji.frozen_revision, ji.queue_position, "
                    + "ji.enqueued_at, ji.release_snapshot_id, ji.idempotency_key, ji.version, "
                    + "ji.created_by, ji.updated_by, ji.created_at, ji.updated_at, "
                    + "ji.published_at, ji.rolled_back_at, ji.canceled_at, "
                    + "p.key AS project_key, i.name AS iteration_name, "
                    + "i.status AS iteration_stage";

    private static final String JI_JOINS =
            "JOIN project p ON p.id = ji.project_id "
                    + "LEFT JOIN iteration i ON i.id = ji.iteration_id";

    private static final String REV_COLUMNS =
            "r.id, r.joint_iteration_id, r.revision, r.status, r.base_ref, r.base_sha, "
                    + "r.manifest_json, r.manifest_hash, r.integration_branch, "
                    + "r.integration_head_sha, r.verified_tree_sha, r.mr_iid, r.mr_url, "
                    + "r.rule_risk_level, r.suggested_risk_level, r.inherited_baseline_risk_level, "
                    + "r.risk_level, r.requires_human_approval, r.precheck_report, "
                    + "r.validation_report, r.artifact_ref, r.preview_url, r.approved_by, "
                    + "r.approved_at, r.approval_note, r.failure_reason, r.superseded_by_revision, "
                    + "r.created_by, r.created_at, r.updated_at";

    private static final String MEMBER_COLUMNS =
            "m.id, m.joint_iteration_id, m.revision_id, m.work_item_id, m.item_key, "
                    + "m.producer_type, m.producer_ref, m.merge_order, m.source_branch, "
                    + "m.source_sha, m.effective_sha, m.latest_source_sha, m.source_updated, "
                    + "m.resolution_id, m.resolution_branch, m.resolved_against_hash, "
                    + "m.member_status, m.conflict_files, m.changed_files, "
                    + "m.acceptance_test_commands, m.is_active, m.created_at, m.updated_at, "
                    + "w.title AS item_title, w.type AS item_type, cr.resolution_key";

    private static final String MEMBER_JOINS =
            "LEFT JOIN work_item w ON w.id = m.work_item_id "
                    + "LEFT JOIN joint_iteration_conflict_resolution cr ON cr.id = m.resolution_id";

    private static final String RESOLUTION_COLUMNS =
            "cr.id, cr.resolution_key, cr.joint_iteration_id, cr.revision_id, cr.revision, "
                    + "cr.member_id, cr.member_work_item_id, cr.conflict_with_item_ids, "
                    + "cr.resolution_branch, cr.base_sha, cr.source_sha, cr.resolved_commit_sha, "
                    + "cr.resolved_against_hash, cr.conflict_files, cr.resolver_type, "
                    + "cr.resolver_run_ref, cr.decision_summary, cr.impact_analysis, "
                    + "cr.test_results, cr.rule_risk_level, cr.ai_suggested_risk_level, "
                    + "cr.final_risk_level, cr.approval_status, cr.approved_by, cr.approved_at, "
                    + "cr.approval_note, cr.created_at, cr.updated_at, "
                    + "w.item_key AS member_item_key, w.title AS member_item_title";

    private static final String SNAPSHOT_COLUMNS =
            "s.id, s.joint_iteration_id, s.revision_id, s.frozen_revision, s.project_id, "
                    + "s.base_ref, s.base_sha_before_release, s.manifest_hash, "
                    + "s.release_commit_sha, s.verified_tree_sha, s.release_tag, "
                    + "s.release_artifact_ref, s.previous_release_snapshot_id, s.rollback_mode, "
                    + "s.rolled_back, s.rollback_commit_sha, s.rollback_tag, "
                    + "s.rollback_artifact_ref, s.rollback_reason, s.rolled_back_by, "
                    + "s.rolled_back_at, s.published_by, s.published_at, s.created_at, "
                    + "p.key AS project_key";

    private static final String RUN_COLUMNS =
            "r.id, r.joint_iteration_id, r.revision_id, r.revision, r.project_id, "
                    + "r.run_type, r.status, r.attempt, r.payload, r.result, "
                    + "r.error_code, r.error_message, r.lease_owner, r.lease_expires_at, "
                    + "r.heartbeat_at, r.cancel_requested, r.idempotency_key, r.created_by, "
                    + "r.created_at, r.updated_at, r.started_at, r.finished_at";

    private static final String EVENT_COLUMNS =
            "e.id, e.joint_iteration_id, e.revision_id, e.revision, e.project_id, "
                    + "e.seq, e.event_type, e.actor_id, e.message, e.data, e.created_at, "
                    + "COALESCE(u.display_name, u.username) AS actor_name";

    private static final String CANDIDATE_COLUMNS =
            "dc.id, dc.project_id, dc.work_item_id, dc.producer_type, dc.producer_ref, "
                    + "dc.source_branch, dc.source_sha, dc.changed_files, "
                    + "dc.acceptance_test_commands, dc.acceptance_tests_ref, "
                    + "dc.requirement_spec_ref, dc.source_updated, dc.status, "
                    + "dc.registered_by, dc.created_at, dc.updated_at, "
                    + "p.key AS project_key, w.item_key, w.title AS item_title, "
                    + "w.type AS item_type, jim.joint_iteration_id AS active_joint_iteration_id";

    private static final String POLICY_COLUMNS =
            "project_id, default_base_ref, queue_drift_policy, merge_strategy, "
                    + "require_approval_for_low_risk, ai_auto_resolve_enabled, "
                    + "max_resolve_attempts, auto_create_single_item_release, "
                    + "high_risk_path_patterns, medium_risk_path_patterns, "
                    + "preview_strategy, version, updated_by, created_at, updated_at";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public ReleaseQueueRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /**
     * 项目基础信息快照。
     */
    public record ProjectInfo(long id, String key, String name) {
    }

    /**
     * 项目工作区与 GitLab 仓库配置快照。
     */
    public record ProjectWorkspaceInfo(
            long projectId,
            String workspacePath,
            String repositoryUrl,
            String gitlabProjectId,
            String defaultBranch,
            String previewUrlTemplate) {
    }

    /**
     * 执行器节点认证与发布准入策略快照。
     */
    public record ExecutorNodeAuthInfo(
            long id,
            String name,
            String status,
            String manualOverride,
            boolean drainMode,
            boolean allowReleaseRuns,
            int maxConcurrency,
            String scheduleWindow,
            String scheduleTimezone,
            Map<String, Object> runtimeConfig) {
    }

    /**
     * 工作项基础状态与归属快照。
     */
    public record WorkItemBasicInfo(long id, long projectId, String projectKey, String itemKey) {
    }

    // ------------------------------------------------------------------
    // 项目、工作区与策略查询
    // ------------------------------------------------------------------

    /**
     * 按项目 Key 查询活跃项目基础信息。
     *
     * @param projectKey 项目 Key
     * @return 项目基础信息
     */
    public Optional<ProjectInfo> findProjectByKey(String projectKey) {
        if (projectKey == null || projectKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT id, key, name FROM project WHERE key = ? AND deleted_at IS NULL",
                (rs, n) -> new ProjectInfo(rs.getLong("id"), rs.getString("key"),
                        rs.getString("name")),
                projectKey.trim())
                .stream()
                .findFirst();
    }

    /**
     * 按项目 ID 查询项目基础信息。
     *
     * @param projectId 项目 ID
     * @return 项目基础信息
     */
    public Optional<ProjectInfo> findProjectById(long projectId) {
        return jdbc.query(
                "SELECT id, key, name FROM project WHERE id = ? AND deleted_at IS NULL",
                (rs, n) -> new ProjectInfo(rs.getLong("id"), rs.getString("key"),
                        rs.getString("name")),
                projectId)
                .stream()
                .findFirst();
    }

    /**
     * 查询项目工作区与 GitLab 仓库配置。
     *
     * @param projectId 项目 ID
     * @return 工作区配置
     */
    public Optional<ProjectWorkspaceInfo> findProjectWorkspace(long projectId) {
        return jdbc.query(
                "SELECT project_id, workspace_path, repository_url, gitlab_project_id, "
                        + "default_branch, preview_url_template "
                        + "FROM project_workspace WHERE project_id = ?",
                (rs, n) -> new ProjectWorkspaceInfo(
                        rs.getLong("project_id"),
                        rs.getString("workspace_path"),
                        rs.getString("repository_url"),
                        rs.getString("gitlab_project_id"),
                        rs.getString("default_branch"),
                        rs.getString("preview_url_template")),
                projectId)
                .stream()
                .findFirst();
    }

    /**
     * 查询项目发布策略；无记录时返回默认策略实例。
     *
     * @param projectId 项目 ID
     * @return 生效的项目发布策略
     */
    public ProjectReleasePolicy findProjectReleasePolicy(long projectId) {
        return jdbc.query(
                "SELECT " + POLICY_COLUMNS + " FROM project_release_policy WHERE project_id = ?",
                (rs, n) -> mapPolicy(rs),
                projectId)
                .stream()
                .findFirst()
                .orElseGet(() -> {
                    ProjectReleasePolicy policy = new ProjectReleasePolicy();
                    policy.setProjectId(projectId);
                    return policy;
                });
    }

    /**
     * 按工作项编号查询基础信息（供详情摘要接口鉴权）。
     *
     * @param itemKey 工作项编号
     * @return 工作项基础信息
     */
    public Optional<WorkItemBasicInfo> findWorkItemBasicByKey(String itemKey) {
        if (itemKey == null || itemKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT w.id, w.project_id, p.key AS project_key, w.item_key "
                        + "FROM work_item w JOIN project p ON p.id = w.project_id "
                        + "WHERE w.item_key = ? AND w.deleted_at IS NULL",
                (rs, n) -> new WorkItemBasicInfo(
                        rs.getLong("id"),
                        rs.getLong("project_id"),
                        rs.getString("project_key"),
                        rs.getString("item_key")),
                itemKey.trim())
                .stream()
                .findFirst();
    }

    // ------------------------------------------------------------------
    // 联合迭代集与串行队列操作
    // ------------------------------------------------------------------

    /**
     * 按 ID 查询联合迭代集。
     *
     * @param id 联合迭代集 ID
     * @return 联合迭代集实体
     */
    public Optional<JointIteration> findJointIteration(long id) {
        return jdbc.query(
                "SELECT " + JI_COLUMNS + " FROM joint_iteration ji " + JI_JOINS
                        + " WHERE ji.id = ?",
                (rs, n) -> mapJointIteration(rs),
                id)
                .stream()
                .findFirst();
    }

    /**
     * 加行锁查询联合迭代集（{@code FOR UPDATE OF ji}）。
     *
     * @param id 联合迭代集 ID
     * @return 已加锁的联合迭代集实体
     */
    public Optional<JointIteration> lockJointIteration(long id) {
        return jdbc.query(
                "SELECT " + JI_COLUMNS + " FROM joint_iteration ji " + JI_JOINS
                        + " WHERE ji.id = ? FOR UPDATE OF ji",
                (rs, n) -> mapJointIteration(rs),
                id)
                .stream()
                .findFirst();
    }

    /**
     * 获取项目目标分支串行发布队列的事务级协调锁。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     */
    public void lockBranchPublishQueue(long projectId, String baseRef) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))",
                rs -> {},
                "steadtrack_release_queue:" + projectId + ":" + normalizeRef(baseRef));
    }

    /**
     * 查询某项目目标基线分支上处于 {@code PUBLISHING} 状态的联合迭代集。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     * @return 正在发布的集合
     */
    public Optional<JointIteration> findPublishingByBranch(long projectId, String baseRef) {
        String normalized = normalizeRef(baseRef);
        return jdbc.query(
                "SELECT " + JI_COLUMNS + " FROM joint_iteration ji " + JI_JOINS
                        + " WHERE ji.project_id = ? AND ji.base_ref = ? "
                        + "AND ji.status = 'PUBLISHING' ORDER BY ji.id ASC LIMIT 1",
                (rs, n) -> mapJointIteration(rs),
                projectId, normalized)
                .stream()
                .findFirst();
    }

    /**
     * 按 FIFO 顺序查询某项目目标基线分支上的排队联合迭代集列表。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     * @return 排队中的联合迭代集列表
     */
    public List<JointIteration> listQueuedByBranch(long projectId, String baseRef) {
        String normalized = normalizeRef(baseRef);
        return jdbc.query(
                "SELECT " + JI_COLUMNS + " FROM joint_iteration ji " + JI_JOINS
                        + " WHERE ji.project_id = ? AND ji.base_ref = ? AND ji.status = 'QUEUED' "
                        + "ORDER BY ji.queue_position ASC NULLS LAST, ji.enqueued_at ASC NULLS LAST, ji.id ASC",
                (rs, n) -> mapJointIteration(rs),
                projectId, normalized);
    }

    /**
     * 计算目标基线队列的下一个入队位置序号。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     * @return 下一个正整数位置序号
     */
    public int nextQueuePosition(long projectId, String baseRef) {
        String normalized = normalizeRef(baseRef);
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(queue_position), 0) FROM joint_iteration "
                        + "WHERE project_id = ? AND base_ref = ? AND status = 'QUEUED'",
                Integer.class,
                projectId, normalized);
        return (max == null ? 0 : max) + 1;
    }

    /**
     * 重排指定项目目标分支的 {@code QUEUED} 队列顺序号，确保从 1 连续递增。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     */
    public void resequencePublishQueue(long projectId, String baseRef) {
        List<JointIteration> queued = listQueuedByBranch(projectId, baseRef);
        int pos = 1;
        for (JointIteration item : queued) {
            if (item.getQueuePosition() == null || item.getQueuePosition() != pos) {
                jdbc.update(
                        "UPDATE joint_iteration SET queue_position = ?, version = version + 1, "
                                + "updated_at = now() WHERE id = ?",
                        pos, item.getId());
            }
            pos++;
        }
    }

    /**
     * 将联合迭代集更新为冻结或排队发布状态。
     *
     * @param jiId 联合迭代集 ID
     * @param status 目标状态（FROZEN 或 QUEUED）
     * @param frozenRevision 冻结版本号
     * @param queuePosition 队列位置（非排队时为 null）
     * @param enqueuedAt 入队时间（非排队时为 null）
     * @param actorId 操作人 ID
     */
    public void updateJointIterationFrozenState(long jiId, JointIterationStatus status,
            Integer frozenRevision, Integer queuePosition, OffsetDateTime enqueuedAt,
            Long actorId) {
        jdbc.update(
                "UPDATE joint_iteration SET status = ?, frozen_revision = ?, "
                        + "queue_position = ?, enqueued_at = ?, updated_by = ?, "
                        + "version = version + 1, updated_at = now() WHERE id = ?",
                status.name(), frozenRevision, queuePosition, enqueuedAt, actorId, jiId);
    }

    /**
     * 将联合迭代集标记为 {@code PUBLISHING}（开始占用分支发布互斥锁）。
     *
     * @param jiId 联合迭代集 ID
     * @param actorId 操作人 ID
     */
    public void markJointIterationPublishing(long jiId, Long actorId) {
        jdbc.update(
                "UPDATE joint_iteration SET status = 'PUBLISHING', updated_by = ?, "
                        + "version = version + 1, updated_at = now() WHERE id = ?",
                actorId, jiId);
    }

    /**
     * 将联合迭代集标记为 {@code PUBLISHED} 并绑定不可变发布快照 ID。
     *
     * @param jiId 联合迭代集 ID
     * @param releaseSnapshotId 发布快照 ID
     * @param actorId 操作人 ID
     */
    public void markJointIterationPublished(long jiId, long releaseSnapshotId, Long actorId) {
        jdbc.update(
                "UPDATE joint_iteration SET status = 'PUBLISHED', release_snapshot_id = ?, "
                        + "queue_position = NULL, enqueued_at = NULL, published_at = now(), "
                        + "updated_by = ?, version = version + 1, updated_at = now() WHERE id = ?",
                releaseSnapshotId, actorId, jiId);
    }

    /**
     * 将联合迭代集标记为 {@code ROLLED_BACK}。
     *
     * @param jiId 联合迭代集 ID
     * @param actorId 操作人 ID
     */
    public void markJointIterationRolledBack(long jiId, Long actorId) {
        jdbc.update(
                "UPDATE joint_iteration SET status = 'ROLLED_BACK', rolled_back_at = now(), "
                        + "updated_by = ?, version = version + 1, updated_at = now() WHERE id = ?",
                actorId, jiId);
    }

    /**
     * 更新联合迭代集的当前版本号、状态与冻结信息（例如基线前进派生新版本或发布失败退回）。
     *
     * @param jiId 联合迭代集 ID
     * @param status 新状态
     * @param currentRevision 当前最新版本号
     * @param frozenRevision 冻结版本号（可空）
     * @param queuePosition 队列位置（可空）
     * @param enqueuedAt 入队时间（可空）
     * @param actorId 操作人 ID
     */
    public void updateJointIterationRevisionAndState(long jiId, JointIterationStatus status,
            int currentRevision, Integer frozenRevision, Integer queuePosition,
            OffsetDateTime enqueuedAt, Long actorId) {
        jdbc.update(
                "UPDATE joint_iteration SET status = ?, current_revision = ?, "
                        + "frozen_revision = ?, queue_position = ?, enqueued_at = ?, "
                        + "updated_by = ?, version = version + 1, updated_at = now() WHERE id = ?",
                status.name(), currentRevision, frozenRevision, queuePosition, enqueuedAt,
                actorId, jiId);
    }

    /**
     * 分页查询项目下的联合迭代集列表。
     *
     * @param projectId 项目 ID
     * @param statuses 可选状态过滤
     * @param baseRef 可选目标分支过滤
     * @param iterationId 可选迭代 ID 过滤
     * @param queryText 可选标题关键字过滤
     * @param limit 页大小
     * @param offset 偏移量
     * @return 联合迭代集列表
     */
    public List<JointIteration> listJointIterations(long projectId, List<String> statuses,
            String baseRef, Long iterationId, String queryText, int limit, int offset) {
        StringBuilder where = new StringBuilder(" WHERE ji.project_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(projectId);
        appendListFilters(where, args, statuses, baseRef, iterationId, queryText);
        args.add(limit);
        args.add(offset);
        return jdbc.query(
                "SELECT " + JI_COLUMNS + " FROM joint_iteration ji " + JI_JOINS
                        + where + " ORDER BY ji.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapJointIteration(rs),
                args.toArray());
    }

    /**
     * 统计符合条件的联合迭代集总数。
     *
     * @param projectId 项目 ID
     * @param statuses 可选状态过滤
     * @param baseRef 可选目标分支过滤
     * @param iterationId 可选迭代 ID 过滤
     * @param queryText 可选标题关键字过滤
     * @return 总数
     */
    public long countJointIterations(long projectId, List<String> statuses, String baseRef,
            Long iterationId, String queryText) {
        StringBuilder where = new StringBuilder(" WHERE ji.project_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(projectId);
        appendListFilters(where, args, statuses, baseRef, iterationId, queryText);
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration ji" + where,
                Long.class,
                args.toArray());
        return total == null ? 0L : total;
    }

    private static void appendListFilters(StringBuilder where, List<Object> args,
            List<String> statuses, String baseRef, Long iterationId, String queryText) {
        if (statuses != null && !statuses.isEmpty()) {
            where.append(" AND ji.status IN (");
            for (int i = 0; i < statuses.size(); i++) {
                if (i > 0) {
                    where.append(", ");
                }
                where.append("?");
                args.add(statuses.get(i));
            }
            where.append(")");
        }
        if (baseRef != null && !baseRef.isBlank()) {
            where.append(" AND ji.base_ref = ?");
            args.add(baseRef.trim());
        }
        if (iterationId != null) {
            where.append(" AND ji.iteration_id = ?");
            args.add(iterationId);
        }
        if (queryText != null && !queryText.isBlank()) {
            where.append(" AND LOWER(ji.title) LIKE ?");
            args.add("%" + queryText.trim().toLowerCase() + "%");
        }
    }

    // ------------------------------------------------------------------
    // 清单版本（joint_iteration_revision）操作
    // ------------------------------------------------------------------

    /**
     * 按 ID 查询清单版本。
     *
     * @param revisionId 版本 ID
     * @return 清单版本实体
     */
    public Optional<ManifestRevision> findRevision(long revisionId) {
        return jdbc.query(
                "SELECT " + REV_COLUMNS + " FROM joint_iteration_revision r WHERE r.id = ?",
                (rs, n) -> mapRevision(rs),
                revisionId)
                .stream()
                .findFirst();
    }

    /**
     * 按联合迭代集 ID 与版本号查询清单版本。
     *
     * @param jiId 联合迭代集 ID
     * @param revision 版本号
     * @return 清单版本实体
     */
    public Optional<ManifestRevision> findRevisionByNumber(long jiId, int revision) {
        return jdbc.query(
                "SELECT " + REV_COLUMNS + " FROM joint_iteration_revision r "
                        + "WHERE r.joint_iteration_id = ? AND r.revision = ?",
                (rs, n) -> mapRevision(rs),
                jiId, revision)
                .stream()
                .findFirst();
    }

    /**
     * 加行锁查询清单版本（{@code FOR UPDATE}）。
     *
     * @param revisionId 版本 ID
     * @return 已加锁的清单版本实体
     */
    public Optional<ManifestRevision> lockRevision(long revisionId) {
        return jdbc.query(
                "SELECT " + REV_COLUMNS + " FROM joint_iteration_revision r "
                        + "WHERE r.id = ? FOR UPDATE",
                (rs, n) -> mapRevision(rs),
                revisionId)
                .stream()
                .findFirst();
    }

    /**
     * 查询联合迭代集的全部清单版本（按版本号降序）。
     *
     * @param jiId 联合迭代集 ID
     * @return 版本列表
     */
    public List<ManifestRevision> listRevisions(long jiId) {
        return jdbc.query(
                "SELECT " + REV_COLUMNS + " FROM joint_iteration_revision r "
                        + "WHERE r.joint_iteration_id = ? ORDER BY r.revision DESC",
                (rs, n) -> mapRevision(rs),
                jiId);
    }

    /**
     * 插入新的不可变清单版本快照。
     *
     * @param rev 清单版本实体
     * @return 插入后的完整实体
     */
    public ManifestRevision insertRevision(ManifestRevision rev) {
        return jdbc.queryForObject(
                "INSERT INTO joint_iteration_revision(joint_iteration_id, revision, status, "
                        + "base_ref, base_sha, manifest_json, manifest_hash, integration_branch, "
                        + "rule_risk_level, suggested_risk_level, inherited_baseline_risk_level, "
                        + "risk_level, requires_human_approval, precheck_report, validation_report, "
                        + "approved_by, approved_at, approval_note, created_by, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, "
                        + "?::jsonb, ?, ?, ?, ?, now(), now()) "
                        + "RETURNING " + REV_COLUMNS.replace("r.", ""),
                (rs, n) -> mapRevision(rs),
                rev.getJointIterationId(),
                rev.getRevision(),
                rev.getStatus().name(),
                rev.getBaseRef(),
                rev.getBaseSha(),
                toJson(rev.getManifestJson()),
                rev.getManifestHash(),
                rev.getIntegrationBranch(),
                rev.getRuleRiskLevel().name(),
                rev.getSuggestedRiskLevel() == null ? null : rev.getSuggestedRiskLevel().name(),
                rev.getInheritedBaselineRiskLevel() == null
                        ? null : rev.getInheritedBaselineRiskLevel().name(),
                rev.getRiskLevel().name(),
                rev.isRequiresHumanApproval(),
                toJson(rev.getPrecheckReport()),
                toJson(rev.getValidationReport()),
                rev.getApprovedBy(),
                rev.getApprovedAt(),
                rev.getApprovalNote(),
                rev.getCreatedBy());
    }

    /**
     * 更新清单版本状态与失败原因。
     *
     * @param revisionId 版本 ID
     * @param status 目标状态
     * @param failureReason 失败原因（可空）
     */
    public void updateRevisionStatus(long revisionId, ManifestRevisionStatus status,
            String failureReason) {
        jdbc.update(
                "UPDATE joint_iteration_revision SET status = ?, failure_reason = ?, "
                        + "updated_at = now() WHERE id = ?",
                status.name(), failureReason, revisionId);
    }

    /**
     * 更新清单版本为已冻结并记录审批信息。
     *
     * @param revisionId 版本 ID
     * @param approvedBy 审批人 ID
     * @param approvalNote 审批备注
     */
    public void updateRevisionFrozen(long revisionId, Long approvedBy, String approvalNote) {
        jdbc.update(
                "UPDATE joint_iteration_revision SET status = 'FROZEN', "
                        + "approved_by = COALESCE(approved_by, ?), "
                        + "approved_at = COALESCE(approved_at, now()), "
                        + "approval_note = COALESCE(?, approval_note), "
                        + "updated_at = now() WHERE id = ?",
                approvedBy, approvalNote, revisionId);
    }

    /**
     * 在队列防雪崩 {@code AUTO_REVERIFY_INHERIT} 模式生成新版本后，暂存原冻结审批与基线风险等级，
     * 供重验通过后自动继承审批判定。
     *
     * @param revisionId 新版本 ID
     * @param approvedBy 原冻结审批人 ID
     * @param approvedAt 原冻结审批时间
     * @param approvalNote 原审批备注
     * @param baselineRiskLevel 原冻结版本最终风险等级
     */
    public void preserveAutoReverifyInheritanceInfo(long revisionId, Long approvedBy,
            OffsetDateTime approvedAt, String approvalNote, RiskLevel baselineRiskLevel) {
        jdbc.update(
                "UPDATE joint_iteration_revision SET approved_by = ?, approved_at = ?, "
                        + "approval_note = ?, inherited_baseline_risk_level = ?, "
                        + "updated_at = now() WHERE id = ?",
                approvedBy,
                approvedAt,
                approvalNote,
                baselineRiskLevel == null ? null : baselineRiskLevel.name(),
                revisionId);
    }

    /**
     * 将被取代的旧清单版本标记为 {@code SUPERSEDED}。
     *
     * @param revisionId 旧版本 ID
     * @param supersededByRevision 新版本号
     */
    public void markRevisionSuperseded(long revisionId, int supersededByRevision) {
        jdbc.update(
                "UPDATE joint_iteration_revision SET status = 'SUPERSEDED', "
                        + "superseded_by_revision = ?, updated_at = now() WHERE id = ?",
                supersededByRevision, revisionId);
    }

    /**
     * 回写预检阶段结果、风险等级与状态。
     *
     * @param revisionId 版本 ID
     * @param status 新状态
     * @param ruleRiskLevel 规则引擎判定风险等级
     * @param suggestedRiskLevel 执行器建议风险等级
     * @param finalRiskLevel 最终风险等级
     * @param requiresHumanApproval 是否要求人工审批
     * @param precheckReport 预检报告 JSON
     * @param failureReason 失败原因（可空）
     */
    public void updateRevisionPrecheckResult(long revisionId, ManifestRevisionStatus status,
            RiskLevel ruleRiskLevel, RiskLevel suggestedRiskLevel, RiskLevel finalRiskLevel,
            boolean requiresHumanApproval, Map<String, Object> precheckReport,
            String failureReason) {
        jdbc.update(
                "UPDATE joint_iteration_revision SET status = ?, rule_risk_level = ?, "
                        + "suggested_risk_level = ?, risk_level = ?, requires_human_approval = ?, "
                        + "precheck_report = ?::jsonb, failure_reason = ?, updated_at = now() "
                        + "WHERE id = ?",
                status.name(),
                ruleRiskLevel.name(),
                suggestedRiskLevel == null ? null : suggestedRiskLevel.name(),
                finalRiskLevel.name(),
                requiresHumanApproval,
                toJson(precheckReport),
                failureReason,
                revisionId);
    }

    /**
     * 回写构建与预发验证阶段结果。
     *
     * @param revisionId 版本 ID
     * @param status 新状态
     * @param integrationBranch 实体集成分支
     * @param integrationHeadSha 集成分支 HEAD SHA
     * @param verifiedTreeSha 验证通过的树哈希
     * @param mrIid GitLab MR IID
     * @param mrUrl GitLab MR 链接
     * @param artifactRef 不可变制品引用
     * @param previewUrl 预览地址
     * @param validationReport 验证报告 JSON
     * @param failureReason 失败原因（可空）
     */
    public void updateRevisionBuildVerifyResult(long revisionId, ManifestRevisionStatus status,
            String integrationBranch, String integrationHeadSha, String verifiedTreeSha,
            Long mrIid, String mrUrl, String artifactRef, String previewUrl,
            Map<String, Object> validationReport, String failureReason) {
        jdbc.update(
                "UPDATE joint_iteration_revision SET status = ?, "
                        + "integration_branch = COALESCE(?, integration_branch), "
                        + "integration_head_sha = ?, verified_tree_sha = ?, "
                        + "mr_iid = COALESCE(?, mr_iid), mr_url = COALESCE(?, mr_url), "
                        + "artifact_ref = COALESCE(?, artifact_ref), "
                        + "preview_url = COALESCE(?, preview_url), "
                        + "validation_report = ?::jsonb, failure_reason = ?, updated_at = now() "
                        + "WHERE id = ?",
                status.name(), integrationBranch, integrationHeadSha, verifiedTreeSha,
                mrIid, mrUrl, artifactRef, previewUrl, toJson(validationReport), failureReason,
                revisionId);
    }

    // ------------------------------------------------------------------
    // 成员与冲突解决记录操作
    // ------------------------------------------------------------------

    /**
     * 查询指定清单版本的有序成员列表。
     *
     * @param revisionId 版本 ID
     * @return 成员列表
     */
    public List<JointIterationMember> listMembers(long revisionId) {
        return jdbc.query(
                "SELECT " + MEMBER_COLUMNS + " FROM joint_iteration_member m " + MEMBER_JOINS
                        + " WHERE m.revision_id = ? ORDER BY m.merge_order ASC, m.id ASC",
                (rs, n) -> mapMember(rs),
                revisionId);
    }

    /**
     * 批量插入新版本的扁平成员快照。
     *
     * @param jiId 联合迭代集 ID
     * @param revisionId 清单版本 ID
     * @param members 成员列表
     */
    public void insertMembers(long jiId, long revisionId, List<JointIterationMember> members) {
        for (JointIterationMember m : members) {
            jdbc.update(
                    "INSERT INTO joint_iteration_member(joint_iteration_id, revision_id, "
                            + "work_item_id, item_key, producer_type, producer_ref, merge_order, "
                            + "source_branch, source_sha, effective_sha, latest_source_sha, "
                            + "source_updated, resolution_id, resolution_branch, "
                            + "resolved_against_hash, member_status, conflict_files, "
                            + "changed_files, acceptance_test_commands, is_active, "
                            + "created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                            + "?::jsonb, ?::jsonb, ?::jsonb, ?, now(), now())",
                    jiId,
                    revisionId,
                    m.getWorkItemId(),
                    m.getItemKey(),
                    m.getProducerType().name(),
                    m.getProducerRef(),
                    m.getMergeOrder(),
                    m.getSourceBranch(),
                    m.getSourceSha(),
                    m.getEffectiveSha(),
                    m.getLatestSourceSha(),
                    m.isSourceUpdated(),
                    m.getResolutionId(),
                    m.getResolutionBranch(),
                    m.getResolvedAgainstHash(),
                    m.getMemberStatus().name(),
                    toJson(m.getConflictFiles() == null ? List.of() : m.getConflictFiles()),
                    toJson(m.getChangedFiles() == null ? List.of() : m.getChangedFiles()),
                    toJson(m.getAcceptanceTestCommands() == null
                            ? List.of() : m.getAcceptanceTestCommands()),
                    m.isActive());
        }
    }

    /**
     * 释放指定联合迭代集下所有活跃成员的排他所有权（置 {@code is_active = false}）。
     *
     * @param jiId 联合迭代集 ID
     */
    public void deactivateMembersByJointIteration(long jiId) {
        jdbc.update(
                "UPDATE joint_iteration_member SET is_active = false, updated_at = now() "
                        + "WHERE joint_iteration_id = ? AND is_active = true",
                jiId);
    }

    /**
     * 释放指定旧版本下的成员活跃标记（生成新版本时调用）。
     *
     * @param revisionId 旧版本 ID
     */
    public void deactivateMembersByRevision(long revisionId) {
        jdbc.update(
                "UPDATE joint_iteration_member SET is_active = false, updated_at = now() "
                        + "WHERE revision_id = ? AND is_active = true",
                revisionId);
    }

    /**
     * 更新成员预检状态与冲突文件清单。
     *
     * @param revisionId 版本 ID
     * @param workItemId 工作项 ID
     * @param status 成员状态
     * @param conflictFiles 冲突文件列表
     */
    public void updateMemberPrecheck(long revisionId, long workItemId, MemberStatus status,
            List<String> conflictFiles) {
        jdbc.update(
                "UPDATE joint_iteration_member SET member_status = ?, conflict_files = ?::jsonb, "
                        + "updated_at = now() WHERE revision_id = ? AND work_item_id = ?",
                status.name(), toJson(conflictFiles == null ? List.of() : conflictFiles),
                revisionId, workItemId);
    }

    /**
     * 回填成员冲突解决完成后的 {@code effective_sha} 与依赖指纹。
     *
     * @param revisionId 版本 ID
     * @param workItemId 工作项 ID
     * @param effectiveSha 解决提交 SHA
     * @param resolutionId 冲突解决记录 ID
     * @param resolutionBranch 解决分支名
     * @param resolvedAgainstHash 依赖指纹
     */
    public void updateMemberResolved(long revisionId, long workItemId, String effectiveSha,
            Long resolutionId, String resolutionBranch, String resolvedAgainstHash) {
        jdbc.update(
                "UPDATE joint_iteration_member SET effective_sha = ?, resolution_id = ?, "
                        + "resolution_branch = ?, resolved_against_hash = ?, "
                        + "member_status = 'RESOLVED', conflict_files = '[]'::jsonb, "
                        + "updated_at = now() WHERE revision_id = ? AND work_item_id = ?",
                effectiveSha, resolutionId, resolutionBranch, resolvedAgainstHash,
                revisionId, workItemId);
    }

    /**
     * 将版本内包含的交付候选更新为 {@code RELEASED} 状态。
     *
     * @param revisionId 清单版本 ID
     */
    public void markCandidatesReleasedByRevision(long revisionId) {
        jdbc.update(
                "UPDATE delivery_candidate SET status = 'RELEASED', source_updated = false, "
                        + "updated_at = now() "
                        + "WHERE work_item_id IN ("
                        + "SELECT work_item_id FROM joint_iteration_member WHERE revision_id = ?"
                        + ")",
                revisionId);
    }

    /**
     * 查询指定版本的成员工作项 ID 列表。
     *
     * @param revisionId 版本 ID
     * @return 工作项 ID 列表
     */
    public List<Long> listWorkItemIdsByRevision(long revisionId) {
        return jdbc.query(
                "SELECT work_item_id FROM joint_iteration_member "
                        + "WHERE revision_id = ? ORDER BY merge_order ASC, id ASC",
                (rs, n) -> rs.getLong("work_item_id"),
                revisionId);
    }

    /**
     * 查询指定版本的冲突解决审计记录列表。
     *
     * @param revisionId 版本 ID
     * @return 冲突解决记录列表
     */
    public List<ConflictResolution> listConflictResolutions(long revisionId) {
        return jdbc.query(
                "SELECT " + RESOLUTION_COLUMNS
                        + " FROM joint_iteration_conflict_resolution cr "
                        + "LEFT JOIN work_item w ON w.id = cr.member_work_item_id "
                        + "WHERE cr.revision_id = ? ORDER BY cr.id ASC",
                (rs, n) -> mapConflictResolution(rs),
                revisionId);
    }

    /**
     * 根据业务键查询冲突解决记录。
     *
     * @param resolutionKey 冲突解决业务键
     * @return 冲突解决记录
     */
    public Optional<ConflictResolution> findConflictResolutionByKey(String resolutionKey) {
        if (resolutionKey == null || resolutionKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT " + RESOLUTION_COLUMNS
                        + " FROM joint_iteration_conflict_resolution cr "
                        + "LEFT JOIN work_item w ON w.id = cr.member_work_item_id "
                        + "WHERE cr.resolution_key = ?",
                (rs, n) -> mapConflictResolution(rs),
                resolutionKey.trim())
                .stream()
                .findFirst();
    }

    /**
     * 更新冲突解决执行结果。
     *
     * @param resolutionId 冲突解决记录 ID
     * @param resolvedCommitSha 解决提交 SHA
     * @param resolvedAgainstHash 依赖指纹
     * @param decisionSummary 解决摘要
     * @param impactAnalysis 影响分析
     * @param testResults 测试结果
     * @param aiSuggestedRiskLevel 建议风险等级
     * @param finalRiskLevel 最终不可降级风险等级
     * @param approvalStatus 审批状态
     */
    public void updateConflictResolutionCompleted(long resolutionId, String resolvedCommitSha,
            String resolvedAgainstHash, String decisionSummary, Map<String, Object> impactAnalysis,
            Map<String, Object> testResults, RiskLevel aiSuggestedRiskLevel,
            RiskLevel finalRiskLevel, ConflictApprovalStatus approvalStatus) {
        jdbc.update(
                "UPDATE joint_iteration_conflict_resolution SET resolved_commit_sha = ?, "
                        + "resolved_against_hash = ?, decision_summary = ?, "
                        + "impact_analysis = ?::jsonb, test_results = ?::jsonb, "
                        + "ai_suggested_risk_level = ?, final_risk_level = ?, "
                        + "approval_status = ?, updated_at = now() WHERE id = ?",
                resolvedCommitSha,
                resolvedAgainstHash,
                decisionSummary,
                toJson(impactAnalysis),
                toJson(testResults),
                aiSuggestedRiskLevel == null ? null : aiSuggestedRiskLevel.name(),
                finalRiskLevel.name(),
                approvalStatus.name(),
                resolutionId);
    }

    /**
     * 统计指定清单版本中未批准的高风险冲突解决记录数。
     *
     * @param revisionId 版本 ID
     * @return 未批准高风险记录数
     */
    public long countUnapprovedHighRiskResolutions(long revisionId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration_conflict_resolution "
                        + "WHERE revision_id = ? AND final_risk_level = 'HIGH' "
                        + "AND approval_status <> 'APPROVED'",
                Long.class,
                revisionId);
        return count == null ? 0L : count;
    }

    /**
     * 统计指定清单版本中仍存在未解决冲突或依赖已失效的成员数。
     *
     * @param revisionId 版本 ID
     * @return 阻断成员数
     */
    public long countUnresolvedOrInvalidatedMembers(long revisionId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration_member "
                        + "WHERE revision_id = ? "
                        + "AND member_status IN ('CONFLICT', 'RESOLVING', 'INVALIDATED')",
                Long.class,
                revisionId);
        return count == null ? 0L : count;
    }

    /**
     * 将该集合内历史未终结的冲突解决审批置为 {@code INVALIDATED}（例如基线前进失效时）。
     *
     * @param revisionId 版本 ID
     */
    public void invalidateConflictResolutionsByRevision(long revisionId) {
        jdbc.update(
                "UPDATE joint_iteration_conflict_resolution SET approval_status = 'INVALIDATED', "
                        + "updated_at = now() WHERE revision_id = ? "
                        + "AND approval_status IN ('PENDING', 'APPROVED')",
                revisionId);
    }

    // ------------------------------------------------------------------
    // 不可变发布快照（joint_iteration_release_snapshot）操作
    // ------------------------------------------------------------------

    /**
     * 写入不可变发布快照记录。
     *
     * @param s 发布快照实体
     * @return 持久化后的发布快照
     */
    public ReleaseSnapshot insertReleaseSnapshot(ReleaseSnapshot s) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration_release_snapshot(joint_iteration_id, revision_id, "
                        + "frozen_revision, project_id, base_ref, base_sha_before_release, "
                        + "manifest_hash, release_commit_sha, verified_tree_sha, release_tag, "
                        + "release_artifact_ref, previous_release_snapshot_id, rollback_mode, "
                        + "rolled_back, published_by, published_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false, ?, now(), now()) "
                        + "RETURNING id",
                Long.class,
                s.getJointIterationId(),
                s.getRevisionId(),
                s.getFrozenRevision(),
                s.getProjectId(),
                s.getBaseRef(),
                s.getBaseShaBeforeRelease(),
                s.getManifestHash(),
                s.getReleaseCommitSha(),
                s.getVerifiedTreeSha(),
                s.getReleaseTag(),
                s.getReleaseArtifactRef(),
                s.getPreviousReleaseSnapshotId(),
                s.getRollbackMode().name(),
                s.getPublishedBy());
        if (id == null) {
            throw new IllegalStateException("插入发布快照失败，未返回 ID");
        }
        return findReleaseSnapshotById(id).orElse(s);
    }

    /**
     * 按主键查询发布快照。
     *
     * @param snapshotId 快照 ID
     * @return 发布快照实体
     */
    public Optional<ReleaseSnapshot> findReleaseSnapshotById(long snapshotId) {
        return jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id WHERE s.id = ?",
                (rs, n) -> mapReleaseSnapshot(rs),
                snapshotId)
                .stream()
                .findFirst();
    }

    /**
     * 按联合迭代集 ID 加锁查询发布快照（{@code FOR UPDATE OF s}）。
     *
     * @param jiId 联合迭代集 ID
     * @return 已加锁的发布快照实体
     */
    public Optional<ReleaseSnapshot> lockReleaseSnapshotByJointIteration(long jiId) {
        return jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id "
                        + "WHERE s.joint_iteration_id = ? FOR UPDATE OF s",
                (rs, n) -> mapReleaseSnapshot(rs),
                jiId)
                .stream()
                .findFirst();
    }

    /**
     * 按联合迭代集 ID 查询发布快照。
     *
     * @param jiId 联合迭代集 ID
     * @return 发布快照实体
     */
    public Optional<ReleaseSnapshot> findReleaseSnapshotByJointIteration(long jiId) {
        return jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id WHERE s.joint_iteration_id = ?",
                (rs, n) -> mapReleaseSnapshot(rs),
                jiId)
                .stream()
                .findFirst();
    }

    /**
     * 查询某项目目标分支最近一次未回滚的稳定发布快照（用于新快照关联上一稳定版本及回滚回切）。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     * @param excludeSnapshotId 需排除的当前快照 ID（可空）
     * @return 上一稳定发布快照
     */
    public Optional<ReleaseSnapshot> findLatestStableSnapshot(long projectId, String baseRef,
            Long excludeSnapshotId) {
        String normalized = normalizeRef(baseRef);
        if (excludeSnapshotId == null) {
            return jdbc.query(
                    "SELECT " + SNAPSHOT_COLUMNS + " FROM joint_iteration_release_snapshot s "
                            + "JOIN project p ON p.id = s.project_id "
                            + "WHERE s.project_id = ? AND s.base_ref = ? AND s.rolled_back = false "
                            + "ORDER BY s.published_at DESC, s.id DESC LIMIT 1",
                    (rs, n) -> mapReleaseSnapshot(rs),
                    projectId, normalized)
                    .stream()
                    .findFirst();
        }
        return jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id "
                        + "WHERE s.project_id = ? AND s.base_ref = ? AND s.rolled_back = false "
                        + "AND s.id <> ? ORDER BY s.published_at DESC, s.id DESC LIMIT 1",
                (rs, n) -> mapReleaseSnapshot(rs),
                projectId, normalized, excludeSnapshotId)
                .stream()
                .findFirst();
    }

    /**
     * 查询工作项最近一次已发布的快照记录（按发布时间倒序）。
     *
     * @param workItemId 工作项 ID
     * @return 最近发布快照
     */
    public Optional<ReleaseSnapshot> findLatestSnapshotForWorkItem(long workItemId) {
        return jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id "
                        + "JOIN joint_iteration_member m ON m.revision_id = s.revision_id "
                        + "WHERE m.work_item_id = ? ORDER BY s.published_at DESC, s.id DESC LIMIT 1",
                (rs, n) -> mapReleaseSnapshot(rs),
                workItemId)
                .stream()
                .findFirst();
    }

    /**
     * 查询工作项是否曾被已回滚快照覆盖（用于二次重发防丢代码检查）。
     *
     * @param workItemId 工作项 ID
     * @return 最近一次已回滚的发布快照
     */
    public Optional<ReleaseSnapshot> findLatestRolledBackSnapshotForWorkItem(long workItemId) {
        return jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id "
                        + "JOIN joint_iteration_member m ON m.revision_id = s.revision_id "
                        + "WHERE m.work_item_id = ? AND s.rolled_back = true "
                        + "ORDER BY s.rolled_back_at DESC NULLS LAST, s.id DESC LIMIT 1",
                (rs, n) -> mapReleaseSnapshot(rs),
                workItemId)
                .stream()
                .findFirst();
    }

    /**
     * 更新发布快照的整体回滚结果字段。
     *
     * @param snapshotId 快照 ID
     * @param rollbackCommitSha 回滚提交 SHA
     * @param rollbackTag 回滚标签
     * @param rollbackArtifactRef 恢复的制品引用
     * @param rollbackReason 回滚原因
     * @param rolledBackBy 触发回滚用户 ID
     */
    public void markReleaseSnapshotRolledBack(long snapshotId, String rollbackCommitSha,
            String rollbackTag, String rollbackArtifactRef, String rollbackReason,
            Long rolledBackBy) {
        jdbc.update(
                "UPDATE joint_iteration_release_snapshot SET rolled_back = true, "
                        + "rollback_commit_sha = ?, rollback_tag = ?, rollback_artifact_ref = ?, "
                        + "rollback_reason = ?, rolled_back_by = ?, rolled_back_at = now() "
                        + "WHERE id = ?",
                rollbackCommitSha, rollbackTag, rollbackArtifactRef, rollbackReason,
                rolledBackBy, snapshotId);
    }

    // ------------------------------------------------------------------
    // 执行器运行队列（joint_iteration_run）操作
    // ------------------------------------------------------------------

    /**
     * 插入原子发布执行作业（若存在同幂等键则直接返回现有记录）。
     *
     * @param run 执行作业实体
     * @return 插入后的执行作业
     */
    public ReleaseRun insertRun(ReleaseRun run) {
        if (run.getIdempotencyKey() != null && !run.getIdempotencyKey().isBlank()) {
            Optional<ReleaseRun> existing = findActiveRunByIdempotencyKey(run.getIdempotencyKey());
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        return jdbc.queryForObject(
                "INSERT INTO joint_iteration_run(joint_iteration_id, revision_id, revision, "
                        + "project_id, run_type, status, attempt, payload, result, "
                        + "idempotency_key, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, now(), now()) "
                        + "RETURNING " + RUN_COLUMNS.replace("r.", ""),
                (rs, n) -> mapRun(rs),
                run.getJointIterationId(),
                run.getRevisionId(),
                run.getRevision(),
                run.getProjectId(),
                run.getRunType().name(),
                run.getStatus().name(),
                Math.max(1, run.getAttempt()),
                toJson(run.getPayload()),
                toJson(run.getResult()),
                run.getIdempotencyKey(),
                run.getCreatedBy());
    }

    /**
     * 按主键查询执行作业。
     *
     * @param runId 作业 ID
     * @return 执行作业实体
     */
    public Optional<ReleaseRun> findRun(long runId) {
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM joint_iteration_run r WHERE r.id = ?",
                (rs, n) -> mapRun(rs),
                runId)
                .stream()
                .findFirst();
    }

    /**
     * 按幂等键查询执行作业。
     *
     * @param idempotencyKey 幂等键
     * @return 执行作业实体
     */
    public Optional<ReleaseRun> findRunByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM joint_iteration_run r "
                        + "WHERE r.idempotency_key = ? ORDER BY r.id DESC LIMIT 1",
                (rs, n) -> mapRun(rs),
                idempotencyKey.trim())
                .stream()
                .findFirst();
    }

    /**
     * 按幂等键查询仍在活跃期（{@code QUEUED} 或 {@code RUNNING}）的执行作业，
     * 与 {@code uk_jirun_idempotency} 局部唯一索引语义保持一致，不阻断失败后重新派发。
     *
     * @param idempotencyKey 幂等键
     * @return 活跃执行作业实体
     */
    public Optional<ReleaseRun> findActiveRunByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM joint_iteration_run r "
                        + "WHERE r.idempotency_key = ? AND r.status IN ('QUEUED', 'RUNNING') "
                        + "ORDER BY r.id DESC LIMIT 1",
                (rs, n) -> mapRun(rs),
                idempotencyKey.trim())
                .stream()
                .findFirst();
    }

    /**
     * 检查指定联合迭代集版本是否存在活跃中（{@code QUEUED/RUNNING}）的指定类型作业。
     *
     * @param jiId 联合迭代集 ID
     * @param revisionId 版本 ID
     * @param runType 作业类型
     * @return 活跃中的作业（若有）
     */
    public Optional<ReleaseRun> findActiveRunByType(long jiId, long revisionId,
            ReleaseRunType runType) {
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM joint_iteration_run r "
                        + "WHERE r.joint_iteration_id = ? AND r.revision_id = ? "
                        + "AND r.run_type = ? AND r.status IN ('QUEUED', 'RUNNING') "
                        + "ORDER BY r.id DESC LIMIT 1",
                (rs, n) -> mapRun(rs),
                jiId, revisionId, runType.name())
                .stream()
                .findFirst();
    }

    /**
     * 获取执行器节点级事务协调锁，串行化同一节点的并发 {@code claim} 配额检查与抢占。
     *
     * @param nodeId 执行器节点 ID
     */
    public void lockExecutorNode(long nodeId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))",
                rs -> {},
                "release-node:" + nodeId);
    }

    /**
     * 获取项目共享预发验证槽位的事务级协调锁，消除多执行器节点并发领取同一项目
     * {@code RELEASE_BUILD_VERIFY} 作业时的 {@code SHARED_SLOT_LOCK} 竞态。
     *
     * @param projectId 项目 ID
     */
    public void lockPreviewSlot(long projectId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))",
                rs -> {},
                "release-preview-slot:" + projectId);
    }

    /**
     * 检查项目当前是否存在正在运行（{@code RUNNING}）的 {@code RELEASE_BUILD_VERIFY} 作业，
     * 用于 {@code SHARED_SLOT_LOCK} 共享预发验证槽位锁互斥校验。
     *
     * @param projectId 项目 ID
     * @return {@code true} 表示槽位已被占用
     */
    public boolean hasRunningBuildVerifyInProject(long projectId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration_run "
                        + "WHERE project_id = ? AND run_type = 'RELEASE_BUILD_VERIFY' "
                        + "AND status = 'RUNNING'",
                Long.class,
                projectId);
        return count != null && count > 0L;
    }

    /**
     * 加行锁查询执行作业（{@code FOR UPDATE}）。
     *
     * @param runId 作业 ID
     * @return 已加锁的执行作业实体
     */
    public Optional<ReleaseRun> lockRun(long runId) {
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM joint_iteration_run r "
                        + "WHERE r.id = ? FOR UPDATE",
                (rs, n) -> mapRun(rs),
                runId)
                .stream()
                .findFirst();
    }

    /**
     * 回收租约已过期的 {@code RUNNING} 发布作业：恢复为 {@code QUEUED} 并递增 {@code attempt}。
     *
     * @return 被回收的作业数量
     */
    public int reclaimExpiredRunLeases() {
        return jdbc.update(
                "UPDATE joint_iteration_run SET status = 'QUEUED', attempt = attempt + 1, "
                        + "lease_owner = NULL, lease_expires_at = NULL, heartbeat_at = NULL, "
                        + "updated_at = now() "
                        + "WHERE status = 'RUNNING' AND lease_expires_at < now()");
    }

    /**
     * 使用 {@code FOR UPDATE SKIP LOCKED} 领取最早的可执行发布作业。
     *
     * @param supportedRunTypes 支持的作业类型列表（空表示全部类型）
     * @param projectIds 限定项目 ID 列表（空表示全部项目）
     * @return 可领取的作业
     */
    public Optional<ReleaseRun> findClaimableRunForUpdate(List<ReleaseRunType> supportedRunTypes,
            List<Long> projectIds) {
        StringBuilder sql = new StringBuilder(
                "SELECT " + RUN_COLUMNS + " FROM joint_iteration_run r "
                        + "JOIN joint_iteration ji ON ji.id = r.joint_iteration_id "
                        + "WHERE r.status = 'QUEUED' AND r.cancel_requested = false "
                        + "AND ji.status <> 'CANCELED' "
                        + "AND NOT (r.run_type = 'RELEASE_BUILD_VERIFY' "
                        + "AND EXISTS (SELECT 1 FROM project_release_policy p "
                        + "WHERE p.project_id = r.project_id AND p.preview_strategy = 'SHARED_SLOT_LOCK') "
                        + "AND EXISTS (SELECT 1 FROM joint_iteration_run running_bv "
                        + "WHERE running_bv.project_id = r.project_id "
                        + "AND running_bv.run_type = 'RELEASE_BUILD_VERIFY' "
                        + "AND running_bv.status = 'RUNNING'))");
        List<Object> args = new ArrayList<>();
        if (supportedRunTypes != null && !supportedRunTypes.isEmpty()) {
            sql.append(" AND r.run_type IN (");
            for (int i = 0; i < supportedRunTypes.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append("?");
                args.add(supportedRunTypes.get(i).name());
            }
            sql.append(")");
        }
        if (projectIds != null && !projectIds.isEmpty()) {
            sql.append(" AND r.project_id IN (");
            for (int i = 0; i < projectIds.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append("?");
                args.add(projectIds.get(i));
            }
            sql.append(")");
        }
        sql.append(" ORDER BY r.created_at ASC, r.id ASC LIMIT 1 FOR UPDATE OF r SKIP LOCKED");
        return jdbc.query(sql.toString(), (rs, n) -> mapRun(rs), args.toArray())
                .stream()
                .findFirst();
    }

    /**
     * 标记作业为 {@code RUNNING} 并授予执行器租约。
     *
     * @param runId 作业 ID
     * @param leaseOwner 执行器节点名
     * @param leaseSeconds 租约秒数
     * @return 更新后的作业
     */
    public Optional<ReleaseRun> markRunRunning(long runId, String leaseOwner, int leaseSeconds) {
        return jdbc.query(
                "UPDATE joint_iteration_run SET status = 'RUNNING', lease_owner = ?, "
                        + "lease_expires_at = now() + (? * interval '1 second'), "
                        + "heartbeat_at = now(), started_at = COALESCE(started_at, now()), "
                        + "updated_at = now() "
                        + "WHERE id = ? AND status = 'QUEUED' "
                        + "RETURNING " + RUN_COLUMNS.replace("r.", ""),
                (rs, n) -> mapRun(rs),
                leaseOwner, Math.max(1, leaseSeconds), runId)
                .stream()
                .findFirst();
    }

    /**
     * 续租正在执行的作业。
     *
     * @param runId 作业 ID
     * @param leaseOwner 租约持有节点名
     * @param leaseSeconds 续租秒数
     * @return 续租后的作业
     */
    public Optional<ReleaseRun> renewRunLease(long runId, String leaseOwner, int leaseSeconds) {
        return jdbc.query(
                "UPDATE joint_iteration_run SET "
                        + "lease_expires_at = now() + (? * interval '1 second'), "
                        + "heartbeat_at = now(), updated_at = now() "
                        + "WHERE id = ? AND status = 'RUNNING' AND lease_owner = ? "
                        + "RETURNING " + RUN_COLUMNS.replace("r.", ""),
                (rs, n) -> mapRun(rs),
                Math.max(1, leaseSeconds), runId, leaseOwner)
                .stream()
                .findFirst();
    }

    /**
     * 结束运行作业并写入结构化结果或错误信息。
     *
     * @param runId 作业 ID
     * @param status 终态（SUCCEEDED/FAILED/CANCELED）
     * @param result 输出结果 JSON
     * @param errorCode 错误码（可空）
     * @param errorMessage 错误信息（可空）
     */
    public void finishRun(long runId, ReleaseRunStatus status, Map<String, Object> result,
            String errorCode, String errorMessage) {
        jdbc.update(
                "UPDATE joint_iteration_run SET status = ?, result = ?::jsonb, error_code = ?, "
                        + "error_message = ?, lease_owner = NULL, lease_expires_at = NULL, "
                        + "finished_at = now(), updated_at = now() WHERE id = ?",
                status.name(), toJson(result), errorCode, errorMessage, runId);
    }

    /**
     * 将失败但可重试的作业重新放回 {@code QUEUED} 并递增重试次数。
     *
     * @param runId 作业 ID
     * @param errorCode 错误码
     * @param errorMessage 错误信息
     * @param result 附带输出
     */
    public void requeueRunForRetry(long runId, String errorCode, String errorMessage,
            Map<String, Object> result) {
        jdbc.update(
                "UPDATE joint_iteration_run SET status = 'QUEUED', attempt = attempt + 1, "
                        + "result = ?::jsonb, error_code = ?, error_message = ?, "
                        + "lease_owner = NULL, lease_expires_at = NULL, updated_at = now() "
                        + "WHERE id = ?",
                toJson(result), errorCode, errorMessage, runId);
    }

    /**
     * 取消联合迭代集下所有未终结运行作业（排队中直接取消，运行中置取消信号）。
     *
     * @param jiId 联合迭代集 ID
     */
    public void cancelActiveRunsByJointIteration(long jiId) {
        jdbc.update(
                "UPDATE joint_iteration_run SET status = 'CANCELED', finished_at = now(), "
                        + "updated_at = now() WHERE joint_iteration_id = ? AND status = 'QUEUED'",
                jiId);
        jdbc.update(
                "UPDATE joint_iteration_run SET cancel_requested = true, updated_at = now() "
                        + "WHERE joint_iteration_id = ? AND status = 'RUNNING'",
                jiId);
    }

    /**
     * 取消指定类型的排队中作业。
     *
     * @param jiId 联合迭代集 ID
     * @param runType 作业类型
     */
    public void cancelQueuedRunsByType(long jiId, ReleaseRunType runType) {
        jdbc.update(
                "UPDATE joint_iteration_run SET status = 'CANCELED', finished_at = now(), "
                        + "updated_at = now() "
                        + "WHERE joint_iteration_id = ? AND run_type = ? AND status = 'QUEUED'",
                jiId, runType.name());
        jdbc.update(
                "UPDATE joint_iteration_run SET cancel_requested = true, updated_at = now() "
                        + "WHERE joint_iteration_id = ? AND run_type = ? AND status = 'RUNNING'",
                jiId, runType.name());
    }

    // ------------------------------------------------------------------
    // 审计事件流水（joint_iteration_event）
    // ------------------------------------------------------------------

    /**
     * 追加不可变审计事件（需在持有 {@code joint_iteration} 行锁的事务内调用以保证 {@code seq} 连续）。
     *
     * @param event 事件实体
     * @return 插入后的事件实体
     */
    public JointIterationEvent appendEvent(JointIterationEvent event) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration_event(joint_iteration_id, revision_id, revision, "
                        + "project_id, seq, event_type, actor_id, message, data, created_at) "
                        + "VALUES (?, ?, ?, ?, "
                        + "(SELECT COALESCE(MAX(seq), 0) + 1 FROM joint_iteration_event "
                        + "WHERE joint_iteration_id = ?), "
                        + "?, ?, ?, ?::jsonb, now()) RETURNING id",
                Long.class,
                event.getJointIterationId(),
                event.getRevisionId(),
                event.getRevision(),
                event.getProjectId(),
                event.getJointIterationId(),
                event.getEventType(),
                event.getActorId(),
                event.getMessage() == null ? "" : event.getMessage(),
                toJson(event.getData()));
        if (id == null) {
            return event;
        }
        return jdbc.query(
                "SELECT " + EVENT_COLUMNS + " FROM joint_iteration_event e "
                        + "LEFT JOIN app_user u ON u.id = e.actor_id WHERE e.id = ?",
                (rs, n) -> mapEvent(rs),
                id)
                .stream()
                .findFirst()
                .orElse(event);
    }

    /**
     * 查询联合迭代集全部审计事件流水。
     *
     * @param jiId 联合迭代集 ID
     * @return 审计事件列表
     */
    public List<JointIterationEvent> listEvents(long jiId) {
        return jdbc.query(
                "SELECT " + EVENT_COLUMNS + " FROM joint_iteration_event e "
                        + "LEFT JOIN app_user u ON u.id = e.actor_id "
                        + "WHERE e.joint_iteration_id = ? ORDER BY e.seq ASC, e.id ASC",
                (rs, n) -> mapEvent(rs),
                jiId);
    }

    // ------------------------------------------------------------------
    // 候选池与工作项摘要只读查询（供 Controller 初期直接提供路由响应）
    // ------------------------------------------------------------------

    /**
     * 查询项目待集成交付候选列表。
     *
     * @param projectId 项目 ID
     * @param status 可选状态过滤
     * @param producerType 可选生产者过滤
     * @param iterationId 可选迭代 ID 过滤
     * @param queryText 可选编号/标题搜索
     * @return 候选列表
     */
    public List<DeliveryCandidate> listCandidates(long projectId, String status,
            String producerType, Long iterationId, String queryText) {
        StringBuilder sql = new StringBuilder(
                "SELECT " + CANDIDATE_COLUMNS + " FROM delivery_candidate dc "
                        + "JOIN project p ON p.id = dc.project_id "
                        + "JOIN work_item w ON w.id = dc.work_item_id "
                        + "LEFT JOIN joint_iteration_member jim "
                        + "ON jim.work_item_id = dc.work_item_id AND jim.is_active = true "
                        + "WHERE dc.project_id = ? AND w.deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        args.add(projectId);
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            sql.append(" AND dc.status = ?");
            args.add(status.trim().toUpperCase());
        }
        if (producerType != null && !producerType.isBlank()) {
            sql.append(" AND dc.producer_type = ?");
            args.add(producerType.trim().toUpperCase());
        }
        if (iterationId != null) {
            sql.append(" AND w.iteration_id = ?");
            args.add(iterationId);
        }
        if (queryText != null && !queryText.isBlank()) {
            sql.append(" AND (LOWER(w.item_key) LIKE ? OR LOWER(w.title) LIKE ?)");
            String like = "%" + queryText.trim().toLowerCase() + "%";
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY dc.updated_at DESC, dc.id DESC");
        return jdbc.query(sql.toString(), (rs, n) -> mapCandidate(rs), args.toArray());
    }

    /**
     * 查询工作项当前交付候选记录。
     *
     * @param workItemId 工作项 ID
     * @return 候选记录
     */
    public Optional<DeliveryCandidate> findCandidateByWorkItemId(long workItemId) {
        return jdbc.query(
                "SELECT " + CANDIDATE_COLUMNS + " FROM delivery_candidate dc "
                        + "JOIN project p ON p.id = dc.project_id "
                        + "JOIN work_item w ON w.id = dc.work_item_id "
                        + "LEFT JOIN joint_iteration_member jim "
                        + "ON jim.work_item_id = dc.work_item_id AND jim.is_active = true "
                        + "WHERE dc.work_item_id = ? AND w.deleted_at IS NULL",
                (rs, n) -> mapCandidate(rs),
                workItemId)
                .stream()
                .findFirst();
    }

    /**
     * 查询工作项当前活跃所属的联合迭代集成员行。
     *
     * @param workItemId 工作项 ID
     * @return 活跃成员记录
     */
    public Optional<JointIterationMember> findActiveMemberByWorkItemId(long workItemId) {
        return jdbc.query(
                "SELECT " + MEMBER_COLUMNS + " FROM joint_iteration_member m " + MEMBER_JOINS
                        + " WHERE m.work_item_id = ? AND m.is_active = true LIMIT 1",
                (rs, n) -> mapMember(rs),
                workItemId)
                .stream()
                .findFirst();
    }

    // ------------------------------------------------------------------
    // 执行器节点认证与并发统计（只读 ai_executor_node / ai_job）
    // ------------------------------------------------------------------

    /**
     * 按 SHA-256 Token 哈希查询执行器节点信息（含 {@code allow_release_runs} 开关）。
     *
     * @param tokenHash SHA-256 十六进制哈希
     * @return 执行器节点信息
     */
    public Optional<ExecutorNodeAuthInfo> findExecutorNodeByTokenHash(String tokenHash) {
        if (tokenHash == null || tokenHash.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT id, name, status, manual_override, drain_mode, allow_release_runs, "
                        + "max_concurrency, schedule_window, schedule_timezone, runtime_config "
                        + "FROM ai_executor_node WHERE token_hash = ?",
                (rs, n) -> new ExecutorNodeAuthInfo(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("status"),
                        rs.getString("manual_override"),
                        rs.getBoolean("drain_mode"),
                        rs.getBoolean("allow_release_runs"),
                        rs.getInt("max_concurrency"),
                        rs.getString("schedule_window"),
                        rs.getString("schedule_timezone"),
                        readMap(rs.getString("runtime_config"))),
                tokenHash)
                .stream()
                .findFirst();
    }

    /**
     * 统计执行器节点当前正在运行的全部作业数量（含普通 AI 任务与联合发布原子作业）。
     *
     * @param nodeName 执行器节点名称
     * @return 运行中作业总数
     */
    public long countRunningJobsOnNode(String nodeName) {
        if (nodeName == null || nodeName.isBlank()) {
            return 0L;
        }
        Long aiCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_job WHERE status = 'RUNNING' AND lease_owner = ?",
                Long.class,
                nodeName);
        Long releaseCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration_run "
                        + "WHERE status = 'RUNNING' AND lease_owner = ?",
                Long.class,
                nodeName);
        return (aiCount == null ? 0L : aiCount) + (releaseCount == null ? 0L : releaseCount);
    }

    // ------------------------------------------------------------------
    // 行映射与 JSON 辅助
    // ------------------------------------------------------------------

    public String toJson(Object value) {
        if (value == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Release JSON 序列化失败", ex);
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

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> list = objectMapper.readValue(json, STRING_LIST_TYPE);
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    private List<Long> readLongList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<Long> list = objectMapper.readValue(json, LONG_LIST_TYPE);
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    private JointIteration mapJointIteration(ResultSet rs) throws SQLException {
        JointIteration ji = new JointIteration();
        ji.setId(rs.getLong("id"));
        ji.setProjectId(rs.getLong("project_id"));
        ji.setIterationId(nullableLong(rs, "iteration_id"));
        ji.setTitle(rs.getString("title"));
        ji.setDescription(rs.getString("description"));
        ji.setBaseRef(rs.getString("base_ref"));
        JointIterationStatus status = JointIterationStatus.parse(rs.getString("status"));
        ji.setStatus(status == null ? JointIterationStatus.DRAFT : status);
        ji.setCurrentRevision(rs.getInt("current_revision"));
        ji.setFrozenRevision(nullableInt(rs, "frozen_revision"));
        ji.setQueuePosition(nullableInt(rs, "queue_position"));
        ji.setEnqueuedAt(offset(rs, "enqueued_at"));
        ji.setReleaseSnapshotId(nullableLong(rs, "release_snapshot_id"));
        ji.setIdempotencyKey(rs.getString("idempotency_key"));
        ji.setVersion(rs.getLong("version"));
        ji.setCreatedBy(nullableLong(rs, "created_by"));
        ji.setUpdatedBy(nullableLong(rs, "updated_by"));
        ji.setCreatedAt(offset(rs, "created_at"));
        ji.setUpdatedAt(offset(rs, "updated_at"));
        ji.setPublishedAt(offset(rs, "published_at"));
        ji.setRolledBackAt(offset(rs, "rolled_back_at"));
        ji.setCanceledAt(offset(rs, "canceled_at"));
        ji.setProjectKey(rs.getString("project_key"));
        ji.setIterationName(rs.getString("iteration_name"));
        ji.setIterationStage(rs.getString("iteration_stage"));
        return ji;
    }

    private ManifestRevision mapRevision(ResultSet rs) throws SQLException {
        ManifestRevision rev = new ManifestRevision();
        rev.setId(rs.getLong("id"));
        rev.setJointIterationId(rs.getLong("joint_iteration_id"));
        rev.setRevision(rs.getInt("revision"));
        ManifestRevisionStatus status = ManifestRevisionStatus.parse(rs.getString("status"));
        rev.setStatus(status == null ? ManifestRevisionStatus.CREATED : status);
        rev.setBaseRef(rs.getString("base_ref"));
        rev.setBaseSha(rs.getString("base_sha"));
        rev.setManifestJson(readMap(rs.getString("manifest_json")));
        rev.setManifestHash(rs.getString("manifest_hash"));
        rev.setIntegrationBranch(rs.getString("integration_branch"));
        rev.setIntegrationHeadSha(rs.getString("integration_head_sha"));
        rev.setVerifiedTreeSha(rs.getString("verified_tree_sha"));
        rev.setMrIid(nullableLong(rs, "mr_iid"));
        rev.setMrUrl(rs.getString("mr_url"));
        RiskLevel ruleRisk = RiskLevel.parse(rs.getString("rule_risk_level"));
        rev.setRuleRiskLevel(ruleRisk == null ? RiskLevel.LOW : ruleRisk);
        rev.setSuggestedRiskLevel(RiskLevel.parse(rs.getString("suggested_risk_level")));
        rev.setInheritedBaselineRiskLevel(
                RiskLevel.parse(rs.getString("inherited_baseline_risk_level")));
        RiskLevel finalRisk = RiskLevel.parse(rs.getString("risk_level"));
        rev.setRiskLevel(finalRisk == null ? RiskLevel.LOW : finalRisk);
        rev.setRequiresHumanApproval(rs.getBoolean("requires_human_approval"));
        rev.setPrecheckReport(readMap(rs.getString("precheck_report")));
        rev.setValidationReport(readMap(rs.getString("validation_report")));
        rev.setArtifactRef(rs.getString("artifact_ref"));
        rev.setPreviewUrl(rs.getString("preview_url"));
        rev.setApprovedBy(nullableLong(rs, "approved_by"));
        rev.setApprovedAt(offset(rs, "approved_at"));
        rev.setApprovalNote(rs.getString("approval_note"));
        rev.setFailureReason(rs.getString("failure_reason"));
        rev.setSupersededByRevision(nullableInt(rs, "superseded_by_revision"));
        rev.setCreatedBy(nullableLong(rs, "created_by"));
        rev.setCreatedAt(offset(rs, "created_at"));
        rev.setUpdatedAt(offset(rs, "updated_at"));
        return rev;
    }

    private JointIterationMember mapMember(ResultSet rs) throws SQLException {
        JointIterationMember m = new JointIterationMember();
        m.setId(rs.getLong("id"));
        m.setJointIterationId(rs.getLong("joint_iteration_id"));
        m.setRevisionId(rs.getLong("revision_id"));
        m.setWorkItemId(rs.getLong("work_item_id"));
        m.setItemKey(rs.getString("item_key"));
        m.setProducerType(ProducerType.parse(rs.getString("producer_type")));
        m.setProducerRef(rs.getString("producer_ref"));
        m.setMergeOrder(rs.getInt("merge_order"));
        m.setSourceBranch(rs.getString("source_branch"));
        m.setSourceSha(rs.getString("source_sha"));
        m.setEffectiveSha(rs.getString("effective_sha"));
        m.setLatestSourceSha(rs.getString("latest_source_sha"));
        m.setSourceUpdated(rs.getBoolean("source_updated"));
        m.setResolutionId(nullableLong(rs, "resolution_id"));
        m.setResolutionBranch(rs.getString("resolution_branch"));
        m.setResolvedAgainstHash(rs.getString("resolved_against_hash"));
        MemberStatus ms = MemberStatus.parse(rs.getString("member_status"));
        m.setMemberStatus(ms == null ? MemberStatus.PENDING : ms);
        m.setConflictFiles(readStringList(rs.getString("conflict_files")));
        m.setChangedFiles(readStringList(rs.getString("changed_files")));
        m.setAcceptanceTestCommands(readStringList(rs.getString("acceptance_test_commands")));
        m.setActive(rs.getBoolean("is_active"));
        m.setCreatedAt(offset(rs, "created_at"));
        m.setUpdatedAt(offset(rs, "updated_at"));
        m.setItemTitle(rs.getString("item_title"));
        m.setItemType(rs.getString("item_type"));
        m.setResolutionKey(rs.getString("resolution_key"));
        return m;
    }

    private ConflictResolution mapConflictResolution(ResultSet rs) throws SQLException {
        ConflictResolution cr = new ConflictResolution();
        cr.setId(rs.getLong("id"));
        cr.setResolutionKey(rs.getString("resolution_key"));
        cr.setJointIterationId(rs.getLong("joint_iteration_id"));
        cr.setRevisionId(rs.getLong("revision_id"));
        cr.setRevision(rs.getInt("revision"));
        cr.setMemberId(rs.getLong("member_id"));
        cr.setMemberWorkItemId(rs.getLong("member_work_item_id"));
        cr.setConflictWithItemIds(readLongList(rs.getString("conflict_with_item_ids")));
        cr.setResolutionBranch(rs.getString("resolution_branch"));
        cr.setBaseSha(rs.getString("base_sha"));
        cr.setSourceSha(rs.getString("source_sha"));
        cr.setResolvedCommitSha(rs.getString("resolved_commit_sha"));
        cr.setResolvedAgainstHash(rs.getString("resolved_against_hash"));
        cr.setConflictFiles(readStringList(rs.getString("conflict_files")));
        cr.setResolverType(ProducerType.parse(rs.getString("resolver_type")));
        cr.setResolverRunRef(rs.getString("resolver_run_ref"));
        cr.setDecisionSummary(rs.getString("decision_summary"));
        cr.setImpactAnalysis(readMap(rs.getString("impact_analysis")));
        cr.setTestResults(readMap(rs.getString("test_results")));
        RiskLevel ruleRisk = RiskLevel.parse(rs.getString("rule_risk_level"));
        cr.setRuleRiskLevel(ruleRisk == null ? RiskLevel.MEDIUM : ruleRisk);
        cr.setAiSuggestedRiskLevel(RiskLevel.parse(rs.getString("ai_suggested_risk_level")));
        RiskLevel finalRisk = RiskLevel.parse(rs.getString("final_risk_level"));
        cr.setFinalRiskLevel(finalRisk == null ? RiskLevel.MEDIUM : finalRisk);
        ConflictApprovalStatus approvalStatus =
                ConflictApprovalStatus.parse(rs.getString("approval_status"));
        cr.setApprovalStatus(approvalStatus == null
                ? ConflictApprovalStatus.PENDING : approvalStatus);
        cr.setApprovedBy(nullableLong(rs, "approved_by"));
        cr.setApprovedAt(offset(rs, "approved_at"));
        cr.setApprovalNote(rs.getString("approval_note"));
        cr.setCreatedAt(offset(rs, "created_at"));
        cr.setUpdatedAt(offset(rs, "updated_at"));
        cr.setMemberItemKey(rs.getString("member_item_key"));
        cr.setMemberItemTitle(rs.getString("member_item_title"));
        return cr;
    }

    private ReleaseSnapshot mapReleaseSnapshot(ResultSet rs) throws SQLException {
        ReleaseSnapshot s = new ReleaseSnapshot();
        s.setId(rs.getLong("id"));
        s.setJointIterationId(rs.getLong("joint_iteration_id"));
        s.setRevisionId(rs.getLong("revision_id"));
        s.setFrozenRevision(rs.getInt("frozen_revision"));
        s.setProjectId(rs.getLong("project_id"));
        s.setBaseRef(rs.getString("base_ref"));
        s.setBaseShaBeforeRelease(rs.getString("base_sha_before_release"));
        s.setManifestHash(rs.getString("manifest_hash"));
        s.setReleaseCommitSha(rs.getString("release_commit_sha"));
        s.setVerifiedTreeSha(rs.getString("verified_tree_sha"));
        s.setReleaseTag(rs.getString("release_tag"));
        s.setReleaseArtifactRef(rs.getString("release_artifact_ref"));
        s.setPreviousReleaseSnapshotId(nullableLong(rs, "previous_release_snapshot_id"));
        RollbackMode mode = RollbackMode.parse(rs.getString("rollback_mode"));
        s.setRollbackMode(mode == null ? RollbackMode.STANDARD_REVERT : mode);
        s.setRolledBack(rs.getBoolean("rolled_back"));
        s.setRollbackCommitSha(rs.getString("rollback_commit_sha"));
        s.setRollbackTag(rs.getString("rollback_tag"));
        s.setRollbackArtifactRef(rs.getString("rollback_artifact_ref"));
        s.setRollbackReason(rs.getString("rollback_reason"));
        s.setRolledBackBy(nullableLong(rs, "rolled_back_by"));
        s.setRolledBackAt(offset(rs, "rolled_back_at"));
        s.setPublishedBy(nullableLong(rs, "published_by"));
        s.setPublishedAt(offset(rs, "published_at"));
        s.setCreatedAt(offset(rs, "created_at"));
        s.setProjectKey(rs.getString("project_key"));
        s.setJointIterationKey("JI-" + s.getJointIterationId());
        return s;
    }

    private ReleaseRun mapRun(ResultSet rs) throws SQLException {
        ReleaseRun r = new ReleaseRun();
        r.setId(rs.getLong("id"));
        r.setJointIterationId(rs.getLong("joint_iteration_id"));
        r.setRevisionId(rs.getLong("revision_id"));
        r.setRevision(rs.getInt("revision"));
        r.setProjectId(rs.getLong("project_id"));
        r.setRunType(ReleaseRunType.parse(rs.getString("run_type")));
        ReleaseRunStatus status = ReleaseRunStatus.parse(rs.getString("status"));
        r.setStatus(status == null ? ReleaseRunStatus.QUEUED : status);
        r.setAttempt(rs.getInt("attempt"));
        r.setPayload(readMap(rs.getString("payload")));
        r.setResult(readMap(rs.getString("result")));
        r.setErrorCode(rs.getString("error_code"));
        r.setErrorMessage(rs.getString("error_message"));
        r.setLeaseOwner(rs.getString("lease_owner"));
        r.setLeaseExpiresAt(offset(rs, "lease_expires_at"));
        r.setHeartbeatAt(offset(rs, "heartbeat_at"));
        r.setCancelRequested(rs.getBoolean("cancel_requested"));
        r.setIdempotencyKey(rs.getString("idempotency_key"));
        r.setCreatedBy(nullableLong(rs, "created_by"));
        r.setCreatedAt(offset(rs, "created_at"));
        r.setUpdatedAt(offset(rs, "updated_at"));
        r.setStartedAt(offset(rs, "started_at"));
        r.setFinishedAt(offset(rs, "finished_at"));
        return r;
    }

    private JointIterationEvent mapEvent(ResultSet rs) throws SQLException {
        JointIterationEvent e = new JointIterationEvent();
        e.setId(rs.getLong("id"));
        e.setJointIterationId(rs.getLong("joint_iteration_id"));
        e.setRevisionId(nullableLong(rs, "revision_id"));
        e.setRevision(nullableInt(rs, "revision"));
        e.setProjectId(rs.getLong("project_id"));
        e.setSeq(rs.getInt("seq"));
        e.setEventType(rs.getString("event_type"));
        e.setActorId(nullableLong(rs, "actor_id"));
        e.setMessage(rs.getString("message"));
        e.setData(readMap(rs.getString("data")));
        e.setCreatedAt(offset(rs, "created_at"));
        e.setActorName(rs.getString("actor_name"));
        return e;
    }

    private DeliveryCandidate mapCandidate(ResultSet rs) throws SQLException {
        DeliveryCandidate dc = new DeliveryCandidate();
        dc.setId(rs.getLong("id"));
        dc.setProjectId(rs.getLong("project_id"));
        dc.setWorkItemId(rs.getLong("work_item_id"));
        dc.setProducerType(ProducerType.parse(rs.getString("producer_type")));
        dc.setProducerRef(rs.getString("producer_ref"));
        dc.setSourceBranch(rs.getString("source_branch"));
        dc.setSourceSha(rs.getString("source_sha"));
        dc.setChangedFiles(readStringList(rs.getString("changed_files")));
        dc.setAcceptanceTestCommands(readStringList(rs.getString("acceptance_test_commands")));
        dc.setAcceptanceTestsRef(rs.getString("acceptance_tests_ref"));
        dc.setRequirementSpecRef(rs.getString("requirement_spec_ref"));
        dc.setSourceUpdated(rs.getBoolean("source_updated"));
        DeliveryCandidateStatus status = DeliveryCandidateStatus.parse(rs.getString("status"));
        dc.setStatus(status == null ? DeliveryCandidateStatus.AVAILABLE : status);
        dc.setRegisteredBy(nullableLong(rs, "registered_by"));
        dc.setCreatedAt(offset(rs, "created_at"));
        dc.setUpdatedAt(offset(rs, "updated_at"));
        dc.setProjectKey(rs.getString("project_key"));
        dc.setItemKey(rs.getString("item_key"));
        dc.setItemTitle(rs.getString("item_title"));
        dc.setItemType(rs.getString("item_type"));
        dc.setActiveJointIterationId(nullableLong(rs, "active_joint_iteration_id"));
        return dc;
    }

    private ProjectReleasePolicy mapPolicy(ResultSet rs) throws SQLException {
        ProjectReleasePolicy p = new ProjectReleasePolicy();
        p.setProjectId(rs.getLong("project_id"));
        p.setDefaultBaseRef(rs.getString("default_base_ref"));
        QueueDriftPolicy drift = QueueDriftPolicy.parse(rs.getString("queue_drift_policy"));
        p.setQueueDriftPolicy(drift == null ? QueueDriftPolicy.AUTO_REVERIFY_INHERIT : drift);
        MergeStrategy ms = MergeStrategy.parse(rs.getString("merge_strategy"));
        p.setMergeStrategy(ms == null ? MergeStrategy.NO_FF : ms);
        p.setRequireApprovalForLowRisk(rs.getBoolean("require_approval_for_low_risk"));
        p.setAiAutoResolveEnabled(rs.getBoolean("ai_auto_resolve_enabled"));
        p.setMaxResolveAttempts(rs.getInt("max_resolve_attempts"));
        p.setAutoCreateSingleItemRelease(rs.getBoolean("auto_create_single_item_release"));
        p.setHighRiskPathPatterns(readStringList(rs.getString("high_risk_path_patterns")));
        p.setMediumRiskPathPatterns(readStringList(rs.getString("medium_risk_path_patterns")));
        PreviewStrategy ps = PreviewStrategy.parse(rs.getString("preview_strategy"));
        p.setPreviewStrategy(ps == null ? PreviewStrategy.DYNAMIC_PER_REVISION : ps);
        p.setVersion(rs.getLong("version"));
        p.setUpdatedBy(nullableLong(rs, "updated_by"));
        p.setCreatedAt(offset(rs, "created_at"));
        p.setUpdatedAt(offset(rs, "updated_at"));
        return p;
    }

    private static OffsetDateTime offset(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.withOffsetSameInstant(SHANGHAI);
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static String normalizeRef(String baseRef) {
        if (baseRef == null || baseRef.isBlank()) {
            return "";
        }
        return ManifestRevisionRules.normalizeBaseRef(baseRef);
    }
}
