// SPDX-License-Identifier: MIT
package com.steadtrack.project.repository;

import com.steadtrack.project.domain.ProjectIterationStageSetting;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code project_iteration_stage_setting} 数据访问。
 */
@Mapper
public interface ProjectIterationStageSettingMapper {

    /**
     * 为项目补齐缺失的七阶段默认行（幂等）。
     */
    @Insert("""
            INSERT INTO project_iteration_stage_setting (project_id, stage_code, enabled, version)
            SELECT #{projectId}, s.stage_code, true, 0
              FROM (VALUES ('DEV'), ('SELF_TEST'), ('INTEGRATION_TEST'),
                           ('PRODUCT_ACCEPTANCE'), ('PRE_RELEASE_VERIFY'),
                           ('GRAY'), ('RELEASED')) AS s(stage_code)
            ON CONFLICT (project_id, stage_code) DO NOTHING
            """)
    int ensureDefaults(@Param("projectId") long projectId);

    @Select("""
            SELECT project_id, stage_code, enabled, updated_by, updated_at, version
              FROM project_iteration_stage_setting
             WHERE project_id = #{projectId}
             ORDER BY stage_code
            """)
    List<ProjectIterationStageSetting> findByProjectId(@Param("projectId") long projectId);

    @Select("""
            SELECT project_id, stage_code, enabled, updated_by, updated_at, version
              FROM project_iteration_stage_setting
             WHERE project_id = #{projectId}
             ORDER BY stage_code
               FOR UPDATE
            """)
    List<ProjectIterationStageSetting> lockByProjectId(@Param("projectId") long projectId);

    @Update("""
            UPDATE project_iteration_stage_setting
               SET enabled = #{enabled},
                   updated_by = #{updatedBy},
                   updated_at = now(),
                   version = #{version}
             WHERE project_id = #{projectId} AND stage_code = #{stageCode}
            """)
    int updateStage(@Param("projectId") long projectId,
            @Param("stageCode") String stageCode,
            @Param("enabled") boolean enabled,
            @Param("updatedBy") Long updatedBy,
            @Param("version") long version);
}
