// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Docmost 外链标题后台任务（STEADTRACK-33）。
 *
 * <ul>
 *   <li>重试任务：固定延迟扫描 PENDING / FAILED 且到期的外链，退避 1m / 5m / 30m / 24h；</li>
 *   <li>刷新任务：每日扫描超过 24h TTL 的 RESOLVED 外链，刷新真实文档标题。</li>
 * </ul>
 *
 * <p>任务异常只记录安全分类，不记录 Token / 响应体 / 异常堆栈，不影响调度线程。</p>
 */
@Component
public class ExternalLinkResolutionJob {

    private static final Logger log = LoggerFactory.getLogger(ExternalLinkResolutionJob.class);

    private final ExternalLinkTitleResolver titleResolver;

    public ExternalLinkResolutionJob(ExternalLinkTitleResolver titleResolver) {
        this.titleResolver = titleResolver;
    }

    @Scheduled(fixedDelayString = "${steadtrack.docmost.retry-interval-ms:60000}")
    public void retryDue() {
        try {
            titleResolver.retryDue();
        } catch (RuntimeException ex) {
            log.warn("docmost retry job failed error={}", ex.getClass().getSimpleName());
        }
    }

    @Scheduled(cron = "${steadtrack.docmost.refresh-cron:0 50 3 * * *}",
            zone = "${steadtrack.timezone:Asia/Shanghai}")
    public void refreshStale() {
        try {
            titleResolver.refreshStale();
        } catch (RuntimeException ex) {
            log.warn("docmost refresh job failed error={}", ex.getClass().getSimpleName());
        }
    }
}
