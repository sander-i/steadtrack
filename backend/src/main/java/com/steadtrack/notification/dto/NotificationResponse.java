// SPDX-License-Identifier: MIT
package com.steadtrack.notification.dto;

import com.steadtrack.notification.domain.Notification;
import java.time.OffsetDateTime;

/**
 * 通知响应（设计 §4.6）。{@code id}/{@code actorId} 为 {@code Long}，
 * 由全局 Jackson 配置输出为字符串，避免前端精度丢失。
 *
 * @param id         通知 ID
 * @param type       类型
 * @param title      标题快照
 * @param body       正文快照
 * @param link       跳转路径
 * @param projectKey 项目 key（可空：项目已删除时为空）
 * @param itemKey    工作项编号（可空）
 * @param actorId    操作人 ID（可空）
 * @param actorName  操作人昵称快照（可空）
 * @param read       是否已读
 * @param readAt     已读时间
 * @param createdAt  创建时间
 */
public record NotificationResponse(
        Long id,
        String type,
        String title,
        String body,
        String link,
        String projectKey,
        String itemKey,
        Long actorId,
        String actorName,
        boolean read,
        OffsetDateTime readAt,
        OffsetDateTime createdAt) {

    /**
     * 实体 → 响应；{@code projectKey} 由调用方补齐（实体只存 projectId）。
     */
    public static NotificationResponse from(Notification n, String projectKey) {
        return new NotificationResponse(
                n.getId(),
                n.getType(),
                n.getTitle(),
                n.getBody(),
                n.getLink(),
                projectKey,
                n.getItemKey(),
                n.getActorId(),
                n.getActorName(),
                n.getReadAt() != null,
                n.getReadAt(),
                n.getCreatedAt());
    }
}
