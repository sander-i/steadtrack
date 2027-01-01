// SPDX-License-Identifier: MIT
package com.steadtrack.ai.worker;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiExecutorRegistry;
import com.steadtrack.ai.service.AiJobService;
import com.steadtrack.ai.service.AiTargetNodePinReconciler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * AI 任务租约回收、阶段超时与历史清理定时任务（STEADTRACK-31 §8.3/§9）。
 */
@Component
public class AiJobLeaseManager {

    private static final Logger log = LoggerFactory.getLogger(AiJobLeaseManager.class);

    private final AiJobService jobService;
    private final AiExecutorRegistry executorRegistry;
    private final AiRepository repository;
    private final AiProperties properties;
    private AiTargetNodePinReconciler pinReconciler;

    public AiJobLeaseManager(AiJobService jobService, AiExecutorRegistry executorRegistry,
            AiRepository repository, AiProperties properties) {
        this.jobService = jobService;
        this.executorRegistry = executorRegistry;
        this.repository = repository;
        this.properties = properties;
    }

    @Autowired(required = false)
    public void setPinReconciler(AiTargetNodePinReconciler pinReconciler) {
        this.pinReconciler = pinReconciler;
    }

    /** 服务启动完成后主动执行一次存量/失效节点绑定自愈对账。 */
    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        if (!properties.isEnabled() || pinReconciler == null) {
            return;
        }
        try {
            pinReconciler.reconcileAll("STARTUP");
        } catch (Exception ex) {
            log.warn("ai startup pin reconcile failed: {} - {}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${steadtrack.ai.lease-sweep-interval-ms:5000}")
    public void sweep() {
        try {
            sweepNow();
        } catch (Exception ex) {
            log.warn("ai lease sweep failed: {} - {}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 立即执行一次租约回收、超时扫描与离线节点清理。 */
    public void sweepNow() {
        if (!properties.isEnabled()) {
            return;
        }
        int reclaimed = jobService.reclaimExpiredLeases();
        int timedOut = jobService.enforceTimeouts();
        executorRegistry.sweepOffline();
        int releasedAffinity = jobService.releaseOfflineRetryAffinity();
        int releasedPins = pinReconciler == null ? 0 : pinReconciler.reconcileAll("LEASE_SWEEP");
        if (reclaimed > 0 || timedOut > 0 || releasedPins > 0) {
            log.info("ai lease sweep: reclaimed={}, timedOut={}, releasedPins={}",
                    reclaimed, timedOut, releasedPins);
        }
    }

    @Scheduled(cron = "${steadtrack.ai.purge-cron:0 40 3 * * *}", zone = "${steadtrack.ai.timezone:Asia/Shanghai}")
    public void purge() {
        try {
            purgeNow();
        } catch (Exception ex) {
            log.warn("ai retention purge failed: {}", ex.getClass().getSimpleName());
        }
    }

    /** 立即清理超过保留期的任务/事件与配置审计事件。 */
    public int purgeNow() {
        if (!properties.isEnabled()) {
            return 0;
        }
        int purged = repository.purgeExpired(properties.getRetentionDays(),
                properties.getConfigAuditRetentionDays());
        int purgedIdem = repository.purgeExpiredIdempotency();
        return purged + purgedIdem;
    }
}
