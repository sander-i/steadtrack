// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.common.mybatis.typehandler.StringArrayTypeHandler;
import com.steadtrack.workitem.domain.FacetCountRow;
import com.steadtrack.workitem.domain.GroupItemCountRow;
import com.steadtrack.workitem.domain.IterationRefRow;
import com.steadtrack.workitem.domain.MyWorkQuery;
import com.steadtrack.workitem.domain.MyWorkSummaryRow;
import com.steadtrack.workitem.domain.ProjectItemCountRow;
import com.steadtrack.workitem.domain.StateItemCountRow;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemChainRow;
import com.steadtrack.workitem.domain.WorkItemLinkRow;
import com.steadtrack.workitem.domain.WorkItemQuery;
import com.steadtrack.workitem.domain.WorkItemUpdate;
import com.steadtrack.workitem.domain.WorkItemViewRow;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.cursor.Cursor;
import org.apache.ibatis.mapping.ResultSetType;

/**
 * {@code work_item} 数据访问。
 *
 * <p>软删除由显式 SQL 处理：详情查询<b>包含</b>已删除行（用于恢复与 4002 判定），
 * 列表、看板与计数只统计 {@code deleted_at IS NULL}。</p>
 *
 * <p>P4 的列表筛选/排序/分页为动态 SQL（{@code <script>} + {@code <if>} + {@code <foreach>}），
 * 列与 JOIN 抽到 {@link WorkItemSql}，确保详情/列表/看板/子项返回一致字段。</p>
 */
@Mapper
public interface WorkItemMapper extends BaseMapper<WorkItem> {

    /**
     * 按编号查工作项（包含已软删；item_key 全局唯一）。
     */
    @Select("SELECT * FROM work_item WHERE item_key = #{itemKey}")
    WorkItem findByItemKey(@Param("itemKey") String itemKey);

    /**
     * 按 ID 查工作项（包含已软删），用于冲突后重读与父子链上溯。
     */
    @Select("SELECT * FROM work_item WHERE id = #{id}")
    WorkItem findByIdIncludingDeleted(@Param("id") long id);

    /**
     * 按 ID 行锁工作项（{@code SELECT ... FOR UPDATE}，包含已软删行）。
     *
     * <p>STEADTRACK-32 阶段工时写操作先锁本行，串行化同一需求上的人工/AI 预估变更与
     * {@code estimate_hours} 回写，避免并发覆盖。</p>
     */
    @Select("SELECT * FROM work_item WHERE id = #{id} FOR UPDATE")
    WorkItem lockById(@Param("id") long id);

