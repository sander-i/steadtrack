// SPDX-License-Identifier: MIT
package com.steadtrack.project.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code project} 数据访问。
 *
 * <p>所有查询显式带 {@code deleted_at IS NULL}（架构设计 §5.7.1 的折中方案）。</p>
 */
@Mapper
public interface ProjectMapper extends BaseMapper<Project> {

    /**
     * 按 key 查询未删除项目。
     */
    @Select("SELECT * FROM project WHERE key = #{key} AND deleted_at IS NULL")
    Project findByKey(@Param("key") String key);

    /**
     * 按 ID 查询未删除项目。
     */
    @Select("SELECT * FROM project WHERE id = #{id} AND deleted_at IS NULL")
    Project findByIdActive(@Param("id") long id);

    /**
     * 全部 ACTIVE 且未删除项目（统计夜间任务 / 管理员「全部项目」范围）。
     */
    @Select("""
            SELECT * FROM project
             WHERE deleted_at IS NULL AND status = 'ACTIVE'
             ORDER BY id
            """)
    List<Project> findActive();

    /**
     * 用户参与的 ACTIVE 且未删除项目（普通用户「全部项目」统计范围）。
     */
    @Select("""
            SELECT p.* FROM project p
             WHERE p.deleted_at IS NULL
               AND p.status = 'ACTIVE'
               AND EXISTS (
                   SELECT 1 FROM project_member pm
                    WHERE pm.project_id = p.id AND pm.user_id = #{userId})
             ORDER BY p.id
            """)
    List<Project> findActiveForMember(@Param("userId") long userId);

    /**
     * 项目列表：status 为 {@code null} 时不按状态过滤（调用方传 ALL）；
     * 缺省值由服务层归一为 ACTIVE，非系统管理员通过 memberUserId 限定「我参与的项目」。
     *
     * <p>成员数在同一条 SQL 中用相关子查询算出；工作项计数由
     * {@code workitem} 模块的 {@code WorkItemStatsPort} 批量填充，
     * 本模块不再直接查询 {@code work_item}。</p>
     */
    @Select("""
            <script>
            SELECT p.*,
                   (SELECT count(*) FROM project_member pm WHERE pm.project_id = p.id)
                       AS member_count
              FROM project p
             WHERE p.deleted_at IS NULL
            <if test="status != null">
               AND p.status = #{status}
            </if>
            <if test="memberUserId != null">
               AND p.id IN (SELECT project_id FROM project_member WHERE user_id = #{memberUserId})
            </if>
            <if test="keyword != null and keyword != ''">
               AND (p.key ILIKE CONCAT('%', #{keyword}, '%')
                    OR p.name ILIKE CONCAT('%', #{keyword}, '%'))
            </if>
             ORDER BY
            <choose>
              <when test="sortField == 'name'">p.name</when>
              <when test="sortField == 'key'">p.key</when>
              <otherwise>p.updated_at</otherwise>
            </choose>
            <choose>
              <when test="sortDirection == 'asc'">ASC</when>
              <otherwise>DESC</otherwise>
            </choose>
            , p.id DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<ProjectRow> search(@Param("status") String status,
            @Param("memberUserId") Long memberUserId,
            @Param("keyword") String keyword,
            @Param("sortField") String sortField,
            @Param("sortDirection") String sortDirection,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /**
     * 与 {@link #search} 相同条件的总数；status 为 {@code null} 时不按状态过滤。
     */
    @Select("""
            <script>
            SELECT count(*) FROM project
             WHERE deleted_at IS NULL
            <if test="status != null">
               AND status = #{status}
            </if>
            <if test="memberUserId != null">
               AND id IN (SELECT project_id FROM project_member WHERE user_id = #{memberUserId})
            </if>
            <if test="keyword != null and keyword != ''">
               AND (key ILIKE CONCAT('%', #{keyword}, '%')
                    OR name ILIKE CONCAT('%', #{keyword}, '%'))
            </if>
            </script>
            """)
    long countSearch(@Param("status") String status,
            @Param("memberUserId") Long memberUserId,
            @Param("keyword") String keyword);

    /**
     * 更新基本信息（PATCH）。description 允许置 NULL（清空）。
     */
    @Update("""
            UPDATE project
               SET name = #{name},
                   description = #{description},
                   owner_id = #{ownerId},
                   bug_verification_four_eyes = #{bugVerificationFourEyes},
                   updated_at = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int updateBasic(@Param("id") long id,
            @Param("name") String name,
            @Param("description") String description,
            @Param("ownerId") long ownerId,
            @Param("bugVerificationFourEyes") boolean bugVerificationFourEyes);

    /**
     * 归档：仅 ACTIVE 项目可归档（并发兜底）。
     */
    @Update("""
            UPDATE project
               SET status = 'ARCHIVED',
                   archived_at = now(),
                   updated_at = now()
             WHERE id = #{id} AND deleted_at IS NULL AND status = 'ACTIVE'
            """)
    int archive(@Param("id") long id);

    /**
     * 工作项取号（FR-ITEM-01 / 架构设计 §5.6）：单条语句完成加锁、自增、返回。
     *
     * <p>必须与 {@code INSERT work_item} 同事务：回滚时计数器一并回滚，不产生空洞。
     * PostgreSQL 对同一行的并发 UPDATE 串行化，因此天然无重号。</p>
     *
     * @return 自增后的 {@code seq_counter}；项目不存在/已删除时返回 {@code null}
     */
    @Select("""
            UPDATE project
               SET seq_counter = seq_counter + 1,
                   updated_at = now()
             WHERE id = #{projectId} AND deleted_at IS NULL
            RETURNING seq_counter
            """)
    Long nextSeq(@Param("projectId") long projectId);
}
