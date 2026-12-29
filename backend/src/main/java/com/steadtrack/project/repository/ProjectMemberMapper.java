// SPDX-License-Identifier: MIT
package com.steadtrack.project.repository;

import com.steadtrack.project.domain.ProjectMember;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code project_member} 数据访问。
 *
 * <p>复合主键 {@code (project_id, user_id)}，全部使用显式 SQL，不使用
 * {@code BaseMapper} 的按 id 方法。</p>
 */
@Mapper
public interface ProjectMemberMapper {

    /**
     * 查单个成员。
     */
    @Select("SELECT * FROM project_member WHERE project_id = #{projectId} AND user_id = #{userId}")
    ProjectMember find(@Param("projectId") long projectId, @Param("userId") long userId);

    /**
     * 查角色；非成员返回 {@code null}。
     */
    @Select("SELECT role FROM project_member WHERE project_id = #{projectId} AND user_id = #{userId}")
    String findRole(@Param("projectId") long projectId, @Param("userId") long userId);

    /**
     * 项目全部成员（排序在服务层按角色 + 用户名完成）。
     */
    @Select("SELECT * FROM project_member WHERE project_id = #{projectId}")
    List<ProjectMember> findByProjectId(@Param("projectId") long projectId);

    /**
     * 项目成员数（项目列表/详情计数用）。
     */
    @Select("SELECT count(*) FROM project_member WHERE project_id = #{projectId}")
    long countByProjectId(@Param("projectId") long projectId);

    /**
     * 新增成员；{@code created_at} 走数据库默认值。
     */
    @Insert("""
            INSERT INTO project_member (project_id, user_id, role)
            VALUES (#{projectId}, #{userId}, #{role})
            """)
    int insert(@Param("projectId") long projectId,
            @Param("userId") long userId,
            @Param("role") String role);

    /**
     * 修改成员角色。
     */
    @Update("""
            UPDATE project_member SET role = #{role}
             WHERE project_id = #{projectId} AND user_id = #{userId}
            """)
    int updateRole(@Param("projectId") long projectId,
            @Param("userId") long userId,
            @Param("role") String role);

    /**
     * 移除成员；不存在时返回 0（幂等）。
     */
    @Delete("DELETE FROM project_member WHERE project_id = #{projectId} AND user_id = #{userId}")
    int delete(@Param("projectId") long projectId, @Param("userId") long userId);
}
