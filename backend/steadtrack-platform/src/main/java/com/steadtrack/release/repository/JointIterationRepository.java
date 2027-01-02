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
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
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
 * 联合迭代发布核心持久层（纯 JdbcTemplate + PostgreSQL JSONB）。
 *
 * <p>严格遵守 SQL 规约与锁序纪律：</p>
 * <ul>
 *   <li>全部查询显式枚举列名，严禁使用 {@code SELECT *}；</li>
 *   <li>全部 {@code UPDATE}/{@code DELETE} 必须带明确 {@code WHERE} 条件；</li>
 *   <li>跨表状态变更按固定锁序 {@code joint_iteration -> joint_iteration_revision -> joint_iteration_member}
 *       加行锁，防止并发更新产生死锁或排他所有权竞态。</li>
 * </ul>
 */
@Repository
public class JointIterationRepository {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<Long>> LONG_LIST_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final String POLICY_COLUMNS =
            "prp.project_id, prp.default_base_ref, prp.queue_drift_policy, prp.merge_strategy, "
                    + "prp.require_approval_for_low_risk, prp.ai_auto_resolve_enabled, "
                    + "prp.max_resolve_attempts, prp.auto_create_single_item_release, "
                    + "prp.high_risk_path_patterns, prp.medium_risk_path_patterns, "
                    + "prp.preview_strategy, prp.version, prp.updated_by, prp.created_at, prp.updated_at";

    private static final String CANDIDATE_COLUMNS =
            "dc.id, dc.project_id, dc.work_item_id, dc.producer_type, dc.producer_ref, "
                    + "dc.source_branch, dc.source_sha, dc.changed_files, "
                    + "dc.acceptance_test_commands, dc.acceptance_tests_ref, dc.requirement_spec_ref, "
                    + "dc.source_updated, dc.status, dc.registered_by, dc.created_at, dc.updated_at, "
                    + "p.key AS project_key, wi.item_key, wi.title AS item_title, wi.type AS item_type, "
                    + "(SELECT jim.joint_iteration_id FROM joint_iteration_member jim "
                    + " WHERE jim.work_item_id = dc.work_item_id AND jim.is_active = true "
                    + " ORDER BY jim.id DESC LIMIT 1) AS active_joint_iteration_id";

    private static final String JI_COLUMNS =
            "ji.id, ji.project_id, ji.iteration_id, ji.title, ji.description, ji.base_ref, "
                    + "ji.status, ji.current_revision, ji.frozen_revision, ji.queue_position, "
                    + "ji.enqueued_at, ji.release_snapshot_id, ji.idempotency_key, ji.version, "
                    + "ji.created_by, ji.updated_by, ji.created_at, ji.updated_at, "
                    + "ji.published_at, ji.rolled_back_at, ji.canceled_at, "
                    + "p.key AS project_key, it.name AS iteration_name, "
                    + "it.status AS iteration_stage";

    private static final String REVISION_COLUMNS =
            "r.id, r.joint_iteration_id, r.revision, r.status, r.base_ref, r.base_sha, "
                    + "r.manifest_json, r.manifest_hash, r.integration_branch, r.integration_head_sha, "
                    + "r.verified_tree_sha, r.mr_iid, r.mr_url, r.rule_risk_level, "
                    + "r.suggested_risk_level, r.inherited_baseline_risk_level, r.risk_level, "
                    + "r.requires_human_approval, r.precheck_report, r.validation_report, "
                    + "r.artifact_ref, r.preview_url, r.approved_by, r.approved_at, "
                    + "r.approval_note, r.failure_reason, r.superseded_by_revision, "
                    + "r.created_by, r.created_at, r.updated_at";

    private static final String MEMBER_COLUMNS =
            "m.id, m.joint_iteration_id, m.revision_id, m.work_item_id, m.item_key, "
                    + "m.producer_type, m.producer_ref, m.merge_order, m.source_branch, "
                    + "m.source_sha, m.effective_sha, m.latest_source_sha, m.source_updated, "
                    + "m.resolution_id, m.resolution_branch, m.resolved_against_hash, "
                    + "m.member_status, m.conflict_files, m.changed_files, "
                    + "m.acceptance_test_commands, m.is_active, m.created_at, m.updated_at, "
                    + "wi.title AS item_title, wi.type AS item_type, "
                    + "cr.resolution_key AS resolution_key";

    private static final String RESOLUTION_COLUMNS =
            "cr.id, cr.resolution_key, cr.joint_iteration_id, cr.revision_id, cr.revision, "
                    + "cr.member_id, cr.member_work_item_id, cr.conflict_with_item_ids, "
                    + "cr.resolution_branch, cr.base_sha, cr.source_sha, cr.resolved_commit_sha, "
                    + "cr.resolved_against_hash, cr.conflict_files, cr.resolver_type, "
                    + "cr.resolver_run_ref, cr.decision_summary, cr.impact_analysis, "
                    + "cr.test_results, cr.rule_risk_level, cr.ai_suggested_risk_level, "
                    + "cr.final_risk_level, cr.approval_status, cr.approved_by, cr.approved_at, "
                    + "cr.approval_note, cr.created_at, cr.updated_at, "
                    + "wi.item_key AS member_item_key, wi.title AS member_item_title";

    private static final String SNAPSHOT_COLUMNS =
            "s.id, s.joint_iteration_id, s.revision_id, s.frozen_revision, s.project_id, "
                    + "s.base_ref, s.base_sha_before_release, s.manifest_hash, "
                    + "s.release_commit_sha, s.verified_tree_sha, s.release_tag, "
                    + "s.release_artifact_ref, s.previous_release_snapshot_id, "
                    + "s.rollback_mode, s.rolled_back, s.rollback_commit_sha, s.rollback_tag, "
                    + "s.rollback_artifact_ref, s.rollback_reason, s.rolled_back_by, "
                    + "s.rolled_back_at, s.published_by, s.published_at, s.created_at, "
                    + "p.key AS project_key";

    private static final String RUN_COLUMNS =
            "r.id, r.joint_iteration_id, r.revision_id, r.revision, r.project_id, "
                    + "r.run_type, r.status, r.attempt, r.payload, r.result, "
                    + "r.error_code, r.error_message, r.lease_owner, r.lease_expires_at, "
                    + "r.heartbeat_at, r.cancel_requested, r.idempotency_key, "
                    + "r.created_by, r.created_at, r.updated_at, r.started_at, r.finished_at";

    private static final String EVENT_COLUMNS =
            "e.id, e.joint_iteration_id, e.revision_id, e.revision, e.project_id, e.seq, "
                    + "e.event_type, e.actor_id, e.message, e.data, e.created_at, "
                    + "u.display_name AS actor_name";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public JointIterationRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // 1. 项目工作区、工作项与迭代基础只读查询
    // ------------------------------------------------------------------

    /**
     * 工作项基础快照（显式字段查询，避免反向依赖 AI 模块）。
     */
    public record WorkItemSnapshot(
            long id,
            long projectId,
            String projectKey,
            String itemKey,
            String title,
            String type,
            Long iterationId,
            Long assigneeId,
            Long reporterId,
            boolean deleted) {
    }

    /**
     * 项目代码工作区上下文。
     */
    public record WorkspaceConfig(
            String repositoryUrl,
            String gitlabProjectId,
            String workspacePath,
            String defaultBranch,
            String previewUrlTemplate) {
    }

    /**
     * 查询项目工作区配置（供组装执行器 {@link RepoContext} 与默认基线）。
     *
     * @param projectId 项目 ID
     * @return 工作区配置，未配置时返回空
     */
    public Optional<WorkspaceConfig> findProjectWorkspaceConfig(long projectId) {
        return jdbc.query(
                "SELECT repository_url, gitlab_project_id, workspace_path, default_branch, preview_url_template "
                        + "FROM project_workspace WHERE project_id = ?",
                (rs, n) -> new WorkspaceConfig(
                        rs.getString("repository_url"),
                        rs.getString("gitlab_project_id"),
                        rs.getString("workspace_path"),
                        rs.getString("default_branch"),
                        rs.getString("preview_url_template")),
                projectId).stream().findFirst();
    }

    /**
     * 构造执行器协议所需的 {@link RepoContext}。
     *
     * @param projectId 项目 ID
     * @return 仓库上下文（缺失时返回空字段对象，保证契约结构完整）
     */
    public RepoContext resolveRepoContext(long projectId) {
        return findProjectWorkspaceConfig(projectId)
                .map(w -> new RepoContext(
                        emptyToNull(w.repositoryUrl()),
                        emptyToNull(w.gitlabProjectId()),
                        emptyToNull(w.workspacePath()),
                        emptyToNull(w.previewUrlTemplate())))
                .orElseGet(() -> new RepoContext(null, null, null, null));
    }

    /**
     * 按工作项 ID 查询基础快照。
     *
     * @param workItemId 工作项 ID
     * @return 工作项快照
     */
    public Optional<WorkItemSnapshot> findWorkItemSnapshot(long workItemId) {
        return jdbc.query(
                "SELECT wi.id, wi.project_id, p.key AS project_key, wi.item_key, wi.title, wi.type, "
                        + "wi.iteration_id, wi.assignee_id, wi.reporter_id, (wi.deleted_at IS NOT NULL) AS deleted "
                        + "FROM work_item wi JOIN project p ON p.id = wi.project_id WHERE wi.id = ?",
                (rs, n) -> mapWorkItemSnapshot(rs),
                workItemId).stream().findFirst();
    }

