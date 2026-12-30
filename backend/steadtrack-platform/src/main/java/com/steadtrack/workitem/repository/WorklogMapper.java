// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.workitem.domain.Worklog;
import com.steadtrack.workitem.domain.WorklogViewRow;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code worklog} 数据访问（M3-2 W-01，设计 §3.3）。
 *
 * <p>工时是明细记录、物理删除，因此所有查询都不带软删条件。列表与合计共用
 * {@code item_id} 条件；工作项详情页的 {@code worklogHours} 由
 * {@link WorkItemSql} 的 LATERAL 聚合提供，不经过本 Mapper（避免 N+1）。</p>
 */
@Mapper
public interface WorklogMapper extends BaseMapper<Worklog> {

    /**
     * 工作项工时列表：{@code work_date DESC, id DESC}（与设计 §4.4 一致）。
     */
    @Select("""
            SELECT wl.id, wl.item_id, wl.user_id,
                   u.display_name AS user_name,
                   wl.work_date, wl.hours, wl.note, wl.created_at, wl.updated_at
              FROM worklog wl
              LEFT JOIN app_user u ON u.id = wl.user_id
             WHERE wl.item_id = #{itemId}
             ORDER BY wl.work_date DESC, wl.id DESC
            """)
    List<WorklogViewRow> findByItemId(@Param("itemId") long itemId);

    /**
     * 工作项工时合计；无记录时返回 0（保留 numeric 精度）。
     */
    @Select("SELECT COALESCE(sum(hours), 0) FROM worklog WHERE item_id = #{itemId}")
    BigDecimal sumHoursByItemId(@Param("itemId") long itemId);

    /**
     * 按 ID 查工时（含登记人昵称），用于编辑/删除后的响应与权限判定。
     */
    @Select("""
            SELECT wl.id, wl.item_id, wl.user_id,
                   u.display_name AS user_name,
                   wl.work_date, wl.hours, wl.note, wl.created_at, wl.updated_at
              FROM worklog wl
              LEFT JOIN app_user u ON u.id = wl.user_id
             WHERE wl.id = #{id}
            """)
    WorklogViewRow findViewById(@Param("id") long id);

    /**
     * 更新工时；{@code updated_at} 由数据库触发器维护，这里显式刷新以免依赖触发器开关。
     */
    @Update("""
            UPDATE worklog
               SET work_date = #{workDate},
                   hours = #{hours},
                   note = #{note},
                   updated_at = now()
             WHERE id = #{id}
            """)
    int updateWorklog(@Param("id") long id,
            @Param("workDate") LocalDate workDate,
            @Param("hours") BigDecimal hours,
            @Param("note") String note);

    /**
     * 物理删除；不存在返回 0（幂等由服务层处理）。
     */
    @Delete("DELETE FROM worklog WHERE id = #{id}")
    int deleteWorklog(@Param("id") long id);
}
