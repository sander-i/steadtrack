// SPDX-License-Identifier: MIT
package com.steadtrack.project.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.project.domain.Milestone;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code milestone} 数据访问。
 *
 * <p>工作项计数由 {@code workitem} 模块的 {@code WorkItemStatsPort} 批量填充，
 * 本 Mapper 不直接查询 {@code work_item}（架构设计 §4.1 模块边界）。</p>
 */
@Mapper
public interface MilestoneMapper extends BaseMapper<Milestone> {

    /**
     * 项目全部里程碑，按 sort、id 升序。
     */
    @Select("""
            SELECT * FROM milestone
             WHERE project_id = #{projectId}
             ORDER BY sort, id
            """)
    List<Milestone> findByProjectId(@Param("projectId") long projectId);

    /**
     * 按 ID + 项目查询（防跨项目越权）。
     */
    @Select("""
            SELECT * FROM milestone
             WHERE id = #{id} AND project_id = #{projectId}
            """)
    Milestone findById(@Param("id") long id, @Param("projectId") long projectId);

    /**
     * 项目内同名里程碑数量，排除指定 ID（新建时传 0）。
     */
    @Select("""
            SELECT count(*) FROM milestone
             WHERE project_id = #{projectId} AND name = #{name} AND id <> #{excludeId}
            """)
    long countByName(@Param("projectId") long projectId,
            @Param("name") String name,
            @Param("excludeId") long excludeId);

    /**
     * 更新全部可变字段；{@code reached} 与 {@code reached_at} 必须同时传，
     * 数据库 {@code ck_milestone_reached} 会再次校验。
     */
    @Update("""
            UPDATE milestone
               SET name = #{name},
                   description = #{description},
                   due_date = #{dueDate},
                   reached = #{reached},
                   reached_at = #{reachedAt},
                   sort = #{sort},
                   updated_at = now()
             WHERE id = #{id} AND project_id = #{projectId}
            """)
    int updateMilestone(@Param("id") long id,
            @Param("projectId") long projectId,
            @Param("name") String name,
            @Param("description") String description,
            @Param("dueDate") LocalDate dueDate,
            @Param("reached") boolean reached,
            @Param("reachedAt") OffsetDateTime reachedAt,
            @Param("sort") int sort);

    /**
     * 物理删除里程碑（调用前须完成引用校验）。
     */
    @Delete("DELETE FROM milestone WHERE id = #{id} AND project_id = #{projectId}")
    int deleteMilestone(@Param("id") long id, @Param("projectId") long projectId);
}