    /**
     * 按工作项编号（如 {@code STEADTRACK-43}）查询基础快照。
     *
     * @param itemKey 工作项编号
     * @return 工作项快照
     */
    public Optional<WorkItemSnapshot> findWorkItemSnapshotByKey(String itemKey) {
        if (itemKey == null || itemKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT wi.id, wi.project_id, p.key AS project_key, wi.item_key, wi.title, wi.type, "
                        + "wi.iteration_id, wi.assignee_id, wi.reporter_id, (wi.deleted_at IS NOT NULL) AS deleted "
                        + "FROM work_item wi JOIN project p ON p.id = wi.project_id WHERE wi.item_key = ?",
                (rs, n) -> mapWorkItemSnapshot(rs),
                itemKey.trim()).stream().findFirst();
    }

    /**
     * 校验迭代是否属于指定项目并返回名称。
     *
     * @param iterationId 迭代 ID
     * @param projectId 项目 ID
     * @return 迭代名称
     */
    public Optional<String> findIterationNameInProject(long iterationId, long projectId) {
        return jdbc.query(
                "SELECT name FROM iteration WHERE id = ? AND project_id = ?",
                (rs, n) -> rs.getString("name"),
                iterationId, projectId).stream().findFirst();
    }

    // ------------------------------------------------------------------
    // 2. 项目发布策略（project_release_policy）
    // ------------------------------------------------------------------

    /**
     * 查询项目级发布策略记录。
     *
     * @param projectId 项目 ID
     * @return 策略实体，未配置时返回空
     */
    public Optional<ProjectReleasePolicy> findProjectPolicy(long projectId) {
        return jdbc.query(
                "SELECT " + POLICY_COLUMNS + " FROM project_release_policy prp WHERE prp.project_id = ?",
                (rs, n) -> mapPolicy(rs),
                projectId).stream().findFirst();
    }

