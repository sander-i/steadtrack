// SPDX-License-Identifier: MIT
package com.steadtrack.ai.repository;

import com.steadtrack.ai.domain.AiMergeModels.Event;
import com.steadtrack.ai.domain.AiMergeModels.Member;
import com.steadtrack.ai.domain.AiMergeModels.MergeSet;
import com.steadtrack.ai.domain.AiMergeModels.Run;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * AI 合并集持久层（STEADTRACK-99）：纯 JdbcTemplate + PostgreSQL jsonb。
 *
 * <p>所有跨行/跨表状态修改由服务层在事务内先锁 ai_merge_set 行，本类只执行确定性 SQL。</p>
 */
@Repository
public class AiMergeSetRepository {

    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final String SET_COLUMNS =
            "s.id, s.project_id, s.base_branch, s.base_sha, s.branch_name, s.head_sha, s.status, "
                    + "s.parent_set_id, s.created_from_job_id, s.mr_iid, s.mr_url, "
                    + "s.approval_required, s.approval_granted, s.approval_sha, s.approved_by, "
                    + "s.approved_at, s.approval_note, s.test_status, s.test_head_sha, "
                    + "s.conflict_attempts, s.superseded_by_set_id, s.failure_reason, s.auto_merge, "
                    + "s.dedupe_key, s.idempotency_key, s.version, s.created_by, s.created_at, "
                    + "s.updated_at, s.merged_at, p.key AS project_key";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AiMergeSetRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // JSON / 时间工具
    // ------------------------------------------------------------------

