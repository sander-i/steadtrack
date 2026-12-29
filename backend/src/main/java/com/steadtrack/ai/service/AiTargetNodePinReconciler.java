// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.repository.AiRepository;
import java.time.OffsetDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 排队任务节点硬绑定自动释放与自愈对账器。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>释放所有 {@code LEGACY_IMPLICIT} 存量隐式绑定；</li>
 *   <li>释放已超过 TTL 的人工硬绑定；</li>
 *   <li>释放目标节点缺失、已禁用、手动下线或心跳离线超过宽限期的硬绑定；</li>
 *   <li>清理 {@code target_node_name IS NULL} 但仍残留 {@code payload.targetNode} 的脏数据；</li>
 *   <li>基于 DB 时钟与条件 UPDATE 保证多后端实例并发幂等，仅实际释放的实例写审计事件；绝不触碰 RUNNING 任务。</li>
 * </ul>
 */
@Service
public class AiTargetNodePinReconciler {

    private static final Logger log = LoggerFactory.getLogger(AiTargetNodePinReconciler.class);

    private final AiRepository repository;
    private final AiProperties properties;
    private final AiAuditService auditService;

    public AiTargetNodePinReconciler(AiRepository repository, AiProperties properties,
            AiAuditService auditService) {
        this.repository = repository;
        this.properties = properties;
        this.auditService = auditService;
    }

    /** 全量扫描并释放所有失效/过期/存量隐式硬绑定。 */
    @Transactional(rollbackFor = Exception.class)
    public int reconcileAll(String trigger) {
        if (!properties.isEnabled()) {
            return 0;
        }
        OffsetDateTime now = repository.databaseNow();
        List<Job> candidates = repository.findQueuedJobsWithTargetPin();
        return reconcileJobs(candidates, now, trigger, null, null);
    }

    /** 针对指定节点立即释放排队中的硬绑定（用于禁用、手动下线、删除节点）。 */
    @Transactional(rollbackFor = Exception.class)
    public int reconcileForNode(String nodeName, String trigger, String overrideReasonCode,
            String overrideNotice) {
        String normalized = AiTargetNodeResolver.normalize(nodeName);
        if (normalized == null || !properties.isEnabled()) {
            return 0;
        }
        OffsetDateTime now = repository.databaseNow();
        List<Job> candidates = repository.findQueuedJobsWithTargetPinForNode(normalized);
        return reconcileJobs(candidates, now, trigger, overrideReasonCode, overrideNotice);
    }

    private int reconcileJobs(List<Job> candidates, OffsetDateTime now, String trigger,
            String overrideReasonCode, String overrideNotice) {
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }
        int released = 0;
        for (Job job : candidates) {
            AiTargetNodeResolver.Resolution resolution = overrideReasonCode != null
                    ? AiTargetNodeResolver.Resolution.fallback(overrideReasonCode, overrideNotice)
                    : AiTargetNodeResolver.resolvePin(repository, properties, job, now);
            if (!resolution.fallbackToAny()) {
                continue;
            }
            String previousNode = AiTargetNodeResolver.firstNonBlank(
                    job.targetNodeName(), job.payloadString("targetNode"));
            String reasonCode = resolution.releaseReasonCode() == null
                    ? "AUTO_RELEASED" : resolution.releaseReasonCode();
            String notice = resolution.notice() == null
                    ? "节点绑定已自动释放，恢复为由任意在线节点领取" : resolution.notice();
            int updated = repository.releaseQueuedTargetNodePin(job.id(), notice);
            if (updated == 0) {
                continue;
            }
            released++;
            auditService.appendJobEvent(job, "TARGET_NODE_RELEASED", notice,
                    auditService.eventData(
                            "jobId", job.id(),
                            "stage", job.stage() == null ? null : job.stage().name(),
                            "previousTargetNode", previousNode,
                            "previousPinSource", job.targetNodePinSource(),
                            "reasonCode", reasonCode,
                            "trigger", trigger == null ? "RECONCILE" : trigger,
                            "releasedAt", now.toString()));
            if (previousNode != null) {
                auditService.appendWorkItemEvent(job.itemId(), "ai_job_target_node_released",
                        previousNode,
                        (job.stage() == null ? "" : job.stage().name() + " ")
                                + "#" + job.id() + " -> AUTO (" + reasonCode + ")",
                        job.createdBy());
            }
        }
        if (released > 0) {
            log.info("ai target node pin reconciler released={} trigger={}", released, trigger);
        }
        return released;
    }
}
