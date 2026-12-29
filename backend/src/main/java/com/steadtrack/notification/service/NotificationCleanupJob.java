// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import com.steadtrack.notification.repository.NotificationMapper;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 通知清理任务（设计 §4.9，STEADTRACK-1 增补邮件投递记录清理）：通知无限增长，需要按保留期回收。
 *
 * <p>三类清理分别覆盖：</p>
 * <ul>
 *   <li>已读且超过保留期：用户已看过，留着只占空间；</li>
 *   <li>未读且超过保留期：僵尸未读（用户长期不登录/不看铃铛），
 *       留着会让未读数永远不归零，同样回收；</li>
 *   <li>已终结（{@code SENT}/{@code FAILED}）且超过保留期的邮件投递记录。</li>
 * </ul>
 *
 * <p>时间与 {@code AuthCleanupJob}（03:10/03:20/03:30）错开 10 分钟到 03:40；
 * 调度线程池单线程，但都是单条 DELETE，耗时可忽略。</p>
 */
@Component
public class NotificationCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(NotificationCleanupJob.class);

    private final NotificationMapper notificationMapper;
    private final NotificationMailService notificationMailService;
    private final ZoneId zoneId;
    private final int readKeepDays;
    private final int unreadKeepDays;

    public NotificationCleanupJob(NotificationMapper notificationMapper,
            String timezone, int readKeepDays, int unreadKeepDays) {
        this(notificationMapper, (NotificationMailService) null, timezone, readKeepDays,
                unreadKeepDays);
    }

    @Autowired
    public NotificationCleanupJob(NotificationMapper notificationMapper,
            ObjectProvider<NotificationMailService> mailServiceProvider,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone,
            @Value("${steadtrack.notification.read-keep-days:90}") int readKeepDays,
            @Value("${steadtrack.notification.unread-keep-days:180}") int unreadKeepDays) {
        this(notificationMapper, mailServiceProvider.getIfAvailable(), timezone, readKeepDays,
                unreadKeepDays);
    }

    private NotificationCleanupJob(NotificationMapper notificationMapper,
            NotificationMailService notificationMailService,
            String timezone, int readKeepDays, int unreadKeepDays) {
        this.notificationMapper = notificationMapper;
        this.notificationMailService = notificationMailService;
        this.zoneId = ZoneId.of(timezone);
        this.readKeepDays = readKeepDays;
        this.unreadKeepDays = unreadKeepDays;
    }

    /**
     * 每日 03:40：先清已读、再清僵尸未读，同时清理过期邮件投递记录。
     */
    @Scheduled(cron = "0 40 3 * * *", zone = "${steadtrack.timezone:Asia/Shanghai}")
    public void purgeExpiredNotifications() {
        OffsetDateTime now = OffsetDateTime.now(zoneId);

        OffsetDateTime readCutoff = now.minusDays(readKeepDays);
        int readDeleted = notificationMapper.deleteReadBefore(readCutoff);
        if (readDeleted > 0) {
            log.info("清理已读通知 {} 条（截止 {}）", readDeleted, readCutoff);
        }

        OffsetDateTime unreadCutoff = now.minusDays(unreadKeepDays);
        int unreadDeleted = notificationMapper.deleteUnreadBefore(unreadCutoff);
        if (unreadDeleted > 0) {
            log.info("清理未读通知 {} 条（截止 {}）", unreadDeleted, unreadCutoff);
        }

        if (notificationMailService != null) {
            int mailDeleted = notificationMailService.purgeExpiredDeliveries();
            if (mailDeleted > 0) {
                log.info("清理过期邮件投递记录 {} 条", mailDeleted);
            }
        }
    }
}
