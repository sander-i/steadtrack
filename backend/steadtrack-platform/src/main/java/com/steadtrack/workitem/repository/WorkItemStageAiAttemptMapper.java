// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.workitem.domain.WorkItemStageAiAttempt;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code work_item_stage_ai_attempt} 数据访问（STEADTRACK-32 AI 幂等明细）。
 */
@Mapper
public interface WorkItemStageAiAttemptMapper extends BaseMapper<WorkItemStageAiAttempt> {

    /**
     * 按唯一键查 attempt。
     */
    @Select("""
            SELECT * FROM work_item_stage_ai_attempt
             WHERE item_id = #{itemId}
               AND stage = #{stage}
               AND ai_job_id = #{aiJobId}
               AND attempt_key = #{attemptKey}
            """)
    WorkItemStageAiAttempt findOne(@Param("itemId") long itemId,
            @Param("stage") String stage,
            @Param("aiJobId") long aiJobId,
            @Param("attemptKey") String attemptKey);

    /**
     * 某需求某阶段全部 attempt，按 id 升序（聚合时由服务层按上报时间选最新有效预估）。
     */
    @Select("""
            SELECT * FROM work_item_stage_ai_attempt
             WHERE item_id = #{itemId} AND stage = #{stage}
             ORDER BY id ASC
            """)
    List<WorkItemStageAiAttempt> findByItemStage(@Param("itemId") long itemId,
            @Param("stage") String stage);

    /**
     * 更新 attempt 的上报字段；created_at 保持首次插入时间。
     */
    @Update("""
            UPDATE work_item_stage_ai_attempt
               SET actual_seconds = #{actualSeconds},
                   actual_reported_at = #{actualReportedAt},
                   base_estimated_hours = #{base},
                   buffer_hours = #{buffer},
                   estimated_hours = #{estimated},
                   estimate_reported_at = #{estimateReportedAt},
                   updated_at = now()
             WHERE id = #{id}
            """)
    int updateAttempt(@Param("id") long id,
            @Param("actualSeconds") Long actualSeconds,
            @Param("actualReportedAt") java.time.OffsetDateTime actualReportedAt,
            @Param("base") java.math.BigDecimal base,
            @Param("buffer") java.math.BigDecimal buffer,
            @Param("estimated") java.math.BigDecimal estimated,
            @Param("estimateReportedAt") java.time.OffsetDateTime estimateReportedAt);
}
