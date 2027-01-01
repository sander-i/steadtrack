// SPDX-License-Identifier: MIT
package com.steadtrack.project.repository;

import com.steadtrack.project.domain.IterationWorkItem;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * {@code iteration_work_item} 数据访问。
 */
@Mapper
public interface IterationWorkItemMapper {

    /**
     * 幂等挂载：同一迭代重复挂载同一工作项忽略。
     */
    @Insert("""
            INSERT INTO iteration_work_item (project_id, iteration_id, work_item_id, mounted_by)
            VALUES (#{projectId}, #{iterationId}, #{workItemId}, #{mountedBy})
            ON CONFLICT (iteration_id, work_item_id) DO NOTHING
            """)
    int insertIgnore(@Param("projectId") long projectId,
            @Param("iterationId") long iterationId,
            @Param("workItemId") long workItemId,
            @Param("mountedBy") Long mountedBy);

    @Select("""
            SELECT id, project_id, iteration_id, work_item_id, mounted_by, mounted_at
              FROM iteration_work_item
             WHERE iteration_id = #{iterationId}
             ORDER BY id
            """)
    List<IterationWorkItem> findByIterationId(@Param("iterationId") long iterationId);

    @Select("""
            SELECT work_item_id FROM iteration_work_item
             WHERE iteration_id = #{iterationId}
             ORDER BY id
            """)
    List<Long> findWorkItemIdsByIterationId(@Param("iterationId") long iterationId);

    @Delete("""
            DELETE FROM iteration_work_item
             WHERE project_id = #{projectId}
               AND iteration_id = #{iterationId}
               AND work_item_id = #{workItemId}
            """)
    int deleteLink(@Param("projectId") long projectId,
            @Param("iterationId") long iterationId,
            @Param("workItemId") long workItemId);

    @Delete("DELETE FROM iteration_work_item WHERE work_item_id = #{workItemId}")
    int deleteByWorkItemId(@Param("workItemId") long workItemId);

    @Delete("DELETE FROM iteration_work_item WHERE iteration_id = #{iterationId}")
    int deleteByIterationId(@Param("iterationId") long iterationId);
}
