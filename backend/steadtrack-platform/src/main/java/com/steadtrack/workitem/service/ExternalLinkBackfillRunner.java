// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时幂等回填存量 Docmost 外链（STEADTRACK-33）。
 *
 * <p>只扫描未删除且描述包含 Docmost 主机的历史工作项；复用同步逻辑，重复启动不会
 * 产生重复链接或事件。回填失败只告警，不阻止应用启动。</p>
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class ExternalLinkBackfillRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ExternalLinkBackfillRunner.class);

    private final ExternalLinkSyncService syncService;

    public ExternalLinkBackfillRunner(ExternalLinkSyncService syncService) {
        this.syncService = syncService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            ExternalLinkSyncService.BackfillSummary summary = syncService.backfillAll();
            if (summary.candidates() > 0) {
                log.info("docmost startup backfill candidates={} changedLinks={} failedItems={}",
                        summary.candidates(), summary.changedLinks(), summary.failedItems());
            }
        } catch (RuntimeException ex) {
            log.warn("docmost startup backfill failed error={}", ex.getClass().getSimpleName());
        }
    }
}
