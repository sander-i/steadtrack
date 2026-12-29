// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.workitem.domain.Comment;
import com.steadtrack.workitem.domain.CommentViewRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code comment} 数据访问（FR-ITEM-06）。
 *
 * <p>列表包含已软删评论（前端显示占位），因此分页与计数都不带
 * {@code deleted_at IS NULL}；软删只影响正文展示与 {@code commentCount}。</p>
 */
@Mapper
public interface CommentMapper extends BaseMapper<Comment> {

    /**
     * 按 ID 查评论（包含已软删），用于 4020 / 4021 / 4022 判定。
     */
    @Select("SELECT * FROM comment WHERE id = #{id}")
    Comment findByIdIncludingDeleted(@Param("id") long id);

    /**
     * 工作项评论分页：按 created_at DESC, id DESC（第 1 页为最新 20 条）；
     * 已删评论仍返回（正文由服务层置空）。
     */
    @Select("""
            SELECT c.id, c.item_id, c.author_id,
                   u.display_name AS author_name, u.avatar_url AS author_avatar_url,
                   c.body, c.edited_at, c.created_at, c.updated_at, c.deleted_at
              FROM comment c
              LEFT JOIN app_user u ON u.id = c.author_id
             WHERE c.item_id = #{itemId}
             ORDER BY c.created_at DESC, c.id DESC
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<CommentViewRow> pageByItemId(@Param("itemId") long itemId,
            @Param("limit") int limit,
            @Param("offset") long offset);

    /**
     * 评论总数（含已删；与列表口径一致）。
     */
    @Select("SELECT count(*) FROM comment WHERE item_id = #{itemId}")
    long countByItemId(@Param("itemId") long itemId);

    /**
     * 编辑正文：{@code edited_at} 只在首次编辑时写入，后续保留首次值。
     */
    @Update("""
            UPDATE comment
               SET body = #{body},
                   edited_at = COALESCE(edited_at, now()),
                   updated_at = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int updateBody(@Param("id") long id, @Param("body") String body);

    /**
     * 软删除；已删除时返回 0（幂等由服务层处理）。
     */
    @Update("""
            UPDATE comment
               SET deleted_at = now(), updated_at = now()
             WHERE id = #{id} AND deleted_at IS NULL
            """)
    int softDelete(@Param("id") long id);
}