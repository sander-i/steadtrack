// SPDX-License-Identifier: MIT
package com.steadtrack.notification.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.notification.domain.Notification;
import com.steadtrack.notification.dto.NotificationPageQuery;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code notification} 数据访问。
 *
 * <p>去重写入用 {@code ON CONFLICT DO NOTHING} 而不是捕获
 * {@code DuplicateKeyException}：PostgreSQL 一旦语句报唯一冲突，整个事务会被
 * 标记为 aborted，后续语句全部失败。ON CONFLICT 让「重复即跳过」成为正常路径，
 * 也保证并发下的幂等。</p>
 */
@Mapper
public interface NotificationMapper extends BaseMapper<Notification> {

    /**
     * 幂等插入：命中 {@code uk_notification_dedupe} 时跳过。
     *
     * @return 1 = 新增；0 = 已存在（重复触发）
     */
    @Insert("""
            INSERT INTO notification
                (user_id, type, project_id, item_id, item_key, comment_id,
                 actor_id, actor_name, title, body, link, dedupe_key, created_at)
            VALUES
                (#{n.userId}, #{n.type}, #{n.projectId}, #{n.itemId}, #{n.itemKey},
                 #{n.commentId}, #{n.actorId}, #{n.actorName}, #{n.title}, #{n.body},
                 #{n.link}, #{n.dedupeKey}, #{n.createdAt})
            ON CONFLICT (user_id, dedupe_key) WHERE dedupe_key IS NOT NULL DO NOTHING
            """)
    int insertIgnore(@Param("n") Notification notification);

    /**
     * 标记单条已读：只允许本人，且只对未读行生效（幂等）。
     *
     * @return 1 = 本次由未读变已读；0 = 已读或非本人
     */
    @Update("""
            UPDATE notification
               SET read_at = now()
             WHERE id = #{id} AND user_id = #{userId} AND read_at IS NULL
            """)
    int markRead(@Param("id") long id, @Param("userId") long userId);

    /**
     * 全部已读；{@code projectKey} 为空时作用于该用户全部未读通知。
     */
    @Update("""
            <script>
            UPDATE notification
               SET read_at = now()
             WHERE user_id = #{userId} AND read_at IS NULL
            <if test="projectKey != null and projectKey != ''">
               AND project_id = (SELECT id FROM project
                                  WHERE key = #{projectKey} AND deleted_at IS NULL)
            </if>
            </script>
            """)
    int markAllRead(@Param("userId") long userId, @Param("projectKey") String projectKey);

    /**
     * 未读数：走 {@code idx_notification_user_unread} 部分索引。
     */
    @Select("SELECT count(*) FROM notification WHERE user_id = #{userId} AND read_at IS NULL")
    long countUnread(@Param("userId") long userId);

    /**
     * 列表查询（设计 §4.6）：status / 项目 / 类型组合过滤，按时间倒序。
     */
    @Select("""
            <script>
            SELECT n.*, p.key AS project_key
              FROM notification n
              LEFT JOIN project p ON p.id = n.project_id
             WHERE n.user_id = #{userId}
            <if test="q.unreadOnly">
               AND n.read_at IS NULL
            </if>
            <if test="q.projectKey != null and q.projectKey != ''">
               AND p.key = #{q.projectKey}
            </if>
            <if test="q.types != null and q.types.size() > 0">
               AND n.type IN
               <foreach collection="q.types" item="t" open="(" separator="," close=")">
                   #{t}
               </foreach>
            </if>
             ORDER BY n.created_at DESC, n.id DESC
             LIMIT #{q.limit} OFFSET #{q.offset}
            </script>
            """)
    List<Notification> search(@Param("q") NotificationPageQuery query,
            @Param("userId") long userId);

    /**
     * 与 {@link #search} 相同条件的总数。
     */
    @Select("""
            <script>
            SELECT count(*)
              FROM notification n
              LEFT JOIN project p ON p.id = n.project_id
             WHERE n.user_id = #{userId}
            <if test="q.unreadOnly">
               AND n.read_at IS NULL
            </if>
            <if test="q.projectKey != null and q.projectKey != ''">
               AND p.key = #{q.projectKey}
            </if>
            <if test="q.types != null and q.types.size() > 0">
               AND n.type IN
               <foreach collection="q.types" item="t" open="(" separator="," close=")">
                   #{t}
               </foreach>
            </if>
            </script>
            """)
    long countSearch(@Param("q") NotificationPageQuery query,
            @Param("userId") long userId);

    /**
     * 物理删除：只允许本人。服务层已先判定 6001/6002，这里再带一次 user_id
     * 作为纵深防御。
     */
    @Delete("DELETE FROM notification WHERE id = #{id} AND user_id = #{userId}")
    int deleteByIdAndUser(@Param("id") long id, @Param("userId") long userId);

    /**
     * 清理已读通知（设计 §4.9）：{@code read_at} 早于保留期。
     */
    @Delete("""
            DELETE FROM notification
             WHERE read_at IS NOT NULL AND read_at < #{before}
            """)
    int deleteReadBefore(@Param("before") OffsetDateTime before);

    /**
     * 清理僵尸未读（设计 §4.9）：{@code created_at} 早于保留期且仍未读。
     */
    @Delete("""
            DELETE FROM notification
             WHERE read_at IS NULL AND created_at < #{before}
            """)
    int deleteUnreadBefore(@Param("before") OffsetDateTime before);
}
