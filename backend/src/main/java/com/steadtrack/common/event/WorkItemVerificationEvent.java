// SPDX-License-Identifier: MIT
package com.steadtrack.common.event;

import java.time.OffsetDateTime;

/**
 * BUG 验收结果领域事件（STEADTRACK-20）：由 {@code workitem} 发布、{@code notification} 监听。
 *
 * <p>与 {@link WorkItemDomainEvent} 分开：验收结果需要结论与备注，放进通用
 * 工作项事件会把字段语义搅乱；通知模块按自己的收件人规则（修复人）处理。</p>
 *
 * @param itemId         工作项 ID
 * @param projectId      项目 ID
 * @param itemKey        工作项编号（冗余，避免监听端再查）
 * @param actorId        验证人用户 ID
 * @param actorName      验证人昵称
 * @param conclusion     PASS / FAIL
 * @param note           验证备注 / 打回原因（可空）
 * @param verificationId 验证记录 ID，用于通知去重
 * @param eventId        {@code work_item_event.id}（field='verification'）
 * @param at             事件时间
 */
public record WorkItemVerificationEvent(
        long itemId,
        long projectId,
        String itemKey,
        long actorId,
        String actorName,
        String conclusion,
        String note,
        long verificationId,
        long eventId,
        OffsetDateTime at) {
}