    private String toJson(Object value) {
        if (value == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("AI 合并集 JSON 序列化失败", ex);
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
            List<String> list = objectMapper.readValue(json, STRING_LIST);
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

    // ------------------------------------------------------------------
    // 合并集
    // ------------------------------------------------------------------

    public long nextSetId() {
        Long id = jdbc.queryForObject(
                "SELECT nextval(pg_get_serial_sequence('ai_merge_set', 'id'))", Long.class);
        if (id == null) {
            throw new IllegalStateException("无法预分配 ai_merge_set.id");
        }
        return id;
    }

    /** 事务级 advisory lock，仅用于创建时串行化同项目去重/幂等判断，不阻塞后续合入。 */
    public void lockCreate(long projectId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> {
        }, "steadtrack_ai_merge_set_create:" + projectId);
    }

    public MergeSet insertSet(MergeSet set) {
        return jdbc.queryForObject(
                "WITH ins AS ("
                        + "INSERT INTO ai_merge_set(id, project_id, base_branch, base_sha, branch_name, "
                        + "head_sha, status, parent_set_id, created_from_job_id, mr_iid, mr_url, "
                        + "approval_required, approval_granted, approval_sha, approved_by, approved_at, "
                        + "approval_note, test_status, test_head_sha, conflict_attempts, "
                        + "superseded_by_set_id, failure_reason, dedupe_key, idempotency_key, version, "
                        + "created_by, created_at, updated_at, merged_at, auto_merge) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now(), ?, ?) "
                        + "RETURNING *) "
                        + "SELECT " + SET_COLUMNS + " FROM ins s JOIN project p ON p.id = s.project_id",
                (rs, n) -> mapSet(rs),
                set.getId(), set.getProjectId(), set.getBaseBranch(), set.getBaseSha(),
                set.getBranchName(), set.getHeadSha(), set.getStatus(), set.getParentSetId(),
                set.getCreatedFromJobId(), set.getMrIid(), set.getMrUrl(),
                set.isApprovalRequired(), set.isApprovalGranted(), set.getApprovalSha(),
                set.getApprovedBy(), set.getApprovedAt(), set.getApprovalNote(),
                set.getTestStatus(), set.getTestHeadSha(), set.getConflictAttempts(),
                set.getSupersededBySetId(), set.getFailureReason(), set.getDedupeKey(),
                set.getIdempotencyKey(), set.getVersion(), set.getCreatedBy(), set.getMergedAt(),
                set.isAutoMerge());
    }

    public MergeSet updateSet(MergeSet set) {
        jdbc.update(
                "UPDATE ai_merge_set SET base_branch = ?, base_sha = ?, branch_name = ?, head_sha = ?, "
                        + "status = ?, parent_set_id = ?, created_from_job_id = ?, mr_iid = ?, mr_url = ?, "
                        + "approval_required = ?, approval_granted = ?, approval_sha = ?, approved_by = ?, "
                        + "approved_at = ?, approval_note = ?, test_status = ?, test_head_sha = ?, "
                        + "conflict_attempts = ?, superseded_by_set_id = ?, failure_reason = ?, "
                        + "dedupe_key = ?, idempotency_key = ?, auto_merge = ?, version = version + 1, "
                        + "updated_at = now(), merged_at = ? WHERE id = ?",
                set.getBaseBranch(), set.getBaseSha(), set.getBranchName(), set.getHeadSha(),
                set.getStatus(), set.getParentSetId(), set.getCreatedFromJobId(), set.getMrIid(),
                set.getMrUrl(), set.isApprovalRequired(), set.isApprovalGranted(),
                set.getApprovalSha(), set.getApprovedBy(), set.getApprovedAt(),
                set.getApprovalNote(), set.getTestStatus(), set.getTestHeadSha(),
                set.getConflictAttempts(), set.getSupersededBySetId(), set.getFailureReason(),
                set.getDedupeKey(), set.getIdempotencyKey(), set.isAutoMerge(), set.getMergedAt(),
                set.getId());
        return findSet(set.getId()).orElse(set);
    }

    public Optional<MergeSet> findSet(long id) {
        return jdbc.query("SELECT " + SET_COLUMNS
                        + " FROM ai_merge_set s JOIN project p ON p.id = s.project_id WHERE s.id = ?",
                (rs, n) -> mapSet(rs), id).stream().findFirst();
    }

    public Optional<MergeSet> lockSet(long id) {
        return jdbc.query("SELECT " + SET_COLUMNS
                        + " FROM ai_merge_set s JOIN project p ON p.id = s.project_id "
                        + "WHERE s.id = ? FOR UPDATE OF s",
                (rs, n) -> mapSet(rs), id).stream().findFirst();
    }

    /** 仅匹配活动合并集（MERGED/FAILED/SUPERSEDED/CANCELED 不参与去重）。 */
    public Optional<MergeSet> findSetByDedupeKey(String dedupeKey) {
        if (dedupeKey == null || dedupeKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query("SELECT " + SET_COLUMNS
                        + " FROM ai_merge_set s JOIN project p ON p.id = s.project_id "
                        + "WHERE s.dedupe_key = ? AND s.status NOT IN "
                        + "('MERGED', 'FAILED', 'SUPERSEDED', 'CANCELED') ORDER BY s.id DESC LIMIT 1",
                (rs, n) -> mapSet(rs), dedupeKey).stream().findFirst();
    }

    public Optional<MergeSet> findSetByIdempotencyKey(long projectId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query("SELECT " + SET_COLUMNS
                        + " FROM ai_merge_set s JOIN project p ON p.id = s.project_id "
                        + "WHERE s.project_id = ? AND s.idempotency_key = ? ORDER BY s.id DESC LIMIT 1",
                (rs, n) -> mapSet(rs), projectId, idempotencyKey).stream().findFirst();
    }

    public List<MergeSet> listSets(Long projectId, String baseBranch, List<String> statuses,
            Long viewerUserId, boolean admin, int limit, int offset) {
        List<Object> args = new ArrayList<>();
        String where = buildSetWhere(projectId, baseBranch, statuses, viewerUserId, admin, args);
        args.add(limit);
        args.add(offset);
        return jdbc.query("SELECT " + SET_COLUMNS
                        + " FROM ai_merge_set s JOIN project p ON p.id = s.project_id " + where
                        + " ORDER BY s.created_at DESC, s.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapSet(rs), args.toArray());
    }

    public long countSets(Long projectId, String baseBranch, List<String> statuses,
            Long viewerUserId, boolean admin) {
        List<Object> args = new ArrayList<>();
        String where = buildSetWhere(projectId, baseBranch, statuses, viewerUserId, admin, args);
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_merge_set s JOIN project p ON p.id = s.project_id " + where,
                Long.class, args.toArray());
        return count == null ? 0L : count;
    }

    private String buildSetWhere(Long projectId, String baseBranch, List<String> statuses,
            Long viewerUserId, boolean admin, List<Object> args) {
        StringBuilder where = new StringBuilder("WHERE 1 = 1");
        if (projectId != null) {
            where.append(" AND s.project_id = ?");
            args.add(projectId);
        }
        if (baseBranch != null && !baseBranch.isBlank()) {
            where.append(" AND s.base_branch = ?");
            args.add(baseBranch.trim());
        }
        if (statuses != null && !statuses.isEmpty()) {
            where.append(" AND s.status IN (");
            for (int i = 0; i < statuses.size(); i++) {
                where.append(i == 0 ? "?" : ", ?");
                args.add(statuses.get(i));
            }
            where.append(")");
        }
        if (!admin) {
            if (viewerUserId == null) {
                where.append(" AND 1 = 0");
            } else {
                where.append(" AND EXISTS (SELECT 1 FROM project_member pm "
                        + "WHERE pm.project_id = s.project_id AND pm.user_id = ?)");
                args.add(viewerUserId);
            }
        }
        return where.toString();
    }

    private MergeSet mapSet(ResultSet rs) throws SQLException {
        MergeSet s = new MergeSet();
        s.setId(rs.getLong("id"));
        s.setProjectId(rs.getLong("project_id"));
        s.setBaseBranch(rs.getString("base_branch"));
        s.setBaseSha(rs.getString("base_sha"));
        s.setBranchName(rs.getString("branch_name"));
        s.setHeadSha(rs.getString("head_sha"));
        s.setStatus(rs.getString("status"));
        s.setParentSetId(nullableLong(rs, "parent_set_id"));
        s.setCreatedFromJobId(nullableLong(rs, "created_from_job_id"));
        s.setMrIid(nullableLong(rs, "mr_iid"));
        s.setMrUrl(rs.getString("mr_url"));
        s.setApprovalRequired(rs.getBoolean("approval_required"));
        s.setApprovalGranted(rs.getBoolean("approval_granted"));
        s.setApprovalSha(rs.getString("approval_sha"));
        s.setApprovedBy(nullableLong(rs, "approved_by"));
        s.setApprovedAt(offset(rs, "approved_at"));
        s.setApprovalNote(rs.getString("approval_note"));
        s.setTestStatus(rs.getString("test_status"));
        s.setTestHeadSha(rs.getString("test_head_sha"));
        s.setConflictAttempts(rs.getInt("conflict_attempts"));
        s.setSupersededBySetId(nullableLong(rs, "superseded_by_set_id"));
        s.setFailureReason(rs.getString("failure_reason"));
        s.setAutoMerge(rs.getBoolean("auto_merge"));
        s.setDedupeKey(rs.getString("dedupe_key"));
        s.setIdempotencyKey(rs.getString("idempotency_key"));
        s.setVersion(rs.getLong("version"));
        s.setCreatedBy(nullableLong(rs, "created_by"));
        s.setCreatedAt(offset(rs, "created_at"));
        s.setUpdatedAt(offset(rs, "updated_at"));
        s.setMergedAt(offset(rs, "merged_at"));
        try {
            s.setProjectKey(rs.getString("project_key"));
        } catch (SQLException ignored) {
            // 某些 RETURNING/精简查询无 project_key 列
        }
        return s;
    }

    // ------------------------------------------------------------------
    // 成员
    // ------------------------------------------------------------------

    public Member insertMember(Member m) {
        Long id = jdbc.queryForObject(
                "INSERT INTO ai_merge_set_member(set_id, member_type, task_item_id, release_job_id, "
                        + "child_set_id, source_branch, source_sha, merge_order, merge_status, "
                        + "merge_commit_sha, conflict_files, resolution_attempts, resolved_by, "
                        + "resolved_at, resolution_commit_sha, active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, now(), now()) "
                        + "RETURNING id",
                Long.class, m.getSetId(), m.getMemberType(), m.getTaskItemId(),
                m.getReleaseJobId(), m.getChildSetId(), m.getSourceBranch(), m.getSourceSha(),
                m.getMergeOrder(), m.getMergeStatus(), m.getMergeCommitSha(),
                toJson(m.getConflictFiles() == null ? List.of() : m.getConflictFiles()),
                m.getResolutionAttempts(), m.getResolvedBy(), m.getResolvedAt(),
                m.getResolutionCommitSha(), m.isActive());
        m.setId(id == null ? 0L : id);
        return m;
    }

    public void updateMember(Member m) {
        jdbc.update(
                "UPDATE ai_merge_set_member SET merge_status = ?, merge_commit_sha = ?, "
                        + "conflict_files = ?::jsonb, resolution_attempts = ?, resolved_by = ?, "
                        + "resolved_at = ?, resolution_commit_sha = ?, active = ?, updated_at = now() "
                        + "WHERE id = ?",
                m.getMergeStatus(), m.getMergeCommitSha(),
                toJson(m.getConflictFiles() == null ? List.of() : m.getConflictFiles()),
                m.getResolutionAttempts(), m.getResolvedBy(), m.getResolvedAt(),
                m.getResolutionCommitSha(), m.isActive(), m.getId());
    }

    public Optional<Member> findMember(long id) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM ai_merge_set_member m "
                        + MEMBER_JOINS + " WHERE m.id = ?",
                (rs, n) -> mapMember(rs), id).stream().findFirst();
    }

