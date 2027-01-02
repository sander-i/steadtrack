// SPDX-License-Identifier: MIT
package com.steadtrack.notification.config;

import com.steadtrack.notification.service.MentionParser;
import com.steadtrack.notification.service.NotificationMailTemplateRenderer;
import java.time.ZoneId;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 通知模块 Bean 装配。
 *
 * <p>{@link MentionParser} 与 {@link NotificationMailTemplateRenderer} 保持为纯对象，
 * 便于单测直接实例化；同时为外部 SMTP I/O 提供独立的 Java 21 虚拟线程执行器，
 * 避免阻塞业务线程与站内通知监听器。</p>
 */
@Configuration
public class NotificationConfig {

    @Bean
    public MentionParser mentionParser() {
        return new MentionParser();
    }

    @Bean
    public NotificationMailTemplateRenderer notificationMailTemplateRenderer(
            NotificationMailProperties mailProperties,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        return new NotificationMailTemplateRenderer(mailProperties, ZoneId.of(timezone));
    }

    /**
     * 邮件通知独立异步执行器：使用 Java 21 虚拟线程隔离阻塞式 SMTP 网络 I/O。
     */
    @Bean(name = "notificationMailExecutor", destroyMethod = "close")
    public ExecutorService notificationMailExecutor() {
        return Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("notif-mail-", 0).factory());
    }
}
