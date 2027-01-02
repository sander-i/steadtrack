// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 邮件通知定时派发与重试调度器（STEADTRACK-1）。
 *
 * <p>周期扫描 {@code notification_mail_delivery} 中已到期（合并窗口到期或退避重试到期）的
 * 待发记录，并提交给独立虚拟线程异步投递。总开关关闭时内部直接返回，不产生数据库查询。</p>
 */
@Component
public class NotificationMailDispatchJob {

    private static final Logger log = LoggerFactory.getLogger(NotificationMailDispatchJob.class);

    private final NotificationMailService notificationMailService;

    public NotificationMailDispatchJob(NotificationMailService notificationMailService) {
        this.notificationMailService = notificationMailService;
    }

    @Scheduled(fixedDelayString = "${steadtrack.notification.mail.poll-interval-ms:5000}")
    public void pollDueMailDeliveries() {
        try {
            notificationMailService.dispatchDueDeliveries();
        } catch (Exception ex) {
            log.warn("邮件通知轮询派发异常，等待下次调度重试", ex);
        }
    }
}
