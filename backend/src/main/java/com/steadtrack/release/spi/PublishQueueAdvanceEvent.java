// SPDX-License-Identifier: MIT
package com.steadtrack.release.spi;

/**
 * 发布队列推进通知事件。
 *
 * <p>用于在队头联合迭代集被取消、成员变更退回或移出队列后，解耦通知
 * {@code PublishQueueService} 在事务提交后或统一锁序下检查并推进后续排队集合。</p>
 *
 * @param projectId 所属项目 ID
 * @param baseRef 目标基线引用（如 {@code refs/heads/main}）
 * @param reason 触发推进的事件原因说明
 */
public record PublishQueueAdvanceEvent(
        long projectId,
        String baseRef,
        String reason) {
}
