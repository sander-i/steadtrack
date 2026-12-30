// SPDX-License-Identifier: MIT
package com.steadtrack.common.event;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 批量工作项事件（M3 §4.4.1 / Q-04）：一次批量请求汇总为按收件人合并的通知。
 *
 * <p>批量操作每条一个独立事务，若逐条发布单条事件会让收件人收到 N 条通知；
 * 因此 {@code BatchService} 在循环结束后发布<b>一个</b>本事件，
 * {@code NotificationService} 按 {@code perUserItemKeys} 为每个收件人生成一条汇总通知。</p>
 *
 * <p>放在 {@code common} 的理由同 {@link WorkItemDomainEvent}。</p>
 *
 * @param type             ASSIGNED / STATE_CHANGED
 * @param batchId          批量请求内生成的 UUID，用于 dedupe_key
 * @param projectId        项目 ID
 * @param projectKey       项目 key（文案用）
 * @param actorId          操作人用户 ID
 * @param actorName        操作人昵称快照
 * @param perUserItemKeys  收件人 → 涉及的工作项 key 列表（已按收件人合并）
 * @param at               事件发生时间
 */
public record BatchWorkItemEvent(
        Type type,
        String batchId,
        long projectId,
        String projectKey,
        long actorId,
        String actorName,
        Map<Long, List<String>> perUserItemKeys,
        OffsetDateTime at) {

    public BatchWorkItemEvent {
        perUserItemKeys = perUserItemKeys == null ? Map.of() : Map.copyOf(perUserItemKeys);
    }

    /**
     * 批量事件类型：只覆盖会产生通知的两类；{@code priority} 变更不产生通知。
     */
    public enum Type {
        ASSIGNED,
        STATE_CHANGED
    }
}
