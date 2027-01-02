// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

/**
 * 工作项查询 SQL 片段：详情、列表、看板、子项共用同一套列与 JOIN，
 * 保证 {@code WorkItemResponse} 的字段（含 P4 的 parent/child/comment 聚合）
 * 在所有读路径上完全一致，且避免 N+1。
 *
 * <p>聚合走 {@code LEFT JOIN LATERAL}：每个工作项一次子查询，但整页只发一条 SQL；
 * 子项/评论数均只统计未删除行。</p>
 */
final class WorkItemSql {

    private WorkItemSql() {
    }

    /** 统一列清单（别名与 {@code WorkItemViewRow} 的驼峰属性对应）。 */
    static final String VIEW_COLUMNS = """
            wi.id, wi.item_key, p.key AS project_key, p.name AS project_name, wi.seq, wi.type,
            CASE WHEN parent.id IS NULL THEN NULL ELSE wi.parent_id END AS parent_id,
            parent.item_key AS parent_key, parent.title AS parent_title,
            wi.title, wi.description, wi.state_id, ws.name AS state_name,
            ws.category AS state_category, ws.verification AS state_verification,
            wi.priority, wi.severity,
            wi.assignee_id, au.display_name AS assignee_name,
            au.avatar_url AS assignee_avatar_url,
            it.id AS iteration_id, it.name AS iteration_name,
            wi.milestone_id, ms.name AS milestone_name,
            wi.reporter_id, ru.display_name AS reporter_name,
            wi.module, wi.labels, wi.estimate_hours, wi.start_date, wi.due_date,
            wi.affected_scope, wi.fix_version, wi.version, wi.closed_at,
            wi.created_at, wi.updated_at, wi.deleted_at,
            COALESCE(agg.child_total, 0) AS child_total,
            COALESCE(agg.child_done, 0) AS child_done,
            COALESCE(cm.comment_count, 0) AS comment_count,
            COALESCE(wl_agg.worklog_hours, 0) AS worklog_hours
            """;

    /** 统一 JOIN（项目/状态/父项/人员/迭代/里程碑/子项进度/评论数/工时合计）。 */
    static final String VIEW_JOINS = """
            FROM work_item wi
            JOIN project p ON p.id = wi.project_id
            JOIN workflow_state ws ON ws.id = wi.state_id
            LEFT JOIN work_item parent ON parent.id = wi.parent_id AND parent.deleted_at IS NULL
            LEFT JOIN app_user au ON au.id = wi.assignee_id
            JOIN app_user ru ON ru.id = wi.reporter_id
            LEFT JOIN LATERAL (
                SELECT i.id, i.name
                  FROM iteration_work_item iwi
                  JOIN iteration i ON i.id = iwi.iteration_id
                 WHERE iwi.work_item_id = wi.id
                 ORDER BY i.id
                 LIMIT 1
            ) it ON TRUE
            LEFT JOIN milestone ms ON ms.id = wi.milestone_id
            LEFT JOIN LATERAL (
                WITH RECURSIVE sub AS (
                    SELECT c.id, c.state_id, 1 AS depth
                      FROM work_item c
                     WHERE c.parent_id = wi.id
                       AND c.deleted_at IS NULL
                    UNION ALL
                    SELECT c.id, c.state_id, sub.depth + 1
                      FROM work_item c
                      JOIN sub ON c.parent_id = sub.id
                     WHERE c.deleted_at IS NULL
                       AND sub.depth BETWEEN 1 AND 19
                )
                SELECT count(*) FILTER (
                           WHERE NOT EXISTS (
                               SELECT 1 FROM work_item g
                                WHERE g.parent_id = sub.id
                                  AND g.deleted_at IS NULL)
                       )::int AS child_total,
                       count(*) FILTER (
                           WHERE NOT EXISTS (
                               SELECT 1 FROM work_item g
                                WHERE g.parent_id = sub.id
                                  AND g.deleted_at IS NULL)
                             AND cws.category = 'done'
                       )::int AS child_done
                  FROM sub
                  JOIN workflow_state cws ON cws.id = sub.state_id
            ) agg ON TRUE
            LEFT JOIN LATERAL (
                SELECT count(*)::int AS comment_count
                  FROM comment cmt
                 WHERE cmt.item_id = wi.id
                   AND cmt.deleted_at IS NULL
            ) cm ON TRUE
            LEFT JOIN LATERAL (
                SELECT sum(wl.hours) AS worklog_hours
                  FROM worklog wl
                 WHERE wl.item_id = wi.id
            ) wl_agg ON TRUE
            """;