    /**
     * 事务内锁定或初始化项目发布策略行。
     *
     * @param projectId 项目 ID
     * @return 策略实体
     */
    public ProjectReleasePolicy lockOrInitProjectPolicy(long projectId, ProjectReleasePolicy defaults) {
        jdbc.update(
                "INSERT INTO project_release_policy (project_id, default_base_ref, queue_drift_policy, "
                        + "merge_strategy, require_approval_for_low_risk, ai_auto_resolve_enabled, "
                        + "max_resolve_attempts, auto_create_single_item_release, "
                        + "high_risk_path_patterns, medium_risk_path_patterns, preview_strategy) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?) "
                        + "ON CONFLICT (project_id) DO NOTHING",
                projectId,
                defaults.getDefaultBaseRef(),
                defaults.getQueueDriftPolicy().name(),
                defaults.getMergeStrategy().name(),
                defaults.isRequireApprovalForLowRisk(),
                defaults.isAiAutoResolveEnabled(),
                defaults.getMaxResolveAttempts(),
                defaults.isAutoCreateSingleItemRelease(),
                toJson(defaults.getHighRiskPathPatterns()),
                toJson(defaults.getMediumRiskPathPatterns()),
                defaults.getPreviewStrategy().name());
        return jdbc.query(
                "SELECT " + POLICY_COLUMNS + " FROM project_release_policy prp "
                        + "WHERE prp.project_id = ? FOR UPDATE",
                (rs, n) -> mapPolicy(rs),
                projectId).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("无法锁定 project_release_policy: " + projectId));
    }

    /**
     * 按乐观锁版本更新项目发布策略。
     *
     * @param policy 目标策略
     * @param expectedVersion 期望版本号
     * @return 更新影响行数（0 表示版本冲突）
     */
    public int updateProjectPolicyWithVersion(ProjectReleasePolicy policy, long expectedVersion) {
        return jdbc.update(
                "UPDATE project_release_policy SET default_base_ref = ?, queue_drift_policy = ?, "
                        + "merge_strategy = ?, require_approval_for_low_risk = ?, "
                        + "ai_auto_resolve_enabled = ?, max_resolve_attempts = ?, "
                        + "auto_create_single_item_release = ?, high_risk_path_patterns = ?::jsonb, "
                        + "medium_risk_path_patterns = ?::jsonb, preview_strategy = ?, "
                        + "version = version + 1, updated_by = ?, updated_at = now() "
                        + "WHERE project_id = ? AND version = ?",
                policy.getDefaultBaseRef(),
                policy.getQueueDriftPolicy().name(),
                policy.getMergeStrategy().name(),
                policy.isRequireApprovalForLowRisk(),
                policy.isAiAutoResolveEnabled(),
                policy.getMaxResolveAttempts(),
                policy.isAutoCreateSingleItemRelease(),
                toJson(policy.getHighRiskPathPatterns()),
                toJson(policy.getMediumRiskPathPatterns()),
                policy.getPreviewStrategy().name(),
                policy.getUpdatedBy(),
                policy.getProjectId(),
                expectedVersion);
    }

    // ------------------------------------------------------------------
    // 3. 待集成交付候选池（delivery_candidate）
    // ------------------------------------------------------------------

    /**
     * 插入或刷新工作项的交付候选快照（每个工作项一条最新快照）。
     *
     * @param c 候选实体
     * @return 持久化后的候选实体
     */
    public DeliveryCandidate upsertCandidate(DeliveryCandidate c) {
        Long id = jdbc.queryForObject(
                "INSERT INTO delivery_candidate (project_id, work_item_id, producer_type, producer_ref, "
                        + "source_branch, source_sha, changed_files, acceptance_test_commands, "
                        + "acceptance_tests_ref, requirement_spec_ref, source_updated, status, "
                        + "registered_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, now(), now()) "
                        + "ON CONFLICT (work_item_id) DO UPDATE SET "
                        + "project_id = EXCLUDED.project_id, "
                        + "producer_type = EXCLUDED.producer_type, "
                        + "producer_ref = EXCLUDED.producer_ref, "
                        + "source_branch = EXCLUDED.source_branch, "
                        + "source_sha = EXCLUDED.source_sha, "
                        + "changed_files = EXCLUDED.changed_files, "
                        + "acceptance_test_commands = EXCLUDED.acceptance_test_commands, "
                        + "acceptance_tests_ref = EXCLUDED.acceptance_tests_ref, "
                        + "requirement_spec_ref = EXCLUDED.requirement_spec_ref, "
                        + "source_updated = EXCLUDED.source_updated, "
                        + "status = EXCLUDED.status, "
                        + "registered_by = EXCLUDED.registered_by, "
                        + "updated_at = now() "
                        + "RETURNING id",
                Long.class,
                c.getProjectId(),
                c.getWorkItemId(),
                c.getProducerType().name(),
                c.getProducerRef(),
                c.getSourceBranch(),
                c.getSourceSha(),
                toJson(c.getChangedFiles() == null ? List.of() : c.getChangedFiles()),
                toJson(c.getAcceptanceTestCommands() == null ? List.of() : c.getAcceptanceTestCommands()),
                c.getAcceptanceTestsRef(),
                c.getRequirementSpecRef(),
                c.isSourceUpdated(),
                c.getStatus().name(),
                c.getRegisteredBy());
        long targetId = id == null ? c.getId() : id;
        return findCandidateById(targetId).orElse(c);
    }

    /**
     * 按 ID 查询交付候选。
     *
     * @param candidateId 候选 ID
     * @return 候选实体
     */
    public Optional<DeliveryCandidate> findCandidateById(long candidateId) {
        return jdbc.query(
                "SELECT " + CANDIDATE_COLUMNS
                        + " FROM delivery_candidate dc "
                        + "JOIN project p ON p.id = dc.project_id "
                        + "JOIN work_item wi ON wi.id = dc.work_item_id "
                        + "WHERE dc.id = ?",
                (rs, n) -> mapCandidate(rs),
                candidateId).stream().findFirst();
    }

    /**
     * 按工作项 ID 查询交付候选。
     *
     * @param workItemId 工作项 ID
     * @return 候选实体
     */
    public Optional<DeliveryCandidate> findCandidateByWorkItemId(long workItemId) {
        return jdbc.query(
                "SELECT " + CANDIDATE_COLUMNS
                        + " FROM delivery_candidate dc "
                        + "JOIN project p ON p.id = dc.project_id "
                        + "JOIN work_item wi ON wi.id = dc.work_item_id "
                        + "WHERE dc.work_item_id = ?",
                (rs, n) -> mapCandidate(rs),
                workItemId).stream().findFirst();
    }

    /**
     * 批量按工作项 ID 列表查询交付候选。
     *
     * @param projectId 项目 ID
     * @param workItemIds 工作项 ID 列表
     * @return 候选列表
     */
    public List<DeliveryCandidate> findCandidatesByWorkItemIds(long projectId, List<Long> workItemIds) {
        if (workItemIds == null || workItemIds.isEmpty()) {
            return List.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        args.add(projectId);
        for (int i = 0; i < workItemIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(workItemIds.get(i));
        }
        return jdbc.query(
                "SELECT " + CANDIDATE_COLUMNS
                        + " FROM delivery_candidate dc "
                        + "JOIN project p ON p.id = dc.project_id "
                        + "JOIN work_item wi ON wi.id = dc.work_item_id "
                        + "WHERE dc.project_id = ? AND wi.deleted_at IS NULL "
                        + "AND dc.work_item_id IN (" + placeholders + ")",
                (rs, n) -> mapCandidate(rs),
                args.toArray());
    }

    /**
     * 查询项目待集成交付候选列表。
     *
     * @param projectId 项目 ID
     * @param status 状态过滤（可空；空表示全部）
     * @param producerType 生产者过滤（可空）
     * @param iterationId 迭代过滤（可空）
     * @param keyword 关键词过滤（匹配 item_key / title / source_branch）
     * @return 候选列表
     */
    public List<DeliveryCandidate> listCandidates(long projectId, DeliveryCandidateStatus status,
            ProducerType producerType, Long iterationId, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT ")
                .append(CANDIDATE_COLUMNS)
                .append(" FROM delivery_candidate dc ")
                .append("JOIN project p ON p.id = dc.project_id ")
                .append("JOIN work_item wi ON wi.id = dc.work_item_id ")
                .append("WHERE dc.project_id = ? AND wi.deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        args.add(projectId);
        if (status != null) {
            sql.append(" AND dc.status = ?");
            args.add(status.name());
        }
        if (producerType != null) {
            sql.append(" AND dc.producer_type = ?");
            args.add(producerType.name());
        }
        if (iterationId != null) {
            sql.append(" AND wi.iteration_id = ?");
            args.add(iterationId);
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (wi.item_key ILIKE ? OR wi.title ILIKE ? OR dc.source_branch ILIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY dc.updated_at DESC, dc.id DESC");
        return jdbc.query(sql.toString(), (rs, n) -> mapCandidate(rs), args.toArray());
    }

    /**
     * 更新候选状态与源分支更新标记。
     *
     * @param workItemId 工作项 ID
     * @param status 新状态
     * @param sourceUpdated 是否存在源更新未同步
     */
    public void updateCandidateStatus(long workItemId, DeliveryCandidateStatus status,
            boolean sourceUpdated) {
        jdbc.update(
                "UPDATE delivery_candidate SET status = ?, source_updated = ?, updated_at = now() "
                        + "WHERE work_item_id = ?",
                status.name(), sourceUpdated, workItemId);
    }

    /**
     * 标记候选源分支出现更新。
     *
     * @param workItemId 工作项 ID
     * @param sourceUpdated 是否源分支更新
     */
    public void updateCandidateSourceUpdated(long workItemId, boolean sourceUpdated) {
        jdbc.update(
                "UPDATE delivery_candidate SET source_updated = ?, updated_at = now() "
                        + "WHERE work_item_id = ?",
                sourceUpdated, workItemId);
    }

    // ------------------------------------------------------------------
    // 4. 联合迭代集主表（joint_iteration）
    // ------------------------------------------------------------------

    /**
     * 已回滚发布快照中关联工作项的历史提交锚点（用于回滚后二次重发防丢代码核查）。
     */
    public record RolledBackWorkItemSnapshot(
            long snapshotId,
            long jointIterationId,
            String releaseTag,
            String releaseCommitSha,
            String rollbackCommitSha,
            String rollbackTag,
            String baseRef,
            String baseShaBeforeRelease,
            long workItemId,
            String itemKey,
            String sourceBranch,
            String sourceSha,
            String effectiveSha) {
    }

    /**
     * 事务级创建串行化锁（仅保护同项目幂等键及初始创建竞态）。
     *
     * @param projectId 项目 ID
     */
    public void lockProjectCreate(long projectId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> {
        }, "steadtrack_joint_iteration_create:" + projectId);
    }

    /**
     * 获取项目目标分支串行发布队列的事务级协调锁（与 {@code ReleaseQueueRepository} 锁键一致）。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线引用
     */
    public void lockBranchPublishQueue(long projectId, String baseRef) {
        String normalizedRef = baseRef == null || baseRef.isBlank() ? "refs/heads/main" : baseRef.trim();
        if (!normalizedRef.startsWith("refs/")) {
            normalizedRef = "refs/heads/" + normalizedRef;
        }
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> {
        }, "steadtrack_release_queue:" + projectId + ":" + normalizedRef);
    }

    /**
     * 重排指定项目目标分支的 {@code QUEUED} 队列位置，保证从 1 连续递增。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     */
    public void resequencePublishQueue(long projectId, String baseRef) {
        List<Long> queuedIds = jdbc.query(
                "SELECT id FROM joint_iteration "
                        + "WHERE project_id = ? AND base_ref = ? AND status = 'QUEUED' "
                        + "ORDER BY queue_position ASC NULLS LAST, enqueued_at ASC NULLS LAST, id ASC",
                (rs, n) -> rs.getLong("id"),
                projectId, baseRef);
        int pos = 1;
        for (Long id : queuedIds) {
            jdbc.update(
                    "UPDATE joint_iteration SET queue_position = ?, version = version + 1, "
                            + "updated_at = now() WHERE id = ?",
                    pos, id);
            pos++;
        }
    }

    /**
     * 插入新的联合迭代集记录。
     *
     * @param ji 容器实体
     * @return 持久化后的容器实体
     */
    public JointIteration insertJointIteration(JointIteration ji) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration (project_id, iteration_id, title, description, base_ref, "
                        + "status, current_revision, frozen_revision, queue_position, enqueued_at, "
                        + "release_snapshot_id, idempotency_key, version, created_by, updated_by, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, now(), now()) "
                        + "RETURNING id",
                Long.class,
                ji.getProjectId(),
                ji.getIterationId(),
                ji.getTitle(),
                ji.getDescription(),
                ji.getBaseRef(),
                ji.getStatus().name(),
                ji.getCurrentRevision(),
                ji.getFrozenRevision(),
                ji.getQueuePosition(),
                ji.getEnqueuedAt(),
                ji.getReleaseSnapshotId(),
                ji.getIdempotencyKey(),
                ji.getCreatedBy(),
                ji.getUpdatedBy());
        long targetId = id == null ? 0L : id;
        return findJointIteration(targetId).orElse(ji);
    }

    /**
     * 按 ID 查询联合迭代集。
     *
     * @param jointIterationId 联合迭代集 ID
     * @return 容器实体
     */
    public Optional<JointIteration> findJointIteration(long jointIterationId) {
        return jdbc.query(
                "SELECT " + JI_COLUMNS
                        + " FROM joint_iteration ji "
                        + "JOIN project p ON p.id = ji.project_id "
                        + "LEFT JOIN iteration it ON it.id = ji.iteration_id "
                        + "WHERE ji.id = ?",
                (rs, n) -> mapJointIteration(rs),
                jointIterationId).stream().findFirst();
    }

    /**
     * 按 ID 行锁联合迭代集（{@code FOR UPDATE OF ji}）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @return 加锁后的容器实体
     */
    public Optional<JointIteration> lockJointIteration(long jointIterationId) {
        return jdbc.query(
                "SELECT " + JI_COLUMNS
                        + " FROM joint_iteration ji "
                        + "JOIN project p ON p.id = ji.project_id "
                        + "LEFT JOIN iteration it ON it.id = ji.iteration_id "
                        + "WHERE ji.id = ? FOR UPDATE OF ji",
                (rs, n) -> mapJointIteration(rs),
                jointIterationId).stream().findFirst();
    }

    /**
     * 按项目与幂等键查找联合迭代集。
     *
     * @param projectId 项目 ID
     * @param idempotencyKey 幂等键
     * @return 容器实体
     */
    public Optional<JointIteration> findByIdempotencyKey(long projectId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT " + JI_COLUMNS
                        + " FROM joint_iteration ji "
                        + "JOIN project p ON p.id = ji.project_id "
                        + "LEFT JOIN iteration it ON it.id = ji.iteration_id "
                        + "WHERE ji.project_id = ? AND ji.idempotency_key = ? "
                        + "ORDER BY ji.id DESC LIMIT 1",
                (rs, n) -> mapJointIteration(rs),
                projectId, idempotencyKey.trim()).stream().findFirst();
    }

    /**
     * 更新联合迭代集状态与版本指针。
     *
     * @param ji 容器实体
     * @return 更新后的容器实体
     */
    public JointIteration updateJointIteration(JointIteration ji) {
        jdbc.update(
                "UPDATE joint_iteration SET title = ?, description = ?, base_ref = ?, status = ?, "
                        + "current_revision = ?, frozen_revision = ?, queue_position = ?, "
                        + "enqueued_at = ?, release_snapshot_id = ?, version = version + 1, "
                        + "updated_by = ?, updated_at = now(), published_at = ?, "
                        + "rolled_back_at = ?, canceled_at = ? "
                        + "WHERE id = ?",
                ji.getTitle(),
                ji.getDescription(),
                ji.getBaseRef(),
                ji.getStatus().name(),
                ji.getCurrentRevision(),
                ji.getFrozenRevision(),
                ji.getQueuePosition(),
                ji.getEnqueuedAt(),
                ji.getReleaseSnapshotId(),
                ji.getUpdatedBy(),
                ji.getPublishedAt(),
                ji.getRolledBackAt(),
                ji.getCanceledAt(),
                ji.getId());
        return findJointIteration(ji.getId()).orElse(ji);
    }

    /**
     * 分页查询项目联合迭代集列表。
     *
     * @param projectId 项目 ID
     * @param statuses 状态集合（为空表示不限制）
     * @param baseRef 目标基线（可空）
     * @param iterationId 关联迭代 ID（可空）
     * @param keyword 关键词（匹配标题或编号）
     * @param limit 页大小
     * @param offset 偏移量
     * @return 联合迭代集列表
     */
    public List<JointIteration> listJointIterations(long projectId, List<JointIterationStatus> statuses,
            String baseRef, Long iterationId, String keyword, int limit, int offset) {
        List<Object> args = new ArrayList<>();
        String where = buildJointIterationWhere(projectId, statuses, baseRef, iterationId, keyword, args);
        args.add(limit);
        args.add(offset);
        return jdbc.query(
                "SELECT " + JI_COLUMNS
                        + " FROM joint_iteration ji "
                        + "JOIN project p ON p.id = ji.project_id "
                        + "LEFT JOIN iteration it ON it.id = ji.iteration_id "
                        + where + " ORDER BY ji.updated_at DESC, ji.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapJointIteration(rs),
                args.toArray());
    }

    /**
     * 统计符合条件的联合迭代集总数。
     *
     * @param projectId 项目 ID
     * @param statuses 状态集合
     * @param baseRef 目标基线
     * @param iterationId 关联迭代 ID
     * @param keyword 关键词
     * @return 总记录数
     */
    public long countJointIterations(long projectId, List<JointIterationStatus> statuses,
            String baseRef, Long iterationId, String keyword) {
        List<Object> args = new ArrayList<>();
        String where = buildJointIterationWhere(projectId, statuses, baseRef, iterationId, keyword, args);
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration ji " + where,
                Long.class,
                args.toArray());
        return count == null ? 0L : count;
    }

    private String buildJointIterationWhere(long projectId, List<JointIterationStatus> statuses,
            String baseRef, Long iterationId, String keyword, List<Object> args) {
        StringBuilder where = new StringBuilder("WHERE ji.project_id = ?");
        args.add(projectId);
        if (statuses != null && !statuses.isEmpty()) {
            where.append(" AND ji.status IN (");
            for (int i = 0; i < statuses.size(); i++) {
                if (i > 0) {
                    where.append(", ");
                }
                where.append("?");
                args.add(statuses.get(i).name());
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
        if (keyword != null && !keyword.isBlank()) {
            String trimmed = keyword.trim();
            where.append(" AND (ji.title ILIKE ? OR ('JI-' || ji.id) ILIKE ?)");
            String like = "%" + trimmed + "%";
            args.add(like);
            args.add(like);
        }
        return where.toString();
    }

    // ------------------------------------------------------------------
    // 5. 不可变清单版本（joint_iteration_revision）
    // ------------------------------------------------------------------

    /**
     * 插入新的清单版本快照。
     *
     * @param rev 清单版本实体
     * @return 持久化后的清单版本实体
     */
    public ManifestRevision insertRevision(ManifestRevision rev) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration_revision (joint_iteration_id, revision, status, base_ref, "
                        + "base_sha, manifest_json, manifest_hash, integration_branch, "
                        + "integration_head_sha, verified_tree_sha, mr_iid, mr_url, rule_risk_level, "
                        + "suggested_risk_level, inherited_baseline_risk_level, risk_level, "
                        + "requires_human_approval, precheck_report, "
                        + "validation_report, artifact_ref, preview_url, approved_by, approved_at, "
                        + "approval_note, failure_reason, superseded_by_revision, created_by, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                        + "?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, now(), now()) RETURNING id",
                Long.class,
                rev.getJointIterationId(),
                rev.getRevision(),
                rev.getStatus().name(),
                rev.getBaseRef(),
                rev.getBaseSha(),
                toJson(rev.getManifestJson() == null ? Map.of() : rev.getManifestJson()),
                rev.getManifestHash(),
                rev.getIntegrationBranch(),
                rev.getIntegrationHeadSha(),
                rev.getVerifiedTreeSha(),
                rev.getMrIid(),
                rev.getMrUrl(),
                rev.getRuleRiskLevel().name(),
                rev.getSuggestedRiskLevel() == null ? null : rev.getSuggestedRiskLevel().name(),
                rev.getInheritedBaselineRiskLevel() == null
                        ? null : rev.getInheritedBaselineRiskLevel().name(),
                rev.getRiskLevel().name(),
                rev.isRequiresHumanApproval(),
                toJson(rev.getPrecheckReport() == null ? Map.of() : rev.getPrecheckReport()),
                toJson(rev.getValidationReport() == null ? Map.of() : rev.getValidationReport()),
                rev.getArtifactRef(),
                rev.getPreviewUrl(),
                rev.getApprovedBy(),
                rev.getApprovedAt(),
                rev.getApprovalNote(),
                rev.getFailureReason(),
                rev.getSupersededByRevision(),
                rev.getCreatedBy());
        long targetId = id == null ? 0L : id;
        return findRevisionById(targetId).orElse(rev);
    }

    /**
     * 批量按联合迭代集 ID 列表查询各自的当前清单版本（消除列表查询 N+1）。
     *
     * @param jointIterationIds 联合迭代集 ID 列表
     * @return 联合迭代集 ID -> 当前清单版本映射
     */
    public Map<Long, ManifestRevision> findCurrentRevisionsByJointIterationIds(
            List<Long> jointIterationIds) {
        if (jointIterationIds == null || jointIterationIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < jointIterationIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(jointIterationIds.get(i));
        }
        List<ManifestRevision> rows = jdbc.query(
                "SELECT " + REVISION_COLUMNS + " FROM joint_iteration_revision r "
                        + "JOIN joint_iteration ji ON ji.id = r.joint_iteration_id "
                        + "AND ji.current_revision = r.revision "
                        + "WHERE ji.id IN (" + placeholders + ")",
                (rs, n) -> mapRevision(rs),
                args.toArray());
        Map<Long, ManifestRevision> map = new LinkedHashMap<>();
        for (ManifestRevision r : rows) {
            map.put(r.getJointIterationId(), r);
        }
        return map;
    }

    /**
     * 按主键查询清单版本。
     *
     * @param revisionId 版本主键 ID
     * @return 版本实体
     */
    public Optional<ManifestRevision> findRevisionById(long revisionId) {
        return jdbc.query(
                "SELECT " + REVISION_COLUMNS + " FROM joint_iteration_revision r WHERE r.id = ?",
                (rs, n) -> mapRevision(rs),
                revisionId).stream().findFirst();
    }

    /**
     * 按主键行锁清单版本（{@code FOR UPDATE}）。
     *
     * @param revisionId 版本主键 ID
     * @return 加锁后的版本实体
     */
    public Optional<ManifestRevision> lockRevisionById(long revisionId) {
        return jdbc.query(
                "SELECT " + REVISION_COLUMNS
                        + " FROM joint_iteration_revision r WHERE r.id = ? FOR UPDATE",
                (rs, n) -> mapRevision(rs),
                revisionId).stream().findFirst();
    }

    /**
     * 按联合迭代集 ID + 版本号查询清单版本。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param revision 版本号
     * @return 版本实体
     */
    public Optional<ManifestRevision> findRevision(long jointIterationId, int revision) {
        return jdbc.query(
                "SELECT " + REVISION_COLUMNS
                        + " FROM joint_iteration_revision r "
                        + "WHERE r.joint_iteration_id = ? AND r.revision = ?",
                (rs, n) -> mapRevision(rs),
                jointIterationId, revision).stream().findFirst();
    }

    /**
     * 按联合迭代集 ID + 版本号行锁清单版本（{@code FOR UPDATE}）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param revision 版本号
     * @return 加锁后的版本实体
     */
    public Optional<ManifestRevision> lockRevision(long jointIterationId, int revision) {
        return jdbc.query(
                "SELECT " + REVISION_COLUMNS
                        + " FROM joint_iteration_revision r "
                        + "WHERE r.joint_iteration_id = ? AND r.revision = ? FOR UPDATE",
                (rs, n) -> mapRevision(rs),
                jointIterationId, revision).stream().findFirst();
    }

    /**
     * 查询某联合迭代集的全部清单版本（按版本号降序，供版本切换器使用）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @return 版本列表
     */
    public List<ManifestRevision> listRevisions(long jointIterationId) {
        return jdbc.query(
                "SELECT " + REVISION_COLUMNS
                        + " FROM joint_iteration_revision r "
                        + "WHERE r.joint_iteration_id = ? ORDER BY r.revision DESC",
                (rs, n) -> mapRevision(rs),
                jointIterationId);
    }

    /**
     * 更新清单版本状态、风险、预检/验证报告或 MR 信息。
     *
     * @param rev 版本实体
     * @return 更新后的版本实体
     */
    public ManifestRevision updateRevision(ManifestRevision rev) {
        jdbc.update(
                "UPDATE joint_iteration_revision SET status = ?, integration_branch = ?, "
                        + "integration_head_sha = ?, verified_tree_sha = ?, mr_iid = ?, mr_url = ?, "
                        + "rule_risk_level = ?, suggested_risk_level = ?, "
                        + "inherited_baseline_risk_level = ?, risk_level = ?, "
                        + "requires_human_approval = ?, precheck_report = ?::jsonb, "
                        + "validation_report = ?::jsonb, artifact_ref = ?, preview_url = ?, "
                        + "approved_by = ?, approved_at = ?, approval_note = ?, failure_reason = ?, "
                        + "superseded_by_revision = ?, updated_at = now() "
                        + "WHERE id = ?",
                rev.getStatus().name(),
                rev.getIntegrationBranch(),
                rev.getIntegrationHeadSha(),
                rev.getVerifiedTreeSha(),
                rev.getMrIid(),
                rev.getMrUrl(),
                rev.getRuleRiskLevel().name(),
                rev.getSuggestedRiskLevel() == null ? null : rev.getSuggestedRiskLevel().name(),
                rev.getInheritedBaselineRiskLevel() == null
                        ? null : rev.getInheritedBaselineRiskLevel().name(),
                rev.getRiskLevel().name(),
                rev.isRequiresHumanApproval(),
                toJson(rev.getPrecheckReport() == null ? Map.of() : rev.getPrecheckReport()),
                toJson(rev.getValidationReport() == null ? Map.of() : rev.getValidationReport()),
                rev.getArtifactRef(),
                rev.getPreviewUrl(),
                rev.getApprovedBy(),
                rev.getApprovedAt(),
                rev.getApprovalNote(),
                rev.getFailureReason(),
                rev.getSupersededByRevision(),
                rev.getId());
        return findRevisionById(rev.getId()).orElse(rev);
    }

    // ------------------------------------------------------------------
    // 6. 联合迭代集扁平成员（joint_iteration_member）
    // ------------------------------------------------------------------

    /**
     * 插入清单成员行。
     *
     * @param m 成员实体
     * @return 持久化后的成员实体
     */
    public JointIterationMember insertMember(JointIterationMember m) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration_member (joint_iteration_id, revision_id, work_item_id, "
                        + "item_key, producer_type, producer_ref, merge_order, source_branch, "
                        + "source_sha, effective_sha, latest_source_sha, source_updated, "
                        + "resolution_id, resolution_branch, resolved_against_hash, member_status, "
                        + "conflict_files, changed_files, acceptance_test_commands, is_active, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                        + "?::jsonb, ?::jsonb, ?::jsonb, ?, now(), now()) RETURNING id",
                Long.class,
                m.getJointIterationId(),
                m.getRevisionId(),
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
        long targetId = id == null ? 0L : id;
        m.setId(targetId);
        return findMemberById(targetId).orElse(m);
    }

    /**
     * 按 ID 查询成员行。
     *
     * @param memberId 成员 ID
     * @return 成员实体
     */
    public Optional<JointIterationMember> findMemberById(long memberId) {
        return jdbc.query(
                "SELECT " + MEMBER_COLUMNS + " FROM joint_iteration_member m "
                        + "JOIN work_item wi ON wi.id = m.work_item_id "
                        + "LEFT JOIN joint_iteration_conflict_resolution cr ON cr.id = m.resolution_id "
                        + "WHERE m.id = ?",
                (rs, n) -> mapMember(rs),
                memberId).stream().findFirst();
    }

    /**
     * 查询指定清单版本的全部有序成员。
     *
     * @param revisionId 清单版本 ID
     * @return 按 {@code merge_order} 升序排列的成员列表
     */
    public List<JointIterationMember> listMembersByRevision(long revisionId) {
        return jdbc.query(
                "SELECT " + MEMBER_COLUMNS + " FROM joint_iteration_member m "
                        + "JOIN work_item wi ON wi.id = m.work_item_id "
                        + "LEFT JOIN joint_iteration_conflict_resolution cr ON cr.id = m.resolution_id "
                        + "WHERE m.revision_id = ? ORDER BY m.merge_order ASC, m.id ASC",
                (rs, n) -> mapMember(rs),
                revisionId);
    }

    /**
     * 批量按清单版本 ID 列表查询有序成员（消除列表查询 N+1）。
     *
     * @param revisionIds 清单版本 ID 列表
     * @return 清单版本 ID -> 有序成员列表映射
     */
    public Map<Long, List<JointIterationMember>> listMembersByRevisionIds(List<Long> revisionIds) {
        if (revisionIds == null || revisionIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < revisionIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(revisionIds.get(i));
        }
        List<JointIterationMember> rows = jdbc.query(
                "SELECT " + MEMBER_COLUMNS + " FROM joint_iteration_member m "
                        + "JOIN work_item wi ON wi.id = m.work_item_id "
                        + "LEFT JOIN joint_iteration_conflict_resolution cr ON cr.id = m.resolution_id "
                        + "WHERE m.revision_id IN (" + placeholders + ") "
                        + "ORDER BY m.revision_id ASC, m.merge_order ASC, m.id ASC",
                (rs, n) -> mapMember(rs),
                args.toArray());
        Map<Long, List<JointIterationMember>> grouped = new LinkedHashMap<>();
        for (JointIterationMember m : rows) {
            grouped.computeIfAbsent(m.getRevisionId(), k -> new ArrayList<>()).add(m);
        }
        return grouped;
    }

    /**
     * 按 {@code merge_order} 升序锁定指定清单版本的全部成员行。
     *
     * @param revisionId 清单版本 ID
     * @return 加锁后的成员列表
     */
    public List<JointIterationMember> lockMembersByRevision(long revisionId) {
        return jdbc.query(
                "SELECT " + MEMBER_COLUMNS + " FROM joint_iteration_member m "
                        + "JOIN work_item wi ON wi.id = m.work_item_id "
                        + "LEFT JOIN joint_iteration_conflict_resolution cr ON cr.id = m.resolution_id "
                        + "WHERE m.revision_id = ? ORDER BY m.merge_order ASC, m.id ASC FOR UPDATE OF m",
                (rs, n) -> mapMember(rs),
                revisionId);
    }

    /**
     * 查询工作项当前持有的活跃成员行（依据 {@code uk_ji_member_active_work_item} 局部唯一索引）。
     *
     * @param workItemId 工作项 ID
     * @return 活跃成员实体
     */
    public Optional<JointIterationMember> findActiveMemberByWorkItemId(long workItemId) {
        return jdbc.query(
                "SELECT " + MEMBER_COLUMNS + " FROM joint_iteration_member m "
                        + "JOIN work_item wi ON wi.id = m.work_item_id "
                        + "LEFT JOIN joint_iteration_conflict_resolution cr ON cr.id = m.resolution_id "
                        + "WHERE m.work_item_id = ? AND m.is_active = true "
                        + "ORDER BY m.id DESC LIMIT 1",
                (rs, n) -> mapMember(rs),
                workItemId).stream().findFirst();
    }

    /**
     * 批量查询给定工作项列表中已被活跃联合迭代集占用的工作项及所属集合 ID。
     *
     * @param workItemIds 工作项 ID 列表
     * @return 工作项 ID -> 活跃联合迭代集 ID 映射
     */
    public Map<Long, Long> findActiveOwnershipByWorkItemIds(List<Long> workItemIds) {
        if (workItemIds == null || workItemIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < workItemIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(workItemIds.get(i));
        }
        Map<Long, Long> ownership = new LinkedHashMap<>();
        jdbc.query(
                "SELECT work_item_id, joint_iteration_id FROM joint_iteration_member "
                        + "WHERE is_active = true AND work_item_id IN (" + placeholders + ")",
                rs -> {
                    ownership.put(rs.getLong("work_item_id"), rs.getLong("joint_iteration_id"));
                },
                args.toArray());
        return ownership;
    }

    /**
     * 停用指定版本的所有活跃成员（生成新版本或集合取消时释放排他索引占位）。
     *
     * @param revisionId 清单版本 ID
     * @return 更新行数
     */
    public int deactivateMembersByRevision(long revisionId) {
        return jdbc.update(
                "UPDATE joint_iteration_member SET is_active = false, updated_at = now() "
                        + "WHERE revision_id = ? AND is_active = true",
                revisionId);
    }

    /**
     * 停用某联合迭代集的全部活跃成员（兜底释放）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @return 更新行数
     */
    public int deactivateAllMembersByJointIteration(long jointIterationId) {
        return jdbc.update(
                "UPDATE joint_iteration_member SET is_active = false, updated_at = now() "
                        + "WHERE joint_iteration_id = ? AND is_active = true",
                jointIterationId);
    }

    /**
     * 更新成员状态与解决关联信息。
     *
     * @param m 成员实体
     */
    public void updateMember(JointIterationMember m) {
        jdbc.update(
                "UPDATE joint_iteration_member SET effective_sha = ?, latest_source_sha = ?, "
                        + "source_updated = ?, resolution_id = ?, resolution_branch = ?, "
                        + "resolved_against_hash = ?, member_status = ?, "
                        + "conflict_files = ?::jsonb, is_active = ?, updated_at = now() "
                        + "WHERE id = ?",
                m.getEffectiveSha(),
                m.getLatestSourceSha(),
                m.isSourceUpdated(),
                m.getResolutionId(),
                m.getResolutionBranch(),
                m.getResolvedAgainstHash(),
                m.getMemberStatus().name(),
                toJson(m.getConflictFiles() == null ? List.of() : m.getConflictFiles()),
                m.isActive(),
                m.getId());
    }

    // ------------------------------------------------------------------
    // 7. 冲突解决与高风险审批（joint_iteration_conflict_resolution）
    // ------------------------------------------------------------------

    /**
     * 插入冲突解决记录。
     *
     * @param cr 冲突解决实体
     * @return 持久化后的实体
     */
    public ConflictResolution insertConflictResolution(ConflictResolution cr) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration_conflict_resolution (resolution_key, joint_iteration_id, "
                        + "revision_id, revision, member_id, member_work_item_id, "
                        + "conflict_with_item_ids, resolution_branch, base_sha, source_sha, "
                        + "resolved_commit_sha, resolved_against_hash, conflict_files, resolver_type, "
                        + "resolver_run_ref, decision_summary, impact_analysis, test_results, "
                        + "rule_risk_level, ai_suggested_risk_level, final_risk_level, "
                        + "approval_status, approved_by, approved_at, approval_note, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, "
                        + "?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, now(), now()) RETURNING id",
                Long.class,
                cr.getResolutionKey(),
                cr.getJointIterationId(),
                cr.getRevisionId(),
                cr.getRevision(),
                cr.getMemberId(),
                cr.getMemberWorkItemId(),
                toJson(cr.getConflictWithItemIds() == null ? List.of() : cr.getConflictWithItemIds()),
                cr.getResolutionBranch(),
                cr.getBaseSha(),
                cr.getSourceSha(),
                cr.getResolvedCommitSha(),
                cr.getResolvedAgainstHash(),
                toJson(cr.getConflictFiles() == null ? List.of() : cr.getConflictFiles()),
                cr.getResolverType().name(),
                cr.getResolverRunRef(),
                cr.getDecisionSummary(),
                toJson(cr.getImpactAnalysis() == null ? Map.of() : cr.getImpactAnalysis()),
                toJson(cr.getTestResults() == null ? Map.of() : cr.getTestResults()),
                cr.getRuleRiskLevel().name(),
                cr.getAiSuggestedRiskLevel() == null ? null : cr.getAiSuggestedRiskLevel().name(),
                cr.getFinalRiskLevel().name(),
                cr.getApprovalStatus().name(),
                cr.getApprovedBy(),
                cr.getApprovedAt(),
                cr.getApprovalNote());
        long targetId = id == null ? 0L : id;
        return findConflictResolutionById(targetId).orElse(cr);
    }

    /**
     * 按主键查询冲突解决记录。
     *
     * @param id 主键
     * @return 冲突解决实体
     */
    public Optional<ConflictResolution> findConflictResolutionById(long id) {
        return jdbc.query(
                "SELECT " + RESOLUTION_COLUMNS
                        + " FROM joint_iteration_conflict_resolution cr "
                        + "JOIN work_item wi ON wi.id = cr.member_work_item_id "
                        + "WHERE cr.id = ?",
                (rs, n) -> mapConflictResolution(rs),
                id).stream().findFirst();
    }

    /**
     * 按主键行锁冲突解决记录。
     *
     * @param id 主键
     * @return 加锁后的冲突解决实体
     */
    public Optional<ConflictResolution> lockConflictResolutionById(long id) {
        return jdbc.query(
                "SELECT " + RESOLUTION_COLUMNS
                        + " FROM joint_iteration_conflict_resolution cr "
                        + "JOIN work_item wi ON wi.id = cr.member_work_item_id "
                        + "WHERE cr.id = ? FOR UPDATE OF cr",
                (rs, n) -> mapConflictResolution(rs),
                id).stream().findFirst();
    }

    /**
     * 按业务键 {@code resolution_key} 查询冲突解决记录。
     *
     * @param resolutionKey 业务唯一键
     * @return 冲突解决实体
     */
    public Optional<ConflictResolution> findConflictResolutionByKey(String resolutionKey) {
        if (resolutionKey == null || resolutionKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT " + RESOLUTION_COLUMNS
                        + " FROM joint_iteration_conflict_resolution cr "
                        + "JOIN work_item wi ON wi.id = cr.member_work_item_id "
                        + "WHERE cr.resolution_key = ?",
                (rs, n) -> mapConflictResolution(rs),
                resolutionKey.trim()).stream().findFirst();
    }

    /**
     * 查询某清单版本关联的冲突解决记录（含本版本生成及成员引用的历史有效记录）。
     *
     * @param revisionId 清单版本 ID
     * @return 冲突解决记录列表
     */
    public List<ConflictResolution> listConflictResolutionsForRevision(long revisionId) {
        return jdbc.query(
                "SELECT DISTINCT " + RESOLUTION_COLUMNS
                        + " FROM joint_iteration_conflict_resolution cr "
                        + "JOIN work_item wi ON wi.id = cr.member_work_item_id "
                        + "WHERE cr.revision_id = ? "
                        + "   OR cr.id IN (SELECT jim.resolution_id FROM joint_iteration_member jim "
                        + "                WHERE jim.revision_id = ? AND jim.resolution_id IS NOT NULL) "
                        + "ORDER BY cr.id ASC",
                (rs, n) -> mapConflictResolution(rs),
                revisionId, revisionId);
    }

    /**
     * 按 ID 列表批量查询冲突解决记录。
     *
     * @param ids 解决记录 ID 列表
     * @return 冲突解决记录列表
     */
    public List<ConflictResolution> findConflictResolutionsByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(ids.get(i));
        }
        return jdbc.query(
                "SELECT " + RESOLUTION_COLUMNS
                        + " FROM joint_iteration_conflict_resolution cr "
                        + "JOIN work_item wi ON wi.id = cr.member_work_item_id "
                        + "WHERE cr.id IN (" + placeholders + ") ORDER BY cr.id ASC",
                (rs, n) -> mapConflictResolution(rs),
                args.toArray());
    }

    /**
     * 统计同一联合迭代集针对某工作项的已有解决记录数量（用于生成唯一 {@code resolutionKey} 及重试上限校验）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param revision 版本号
     * @param memberWorkItemId 成员工作项 ID
     * @return 记录数
     */
    public int countResolutionsForMemberInRevision(long jointIterationId, int revision,
            long memberWorkItemId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration_conflict_resolution "
                        + "WHERE joint_iteration_id = ? AND revision = ? AND member_work_item_id = ?",
                Integer.class,
                jointIterationId, revision, memberWorkItemId);
        return count == null ? 0 : count;
    }

    /**
     * 统计某联合迭代集当前未失效的冲突解决尝试总次数。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param memberWorkItemId 成员工作项 ID
     * @return 尝试次数
     */
    public int countActiveResolutionAttempts(long jointIterationId, long memberWorkItemId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM joint_iteration_conflict_resolution "
                        + "WHERE joint_iteration_id = ? AND member_work_item_id = ? "
                        + "AND approval_status <> 'INVALIDATED'",
                Integer.class,
                jointIterationId, memberWorkItemId);
        return count == null ? 0 : count;
    }

    /**
     * 更新冲突解决记录。
     *
     * @param cr 冲突解决实体
     * @return 更新后的实体
     */
    public ConflictResolution updateConflictResolution(ConflictResolution cr) {
        jdbc.update(
                "UPDATE joint_iteration_conflict_resolution SET resolved_commit_sha = ?, "
                        + "resolver_run_ref = ?, decision_summary = ?, impact_analysis = ?::jsonb, "
                        + "test_results = ?::jsonb, rule_risk_level = ?, ai_suggested_risk_level = ?, "
                        + "final_risk_level = ?, approval_status = ?, approved_by = ?, "
                        + "approved_at = ?, approval_note = ?, updated_at = now() "
                        + "WHERE id = ?",
                cr.getResolvedCommitSha(),
                cr.getResolverRunRef(),
                cr.getDecisionSummary(),
                toJson(cr.getImpactAnalysis() == null ? Map.of() : cr.getImpactAnalysis()),
                toJson(cr.getTestResults() == null ? Map.of() : cr.getTestResults()),
                cr.getRuleRiskLevel().name(),
                cr.getAiSuggestedRiskLevel() == null ? null : cr.getAiSuggestedRiskLevel().name(),
                cr.getFinalRiskLevel().name(),
                cr.getApprovalStatus().name(),
                cr.getApprovedBy(),
                cr.getApprovedAt(),
                cr.getApprovalNote(),
                cr.getId());
        return findConflictResolutionById(cr.getId()).orElse(cr);
    }

    /**
     * 将被依赖失效engine作废的冲突解决记录批量标记为 {@code INVALIDATED}。
     *
     * @param resolutionIds 作废解决记录 ID 列表
     */
    public void invalidateConflictResolutions(List<Long> resolutionIds) {
        if (resolutionIds == null || resolutionIds.isEmpty()) {
            return;
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < resolutionIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(resolutionIds.get(i));
        }
        jdbc.update(
                "UPDATE joint_iteration_conflict_resolution "
                        + "SET approval_status = 'INVALIDATED', updated_at = now() "
                        + "WHERE id IN (" + placeholders + ") AND approval_status <> 'INVALIDATED'",
                args.toArray());
    }

    /**
     * 将联合迭代集中指定工作项对应的全部未作废冲突解决记录批量置为 {@code INVALIDATED}
     * （用于 {@code SYNC_SOURCE}、{@code REMOVE}、{@code REPLACE} 后彻底阻断旧解决记录再被审批）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param workItemIds 目标工作项 ID 列表
     */
    public void invalidateActiveResolutionsForWorkItems(long jointIterationId,
            List<Long> workItemIds) {
        if (workItemIds == null || workItemIds.isEmpty()) {
            return;
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        args.add(jointIterationId);
        for (int i = 0; i < workItemIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(workItemIds.get(i));
        }
        jdbc.update(
                "UPDATE joint_iteration_conflict_resolution "
                        + "SET approval_status = 'INVALIDATED', updated_at = now() "
                        + "WHERE joint_iteration_id = ? "
                        + "AND member_work_item_id IN (" + placeholders + ") "
                        + "AND approval_status <> 'INVALIDATED'",
                args.toArray());
    }

    /**
     * 将被取代版本中未被新版本继承保留的冲突解决记录置为 {@code INVALIDATED}。
     *
     * @param revisionId 被取代的清单版本 ID
     * @param retainedResolutionIds 新版本仍继续引用的解决记录 ID 列表（可空）
     */
    public void invalidateUnretainedResolutionsInRevision(long revisionId,
            List<Long> retainedResolutionIds) {
        if (retainedResolutionIds == null || retainedResolutionIds.isEmpty()) {
            jdbc.update(
                    "UPDATE joint_iteration_conflict_resolution "
                            + "SET approval_status = 'INVALIDATED', updated_at = now() "
                            + "WHERE revision_id = ? AND approval_status <> 'INVALIDATED'",
                    revisionId);
            return;
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        args.add(revisionId);
        for (int i = 0; i < retainedResolutionIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(retainedResolutionIds.get(i));
        }
        jdbc.update(
                "UPDATE joint_iteration_conflict_resolution "
                        + "SET approval_status = 'INVALIDATED', updated_at = now() "
                        + "WHERE revision_id = ? "
                        + "AND id NOT IN (" + placeholders + ") "
                        + "AND approval_status <> 'INVALIDATED'",
                args.toArray());
    }

    // ------------------------------------------------------------------
    // 8. 发布快照只读查询（joint_iteration_release_snapshot）
    // ------------------------------------------------------------------

    /**
     * 查询指定工作项最近关联的已回滚发布快照及当时成员提交信息（用于防丢代码拦截）。
     *
     * @param workItemId 工作项 ID
     * @return 已回滚快照锚点
     */
    public Optional<RolledBackWorkItemSnapshot> findLatestRolledBackSnapshotForWorkItem(
            long workItemId) {
        return jdbc.query(
                "SELECT s.id AS snapshot_id, s.joint_iteration_id, s.release_tag, "
                        + "s.release_commit_sha, s.rollback_commit_sha, s.rollback_tag, "
                        + "s.base_ref, s.base_sha_before_release, m.work_item_id, m.item_key, "
                        + "m.source_branch, m.source_sha, m.effective_sha "
                        + "FROM joint_iteration_release_snapshot s "
                        + "JOIN joint_iteration_member m ON m.revision_id = s.revision_id "
                        + "WHERE m.work_item_id = ? AND s.rolled_back = true "
                        + "ORDER BY s.rolled_back_at DESC NULLS LAST, s.id DESC LIMIT 1",
                (rs, n) -> mapRolledBackSnapshot(rs),
                workItemId).stream().findFirst();
    }

    /**
     * 批量查询多个工作项最近关联的已回滚发布快照锚点。
     *
     * @param workItemIds 工作项 ID 列表
     * @return 工作项 ID -> 最近已回滚快照锚点映射
     */
    public Map<Long, RolledBackWorkItemSnapshot> findLatestRolledBackSnapshotsForWorkItems(
            List<Long> workItemIds) {
        if (workItemIds == null || workItemIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < workItemIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(workItemIds.get(i));
        }
        List<RolledBackWorkItemSnapshot> rows = jdbc.query(
                "SELECT DISTINCT ON (m.work_item_id) "
                        + "s.id AS snapshot_id, s.joint_iteration_id, s.release_tag, "
                        + "s.release_commit_sha, s.rollback_commit_sha, s.rollback_tag, "
                        + "s.base_ref, s.base_sha_before_release, m.work_item_id, m.item_key, "
                        + "m.source_branch, m.source_sha, m.effective_sha "
                        + "FROM joint_iteration_release_snapshot s "
                        + "JOIN joint_iteration_member m ON m.revision_id = s.revision_id "
                        + "WHERE m.work_item_id IN (" + placeholders + ") AND s.rolled_back = true "
                        + "ORDER BY m.work_item_id, s.rolled_back_at DESC NULLS LAST, s.id DESC",
                (rs, n) -> mapRolledBackSnapshot(rs),
                args.toArray());
        Map<Long, RolledBackWorkItemSnapshot> map = new LinkedHashMap<>();
        for (RolledBackWorkItemSnapshot row : rows) {
            map.put(row.workItemId(), row);
        }
        return map;
    }

    /**
     * 批量按联合迭代集 ID 列表查询发布快照（消除列表查询 N+1）。
     *
     * @param jointIterationIds 联合迭代集 ID 列表
     * @return 联合迭代集 ID -> 发布快照映射
     */
    public Map<Long, ReleaseSnapshot> findReleaseSnapshotsByJointIterationIds(
            List<Long> jointIterationIds) {
        if (jointIterationIds == null || jointIterationIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < jointIterationIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
            args.add(jointIterationIds.get(i));
        }
        List<ReleaseSnapshot> rows = jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS
                        + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id "
                        + "WHERE s.joint_iteration_id IN (" + placeholders + ")",
                (rs, n) -> mapReleaseSnapshot(rs),
                args.toArray());
        Map<Long, ReleaseSnapshot> map = new LinkedHashMap<>();
        for (ReleaseSnapshot s : rows) {
            map.put(s.getJointIterationId(), s);
        }
        return map;
    }

    /**
     * 按联合迭代集 ID 查询发布快照。
     *
     * @param jointIterationId 联合迭代集 ID
     * @return 发布快照
     */
    public Optional<ReleaseSnapshot> findReleaseSnapshotByJointIterationId(long jointIterationId) {
        Optional<ReleaseSnapshot> opt = jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS
                        + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id "
                        + "WHERE s.joint_iteration_id = ?",
                (rs, n) -> mapReleaseSnapshot(rs),
                jointIterationId).stream().findFirst();
        opt.ifPresent(s -> s.setWorkItemIds(listMemberWorkItemIds(s.getRevisionId())));
        return opt;
    }

    /**
     * 查询某工作项最近一次已发布的快照记录（用于工作项详情页「交付与发布」摘要）。
     *
     * @param workItemId 工作项 ID
     * @return 最近发布快照
     */
    public Optional<ReleaseSnapshot> findLatestPublishedSnapshotForWorkItem(long workItemId) {
        return jdbc.query(
                "SELECT " + SNAPSHOT_COLUMNS
                        + " FROM joint_iteration_release_snapshot s "
                        + "JOIN project p ON p.id = s.project_id "
                        + "JOIN joint_iteration_member m ON m.revision_id = s.revision_id "
                        + "WHERE m.work_item_id = ? "
                        + "ORDER BY s.published_at DESC, s.id DESC LIMIT 1",
                (rs, n) -> mapReleaseSnapshot(rs),
                workItemId).stream().findFirst();
    }

    private List<Long> listMemberWorkItemIds(long revisionId) {
        return jdbc.query(
                "SELECT work_item_id FROM joint_iteration_member "
                        + "WHERE revision_id = ? ORDER BY merge_order ASC, id ASC",
                (rs, n) -> rs.getLong("work_item_id"),
                revisionId);
    }

    // ------------------------------------------------------------------
    // 9. 执行器运行队列表（joint_iteration_run）
    // ------------------------------------------------------------------

    /**
     * 向 {@code joint_iteration_run} 插入一条原子执行器作业。
     *
     * @param run 运行实体
     * @return 持久化后的运行实体
     */
    public ReleaseRun insertRun(ReleaseRun run) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration_run (joint_iteration_id, revision_id, revision, project_id, "
                        + "run_type, status, attempt, payload, result, error_code, error_message, "
                        + "idempotency_key, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, now(), now()) "
                        + "RETURNING id",
                Long.class,
                run.getJointIterationId(),
                run.getRevisionId(),
                run.getRevision(),
                run.getProjectId(),
                run.getRunType().name(),
                (run.getStatus() == null ? ReleaseRunStatus.QUEUED : run.getStatus()).name(),
                Math.max(1, run.getAttempt()),
                toJson(run.getPayload() == null ? Map.of() : run.getPayload()),
                toJson(run.getResult() == null ? Map.of() : run.getResult()),
                run.getErrorCode(),
                run.getErrorMessage(),
                run.getIdempotencyKey(),
                run.getCreatedBy());
        long targetId = id == null ? 0L : id;
        return findRunById(targetId).orElse(run);
    }

    /**
     * 按主键查询运行记录。
     *
     * @param runId 运行 ID
     * @return 运行实体
     */
    public Optional<ReleaseRun> findRunById(long runId) {
        return jdbc.query(
                "SELECT " + RUN_COLUMNS + " FROM joint_iteration_run r WHERE r.id = ?",
                (rs, n) -> mapRun(rs),
                runId).stream().findFirst();
    }

    /**
     * 按幂等键查询已派发的运行记录。
     *
     * @param idempotencyKey 幂等键
     * @return 运行实体
     */
    public Optional<ReleaseRun> findRunByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                "SELECT " + RUN_COLUMNS
                        + " FROM joint_iteration_run r WHERE r.idempotency_key = ?",
                (rs, n) -> mapRun(rs),
                idempotencyKey.trim()).stream().findFirst();
    }

    /**
     * 查询某版本下指定类型的活跃（QUEUED/RUNNING）作业。
     *
     * @param revisionId 清单版本 ID
     * @param runType 作业类型
     * @return 活跃作业
     */
    public Optional<ReleaseRun> findActiveRun(long revisionId, ReleaseRunType runType) {
        return jdbc.query(
                "SELECT " + RUN_COLUMNS
                        + " FROM joint_iteration_run r "
                        + "WHERE r.revision_id = ? AND r.run_type = ? "
                        + "AND r.status IN ('QUEUED', 'RUNNING') ORDER BY r.id DESC LIMIT 1",
                (rs, n) -> mapRun(rs),
                revisionId, runType.name()).stream().findFirst();
    }

    /**
     * 取消某联合迭代集下所有未完成的执行器作业：排队中直接置 {@code CANCELED}，运行中设置 {@code cancel_requested = true}。
     *
     * @param jointIterationId 联合迭代集 ID
     */
    public void cancelActiveRunsForJointIteration(long jointIterationId) {
        jdbc.update(
                "UPDATE joint_iteration_run SET status = 'CANCELED', finished_at = now(), "
                        + "updated_at = now() WHERE joint_iteration_id = ? AND status = 'QUEUED'",
                jointIterationId);
        jdbc.update(
                "UPDATE joint_iteration_run SET cancel_requested = true, updated_at = now() "
                        + "WHERE joint_iteration_id = ? AND status = 'RUNNING' AND cancel_requested = false",
                jointIterationId);
    }

    // ------------------------------------------------------------------
    // 10. 不可变审计事件流水（joint_iteration_event）
    // ------------------------------------------------------------------

    /**
     * 追加一条不可变审计事件（调用方须持有 {@code joint_iteration} 行锁以保证 {@code seq} 严格递增）。
     *
     * @param e 事件实体
     * @return 持久化后的事件实体
     */
    public JointIterationEvent appendEvent(JointIterationEvent e) {
        Long id = jdbc.queryForObject(
                "INSERT INTO joint_iteration_event (joint_iteration_id, revision_id, revision, "
                        + "project_id, seq, event_type, actor_id, message, data, created_at) "
                        + "VALUES (?, ?, ?, ?, "
                        + "(SELECT COALESCE(MAX(seq), 0) + 1 FROM joint_iteration_event WHERE joint_iteration_id = ?), "
                        + "?, ?, ?, ?::jsonb, now()) RETURNING id",
                Long.class,
                e.getJointIterationId(),
                e.getRevisionId(),
                e.getRevision(),
                e.getProjectId(),
                e.getJointIterationId(),
                e.getEventType(),
                e.getActorId(),
                e.getMessage() == null ? "" : e.getMessage(),
                toJson(e.getData() == null ? Map.of() : e.getData()));
        long targetId = id == null ? 0L : id;
        return jdbc.query(
                "SELECT " + EVENT_COLUMNS
                        + " FROM joint_iteration_event e "
                        + "LEFT JOIN app_user u ON u.id = e.actor_id "
                        + "WHERE e.id = ?",
                (rs, n) -> mapEvent(rs),
                targetId).stream().findFirst().orElse(e);
    }

    /**
     * 查询某联合迭代集的全部审计时间线事件（按 {@code seq} 升序）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @return 事件列表
     */
    public List<JointIterationEvent> listEvents(long jointIterationId) {
        return jdbc.query(
                "SELECT " + EVENT_COLUMNS
                        + " FROM joint_iteration_event e "
                        + "LEFT JOIN app_user u ON u.id = e.actor_id "
                        + "WHERE e.joint_iteration_id = ? ORDER BY e.seq ASC, e.id ASC",
                (rs, n) -> mapEvent(rs),
                jointIterationId);
    }

    // ------------------------------------------------------------------
    // ResultSet 映射与 JSON 工具
    // ------------------------------------------------------------------

    private WorkItemSnapshot mapWorkItemSnapshot(ResultSet rs) throws SQLException {
        return new WorkItemSnapshot(
                rs.getLong("id"),
                rs.getLong("project_id"),
                rs.getString("project_key"),
                rs.getString("item_key"),
                rs.getString("title"),
                rs.getString("type"),
                nullableLong(rs, "iteration_id"),
                nullableLong(rs, "assignee_id"),
                nullableLong(rs, "reporter_id"),
                rs.getBoolean("deleted"));
    }

    private ProjectReleasePolicy mapPolicy(ResultSet rs) throws SQLException {
        ProjectReleasePolicy p = new ProjectReleasePolicy();
        p.setProjectId(rs.getLong("project_id"));
        p.setDefaultBaseRef(rs.getString("default_base_ref"));
        p.setQueueDriftPolicy(QueueDriftPolicy.parse(rs.getString("queue_drift_policy")));
        p.setMergeStrategy(MergeStrategy.parse(rs.getString("merge_strategy")));
        p.setRequireApprovalForLowRisk(rs.getBoolean("require_approval_for_low_risk"));
        p.setAiAutoResolveEnabled(rs.getBoolean("ai_auto_resolve_enabled"));
        p.setMaxResolveAttempts(rs.getInt("max_resolve_attempts"));
        p.setAutoCreateSingleItemRelease(rs.getBoolean("auto_create_single_item_release"));
        p.setHighRiskPathPatterns(readStringList(rs.getString("high_risk_path_patterns")));
        p.setMediumRiskPathPatterns(readStringList(rs.getString("medium_risk_path_patterns")));
        p.setPreviewStrategy(PreviewStrategy.parse(rs.getString("preview_strategy")));
        p.setVersion(rs.getLong("version"));
        p.setUpdatedBy(nullableLong(rs, "updated_by"));
        p.setCreatedAt(offset(rs, "created_at"));
        p.setUpdatedAt(offset(rs, "updated_at"));
        return p;
    }

    private DeliveryCandidate mapCandidate(ResultSet rs) throws SQLException {
        DeliveryCandidate c = new DeliveryCandidate();
        c.setId(rs.getLong("id"));
        c.setProjectId(rs.getLong("project_id"));
        c.setWorkItemId(rs.getLong("work_item_id"));
        c.setProducerType(ProducerType.parse(rs.getString("producer_type")));
        c.setProducerRef(rs.getString("producer_ref"));
        c.setSourceBranch(rs.getString("source_branch"));
        c.setSourceSha(rs.getString("source_sha"));
        c.setChangedFiles(readStringList(rs.getString("changed_files")));
        c.setAcceptanceTestCommands(readStringList(rs.getString("acceptance_test_commands")));
        c.setAcceptanceTestsRef(rs.getString("acceptance_tests_ref"));
        c.setRequirementSpecRef(rs.getString("requirement_spec_ref"));
        c.setSourceUpdated(rs.getBoolean("source_updated"));
        c.setStatus(DeliveryCandidateStatus.parse(rs.getString("status")));
        c.setRegisteredBy(nullableLong(rs, "registered_by"));
        c.setCreatedAt(offset(rs, "created_at"));
        c.setUpdatedAt(offset(rs, "updated_at"));
        c.setProjectKey(rs.getString("project_key"));
        c.setItemKey(rs.getString("item_key"));
        c.setItemTitle(rs.getString("item_title"));
        c.setItemType(rs.getString("item_type"));
        c.setActiveJointIterationId(nullableLong(rs, "active_joint_iteration_id"));
        return c;
    }

    private JointIteration mapJointIteration(ResultSet rs) throws SQLException {
        JointIteration ji = new JointIteration();
        ji.setId(rs.getLong("id"));
        ji.setProjectId(rs.getLong("project_id"));
        ji.setIterationId(nullableLong(rs, "iteration_id"));
        ji.setTitle(rs.getString("title"));
        ji.setDescription(rs.getString("description"));
        ji.setBaseRef(rs.getString("base_ref"));
        ji.setStatus(JointIterationStatus.parse(rs.getString("status")));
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
        ManifestRevision r = new ManifestRevision();
        r.setId(rs.getLong("id"));
        r.setJointIterationId(rs.getLong("joint_iteration_id"));
        r.setRevision(rs.getInt("revision"));
        r.setStatus(ManifestRevisionStatus.parse(rs.getString("status")));
        r.setBaseRef(rs.getString("base_ref"));
        r.setBaseSha(rs.getString("base_sha"));
        r.setManifestJson(readMap(rs.getString("manifest_json")));
        r.setManifestHash(rs.getString("manifest_hash"));
        r.setIntegrationBranch(rs.getString("integration_branch"));
        r.setIntegrationHeadSha(rs.getString("integration_head_sha"));
        r.setVerifiedTreeSha(rs.getString("verified_tree_sha"));
        r.setMrIid(nullableLong(rs, "mr_iid"));
        r.setMrUrl(rs.getString("mr_url"));
        r.setRuleRiskLevel(RiskLevel.parse(rs.getString("rule_risk_level")));
        r.setSuggestedRiskLevel(RiskLevel.parse(rs.getString("suggested_risk_level")));
        r.setInheritedBaselineRiskLevel(
                RiskLevel.parse(rs.getString("inherited_baseline_risk_level")));
        r.setRiskLevel(RiskLevel.parse(rs.getString("risk_level")));
        r.setRequiresHumanApproval(rs.getBoolean("requires_human_approval"));
        r.setPrecheckReport(readMap(rs.getString("precheck_report")));
        r.setValidationReport(readMap(rs.getString("validation_report")));
        r.setArtifactRef(rs.getString("artifact_ref"));
        r.setPreviewUrl(rs.getString("preview_url"));
        r.setApprovedBy(nullableLong(rs, "approved_by"));
        r.setApprovedAt(offset(rs, "approved_at"));
        r.setApprovalNote(rs.getString("approval_note"));
        r.setFailureReason(rs.getString("failure_reason"));
        r.setSupersededByRevision(nullableInt(rs, "superseded_by_revision"));
        r.setCreatedBy(nullableLong(rs, "created_by"));
        r.setCreatedAt(offset(rs, "created_at"));
        r.setUpdatedAt(offset(rs, "updated_at"));
        return r;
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
        m.setMemberStatus(MemberStatus.parse(rs.getString("member_status")));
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
        cr.setRuleRiskLevel(RiskLevel.parse(rs.getString("rule_risk_level")));
        cr.setAiSuggestedRiskLevel(RiskLevel.parse(rs.getString("ai_suggested_risk_level")));
        cr.setFinalRiskLevel(RiskLevel.parse(rs.getString("final_risk_level")));
        cr.setApprovalStatus(ConflictApprovalStatus.parse(rs.getString("approval_status")));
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
        s.setRollbackMode(RollbackMode.parse(rs.getString("rollback_mode")));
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

    private RolledBackWorkItemSnapshot mapRolledBackSnapshot(ResultSet rs) throws SQLException {
        return new RolledBackWorkItemSnapshot(
                rs.getLong("snapshot_id"),
                rs.getLong("joint_iteration_id"),
                rs.getString("release_tag"),
                rs.getString("release_commit_sha"),
                rs.getString("rollback_commit_sha"),
                rs.getString("rollback_tag"),
                rs.getString("base_ref"),
                rs.getString("base_sha_before_release"),
                rs.getLong("work_item_id"),
                rs.getString("item_key"),
                rs.getString("source_branch"),
                rs.getString("source_sha"),
                rs.getString("effective_sha"));
    }

    private ReleaseRun mapRun(ResultSet rs) throws SQLException {
        ReleaseRun run = new ReleaseRun();
        run.setId(rs.getLong("id"));
        run.setJointIterationId(rs.getLong("joint_iteration_id"));
        run.setRevisionId(rs.getLong("revision_id"));
        run.setRevision(rs.getInt("revision"));
        run.setProjectId(rs.getLong("project_id"));
        run.setRunType(ReleaseRunType.parse(rs.getString("run_type")));
        run.setStatus(ReleaseRunStatus.parse(rs.getString("status")));
        run.setAttempt(rs.getInt("attempt"));
        run.setPayload(readMap(rs.getString("payload")));
        run.setResult(readMap(rs.getString("result")));
        run.setErrorCode(rs.getString("error_code"));
        run.setErrorMessage(rs.getString("error_message"));
        run.setLeaseOwner(rs.getString("lease_owner"));
        run.setLeaseExpiresAt(offset(rs, "lease_expires_at"));
        run.setHeartbeatAt(offset(rs, "heartbeat_at"));
        run.setCancelRequested(rs.getBoolean("cancel_requested"));
        run.setIdempotencyKey(rs.getString("idempotency_key"));
        run.setCreatedBy(nullableLong(rs, "created_by"));
        run.setCreatedAt(offset(rs, "created_at"));
        run.setUpdatedAt(offset(rs, "updated_at"));
        run.setStartedAt(offset(rs, "started_at"));
        run.setFinishedAt(offset(rs, "finished_at"));
        return run;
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

    private String toJson(Object value) {
        if (value == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("联合迭代发布 JSON 序列化失败", ex);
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

    private static String emptyToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
