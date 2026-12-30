// SPDX-License-Identifier: MIT
package com.steadtrack.project.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.project.domain.Iteration;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code iteration} 数据访问。
 *
 * <p>工作项计数由 {@code workitem} 模块的 {@code WorkItemStatsPort} 批量填充，
 * 本 Mapper 不直接查询 {@code work_item}（架构设计 §4.1 模块边界）。</p>
 */
@Mapper
public interface IterationMapper extends BaseMapper<Iteration> {

    /**
     * 项目全部迭代，按 sort、id 升序。
     */
    @Select("""
            SELECT * FROM iteration
             WHERE project_id = #{projectId}
             ORDER BY sort, id
            """)
    List<Iteration> findByProjectId(@Param("projectId") long projectId);

    /**
     * 按 ID + 项目查询（防跨项目越权）。
     */
    @Select("""
            SELECT * FROM iteration
             WHERE id = #{id} AND project_id = #{projectId}
            """)
    Iteration findById(@Param("id") long id, @Param("projectId") long projectId);

    /**
     * 项目内同名迭代数量，排除指定 ID（新建时传 0）。
     */
    @Select("""
            SELECT count(*) FROM iteration
             WHERE project_id = #{projectId} AND name = #{name} AND id <> #{excludeId}
            """)
    long countByName(@Param("projectId") long projectId,
            @Param("name") String name,
            @Param("excludeId") long excludeId);

    /**
     * 项目内 ACTIVE 迭代数量，排除指定 ID。
     *
     * <p>并发下两个请求可能同时通过该检查，最终由部分唯一索引
     * {@code uk_iteration_one_active} 兜底（→ 3015）。</p>
     */
    @Select("""
            SELECT count(*) FROM iteration
             WHERE project_id = #{projectId} AND status = 'ACTIVE' AND id <> #{excludeId}
            """)
    long countActive(@Param("projectId") long projectId, @Param("excludeId") long excludeId);

    /**
     * 更新全部可变字段；{@code updated_at} 由数据库触发器维护。
     */
    @Update("""
            UPDATE iteration
               SET name = #{name},
                   goal = #{goal},
                   status = #{status},
                   start_date = #{startDate},
                   end_date = #{endDate},
                   sort = #{sort},
                   updated_at = now()
             WHERE id = #{id} AND project_id = #{projectId}
            """)
    int updateIteration(@Param("id") long id,
            @Param("projectId") long projectId,
            @Param("name") String name,
            @Param("goal") String goal,
            @Param("status") String status,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            @Param("sort") int sort);

    /**
     * 物理删除迭代（调用前须完成引用校验）。
     */
    @Delete("DELETE FROM iteration WHERE id = #{id} AND project_id = #{projectId}")
    int deleteIteration(@Param("id") long id, @Param("projectId") long projectId);
}