    /**
     * 列表/看板共用的筛选条件（projectId 必填，软删一律排除）。
     *
     * <p>多值参数是 OR 语义；{@code none} 字面量与具体 ID 之间也是 OR。
     * 关键字走 trgm 索引可用的 ILIKE；标签用 {@code @>} 命中 GIN 索引。</p>
     */
    static final String SEARCH_WHERE = """
             WHERE wi.project_id = #{q.projectId}
               AND wi.deleted_at IS NULL
            <if test="q.types != null and q.types.size() > 0">
               AND wi.type IN
               <foreach collection="q.types" item="value" open="(" separator="," close=")">#{value}</foreach>
            </if>
            <if test="q.stateIds != null and q.stateIds.size() > 0">
               AND wi.state_id IN
               <foreach collection="q.stateIds" item="value" open="(" separator="," close=")">#{value}</foreach>
            </if>
            <if test="q.assigneeNone or (q.assigneeIds != null and q.assigneeIds.size() > 0)">
               AND (
               <if test="q.assigneeNone">wi.assignee_id IS NULL</if>
               <if test="q.assigneeNone and q.assigneeIds != null and q.assigneeIds.size() > 0"> OR </if>
               <if test="q.assigneeIds != null and q.assigneeIds.size() > 0">
                   wi.assignee_id IN
                   <foreach collection="q.assigneeIds" item="value" open="(" separator="," close=")">#{value}</foreach>
               </if>
               )
            </if>
            <if test="q.iterationNone or (q.iterationIds != null and q.iterationIds.size() > 0)">
               AND (
               <if test="q.iterationNone">NOT EXISTS (
                   SELECT 1 FROM iteration_work_item iwi_none
                    WHERE iwi_none.work_item_id = wi.id)
               </if>
               <if test="q.iterationNone and q.iterationIds != null and q.iterationIds.size() > 0"> OR </if>
               <if test="q.iterationIds != null and q.iterationIds.size() > 0">
                   EXISTS (
                       SELECT 1 FROM iteration_work_item iwi_filter
                        WHERE iwi_filter.work_item_id = wi.id
                          AND iwi_filter.iteration_id IN
                          <foreach collection="q.iterationIds" item="value" open="(" separator="," close=")">#{value}</foreach>)
               </if>
               )
            </if>
            <if test="q.milestoneNone or (q.milestoneIds != null and q.milestoneIds.size() > 0)">
               AND (
               <if test="q.milestoneNone">wi.milestone_id IS NULL</if>
               <if test="q.milestoneNone and q.milestoneIds != null and q.milestoneIds.size() > 0"> OR </if>
               <if test="q.milestoneIds != null and q.milestoneIds.size() > 0">
                   wi.milestone_id IN
                   <foreach collection="q.milestoneIds" item="value" open="(" separator="," close=")">#{value}</foreach>
               </if>
               )
            </if>
            <if test="q.moduleNone or (q.modules != null and q.modules.size() > 0)">
               AND (
               <if test="q.moduleNone">wi.module IS NULL</if>
               <if test="q.moduleNone and q.modules != null and q.modules.size() > 0"> OR </if>
               <if test="q.modules != null and q.modules.size() > 0">
                   wi.module IN
                   <foreach collection="q.modules" item="value" open="(" separator="," close=")">#{value}</foreach>
               </if>
               )
            </if>
            <if test="q.priorities != null and q.priorities.size() > 0">
               AND wi.priority IN
               <foreach collection="q.priorities" item="value" open="(" separator="," close=")">#{value}</foreach>
            </if>
            <if test="q.labels != null and q.labels.size() > 0">
               AND (
               <foreach collection="q.labels" item="value" separator=" OR ">
                   wi.labels @&gt; ARRAY[#{value}]::text[]
               </foreach>
               )
            </if>
            <if test="q.q != null and q.q != ''">
               AND (wi.title ILIKE '%' || #{q.q} || '%'
                    OR wi.description ILIKE '%' || #{q.q} || '%'
                    OR wi.item_key ILIKE '%' || #{q.q} || '%')
            </if>
            <if test="q.createdFrom != null">
               AND wi.created_at &gt;= #{q.createdFrom}
            </if>
            <if test="q.createdToExclusive != null">
               AND wi.created_at &lt; #{q.createdToExclusive}
            </if>
            <if test="q.dueFrom != null">
               AND wi.due_date &gt;= #{q.dueFrom}
            </if>
            <if test="q.dueTo != null">
               AND wi.due_date &lt;= #{q.dueTo}
            </if>
            <if test="q.pendingVerification != null">
               <choose>
                 <when test="q.pendingVerification">
                   AND wi.type = 'BUG'
                   AND ws.verification = true
                 </when>
                 <otherwise>
                   AND ws.verification = false
                 </otherwise>
               </choose>
            </if>
            <if test="q.overdue != null">
               <choose>
                 <when test="q.overdue">
                   AND ws.category NOT IN ('done', 'canceled')
                   AND wi.due_date IS NOT NULL
                   AND wi.due_date &lt; #{q.today}
                 </when>
                 <otherwise>
                   AND NOT (ws.category NOT IN ('done', 'canceled')
                            AND wi.due_date IS NOT NULL
                            AND wi.due_date &lt; #{q.today})
                 </otherwise>
               </choose>
            </if>
            """;

