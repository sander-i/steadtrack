// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.repository.AiRepository;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;

/**
 * AI 任务目标执行节点硬绑定解析器。
 *
 * <p>长期调度语义：</p>
 * <ul>
 *   <li>仅显式人工创建的硬绑定（MANUAL_START / MANUAL_ASSIGN / MANUAL_TRANSFER）可被保留；</li>
 *   <li>禁止从历史执行器、leaseOwner、审批来源节点等隐式信息派生硬绑定；</li>
 *   <li>LEGACY_IMPLICIT 绑定、已过期绑定、目标节点缺失/禁用/手动 OFFLINE 立即释放；</li>
 *   <li>目标节点因心跳超时离线且超过配置宽限时间（timeout + offlineGraceSeconds）后自动释放。</li>
 * </ul>
 */
final class AiTargetNodeResolver {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private AiTargetNodeResolver() {
    }

    /** 节点绑定解析结果（含释放原因码，供审计与 reconciler 使用）。 */
    record Resolution(String targetNode, boolean retained, boolean fallbackToAny,
            String releaseReasonCode, String notice) {

        Resolution(String targetNode, boolean retained, boolean fallbackToAny, String notice) {
            this(targetNode, retained, fallbackToAny, null, notice);
        }

        static Resolution none() {
            return new Resolution(null, false, false, null, null);
        }

        static Resolution retained(String nodeName, String notice) {
            return new Resolution(nodeName, true, false, null, notice);
        }

        static Resolution fallback(String reasonCode, String notice) {
            return new Resolution(null, false, true, reasonCode, notice);
        }
    }

    /**
     * 解析已有任务的显式人工硬绑定是否仍有效（用于审批恢复、重试、租约回收与 reconciler）。
     */
    static Resolution resolvePin(AiRepository repository, AiProperties properties,
            Job job, OffsetDateTime now) {
        if (job == null) {
            return Resolution.none();
        }
        TargetNodePin pin = job.toTargetNodePin();
        if (!pin.isPresent()) {
            String driftTarget = normalize(job.payloadString("targetNode"));
            if (driftTarget != null) {
                return Resolution.fallback("PAYLOAD_DRIFT_CLEANUP",
                        "检测到残留的 payload.targetNode=" + driftTarget + "，已自动清理并恢复自由领取");
            }
            return Resolution.none();
        }
        if (!pin.isExplicitManual()) {
            return Resolution.fallback("LEGACY_IMPLICIT",
                    "存量隐式节点绑定（" + pin.nodeName() + "）已自动释放，恢复为由任意在线节点领取");
        }
        OffsetDateTime clock = now == null ? OffsetDateTime.now(SHANGHAI) : now;
        if (pin.isExpired(clock)) {
            return Resolution.fallback("PIN_EXPIRED",
                    "节点绑定 " + pin.nodeName() + " 已过期，已自动释放为由任意在线节点领取");
        }
        return evaluateNodeAvailability(repository, properties, pin.nodeName(), clock);
    }

    /**
     * 按给定节点名核验可用性（仅供显式绑定场景调用）。
     *
     * <p>心跳超时节点若未超过 {@code heartbeatTimeout + offlineGraceSeconds} 宽限窗口则暂时保留；
     * 超过宽限窗口则自动释放，避免任务无限滞留队列。</p>
     */
    static Resolution resolve(AiRepository repository, AiProperties properties,
            String... candidates) {
        String preferred = firstNonBlank(candidates);
        if (preferred == null) {
            return Resolution.none();
        }
        return evaluateNodeAvailability(repository, properties, preferred,
                OffsetDateTime.now(SHANGHAI));
    }

    private static Resolution evaluateNodeAvailability(AiRepository repository,
            AiProperties properties, String preferred, OffsetDateTime now) {
        Optional<ExecutorNode> nodeOpt = repository.findNodeByName(preferred);
        if (nodeOpt.isPresent()) {
            ExecutorNode node = nodeOpt.get();
            if ("DISABLED".equalsIgnoreCase(node.status())) {
                return Resolution.fallback("NODE_DISABLED",
                        "原执行节点 " + preferred + " 已禁用，已回退为由任意在线节点领取");
            }
            if ("OFFLINE".equalsIgnoreCase(node.manualOverride())) {
                return Resolution.fallback("NODE_MANUAL_OFFLINE",
                        "原执行节点 " + preferred + " 已被手动下线，已回退为由任意在线节点领取");
            }
            if ("ONLINE".equalsIgnoreCase(node.manualOverride())) {
                return Resolution.retained(preferred, null);
            }
            GlobalConfig global = repository == null ? null : repository.findGlobalConfig();
            AiRuntimeSettings.Effective settings = AiRuntimeSettings.effective(
                    global == null ? null : global.runtimeConfig(), properties);
            long heartbeatTimeout = Math.max(1L, settings.executorHeartbeatTimeoutSeconds());
            long graceSeconds = (properties == null || properties.getPin() == null)
                    ? 60L : Math.max(0L, properties.getPin().getOfflineGraceSeconds());

            boolean withinOnlineWindow = "ONLINE".equalsIgnoreCase(node.status())
                    && node.lastHeartbeatAt() != null
                    && node.lastHeartbeatAt().isAfter(now.minusSeconds(heartbeatTimeout));
            if (withinOnlineWindow) {
                return Resolution.retained(preferred, null);
            }

            OffsetDateTime lastSeen = node.lastHeartbeatAt();
            OffsetDateTime releaseDeadline = now.minusSeconds(heartbeatTimeout + graceSeconds);
            boolean withinGrace = lastSeen != null && lastSeen.isAfter(releaseDeadline);
            if (withinGrace) {
                return Resolution.retained(preferred,
                        "原执行节点 " + preferred + " 心跳暂不可达，宽限期内（" + graceSeconds
                                + "s）保留绑定");
            }
            return Resolution.fallback("NODE_HEARTBEAT_OFFLINE",
                    "原执行节点 " + preferred + " 心跳离线超过宽限期，已自动释放为由任意在线节点领取");
        }

        if (isLocalMockNode(repository, properties, preferred)) {
            return Resolution.retained(preferred, null);
        }
        return Resolution.fallback("NODE_MISSING",
                "原执行节点 " + preferred + " 已不存在，已回退为由任意在线节点领取");
    }

    /** 返回首个去除首尾空白后非空的节点名称。 */
    static String firstNonBlank(String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (String candidate : candidates) {
            String normalized = normalize(candidate);
            if (normalized != null) {
                return normalized;
            }
        }
        return null;
    }

    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isLocalMockNode(AiRepository repository, AiProperties properties,
            String nodeName) {
        if (properties == null || properties.getExecutor() == null) {
            return false;
        }
        String localNodeName = normalize(properties.getExecutor().getNodeName());
        if (localNodeName == null || !localNodeName.equals(nodeName)) {
            return false;
        }
        GlobalConfig global = repository == null ? null : repository.findGlobalConfig();
        String mode = AiRuntimeSettings
                .effective(global == null ? null : global.runtimeConfig(), properties)
                .executorMode();
        return AiModels.EXECUTOR_MODE_LOCAL_MOCK.equalsIgnoreCase(mode);
    }
}
