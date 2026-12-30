// SPDX-License-Identifier: MIT
package com.steadtrack.notification.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 邮件通知投递记录与重试队列实体（表 {@code notification_mail_delivery}，V23）。
 *
 * <p>记录每封通知邮件的目标地址、合并事件快照、投递状态、尝试次数、
 * 下次重试时间及最近失败原因，实现异步发送、失败指数退避与同工作项频率合并。</p>
 */
@Getter
@Setter
@TableName("notification_mail_delivery")
public class NotificationMailDelivery {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String recipientEmail;

    private String notificationType;

    private Long projectId;

    private Long itemId;

    private String itemKey;

    private String dedupeKey;

    private String coalesceKey;

    private String subject;

    /** JSONB 数组字符串，元素结构为 {@link MailEventSnapshot}。 */
    private String payloadEvents;

    private Integer mergedCount;

    /** {@link MailDeliveryStatus} 名称。 */
    private String status;

    private Integer attemptCount;

    private Integer maxAttempts;

    private OffsetDateTime nextAttemptAt;

    private String lastError;

    private OffsetDateTime sentAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;
}
