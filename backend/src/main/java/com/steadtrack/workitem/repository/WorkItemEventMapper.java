// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.workitem.domain.ActivityRow;
import com.steadtrack.workitem.domain.WorkItemEvent;
import com.steadtrack.workitem.domain.WorkItemEventViewRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * {@code work_item_event} 数据访问（只追加）。
 */
@Mapper
public interface WorkItemEventMapper extends BaseMapper<WorkItemEvent> {

    /**
     * 工作项事件分页，按 at DESC, id DESC（同微秒用 id 稳定排序）。
     */
    @Select("""
            SELECT e.id, e.field, e.old_value, e.new_value, e.actor_id,
                   u.display_name AS actor_name, e.at
              FROM work_item_event e
              LEFT JOIN app_user u ON u.id = e.actor_id
             WHERE e.item_id = #{itemId}
             ORDER BY e.at DESC, e.id DESC
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<WorkItemEventViewRow> pageByItemId(@Param("itemId") long itemId,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /**
     * 工作项事件总数（已删除工作项的历史仍可查）。
     */
    @Select("SELECT count(*) FROM work_item_event WHERE item_id = #{itemId}")
    long countByItemId(@Param("itemId") long itemId);

    /**
     * 项目 / 跨项目动态：最近事件 + 工作项与项目展示字段。
     *
     * <p>{@code projectId} 与 {@code memberUserId} 二选一：项目概览传项目 ID；
     * 工作台传 memberUserId（系统管理员传 null 表示全部可见项目）。</p>
     */
    @Select("""
            <script>
            SELECT e.id, wi.item_key, wi.title AS item_title,
                   p.key AS project_key, p.name AS project_name,
                   e.field, e.old_value, e.new_value,
                   e.actor_id, u.display_name AS actor_name, e.at
              FROM work_item_event e
              JOIN work_item wi ON wi.id = e.item_id
              JOIN project p ON p.id = wi.project_id
              LEFT JOIN app_user u ON u.id = e.actor_id
             WHERE wi.deleted_at IS NULL
               AND p.status = 'ACTIVE'
            <if test="projectId != null">
               AND wi.project_id = #{projectId}
            </if>
            <if test="memberUserId != null">
               AND EXISTS (
                   SELECT 1 FROM project_member pm
                    WHERE pm.project_id = wi.project_id
                      AND pm.user_id = #{memberUserId})
            </if>
             ORDER BY e.at DESC, e.id DESC
             LIMIT #{limit}
            </script>
            """)
    List<ActivityRow> listActivity(@Param("projectId") Long projectId,
            @Param("memberUserId") Long memberUserId,
            @Param("limit") int limit);
}