    /**
     * 「我的工作项」/ 全局搜索的跨项目条件（不按 projectId 过滤）。
     *
     * <p>可见性：非系统管理员通过 {@code memberUserId} 限定为项目成员；
     * 系统管理员传 null，可搜索全部 ACTIVE 项目。归档项目不参与。</p>
     */
    static final String MY_WORK_WHERE = """
            <where>
               wi.deleted_at IS NULL
               AND p.status = 'ACTIVE'
            <if test="q.memberUserId != null">
               AND EXISTS (
                   SELECT 1 FROM project_member pm
                    WHERE pm.project_id = wi.project_id
                      AND pm.user_id = #{q.memberUserId})
            </if>
            <if test="q.userId != null">
               AND wi.assignee_id = #{q.userId}
            </if>
            <if test="q.stateCategories != null and q.stateCategories.size() > 0">
               AND ws.category IN
               <foreach collection="q.stateCategories" item="value" open="(" separator="," close=")">#{value}</foreach>
            </if>
            <if test="q.overdue">
               AND ws.category NOT IN ('done', 'canceled')
               AND wi.due_date IS NOT NULL
               AND wi.due_date &lt; #{q.today}
            </if>
            <if test="q.dueToday">
               AND ws.category NOT IN ('done', 'canceled')
               AND wi.due_date = #{q.today}
            </if>
            <if test="q.projectKey != null and q.projectKey != ''">
               AND p.key = #{q.projectKey}
            </if>
            <if test="q.q != null and q.q != ''">
               AND (wi.title ILIKE '%' || #{q.q} || '%'
                    OR wi.item_key ILIKE '%' || #{q.q} || '%')
            </if>
            </where>
            """;

    /**
     * 「我的工作项」排序；默认更新时间倒序，按截止日期排序时 NULLS LAST。
     */
    static final String MY_WORK_ORDER_BY = """
            ORDER BY
            <choose>
              <when test="q.sortField == 'priority'">CASE wi.priority WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END</when>
              <when test="q.sortField == 'dueDate'">wi.due_date</when>
              <when test="q.sortField == 'itemKey'">wi.seq</when>
              <otherwise>wi.updated_at</otherwise>
            </choose>
            <choose>
              <when test="q.sortDirection == 'asc'">ASC</when>
              <otherwise>DESC</otherwise>
            </choose>
            <if test="q.sortField == 'dueDate'">NULLS LAST</if>
            , wi.id DESC
            """;