    public List<Member> listMembers(long setId) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM ai_merge_set_member m "
                        + MEMBER_JOINS + " WHERE m.set_id = ? ORDER BY m.merge_order ASC, m.id ASC",
                (rs, n) -> mapMember(rs), setId);
    }

    public List<Member> listActiveMembers(long setId) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM ai_merge_set_member m "
                        + MEMBER_JOINS
                        + " WHERE m.set_id = ? AND m.active = true ORDER BY m.merge_order ASC, m.id ASC",
                (rs, n) -> mapMember(rs), setId);
    }

    public int deactivateSetMembers(long setId) {
        return jdbc.update(
                "UPDATE ai_merge_set_member SET active = false, updated_at = now() "
                        + "WHERE set_id = ? AND active = true", setId);
    }

    public int reactivateSetMembers(long setId) {
        return jdbc.update(
                "UPDATE ai_merge_set_member SET active = true, updated_at = now() "
                        + "WHERE set_id = ? AND active = false", setId);
    }

    /** 递归收集叶子 TASK 的 task_item_id（去重、升序）。忽略 active 标志，仅看结构。 */
    public List<Long> leafTaskItemIds(long setId) {
        return jdbc.query(
                "WITH RECURSIVE tree AS ("
                        + "SELECT m.member_type, m.task_item_id, m.child_set_id, 1 AS depth "
                        + "FROM ai_merge_set_member m WHERE m.set_id = ? "
                        + "UNION ALL "
                        + "SELECT c.member_type, c.task_item_id, c.child_set_id, t.depth + 1 "
                        + "FROM ai_merge_set_member c JOIN tree t ON c.set_id = t.child_set_id "
                        + "WHERE t.member_type = 'SET' AND t.child_set_id IS NOT NULL AND t.depth < 32"
                        + ") SELECT DISTINCT task_item_id FROM tree "
                        + "WHERE member_type = 'TASK' AND task_item_id IS NOT NULL ORDER BY task_item_id",
                (rs, n) -> rs.getLong(1), setId);
    }

    /** 递归收集叶子 TASK 成员行（含 itemKey/itemTitle/releaseJobId）；调用方按 taskItemId 去重。 */
    public List<Member> listLeafTaskMembers(long setId) {
        return jdbc.query(
                "WITH RECURSIVE tree AS ("
                        + "SELECT m.id, m.task_item_id, m.child_set_id, m.member_type, 1 AS depth "
                        + "FROM ai_merge_set_member m WHERE m.set_id = ? "
                        + "UNION ALL "
                        + "SELECT c.id, c.task_item_id, c.child_set_id, c.member_type, t.depth + 1 "
                        + "FROM ai_merge_set_member c JOIN tree t ON c.set_id = t.child_set_id "
                        + "WHERE t.member_type = 'SET' AND t.child_set_id IS NOT NULL AND t.depth < 32"
                        + ") SELECT " + MEMBER_COLUMNS + " FROM tree t "
                        + "JOIN ai_merge_set_member m ON m.id = t.id " + MEMBER_JOINS
                        + " WHERE t.member_type = 'TASK' AND t.task_item_id IS NOT NULL "
                        + "ORDER BY m.merge_order ASC, m.id ASC",
                (rs, n) -> mapMember(rs), setId);
    }

    /** 嵌套深度：根为 1；按结构递归（忽略 active）。 */
    public int maxNestingDepth(long setId) {
        Integer depth = jdbc.queryForObject(
                "WITH RECURSIVE tree AS ("
                        + "SELECT id AS set_id, 1 AS depth FROM ai_merge_set WHERE id = ? "
                        + "UNION ALL "
                        + "SELECT m.child_set_id, t.depth + 1 FROM tree t "
                        + "JOIN ai_merge_set_member m ON m.set_id = t.set_id "
                        + "WHERE m.member_type = 'SET' AND m.child_set_id IS NOT NULL AND t.depth < 32"
                        + ") SELECT COALESCE(MAX(depth), 0) FROM tree",
                Integer.class, setId);
        return depth == null ? 0 : depth;
    }

    /**
     * 任务当前所属的活动合并集：直接 TASK 成员或沿 SET 成员向上递归得到的活动祖先。
     * 用于 AI_JOB_IN_MERGE_SET 与创建/重试所有权校验。
     */
    public Optional<Long> activeMergeSetIdForTask(long taskItemId) {
        return activeAncestorSetId("TASK", "task_item_id", taskItemId);
    }

    /** 子合并集当前是否被某个活动父合并集持有；返回父 ID。 */
    public Optional<Long> activeParentSetId(long childSetId) {
        return jdbc.query(
                "SELECT p.id FROM ai_merge_set_member m JOIN ai_merge_set p ON p.id = m.set_id "
                        + "WHERE m.member_type = 'SET' AND m.child_set_id = ? AND m.active = true "
                        + "AND p.status NOT IN ('MERGED', 'FAILED', 'SUPERSEDED', 'CANCELED') "
                        + "ORDER BY p.id DESC LIMIT 1",
                (rs, n) -> rs.getLong(1), childSetId).stream().findFirst();
    }

    /** 找出“结构上包含 childSetId”且仍活动的父集合（用于创建校验/循环检测）。 */
    public Optional<Long> activeStructurallyContainingParent(long childSetId) {
        return activeAncestorSetId("SET", "child_set_id", childSetId);
    }

    private Optional<Long> activeAncestorSetId(String memberType, String memberColumn,
            long memberId) {
        return jdbc.query(
                "WITH RECURSIVE up AS ("
                        + "SELECT m.set_id, 0 AS depth FROM ai_merge_set_member m "
                        + "WHERE m.member_type = '" + memberType + "' AND m." + memberColumn + " = ? "
                        + "UNION ALL "
                        + "SELECT p.set_id, u.depth + 1 FROM up u "
                        + "JOIN ai_merge_set_member p ON p.child_set_id = u.set_id "
                        + "AND p.member_type = 'SET' WHERE u.depth < 32"
                        + ") SELECT s.id FROM up JOIN ai_merge_set s ON s.id = up.set_id "
                        + "WHERE s.status NOT IN ('MERGED', 'FAILED', 'SUPERSEDED', 'CANCELED') "
                        + "ORDER BY up.depth DESC, s.id DESC LIMIT 1",
                (rs, n) -> rs.getLong(1), memberId).stream().findFirst();
    }

    private static final String MEMBER_COLUMNS =
            "m.id, m.set_id, m.member_type, m.task_item_id, m.release_job_id, m.child_set_id, "
                    + "m.source_branch, m.source_sha, m.merge_order, m.merge_status, "
                    + "m.merge_commit_sha, m.conflict_files, m.resolution_attempts, m.resolved_by, "
                    + "m.resolved_at, m.resolution_commit_sha, m.active, m.created_at, m.updated_at, "
                    + "w.item_key, w.title AS item_title, cs.status AS child_set_status, "
                    + "cs.head_sha AS child_set_head_sha";

    private static final String MEMBER_JOINS =
            "LEFT JOIN work_item w ON w.id = m.task_item_id "
                    + "LEFT JOIN ai_merge_set cs ON cs.id = m.child_set_id";

    private Member mapMember(ResultSet rs) throws SQLException {
        Member m = new Member();
        m.setId(rs.getLong("id"));
        m.setSetId(rs.getLong("set_id"));
        m.setMemberType(rs.getString("member_type"));
        m.setTaskItemId(nullableLong(rs, "task_item_id"));
        m.setReleaseJobId(nullableLong(rs, "release_job_id"));
        m.setChildSetId(nullableLong(rs, "child_set_id"));
        m.setSourceBranch(rs.getString("source_branch"));
        m.setSourceSha(rs.getString("source_sha"));
        m.setMergeOrder(rs.getInt("merge_order"));
        m.setMergeStatus(rs.getString("merge_status"));
        m.setMergeCommitSha(rs.getString("merge_commit_sha"));
        m.setConflictFiles(readStringList(rs.getString("conflict_files")));
        m.setResolutionAttempts(rs.getInt("resolution_attempts"));
        m.setResolvedBy(rs.getString("resolved_by"));
        m.setResolvedAt(offset(rs, "resolved_at"));
        m.setResolutionCommitSha(rs.getString("resolution_commit_sha"));
        m.setActive(rs.getBoolean("active"));
        m.setCreatedAt(offset(rs, "created_at"));
        m.setUpdatedAt(offset(rs, "updated_at"));
        try {
            m.setItemKey(rs.getString("item_key"));
            m.setItemTitle(rs.getString("item_title"));
            m.setChildSetStatus(rs.getString("child_set_status"));
            m.setChildSetHeadSha(rs.getString("child_set_head_sha"));
        } catch (SQLException ignored) {
            // 精简查询无关联列
        }
        return m;
    }

    // ------------------------------------------------------------------
    // 事件（只追加；调用方持有 set 行锁以保证 seq 连续）
    // ------------------------------------------------------------------

    public Event appendEvent(Event e) {
        return jdbc.queryForObject(
                "INSERT INTO ai_merge_set_event(set_id, project_id, seq, event_type, member_id, "
                        + "message, data, created_at) VALUES (?, ?, "
                        + "(SELECT COALESCE(MAX(seq), 0) + 1 FROM ai_merge_set_event WHERE set_id = ?), "
                        + "?, ?, ?, ?::jsonb, now()) RETURNING *",
                (rs, n) -> mapEvent(rs),
                e.getSetId(), e.getProjectId(), e.getSetId(), e.getEventType(),
                e.getMemberId(), e.getMessage() == null ? "" : e.getMessage(),
                toJson(e.getData() == null ? Map.of() : e.getData()));
    }

    public List<Event> listEvents(long setId) {
        return jdbc.query("SELECT * FROM ai_merge_set_event WHERE set_id = ? ORDER BY seq ASC, id ASC",
                (rs, n) -> mapEvent(rs), setId);
    }

    private Event mapEvent(ResultSet rs) throws SQLException {
        Event e = new Event();
        e.setId(rs.getLong("id"));
        e.setSetId(rs.getLong("set_id"));
        e.setProjectId(nullableLong(rs, "project_id"));
        e.setSeq(rs.getInt("seq"));
        e.setEventType(rs.getString("event_type"));
        e.setMemberId(nullableLong(rs, "member_id"));
        e.setMessage(rs.getString("message"));
        e.setData(readMap(rs.getString("data")));
        e.setCreatedAt(offset(rs, "created_at"));
        return e;
    }

    // ------------------------------------------------------------------
    // 运行队列（SET_INTEGRATE / SET_RESOLVE）
    // ------------------------------------------------------------------

    public Run insertRun(Run r) {
        return jdbc.queryForObject(
                "INSERT INTO ai_merge_set_run(set_id, project_id, run_type, status, attempt, "
                        + "payload, result, idempotency_key, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, now(), now()) RETURNING *",
                (rs, n) -> mapRun(rs),
                r.getSetId(), r.getProjectId(), r.getRunType(),
                r.getStatus() == null ? "QUEUED" : r.getStatus(), Math.max(1, r.getAttempt()),
                toJson(r.getPayload() == null ? Map.of() : r.getPayload()),
                toJson(r.getResult() == null ? Map.of() : r.getResult()),
                r.getIdempotencyKey());
    }

    public Optional<Run> findRun(long id) {
        return jdbc.query("SELECT * FROM ai_merge_set_run WHERE id = ?",
                (rs, n) -> mapRun(rs), id).stream().findFirst();
    }

    public Optional<Run> lockRun(long id) {
        return jdbc.query("SELECT * FROM ai_merge_set_run WHERE id = ? FOR UPDATE",
                (rs, n) -> mapRun(rs), id).stream().findFirst();
    }

    /** 领取最早的可执行 QUEUED run；所属 set 已终态/取消则跳过。 */
    public Optional<Run> findClaimableRunForUpdate() {
        return jdbc.query(
                "SELECT r.* FROM ai_merge_set_run r JOIN ai_merge_set s ON s.id = r.set_id "
                        + "WHERE r.status = 'QUEUED' AND r.cancel_requested = false "
                        + "AND s.status NOT IN ('MERGED', 'FAILED', 'SUPERSEDED', 'CANCELED') "
                        + "ORDER BY r.created_at ASC, r.id ASC LIMIT 1 FOR UPDATE OF r SKIP LOCKED",
                (rs, n) -> mapRun(rs)).stream().findFirst();
    }

    public Optional<Run> markRunRunning(long runId, String leaseOwner, int leaseSeconds) {
        return jdbc.query(
                "UPDATE ai_merge_set_run SET status = 'RUNNING', lease_owner = ?, "
                        + "lease_expires_at = now() + (? * interval '1 second'), heartbeat_at = now(), "
                        + "started_at = COALESCE(started_at, now()), updated_at = now() "
                        + "WHERE id = ? AND status = 'QUEUED' RETURNING *",
                (rs, n) -> mapRun(rs), leaseOwner, Math.max(1, leaseSeconds), runId)
                .stream().findFirst();
    }

    public Optional<Run> renewRunLease(long runId, String leaseOwner, int leaseSeconds) {
        return jdbc.query(
                "UPDATE ai_merge_set_run SET lease_expires_at = now() + (? * interval '1 second'), "
                        + "heartbeat_at = now(), updated_at = now() "
                        + "WHERE id = ? AND status = 'RUNNING' AND lease_owner = ? RETURNING *",
                (rs, n) -> mapRun(rs), Math.max(1, leaseSeconds), runId, leaseOwner)
                .stream().findFirst();
    }

    /** 回收过期 RUNNING 租约：回到 QUEUED 并递增 attempt。 */
    public int reclaimExpiredRunLeases() {
        return jdbc.update(
                "UPDATE ai_merge_set_run SET status = 'QUEUED', attempt = attempt + 1, "
                        + "lease_owner = NULL, lease_expires_at = NULL, heartbeat_at = NULL, "
                        + "updated_at = now() WHERE status = 'RUNNING' AND lease_expires_at < now()");
    }

    public void finishRun(long runId, String status, Map<String, Object> result,
            String errorCode, String errorMessage) {
        jdbc.update(
                "UPDATE ai_merge_set_run SET status = ?, result = ?::jsonb, error_code = ?, "
                        + "error_message = ?, lease_owner = NULL, lease_expires_at = NULL, "
                        + "finished_at = now(), updated_at = now() WHERE id = ?",
                status, toJson(result == null ? Map.of() : result), errorCode, errorMessage, runId);
    }

    /** 取消 set 的未完成 run：QUEUED 直接 CANCELED，RUNNING 标记 cancel_requested。 */
    public void cancelActiveRuns(long setId) {
        jdbc.update(
                "UPDATE ai_merge_set_run SET status = 'CANCELED', finished_at = now(), "
                        + "updated_at = now() WHERE set_id = ? AND status = 'QUEUED'", setId);
        jdbc.update(
                "UPDATE ai_merge_set_run SET cancel_requested = true, updated_at = now() "
                        + "WHERE set_id = ? AND status = 'RUNNING'", setId);
    }

    public Optional<Run> findActiveRun(long setId) {
        return jdbc.query(
                "SELECT * FROM ai_merge_set_run WHERE set_id = ? AND status IN ('QUEUED', 'RUNNING') "
                        + "ORDER BY id DESC LIMIT 1",
                (rs, n) -> mapRun(rs), setId).stream().findFirst();
    }

    public List<Run> listRuns(long setId) {
        return jdbc.query("SELECT * FROM ai_merge_set_run WHERE set_id = ? ORDER BY id ASC",
                (rs, n) -> mapRun(rs), setId);
    }

    private Run mapRun(ResultSet rs) throws SQLException {
        Run r = new Run();
        r.setId(rs.getLong("id"));
        r.setSetId(rs.getLong("set_id"));
        r.setProjectId(rs.getLong("project_id"));
        r.setRunType(rs.getString("run_type"));
        r.setStatus(rs.getString("status"));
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
        r.setCreatedAt(offset(rs, "created_at"));
        r.setUpdatedAt(offset(rs, "updated_at"));
        r.setStartedAt(offset(rs, "started_at"));
        r.setFinishedAt(offset(rs, "finished_at"));
        return r;
    }

    // ------------------------------------------------------------------
    // 短租约闸门
    // ------------------------------------------------------------------

    /** 获取或接管过期租约；成功返回 owner_token，被占用返回 null。 */
    public String tryAcquireGate(long projectId, String baseBranch, String ownerToken,
            String holder, int ttlSeconds) {
        return jdbc.query(
                "INSERT INTO ai_merge_gate(project_id, base_branch, owner_token, holder, "
                        + "acquired_at, expires_at) VALUES (?, ?, ?, ?, now(), "
                        + "now() + (? * interval '1 second')) "
                        + "ON CONFLICT (project_id, base_branch) DO UPDATE SET "
                        + "owner_token = EXCLUDED.owner_token, holder = EXCLUDED.holder, "
                        + "acquired_at = EXCLUDED.acquired_at, expires_at = EXCLUDED.expires_at "
                        + "WHERE ai_merge_gate.expires_at <= now() "
                        + "OR ai_merge_gate.owner_token = EXCLUDED.owner_token "
                        + "RETURNING owner_token",
                (rs, n) -> rs.getString(1), projectId, baseBranch, ownerToken, holder,
                Math.max(1, ttlSeconds)).stream().findFirst().orElse(null);
    }

    public boolean releaseGate(long projectId, String baseBranch, String ownerToken) {
        return jdbc.update(
                "DELETE FROM ai_merge_gate WHERE project_id = ? AND base_branch = ? "
                        + "AND owner_token = ?", projectId, baseBranch, ownerToken) > 0;
    }

    // ------------------------------------------------------------------
    // 工作项查询（TASK 成员校验）
    // ------------------------------------------------------------------

    public Optional<TaskInfo> findTaskItem(long itemId) {
        return jdbc.query(
                "SELECT id, item_key, title, project_id, COALESCE(description, '') AS description "
                        + "FROM work_item WHERE id = ? AND deleted_at IS NULL",
                (rs, n) -> new TaskInfo(
                        rs.getLong("id"), rs.getString("item_key"), rs.getString("title"),
                        rs.getLong("project_id"), rs.getString("description")),
                itemId).stream().findFirst();
    }

    public record TaskInfo(long id, String itemKey, String title, long projectId,
            String description) {
    }
}
