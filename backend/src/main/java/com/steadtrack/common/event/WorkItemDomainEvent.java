// SPDX-License-Identifier: MIT
package com.steadtrack.common.event;

import java.time.OffsetDateTime;

/**
 * 工作项单条领域事件（M3 §4.3）：由 {@code workitem} 发布、{@code notification} 监听。
 *
 * <p>放在 {@code common} 是因为 {@code workitem} 不能依赖 {@code notification}
 * （ArchUnit 规则），事件类是两者唯一允许的共同契约。本类只使用 JDK 类型，
 * {@code common} 不因此反向依赖任何业务模块。</p>
 *
 * <p>状态名与工作项快照<b>不</b>随事件携带：发布方只需 ID，展示文案由
 * {@code NotificationService} 在监听时查询，保持发布点改动最小。</p>
 *
 * @param type         事件类型
 * @param itemId       工作项 ID
 * @param projectId    项目 ID
 * @param itemKey      工作项编号（冗余，避免监听端再查一次）
 * @param actorId      操作人用户 ID
 * @param actorName    操作人昵称快照
 * @param oldAssigneeId 变更前负责人（可空）
 * @param newAssigneeId 变更后负责人（可空）
 * @param oldStateId   变更前状态 ID（可空）
 * @param newStateId   变更后状态 ID（可空）
 * @param oldStateName 变更前状态名（可空，当前发布点不填）
 * @param newStateName 变更后状态名（可空，当前发布点不填）
 * @param commentId    评论 ID（仅 COMMENTED / 含评论的事件）
 * @param commentBody  评论正文（仅 COMMENTED，供 @ 解析与正文摘要）
 * @param eventId      {@code work_item_event.id}，用于 dedupe_key 区分不同次操作
 * @param at           事件发生时间
 */
public record WorkItemDomainEvent(
        Type type,
        long itemId,
        long projectId,
        String itemKey,
        long actorId,
        String actorName,
        Long oldAssigneeId,
        Long newAssigneeId,
        Long oldStateId,
        Long newStateId,
        String oldStateName,
        String newStateName,
        Long commentId,
        String commentBody,
        long eventId,
        OffsetDateTime at) {

    /**
     * 单条事件类型；{@code MENTIONED} 不在此列——它由评论正文解析产生，
     * 不是独立的领域事件。
     */
    public enum Type {
        ASSIGNED,
        STATE_CHANGED,
        COMMENTED,
        RESTORED
    }
}
