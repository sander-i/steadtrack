// SPDX-License-Identifier: MIT
package com.steadtrack.notification.domain;

import java.time.OffsetDateTime;

/**
 * 序列化存储在 {@code notification_mail_delivery.payload_events} 中的单条通知快照。
 *
 * <p>同一工作项短时间内产生的多条通知事件会按顺序追加到同一条投递记录中，
 * 渲染邮件时既可展示单条详情，也可合并渲染为多条动态摘要。</p>
 *
 * @param type      通知类型名称（{@link NotificationType#name()}）
 * @param itemKey   工作项编号，批量汇总场景可为空
 * @param actorName 操作人名称快照
 * @param title     通知标题快照
 * @param body      通知正文摘要，可为空
 * @param link      站内相对路径（如 {@code /projects/PAY/items/PAY-12#comment-88}）
 * @param createdAt 通知生成时间
 */
public record MailEventSnapshot(
        String type,
        String itemKey,
        String actorName,
        String title,
        String body,
        String link,
        OffsetDateTime createdAt) {
}