    /**
     * 列表排序：字段白名单已由解析器校验；末尾补 id DESC 保证稳定分页。
     *
     * <p>{@code itemKey} 按 {@code wi.seq}（项目内自增序号）排序，不按
     * {@code wi.item_key} 字符串排序：后者字典序会把 PAY-100 排到 PAY-2 前面。
     * {@code state} 先按类别固定顺序（todo → doing → done → canceled），再按
     * {@code ws.sort}、{@code ws.id}：只按 sort 会让不同类别交错（例如「已完成」
     * 排在「进行中」之前）。{@code ws} 已由 {@link #VIEW_JOINS} 关联，无需补 JOIN。</p>
     */
    static final String ORDER_BY = """
            ORDER BY
            <choose>
              <when test="q.sortField == 'state'">
                CASE ws.category WHEN 'todo' THEN 0 WHEN 'doing' THEN 1 WHEN 'done' THEN 2 WHEN 'canceled' THEN 3 ELSE 4 END
                <choose>
                  <when test="q.sortDirection == 'asc'">ASC</when>
                  <otherwise>DESC</otherwise>
                </choose>,
                ws.sort
                <choose>
                  <when test="q.sortDirection == 'asc'">ASC</when>
                  <otherwise>DESC</otherwise>
                </choose>,
                ws.id
                <choose>
                  <when test="q.sortDirection == 'asc'">ASC</when>
                  <otherwise>DESC</otherwise>
                </choose>
              </when>
              <otherwise>
                <choose>
                  <when test="q.sortField == 'createdAt'">wi.created_at</when>
                  <when test="q.sortField == 'priority'">CASE wi.priority WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END</when>
                  <when test="q.sortField == 'dueDate'">wi.due_date</when>
                  <when test="q.sortField == 'itemKey'">wi.seq</when>
                  <otherwise>wi.updated_at</otherwise>
                </choose>
                <choose>
                  <when test="q.sortDirection == 'asc'">ASC</when>
                  <otherwise>DESC</otherwise>
                </choose>
                <if test="q.sortField == 'dueDate'">NULLS LAST</if>
              </otherwise>
            </choose>
            , wi.id DESC
            """;

    /**
     * 看板排序：先按状态类别分组（todo → doing → done → canceled），同类内按
     * 状态列顺序，再列内排序。
     *
     * <p>{@code BOARD_SORTS} 目前只允许 updatedAt/priority/dueDate，itemKey/state
     * 分支保留映射与列表保持一致，待看板列内排序扩展白名单时直接生效。</p>
     */
    static final String BOARD_ORDER_BY = """
            ORDER BY
            CASE ws.category WHEN 'todo' THEN 0 WHEN 'doing' THEN 1 WHEN 'done' THEN 2 WHEN 'canceled' THEN 3 ELSE 4 END ASC,
            ws.sort ASC, ws.id ASC,
            <choose>
              <when test="q.sortField == 'priority'">CASE wi.priority WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END</when>
              <when test="q.sortField == 'dueDate'">wi.due_date</when>
              <when test="q.sortField == 'itemKey'">wi.seq</when>
              <when test="q.sortField == 'state'">CASE ws.category WHEN 'todo' THEN 0 WHEN 'doing' THEN 1 WHEN 'done' THEN 2 WHEN 'canceled' THEN 3 ELSE 4 END, ws.sort, ws.id</when>
              <otherwise>wi.updated_at</otherwise>
            </choose>
            <choose>
              <when test="q.sortDirection == 'asc'">ASC</when>
              <otherwise>DESC</otherwise>
            </choose>
            <if test="q.sortField == 'dueDate'">NULLS LAST</if>
            , wi.id DESC
            """;
}