// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import com.steadtrack.common.event.BatchWorkItemEvent;
import com.steadtrack.common.event.WorkItemDomainEvent;
import com.steadtrack.common.event.WorkItemVerificationEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 通知事件监听（设计 §4.3）：业务事务<b>提交后</b>同步生成通知。
 *
 * <p>三个刻意的选择：</p>
 * <ol>
 *   <li>{@code AFTER_COMMIT}：通知失败不能回滚业务（评论已写入，通知丢了可接受）。</li>
 *   <li>不加 {@code @Async}：现有架构无调度线程池，通知量小（每次 ≤ 项目成员数），
 *       同步执行语义最简单，失败也只记日志。</li>
 *   <li>{@code fallbackExecution = true}：批量事件在循环结束后发布，此时已无外层
 *       事务；测试直调也可能无事务。没有它这些场景会被静默跳过。</li>
 * </ol>
 *
 * <p>异常全部吞掉：监听器抛异常会冒泡到发布方（AFTER_COMMIT 阶段），
 * 表现为「业务成功但接口报错」，比丢一条通知更糟。</p>
 */
@Component
public class NotificationEventListener {

    private static final Logger log = LoggerFactory.getLogger(NotificationEventListener.class);

    private final NotificationService notificationService;

    public NotificationEventListener(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onWorkItemEvent(WorkItemDomainEvent event) {
        try {
            notificationService.handle(event);
        } catch (RuntimeException ex) {
            log.warn("notification handling failed type={} itemId={}",
                    event == null ? null : event.type(),
                    event == null ? null : event.itemId(), ex);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onWorkItemVerificationEvent(WorkItemVerificationEvent event) {
        try {
            notificationService.handle(event);
        } catch (RuntimeException ex) {
            log.warn("verification notification handling failed itemId={}",
                    event == null ? null : event.itemId(), ex);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBatchWorkItemEvent(BatchWorkItemEvent event) {
        try {
            notificationService.handle(event);
        } catch (RuntimeException ex) {
            log.warn("batch notification handling failed type={} batchId={}",
                    event == null ? null : event.type(),
                    event == null ? null : event.batchId(), ex);
        }
    }
}
