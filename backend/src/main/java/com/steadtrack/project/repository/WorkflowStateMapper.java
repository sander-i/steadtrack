// SPDX-License-Identifier: MIT
package com.steadtrack.project.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.project.domain.WorkflowState;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code workflow_state} 数据访问。
 */
@Mapper
public interface WorkflowStateMapper extends BaseMapper<WorkflowState> {

    /**
     * 项目全部状态，按 sort、id 升序（看板列顺序）。
     *
     * <p>工作项引用计数由 {@code workitem} 模块的 {@code WorkItemStatsPort}
     * 批量填充，本 SQL 不再直接查询 {@code work_item}。</p>
     */
    @Select("""
            SELECT * FROM workflow_state
             WHERE project_id = #{projectId}
             ORDER BY sort, id
            """)
    List<WorkflowState> findByProjectId(@Param("projectId") long projectId);

    /**
     * 按 ID + 项目查询状态（防跨项目越权）。
     */
    @Select("""
            SELECT * FROM workflow_state
             WHERE id = #{id} AND project_id = #{projectId}
            """)
    WorkflowState findById(@Param("id") long id, @Param("projectId") long projectId);

    /**
     * 项目默认待办状态：{@code category = 'todo' AND active = true} 中 sort、id 最小者。
     *
     * <p>创建工作项时的默认状态（FR-ITEM-01）；项目没有可用待办状态时返回 {@code null}，
     * 由调用方转 3021 / HTTP 409。</p>
     */
    @Select("""
            SELECT * FROM workflow_state
             WHERE project_id = #{projectId}
               AND category = 'todo'
               AND active = true
             ORDER BY sort, id
             LIMIT 1
            """)
    WorkflowState findDefaultTodoState(@Param("projectId") long projectId);

    /**
     * 项目默认进行中状态：{@code category = 'doing' AND active = true} 中 sort、id 最小者，
     * 可排除指定状态（验收不通过时排除「待验证」本身，STEADTRACK-20）。
     */
    @Select("""
            <script>
            SELECT * FROM workflow_state
             WHERE project_id = #{projectId}
               AND category = 'doing'
               AND active = true
            <if test="excludeStateId != null">
               AND id &lt;&gt; #{excludeStateId}
            </if>
             ORDER BY sort, id
             LIMIT 1
            </script>
            """)
    WorkflowState findDefaultDoingState(@Param("projectId") long projectId,
            @Param("excludeStateId") Long excludeStateId);

    /**
     * 项目默认已完成状态：{@code category = 'done' AND active = true} 中 sort、id 最小者。
     * 验收通过时进入该状态（STEADTRACK-20）；没有可用 done 状态时返回 {@code null}。
     */
    @Select("""
            SELECT * FROM workflow_state
             WHERE project_id = #{projectId}
               AND category = 'done'
               AND active = true
             ORDER BY sort, id
             LIMIT 1
            """)
    WorkflowState findDefaultDoneState(@Param("projectId") long projectId);

    /**
     * 项目启用中的验收状态（verification = true AND active = true）；
     * 未配置时返回 {@code null}，BUG 走普通工作流。
     */
    @Select("""
            SELECT * FROM workflow_state
             WHERE project_id = #{projectId}
               AND verification = true
               AND active = true
             ORDER BY sort, id
             LIMIT 1
            """)
    WorkflowState findVerificationState(@Param("projectId") long projectId);

    /**
     * 项目内启用中的验收状态数量，排除指定状态（新建时传 0）。
     */
    @Select("""
            SELECT count(*) FROM workflow_state
             WHERE project_id = #{projectId}
               AND verification = true
               AND active = true
               AND id <> #{excludeId}
            """)
    long countActiveVerificationStates(@Param("projectId") long projectId,
            @Param("excludeId") long excludeId);

    /**
     * 某类别状态数量（至少保留 1 个 done 的校验用）。
     */
    @Select("SELECT count(*) FROM workflow_state WHERE project_id = #{projectId} AND category = #{category}")
    long countByCategory(@Param("projectId") long projectId, @Param("category") String category);

    /**
     * 项目内同名状态数量，排除指定 ID（新建时传 0）。
     */
    @Select("""
            SELECT count(*) FROM workflow_state
             WHERE project_id = #{projectId} AND name = #{name} AND id <> #{excludeId}
            """)
    long countByName(@Param("projectId") long projectId,
            @Param("name") String name,
            @Param("excludeId") long excludeId);

    /**
     * 更新名称/排序/启用状态/验收标记；category 不可修改（ADR-09）。
     */
    @Update("""
            UPDATE workflow_state
               SET name = #{name},
                   sort = #{sort},
                   active = #{active},
                   verification = #{verification},
                   updated_at = now()
             WHERE id = #{id} AND project_id = #{projectId}
            """)
    int updateState(@Param("id") long id,
            @Param("projectId") long projectId,
            @Param("name") String name,
            @Param("sort") int sort,
            @Param("active") boolean active,
            @Param("verification") boolean verification);

    /**
     * 物理删除状态（调用前须完成引用与 done 类别校验）。
     */
    @Delete("DELETE FROM workflow_state WHERE id = #{id} AND project_id = #{projectId}")
    int deleteState(@Param("id") long id, @Param("projectId") long projectId);
}
