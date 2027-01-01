// SPDX-License-Identifier: MIT
package com.steadtrack.ai.worker;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.ExecutorNodeAgent;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiExecutorCapabilityParser;
import com.steadtrack.ai.service.AiExecutorRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 同 agent 多节点软指派器（T-17 / D-5）。
 *
 * <p>为 {@code target_node_name IS NULL} 且 {@code target_agent} 非空的 QUEUED 任务，在支持该
 * agent 的在线 REGENT 节点中选择活跃任务最少者写入 {@code assigned_node_name}，并列按最近
 * 指派时间轮询。assign 仅做软推荐，claim SQL 仍强制校验 assigned_node_name / target_agent /
 * 重试亲和与 workspace 绑定。节点离线或不再上报该 agent 时自动清除并重算。</p>
 */
@Component
public class AiJobNodeAssigner {

    private static final Logger log = LoggerFactory.getLogger(AiJobNodeAssigner.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private final AiProperties properties;
    private final AiRepository repository;
    private final AiExecutorRegistry executorRegistry;

    public AiJobNodeAssigner(AiProperties properties, AiRepository repository,
            AiExecutorRegistry executorRegistry) {
        this.properties = properties;
        this.repository = repository;
        this.executorRegistry = executorRegistry;
    }

    @Scheduled(fixedDelayString = "${steadtrack.ai.assign-tick-ms:10000}")
    public void tick() {
        try {
            int changed = assignNow();
            if (changed > 0) {
                log.debug("ai node assigner updated {} assignments", changed);
            }
        } catch (Exception ex) {
            log.warn("ai node assigner failed: {} - {}", ex.getClass().getSimpleName(),
                    ex.getMessage());
        }
    }

    /** 执行一轮软指派重算，返回变更条数。 */
    @Transactional(rollbackFor = Exception.class)
    public int assignNow() {
        if (!properties.isEnabled()) {
            return 0;
        }
        Instant now = Instant.now();
        List<ExecutorNode> nodes = repository.listExecutorNodes();
        Map<Long, List<ExecutorNodeAgent>> agentsByNode = new HashMap<>();
        for (ExecutorNodeAgent agent : repository.listNodeAgents(null)) {
            agentsByNode.computeIfAbsent(agent.nodeId(), k -> new ArrayList<>()).add(agent);
        }
        Map<String, List<NodeCandidate>> candidatesByAgent = new LinkedHashMap<>();
        for (ExecutorNode node : nodes) {
            if (!"REGENT".equalsIgnoreCase(node.apiProtocol())) {
                continue;
            }
            if (!executorRegistry.claimEnabled(node, now)) {
                continue;
            }
            List<ExecutorNodeAgent> agents = agentsByNode.getOrDefault(node.id(), List.of());
            Set<String> supported = new LinkedHashSet<>();
            Map<String, Object> caps = node.capabilities() == null ? Map.of() : node.capabilities();
            boolean aggregate = caps.get("agents") instanceof List<?> l && !l.isEmpty();
            if (aggregate) {
                for (ExecutorNodeAgent agent : agents) {
                    if ("ACTIVE".equalsIgnoreCase(agent.status())) {
                        supported.add(agent.agentId());
                    }
                }
            } else {
                String perAgent = perAgentId(node, caps);
                if (perAgent != null) {
                    supported.add(perAgent);
                }
                for (ExecutorNodeAgent agent : agents) {
                    if ("ACTIVE".equalsIgnoreCase(agent.status())) {
                        supported.add(agent.agentId());
                    }
                }
            }
            for (String agentId : supported) {
                candidatesByAgent.computeIfAbsent(agentId, k -> new ArrayList<>())
                        .add(new NodeCandidate(node.name()));
            }
        }

        int changed = 0;
        // 清理失效指派：节点离线/不再支持该 agent/重试亲和节点变更
        for (Job job : repository.listQueuedJobsWithAssignment(500)) {
            List<NodeCandidate> candidates = job.targetAgent() == null
                    ? List.of() : candidatesByAgent.getOrDefault(job.targetAgent(), List.of());
            String assigned = job.assignedNodeName();
            boolean stillValid = candidates.stream().anyMatch(c -> c.name().equals(assigned));
            if (stillValid && job.retryAffinityNode() != null
                    && !job.retryAffinityNode().equals(assigned)) {
                stillValid = false;
            }
            if (!stillValid) {
                repository.clearAssignedJobNode(job.id());
                changed++;
            }
        }
        // 为未指派的任务选择负载最低节点（并列按最近指派时间轮询）
        for (Job job : repository.listQueuedJobsForAssignment(500)) {
            if (job.targetAgent() == null || job.targetAgent().isBlank()) {
                continue;
            }
            List<NodeCandidate> candidates = candidatesByAgent.get(job.targetAgent());
            if (candidates == null || candidates.isEmpty()) {
                continue;
            }
            if (job.retryAffinityNode() != null && !job.retryAffinityNode().isBlank()) {
                boolean sticky = hasWorkspace(job) || job.retryAffinityCount() < 3;
                if (sticky) {
                    boolean affinityOnline = candidates.stream()
                            .anyMatch(c -> c.name().equals(job.retryAffinityNode()));
                    if (affinityOnline) {
                        if (repository.assignJobNode(job.id(), job.retryAffinityNode()) > 0) {
                            changed++;
                        }
                        continue;
                    }
                    // 亲和节点离线：等待 lease sweep 释放亲和后再指派
                    continue;
                }
            }
            NodeCandidate best = null;
            long bestLoad = Long.MAX_VALUE;
            OffsetDateTime bestLast = null;
            for (NodeCandidate candidate : candidates) {
                long load = repository.countRunningJobsByLeaseOwner(candidate.name());
                if (bestLoad != Long.MAX_VALUE && load > bestLoad) {
                    continue;
                }
                if (load < bestLoad) {
                    best = candidate;
                    bestLoad = load;
                    bestLast = null;
                    continue;
                }
                if (bestLast == null) {
                    bestLast = repository.findLastAssignedAt(best.name()).orElse(null);
                }
                OffsetDateTime last = repository.findLastAssignedAt(candidate.name()).orElse(null);
                if (last == null || (bestLast != null && last.isBefore(bestLast))) {
                    best = candidate;
                    bestLast = last;
                }
            }
            if (best != null && repository.assignJobNode(job.id(), best.name()) > 0) {
                changed++;
            }
        }
        return changed;
    }

    private static boolean hasWorkspace(Job job) {
        Object ws = job.payload().get("workspace");
        return ws != null && !String.valueOf(ws).isBlank();
    }

    private static String perAgentId(ExecutorNode node, Map<String, Object> caps) {
        Object top = caps.get("agentId");
        if (top != null && !String.valueOf(top).isBlank()) {
            return String.valueOf(top).trim();
        }
        return AiExecutorCapabilityParser.fallbackAgentIdFromNodeName(node.name());
    }

    private record NodeCandidate(String name) {
    }
}
