// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.workitem.domain.StageEffortAssignmentRow;
import com.steadtrack.workitem.domain.WorkItemStageAssignment;
import java.math.BigDecimal;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code work_item_stage_assignment} 数据访问（STEADTRACK-32）。
 *
 * <p>有效记录统一过滤 {@code removed_at IS NULL}；同一阶段同一人工成员的有效唯一性
 * 由部分唯一索引 {@code uq_stage_human_assignee} 兜底，AI 聚合行由
 * {@code uq_stage_ai_assignee} 兜底。</p>
 */
@Mapper
public interface WorkItemStageAssignmentMapper extends BaseMapper<WorkItemStageAssignment> {

    String SELECT_VIEW = """
            SELECT a.id, a.item_id, a.project_id, a.stage, a.assignee_type, a.user_id,
                   u.display_name AS user_name, a.executor_name,
                   a.base_estimated_hours, a.buffer_hours, a.estimated_hours, a.actual_hours,
                   a.source, a.ai_job_id, a.note, a.version,
                   a.created_by, a.updated_by, a.removed_at, a.removed_by,
                   a.created_at, a.updated_at
              FROM work_item_stage_assignment a
              LEFT JOIN app_user u ON u.id = a.user_id
            """;

    /**
     * 需求全部有效记录：AI 聚合行在前，人工行按创建顺序（id）升序。
     */
    @Select(SELECT_VIEW + """
             WHERE a.item_id = #{itemId} AND a.removed_at IS NULL
             ORDER BY CASE WHEN a.assignee_type = 'AI' THEN 0 ELSE 1 END, a.id ASC
            """)
    List<StageEffortAssignmentRow> findActiveByItemId(@Param("itemId") long itemId);

    /**
     * 单阶段全部有效记录（AI 在前，人工按 id 升序）。
     */
    @Select(SELECT_VIEW + """
             WHERE a.item_id = #{itemId} AND a.stage = #{stage} AND a.removed_at IS NULL
             ORDER BY CASE WHEN a.assignee_type = 'AI' THEN 0 ELSE 1 END, a.id ASC
            """)
    List<StageEffortAssignmentRow> findActiveByItemIdAndStage(@Param("itemId") long itemId,
            @Param("stage") String stage);

    /**
     * 单阶段某人工成员的有效记录；不存在返回 {@code null}。
     */
    @Select(SELECT_VIEW + """
             WHERE a.item_id = #{itemId} AND a.stage = #{stage}
               AND a.assignee_type = 'HUMAN' AND a.user_id = #{userId}
               AND a.removed_at IS NULL
             LIMIT 1
            """)
    StageEffortAssignmentRow findActiveHuman(@Param("itemId") long itemId,
            @Param("stage") String stage, @Param("userId") long userId);

    /**
     * 单阶段 AI 聚合有效记录；不存在返回 {@code null}。
     */
    @Select(SELECT_VIEW + """
             WHERE a.item_id = #{itemId} AND a.stage = #{stage}
               AND a.assignee_type = 'AI' AND a.removed_at IS NULL
             LIMIT 1
            """)
    StageEffortAssignmentRow findActiveAi(@Param("itemId") long itemId,
            @Param("stage") String stage);

    /**
     * 更新人工工时（乐观锁条件；调用方已锁 {@code work_item} 行串行化）。
     */
    @Update("""
            UPDATE work_item_stage_assignment
               SET base_estimated_hours = #{base},
                   buffer_hours = #{buffer},
                   estimated_hours = #{estimated},
                   actual_hours = #{actual},
                   note = #{note},
                   updated_by = #{updatedBy},
                   updated_at = now(),
                   version = version + 1
             WHERE id = #{id}
               AND version = #{expectedVersion}
               AND removed_at IS NULL
            """)
    int updateHuman(@Param("id") long id,
            @Param("expectedVersion") long expectedVersion,
            @Param("base") BigDecimal base,
            @Param("buffer") BigDecimal buffer,
            @Param("estimated") BigDecimal estimated,
            @Param("actual") BigDecimal actual,
            @Param("note") String note,
            @Param("updatedBy") long updatedBy);

    /**
     * 人工指派软删除；只影响目标行，历史保留。
     */
    @Update("""
            UPDATE work_item_stage_assignment
               SET removed_at = now(),
                   removed_by = #{removedBy},
                   updated_by = #{removedBy},
                   updated_at = now(),
                   version = version + 1
             WHERE id = #{id} AND removed_at IS NULL
            """)
    int softDeleteHuman(@Param("id") long id, @Param("removedBy") long removedBy);

    /**
     * 更新 AI 聚合行；{@code ai_job_id} 无外键。
     */
    @Update("""
            UPDATE work_item_stage_assignment
               SET executor_name = #{executorName},
                   base_estimated_hours = #{base},
                   buffer_hours = #{buffer},
                   estimated_hours = #{estimated},
                   actual_hours = #{actual},
                   ai_job_id = #{aiJobId},
                   updated_at = now(),
                   version = version + 1
             WHERE id = #{id} AND removed_at IS NULL
            """)
    int updateAi(@Param("id") long id,
            @Param("executorName") String executorName,
            @Param("base") BigDecimal base,
            @Param("buffer") BigDecimal buffer,
            @Param("estimated") BigDecimal estimated,
            @Param("actual") BigDecimal actual,
            @Param("aiJobId") Long aiJobId);
}
