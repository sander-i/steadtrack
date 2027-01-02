// SPDX-License-Identifier: MIT
package com.steadtrack.notification.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 邮件通知通道配置（STEADTRACK-1，前缀 {@code steadtrack.notification.mail}）。
 *
 * <p>所有配置项均通过环境变量注入，默认 {@code enabled = false}，避免影响本地开发、
 * 单测及未接入 SMTP 的部署环境。</p>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "steadtrack.notification.mail")
public class NotificationMailProperties {

    /** 邮件通知总开关，默认关闭。 */
    private boolean enabled = false;

    /** 发件人邮箱地址（如 {@code noreply@example.com}）。 */
    private String from = "";

    /** 发件人展示名，默认「SteadTrack」。 */
    private String fromName = "SteadTrack";

    /** 可选默认收件人：当目标用户未填写个人邮箱时回退使用，便于单人自用。 */
    private String defaultTo = "";

    /** 站点访问基址（如 {@code https://steadtrack.example.com}），用于拼装邮件内绝对链接。 */
    private String publicBaseUrl = "";

    /** 最大投递尝试次数（含首次发送），默认 3 次。 */
    private int maxAttempts = 3;

    /** 首次失败后的初始退避秒数（后续按 2 倍指数退避），默认 30 秒。 */
    private long retryBackoffSeconds = 30;

    /** 同一工作项短时间多次事件的合并窗口（秒）；0 表示不延迟立即投递。 */
    private long coalesceWindowSeconds = 30;

    /** 后台轮询到期/重试邮件的间隔（毫秒），默认 5000ms。 */
    private long pollIntervalMs = 5000;

    /** 每次轮询最多扫描并派发的待发记录条数。 */
    private int batchSize = 20;

    /** 处于 SENDING 状态超时自动回收的秒数，默认 300 秒。 */
    private long sendingTimeoutSeconds = 300;

    /** 已完成/已失败投递记录的保留天数，默认 90 天。 */
    private int keepDays = 90;

    /** 邮件发送最大并发连接数，避免瞬时并发打满 SMTP 服务商限额。 */
    private int maxConcurrency = 4;

    /** 有效最大尝试次数（至少 1 次）。 */
    public int effectiveMaxAttempts() {
        return Math.max(1, maxAttempts);
    }

    /** 有效初始退避秒数（至少 1 秒）。 */
    public long effectiveRetryBackoffSeconds() {
        return Math.max(1L, retryBackoffSeconds);
    }

    /** 有效合并窗口秒数（不小于 0）。 */
    public long effectiveCoalesceWindowSeconds() {
        return Math.max(0L, coalesceWindowSeconds);
    }

    /** 有效单批扫描数量（1–200）。 */
    public int effectiveBatchSize() {
        return Math.min(200, Math.max(1, batchSize));
    }

    /** 有效 SENDING 超时秒数（至少 30 秒）。 */
    public long effectiveSendingTimeoutSeconds() {
        return Math.max(30L, sendingTimeoutSeconds);
    }

    /** 有效记录保留天数（至少 1 天）。 */
    public int effectiveKeepDays() {
        return Math.max(1, keepDays);
    }

    /** 有效最大并发发送数（至少 1）。 */
    public int effectiveMaxConcurrency() {
        return Math.max(1, maxConcurrency);
    }
}