    /**
     * 阶段工时汇总回写 {@code estimate_hours}（STEADTRACK-32）。
     *
     * <p>不做版本条件（调用方已持有行锁）；递增 {@code version}，使持有旧版本的
     * 普通 PATCH 能感知派生字段变化。{@code estimateHours} 可为 {@code null}。</p>
     */
    @Update("""
            UPDATE work_item
               SET estimate_hours = #{estimateHours},
                   version = version + 1,
                   updated_at = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int updateEstimateHours(@Param("id") long id,
            @Param("estimateHours") java.math.BigDecimal estimateHours);

    /**
     * 列表筛选 + 排序 + 分页（只含未删除）。
     *
     * <p>本方法定义 {@code workItemViewMap}，后续返回 {@link WorkItemViewRow} 的方法
     * 通过 {@code @ResultMap} 复用；{@code labels} 显式指定 PostgreSQL 数组类型处理器。</p>
     */
    @Results(id = "workItemViewMap", value = {
            @Result(column = "labels", property = "labels",
                    typeHandler = StringArrayTypeHandler.class)
    })
    @Select("<script>SELECT " + WorkItemSql.VIEW_COLUMNS + WorkItemSql.VIEW_JOINS
            + WorkItemSql.SEARCH_WHERE + WorkItemSql.ORDER_BY
            + " LIMIT #{q.limit} OFFSET #{q.offset}</script>")
    List<WorkItemViewRow> search(@Param("q") WorkItemQuery query);

    /**
     * 与 {@link #search} 相同条件的总数（分页与 count 用同一套条件）。
     */
    @Select("<script>SELECT count(*) FROM work_item wi"
            + " JOIN workflow_state ws ON ws.id = wi.state_id"
            + WorkItemSql.SEARCH_WHERE + "</script>")
    long countSearch(@Param("q") WorkItemQuery query);

    /**
     * 跨项目「我的工作项」/ 全局搜索（M6）：只含未删除、ACTIVE 项目。
     *
     * <p>{@code q.userId} 为空时是全局搜索；非空时只看指派给该用户的工作项。
     * 可见性由 {@code q.memberUserId} 控制（系统管理员为 null）。</p>
     */
    @ResultMap("workItemViewMap")
    @Select("<script>SELECT " + WorkItemSql.VIEW_COLUMNS + WorkItemSql.VIEW_JOINS
            + WorkItemSql.MY_WORK_WHERE + WorkItemSql.MY_WORK_ORDER_BY
            + " LIMIT #{q.limit} OFFSET #{q.offset}</script>")
    List<WorkItemViewRow> searchMyWork(@Param("q") MyWorkQuery query);

    /**
     * 与 {@link #searchMyWork} 相同条件的总数。
     */
    @Select("<script>SELECT count(*) FROM work_item wi"
            + " JOIN project p ON p.id = wi.project_id"
            + " JOIN workflow_state ws ON ws.id = wi.state_id"
            + WorkItemSql.MY_WORK_WHERE + "</script>")
    long countMyWork(@Param("q") MyWorkQuery query);

    /**
     * 工作台摘要：指派给我且未完成的工作项总数 / 逾期 / 今日到期。
     */
    @Select("""
            <script>
            SELECT count(*) FILTER (WHERE ws.category NOT IN ('done', 'canceled')) AS pending,
                   count(*) FILTER (WHERE ws.category NOT IN ('done', 'canceled')
                                      AND wi.due_date IS NOT NULL
                                      AND wi.due_date &lt; #{today}) AS overdue,
                   count(*) FILTER (WHERE ws.category NOT IN ('done', 'canceled')
                                      AND wi.due_date = #{today}) AS due_today
              FROM work_item wi
              JOIN project p ON p.id = wi.project_id
              JOIN workflow_state ws ON ws.id = wi.state_id
             WHERE wi.deleted_at IS NULL
               AND p.status = 'ACTIVE'
               AND wi.assignee_id = #{userId}
            <if test="memberUserId != null">
               AND EXISTS (
                   SELECT 1 FROM project_member pm
                    WHERE pm.project_id = wi.project_id
                      AND pm.user_id = #{memberUserId})
            </if>
            </script>
            """)
    MyWorkSummaryRow summary(
            @Param("userId") long userId,
            @Param("memberUserId") Long memberUserId,
            @Param("today") java.time.LocalDate today);

    /**
     * 与 {@link #search} 完全相同的筛选/排序，但以服务端游标流式返回（P6 CSV 导出）。
     *
     * <p>必须在外层事务中消费：PostgreSQL 驱动在 {@code autoCommit=false} 且
     * {@code fetchSize>0} 时使用游标分批取数，避免把 10 万行一次性载入内存。
     * 调用方负责 close（try-with-resources）。</p>
     */
    @Options(fetchSize = 500, resultSetType = ResultSetType.FORWARD_ONLY)
    @ResultMap("workItemViewMap")
    @Select("<script>SELECT " + WorkItemSql.VIEW_COLUMNS + WorkItemSql.VIEW_JOINS
            + WorkItemSql.SEARCH_WHERE + WorkItemSql.ORDER_BY + "</script>")
    Cursor<WorkItemViewRow> cursorSearch(@Param("q") WorkItemQuery query);

    /**
     * 看板数据：同一套筛选条件，不翻页；按状态列顺序 + 列内排序返回，
     * 由服务层按泳道/列分组并截断。
     */
    @ResultMap("workItemViewMap")
    @Select("<script>SELECT " + WorkItemSql.VIEW_COLUMNS + WorkItemSql.VIEW_JOINS
            + WorkItemSql.SEARCH_WHERE + WorkItemSql.BOARD_ORDER_BY + "</script>")
    List<WorkItemViewRow> listForBoard(@Param("q") WorkItemQuery query);

    /**
     * 子项列表（只含未删除），按创建时间、ID 升序。
     */
    @ResultMap("workItemViewMap")
    @Select("SELECT " + WorkItemSql.VIEW_COLUMNS + WorkItemSql.VIEW_JOINS
            + " WHERE wi.parent_id = #{parentId} AND wi.deleted_at IS NULL"
            + " ORDER BY wi.created_at ASC, wi.id ASC")
    List<WorkItemViewRow> listChildren(@Param("parentId") long parentId);

    /**
     * 详情查询：一次 JOIN 带出项目 key、状态名/类别、负责人与报告人展示字段、
     * 父项信息、子项进度与评论数（避免 N+1）。
     */
    @ResultMap("workItemViewMap")
    @Select("SELECT " + WorkItemSql.VIEW_COLUMNS + WorkItemSql.VIEW_JOINS
            + " WHERE wi.item_key = #{itemKey}")
    WorkItemViewRow findByItemKeyView(@Param("itemKey") String itemKey);

    /**
     * 按 ID 查详情（写入后回读）。
     */
    @ResultMap("workItemViewMap")
    @Select("SELECT " + WorkItemSql.VIEW_COLUMNS + WorkItemSql.VIEW_JOINS
            + " WHERE wi.id = #{id}")
    WorkItemViewRow findViewById(@Param("id") long id);

    /**
     * 条件更新（乐观锁）：影响行数 0 表示版本不匹配或已被并发删除。
     *
     * <p>{@code closed_at} 同事务维护：非 done → done 写 {@code now()}，done → 非 done
     * 置 NULL，done → done 或状态未变保持原值（架构设计 §5.5）。</p>
     */
    @Update("""
            UPDATE work_item
               SET title = #{c.title},
                   description = #{c.description},
                   state_id = #{c.stateId},
                   parent_id = #{c.parentId},
                   priority = #{c.priority},
                   severity = #{c.severity},
                   affected_scope = #{c.affectedScope},
                   fix_version = #{c.fixVersion},
                   assignee_id = #{c.assigneeId},
                   iteration_id = #{c.iterationId},
                   milestone_id = #{c.milestoneId},
                   module = #{c.module},
                   labels = #{c.labels,typeHandler=com.steadtrack.common.mybatis.typehandler.StringArrayTypeHandler},
                   estimate_hours = #{c.estimateHours},
                   start_date = #{c.startDate},
                   due_date = #{c.dueDate},
                   closed_at = CASE
                       WHEN #{c.stateChanged} AND #{c.newStateDone} AND NOT #{c.oldStateDone}
                           THEN now()
                       WHEN #{c.stateChanged} AND #{c.oldStateDone} AND NOT #{c.newStateDone}
                           THEN NULL
                       ELSE closed_at
                   END,
                   version = version + 1,
                   updated_at = now()
             WHERE id = #{c.id}
               AND version = #{c.expectedVersion}
               AND deleted_at IS NULL
            """)
    int updateWithVersion(@Param("c") WorkItemUpdate update);

    /**
     * 仅改状态（验收结论提交用，STEADTRACK-20）：乐观锁 + done 类别维护 closed_at。
     *
     * <p>验收通过进入 done 写 {@code now()}；不通过打回 doing 置 NULL。</p>
     */
    @Update("""
            UPDATE work_item
               SET state_id = #{stateId},
                   closed_at = CASE WHEN #{newStateDone} THEN now() ELSE NULL END,
                   version = version + 1,
                   updated_at = now()
             WHERE id = #{id}
               AND version = #{expectedVersion}
               AND deleted_at IS NULL
            """)
    int updateStateWithVersion(@Param("id") long id,
            @Param("expectedVersion") long expectedVersion,
            @Param("stateId") long stateId,
            @Param("newStateDone") boolean newStateDone);

    /**
     * 设置/清除父项（FR-ITEM-05）。不做版本条件：父子操作本身不带 If-Match，
     * 但仍递增 version，保证后续 PATCH 能感知变化。
     */
    @Update("""
            UPDATE work_item
               SET parent_id = #{parentId}, version = version + 1, updated_at = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int updateParentId(@Param("id") long id, @Param("parentId") Long parentId);

    /**
     * 父项当前未删除子项数；{@code excludeId} 用于「改挂」时不把子项自身计入。
     */
    @Select("""
            <script>
            SELECT count(*) FROM work_item
             WHERE parent_id = #{parentId} AND deleted_at IS NULL
            <if test="excludeId != null">
               AND id &lt;&gt; #{excludeId}
            </if>
            </script>
            """)
    long countChildren(@Param("parentId") long parentId, @Param("excludeId") Long excludeId);

    /**
     * 未删除直接子项 ID（STEADTRACK-18 层级高度计算）。
     */
    @Select("""
            SELECT id FROM work_item
             WHERE parent_id = #{parentId} AND deleted_at IS NULL
            """)
    List<Long> findChildIds(@Param("parentId") long parentId);

    /**
     * 批量查询父链节点（STEADTRACK-18）：未删除行，只取上溯字段。
     */
    @Select("""
            <script>
            SELECT id, item_key, title, type, parent_id
              FROM work_item
             WHERE deleted_at IS NULL
               AND id IN
               <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<WorkItemChainRow> findChainNodes(@Param("ids") Collection<Long> ids);

    /**
     * 软删除（If-Match 缺省时使用）：并发更新不阻塞，删除以当前版本为准。
     */
    @Update("""
            UPDATE work_item
               SET deleted_at = now(), version = version + 1, updated_at = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int softDelete(@Param("id") long id);

    /**
     * 软删除（If-Match 携带时使用）：版本不匹配返回 0 → 409。
     */
    @Update("""
            UPDATE work_item
               SET deleted_at = now(), version = version + 1, updated_at = now()
             WHERE id = #{id} AND version = #{expectedVersion} AND deleted_at IS NULL
            """)
    int softDeleteWithVersion(@Param("id") long id, @Param("expectedVersion") long expectedVersion);

    /**
     * 恢复软删除：只对已删除行生效（幂等由服务层处理）。
     */
    @Update("""
            UPDATE work_item
               SET deleted_at = NULL, version = version + 1, updated_at = now()
             WHERE id = #{id} AND deleted_at IS NOT NULL
            """)
    int restore(@Param("id") long id);

    /**
     * 引用指定状态的工作项数（含软删，与 3023 口径一致）。
     */
    @Select("SELECT count(*) FROM work_item WHERE state_id = #{stateId}")
    long countByStateId(@Param("stateId") long stateId);

    /**
     * 项目内各状态引用数（含软删）。
     */
    @Select("""
            SELECT state_id, count(*) AS item_count
              FROM work_item
             WHERE project_id = #{projectId}
             GROUP BY state_id
            """)
    List<StateItemCountRow> stateItemCounts(@Param("projectId") long projectId);

    /**
     * 批量项目计数：itemCount = 未删除；doneItemCount = 未删除且 category='done'。
     */
    @Select("""
            <script>
            SELECT wi.project_id AS project_id,
                   count(*) AS item_count,
                   count(*) FILTER (WHERE ws.category = 'done') AS done_item_count
              FROM work_item wi
              JOIN workflow_state ws ON ws.id = wi.state_id
             WHERE wi.deleted_at IS NULL
               AND wi.project_id IN
               <foreach collection="projectIds" item="projectId" open="(" separator="," close=")">
                   #{projectId}
               </foreach>
             GROUP BY wi.project_id
            </script>
            """)
    List<ProjectItemCountRow> countsByProjectIds(@Param("projectIds") Collection<Long> projectIds);

    /**
     * 批量迭代计数：itemCount = 未删除；doneItemCount = 未删除且 category='done'。
     *
     * <p>只返回有工作项的迭代；调用方用 {@code getOrDefault} 补 0。</p>
     */
    @Select("""
            <script>
            SELECT iwi.iteration_id AS iteration_id,
                   count(DISTINCT wi.id) AS item_count,
                   count(DISTINCT wi.id) FILTER (WHERE ws.category = 'done') AS done_item_count
              FROM iteration_work_item iwi
              JOIN work_item wi ON wi.id = iwi.work_item_id
              JOIN workflow_state ws ON ws.id = wi.state_id
             WHERE wi.deleted_at IS NULL
               AND iwi.iteration_id IN
               <foreach collection="iterationIds" item="iterationId" open="(" separator="," close=")">
                   #{iterationId}
               </foreach>
             GROUP BY iwi.iteration_id
            </script>
            """)
    List<GroupItemCountRow> countsByIterationIds(
            @Param("iterationIds") Collection<Long> iterationIds);

    /**
     * 批量里程碑计数：口径同 {@link #countsByIterationIds}。
     */
    @Select("""
            <script>
            SELECT wi.milestone_id AS milestone_id,
                   count(*) AS item_count,
                   count(*) FILTER (WHERE ws.category = 'done') AS done_item_count
              FROM work_item wi
              JOIN workflow_state ws ON ws.id = wi.state_id
             WHERE wi.deleted_at IS NULL
               AND wi.milestone_id IN
               <foreach collection="milestoneIds" item="milestoneId" open="(" separator="," close=")">
                   #{milestoneId}
               </foreach>
             GROUP BY wi.milestone_id
            </script>
            """)
    List<GroupItemCountRow> countsByMilestoneIds(
            @Param("milestoneIds") Collection<Long> milestoneIds);

    /**
     * 模块候选（facets）：项目内未删除工作项的 {@code module} 去重计数。
     *
     * <p>空串 / 纯空白不算有效模块；按使用次数倒序、取值升序，最多 100 个。</p>
     */
    @Select("""
            SELECT module AS value, count(*) AS item_count
              FROM work_item
             WHERE project_id = #{projectId}
               AND deleted_at IS NULL
               AND module IS NOT NULL
               AND btrim(module) <> ''
             GROUP BY module
             ORDER BY item_count DESC, value ASC
             LIMIT 100
            """)
    List<FacetCountRow> moduleFacets(@Param("projectId") long projectId);

    /**
     * 标签候选（facets）：{@code unnest} 展开 {@code text[]} 后去重计数。
     *
     * <p>同一工作项内重复标签只计一次；NULL / 空串 / 纯空白标签忽略；
     * 按使用次数倒序、取值升序，最多 100 个。</p>
     */
    @Select("""
            SELECT l.label AS value, count(DISTINCT wi.id) AS item_count
              FROM work_item wi
              CROSS JOIN LATERAL unnest(wi.labels) AS l(label)
             WHERE wi.project_id = #{projectId}
               AND wi.deleted_at IS NULL
               AND l.label IS NOT NULL
               AND btrim(l.label) <> ''
             GROUP BY l.label
             ORDER BY item_count DESC, value ASC
             LIMIT 100
            """)
    List<FacetCountRow> labelFacets(@Param("projectId") long projectId);

    /**
     * 当前项目下指定 ID 的未删除工作项摘要（迭代挂载校验）。
     */
    @Select("""
            <script>
            SELECT id, item_key, title, type
              FROM work_item
             WHERE project_id = #{projectId}
               AND deleted_at IS NULL
               AND id IN
               <foreach collection="itemIds" item="id" open="(" separator="," close=")">#{id}</foreach>
             ORDER BY id
            </script>
            """)
    List<WorkItemLinkRow> findActiveLinkRows(@Param("projectId") long projectId,
            @Param("itemIds") Collection<Long> itemIds);

    /**
     * 迭代已挂载的未删除工作项摘要。
     */
    @Select("""
            SELECT wi.id, wi.item_key, wi.title, wi.type
              FROM iteration_work_item iwi
              JOIN work_item wi ON wi.id = iwi.work_item_id
             WHERE iwi.project_id = #{projectId}
               AND iwi.iteration_id = #{iterationId}
               AND wi.deleted_at IS NULL
             ORDER BY wi.id
            """)
    List<WorkItemLinkRow> findMountedLinkRows(@Param("projectId") long projectId,
            @Param("iterationId") long iterationId);

    /**
     * 工作项自身及所有后代挂载的去重迭代（递归 CTE，深度上限 19）。
     */
    @Select("""
            WITH RECURSIVE sub AS (
                SELECT id, 0 AS depth
                  FROM work_item
                 WHERE id = #{itemId}
                UNION ALL
                SELECT c.id, sub.depth + 1
                  FROM work_item c
                  JOIN sub ON c.parent_id = sub.id
                 WHERE c.deleted_at IS NULL
                   AND sub.depth BETWEEN 0 AND 19
            )
            SELECT DISTINCT i.id, i.name, i.status, i.base_branch
              FROM sub
              JOIN iteration_work_item iwi ON iwi.work_item_id = sub.id
              JOIN iteration i ON i.id = iwi.iteration_id
             ORDER BY i.id
            """)
    List<IterationRefRow> findMountedIterationsInSubtree(@Param("itemId") long itemId);
}