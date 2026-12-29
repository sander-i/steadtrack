// SPDX-License-Identifier: MIT
package com.steadtrack.notification.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.steadtrack.notification.domain.NotificationMailDelivery;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * {@code notification_mail_delivery} 数据访问（STEADTRACK-1）。
 *
 * <p>配合部分唯一索引 {@code uk_nmd_pending_coalesce} 与 {@code uk_nmd_user_dedupe}，
 * 提供并发安全的同工作项事件合并、幂等建单与原子认领投递能力。</p>
 */
@Mapper
public interface NotificationMailDeliveryMapper extends BaseMapper<NotificationMailDelivery> {

    /**
     * 若同一用户在合并窗口内已有尚未尝试发送（{@code status = 'PENDING' AND attempt_count = 0}）
     * 的同 {@code coalesce_key} 记录，则将新事件追加到 {@code payload_events} JSONB 数组。
     *
     * <p>刻意不推迟 {@code next_attempt_at}，保证首条事件在固定合并窗口到期后必会发出。</p>
     *
     * @return 1 = 合并成功；0 = 无可合并的待发记录
     */
    @Update("""
            UPDATE notification_mail_delivery
               SET payload_events = payload_events || CAST(#{eventArrayJson} AS jsonb),
                   merged_count   = merged_count + 1,
                   subject        = LEFT('[SteadTrack] ' || COALESCE(NULLIF(item_key, ''), '工作项')
                                         || ' 有 ' || (merged_count + 1) || ' 条新动态', 256),
                   updated_at     = #{now}
             WHERE user_id = #{userId}
               AND coalesce_key = #{coalesceKey}
               AND status = 'PENDING'
               AND attempt_count = 0
            """)
    int appendToPendingCoalesce(@Param("userId") long userId,
            @Param("coalesceKey") String coalesceKey,
            @Param("eventArrayJson") String eventArrayJson,
            @Param("now") OffsetDateTime now);

    /**
     * 幂等插入新投递任务；命中唯一约束（重复 dedupe_key 或并发产生同 coalesce_key）时跳过。
     *
     * @return 1 = 新增；0 = 冲突跳过
     */
    @Insert("""
            INSERT INTO notification_mail_delivery
                (user_id, recipient_email, notification_type, project_id, item_id, item_key,
                 dedupe_key, coalesce_key, subject, payload_events, merged_count, status,
                 attempt_count, max_attempts, next_attempt_at, created_at, updated_at)
            VALUES
                (#{d.userId}, #{d.recipientEmail}, #{d.notificationType}, #{d.projectId},
                 #{d.itemId}, #{d.itemKey}, #{d.dedupeKey}, #{d.coalesceKey}, #{d.subject},
                 CAST(#{d.payloadEvents} AS jsonb), #{d.mergedCount}, #{d.status},
                 #{d.attemptCount}, #{d.maxAttempts}, #{d.nextAttemptAt},
                 #{d.createdAt}, #{d.updatedAt})
            ON CONFLICT DO NOTHING
            """)
    @Options(useGeneratedKeys = true, keyProperty = "d.id")
    int insertIgnore(@Param("d") NotificationMailDelivery delivery);

    /**
     * 查询已到期的待投递记录 ID，按计划投递时间升序。
     */
    @Select("""
            SELECT id
              FROM notification_mail_delivery
             WHERE status = 'PENDING'
               AND next_attempt_at <= #{now}
             ORDER BY next_attempt_at ASC, id ASC
             LIMIT #{limit}
            """)
    List<Long> findDuePendingIds(@Param("now") OffsetDateTime now, @Param("limit") int limit);

    /**
     * 原子认领待发记录：置为 {@code SENDING} 并递增尝试次数。
     *
     * @return 1 = 认领成功；0 = 已被其它线程认领或状态已变
     */
    @Update("""
            UPDATE notification_mail_delivery
               SET status = 'SENDING',
                   attempt_count = attempt_count + 1,
                   updated_at = #{now}
             WHERE id = #{id}
               AND status = 'PENDING'
            """)
    int claimForSending(@Param("id") long id, @Param("now") OffsetDateTime now);

    /**
     * 标记投递成功。
     */
    @Update("""
            UPDATE notification_mail_delivery
               SET status = 'SENT',
                   sent_at = #{sentAt},
                   last_error = NULL,
                   updated_at = #{sentAt}
             WHERE id = #{id}
            """)
    int markSent(@Param("id") long id, @Param("sentAt") OffsetDateTime sentAt);

    /**
     * 投递失败且仍有重试机会：回退为 {@code PENDING} 并设置下次退避时间。
     */
    @Update("""
            UPDATE notification_mail_delivery
               SET status = 'PENDING',
                   next_attempt_at = #{nextAttemptAt},
                   last_error = #{lastError},
                   updated_at = #{now}
             WHERE id = #{id}
            """)
    int markRetryPending(@Param("id") long id,
            @Param("nextAttemptAt") OffsetDateTime nextAttemptAt,
            @Param("lastError") String lastError,
            @Param("now") OffsetDateTime now);

    /**
     * 达到最大尝试次数，标记终态失败。
     */
    @Update("""
            UPDATE notification_mail_delivery
               SET status = 'FAILED',
                   last_error = #{lastError},
                   updated_at = #{now}
             WHERE id = #{id}
            """)
    int markFailed(@Param("id") long id,
            @Param("lastError") String lastError,
            @Param("now") OffsetDateTime now);

    /**
     * 回收滞留超时的 {@code SENDING} 记录（未达最大尝试次数时回到 PENDING 重试）。
     */
    @Update("""
            UPDATE notification_mail_delivery
               SET status = 'PENDING',
                   next_attempt_at = #{now},
                   last_error = COALESCE(last_error, '投递任务超时自动重试'),
                   updated_at = #{now}
             WHERE status = 'SENDING'
               AND updated_at < #{before}
               AND attempt_count < max_attempts
            """)
    int recoverStuckSendingToPending(@Param("before") OffsetDateTime before,
            @Param("now") OffsetDateTime now);

    /**
     * 回收滞留超时且已达最大尝试次数的 {@code SENDING} 记录为 {@code FAILED}。
     */
    @Update("""
            UPDATE notification_mail_delivery
               SET status = 'FAILED',
                   last_error = COALESCE(last_error, '投递任务超时且已达最大重试次数'),
                   updated_at = #{now}
             WHERE status = 'SENDING'
               AND updated_at < #{before}
               AND attempt_count >= max_attempts
            """)
    int recoverStuckSendingToFailed(@Param("before") OffsetDateTime before,
            @Param("now") OffsetDateTime now);

    /**
     * 清理超过保留期的终态（{@code SENT} / {@code FAILED}）投递记录。
     */
    @Delete("""
            DELETE FROM notification_mail_delivery
             WHERE status IN ('SENT', 'FAILED')
               AND updated_at < #{before}
            """)
    int deleteTerminalBefore(@Param("before") OffsetDateTime before);
}
