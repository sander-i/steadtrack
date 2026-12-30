// SPDX-License-Identifier: MIT
package com.steadtrack.notification.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 站内通知实体（表 {@code notification}，V8）。
 *
 * <p>本表没有 {@code version}/{@code updated_at}/{@code deleted_at}：
 * 通知只在生成时写入、读时标记已读，删除为物理删除，因此不继承
 * {@link com.steadtrack.common.mybatis.BaseEntity}。</p>
 *
 * <p>{@code title}/{@code body}/{@code actorName} 均为生成时快照，
 * 不随后续工作项或用户资料变化（设计 §3.1）。</p>
 */
@Getter
@Setter
@TableName("notification")
public class Notification {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 收件人。 */
    private Long userId;

    /** {@link NotificationType} 名称。 */
    private String type;

    private Long projectId;

    private Long itemId;

    private String itemKey;

    private Long commentId;

    private Long actorId;

    private String actorName;

    private String title;

    private String body;

    /** 前端跳转路径，如 {@code /projects/PAY/items/PAY-12#comment-88}。 */
    private String link;

    /** 幂等去重键；见设计 §3.2。 */
    private String dedupeKey;

    /** NULL = 未读。 */
    private OffsetDateTime readAt;

    private OffsetDateTime createdAt;

    /**
     * 项目 key，非数据库列：列表查询 LEFT JOIN project 带出，避免响应组装时
     * 再按 projectId 批量查一次。
     */
    @TableField(exist = false)
    private String projectKey;
}
