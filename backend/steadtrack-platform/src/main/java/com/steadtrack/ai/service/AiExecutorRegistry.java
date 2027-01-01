// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiExecutorNodeConfig;
import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.AgentCapability;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.ExecutorNodeAgent;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeAgentView;
import com.steadtrack.ai.dto.RegentDtos;
import com.steadtrack.ai.protocol.RegentErrorCode;
import com.steadtrack.ai.protocol.RegentException;
import com.steadtrack.ai.dto.AiDtos.ExecutorDesiredConfig;
import com.steadtrack.ai.dto.AiDtos.ExecutorHeartbeatRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorHeartbeatResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * 执行器节点注册、Service Token 认证与心跳（STEADTRACK-31 §8.3）。
 *
 * <p>Service Token 仅以 SHA-256 哈希入库；启动引导只从环境变量读取，不写日志。</p>
 */
@Service
public class AiExecutorRegistry {

    private static final Logger log = LoggerFactory.getLogger(AiExecutorRegistry.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private static final Pattern SENSITIVE_KEY_PATTERN = Pattern.compile(
            "(token|secret|password|passwd|credential|authorization|api[_-]?key|private[_-]?key)",
            Pattern.CASE_INSENSITIVE);

    private final AiProperties properties;
    private final AiRepository repository;
    private final AiRuntimeSettings runtimeSettings;

    public AiExecutorRegistry(AiProperties properties, AiRepository repository,
            AiRuntimeSettings runtimeSettings) {
        this.properties = properties;
        this.repository = repository;
        this.runtimeSettings = runtimeSettings;
    }

    public record ExecutorPrincipal(long nodeId, String nodeName, String status,
            String apiProtocol) {

        /** 兼容 regent 方言引入之前的构造（默认 LEGACY）。 */
        public ExecutorPrincipal(long nodeId, String nodeName, String status) {
            this(nodeId, nodeName, status, "LEGACY");
        }

        public boolean regent() {
            return "REGENT".equalsIgnoreCase(apiProtocol);
        }
    }

    /** 认证失败原因分类（用于 REGENT 401 NODE_UNKNOWN 五种 message）。 */
    public enum AuthFailureKind {
        MISSING_TOKEN, DELETED, TOKEN_ROTATED_EXPIRED, DISABLED, INVALID
    }

    public record AuthResult(ExecutorPrincipal principal, AuthFailureKind failureKind,
            String nodeName, String apiProtocol) {
        public AuthResult(ExecutorPrincipal principal, AuthFailureKind failureKind,
                String nodeName) {
            this(principal, failureKind, nodeName, null);
        }
        public boolean ok() {
            return principal != null;
        }
    }

    public static final String MSG_MISSING_TOKEN =
            "缺少 Authorization Bearer 令牌：请在请求头携带 Authorization: Bearer <节点令牌>";
    public static final String MSG_ROTATED_EXPIRED =
            "令牌已轮换且超过 5 分钟宽限期：请改用最近一次 enroll 或 rotate 返回的新令牌";
    public static final String MSG_INVALID =
            "令牌无效或已被吊销：未匹配到任何有效执行节点，请使用管理员重新签发的接入码或凭据重新 enroll";

    public static String deletedMessage(String nodeName) {
        return "执行节点已不存在：" + nodeName + "，请重新 enroll 注册节点";
    }

    public static String disabledMessage(String nodeName) {
        return "执行节点已禁用：" + nodeName + "，请联系管理员启用或重新签发令牌";
    }

    public static String authFailureMessage(AuthFailureKind kind, String nodeName) {
        if (kind == null) {
            return MSG_INVALID;
        }
        return switch (kind) {
            case MISSING_TOKEN -> MSG_MISSING_TOKEN;
            case DELETED -> deletedMessage(nodeName == null ? "" : nodeName);
            case TOKEN_ROTATED_EXPIRED -> MSG_ROTATED_EXPIRED;
            case DISABLED -> disabledMessage(nodeName == null ? "" : nodeName);
            case INVALID -> MSG_INVALID;
        };
    }

    /** 应用启动后按配置引导注册执行器节点（token/nodes 非空且功能开启时）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void bootstrapNode() {
        if (!properties.isEnabled()) {
            return;
        }
        List<AiExecutorNodeConfig.NodeEntry> entries =
                AiExecutorNodeConfig.resolve(properties.getExecutor());
        for (AiExecutorNodeConfig.NodeEntry entry : entries) {
            try {
                ExecutorNode node = repository.upsertBootstrapNode(entry.name(),
                        hashToken(entry.token()));
                log.info("AI executor node bootstrapped: name={}, status={}", node.name(),
                        node.status());
            } catch (Exception ex) {
                log.warn("AI executor bootstrap skipped: node={}, error={}, msg={}", entry.name(),
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
    }

    public static String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /** 校验 Service Token；无效/禁用返回空。 */
    public Optional<ExecutorPrincipal> authenticate(String rawToken) {
        AuthResult result = authenticateDetailed(rawToken);
        return Optional.ofNullable(result.principal());
    }

    /**
     * 校验 Service Token 并返回失败原因分类（REGENT 401 五种 message 依据）。
     *
     * <p>支持 previous_token_hash 宽限期（轮换旧 token 在 expires 前仍可鉴权）。</p>
     */
    public AuthResult authenticateDetailed(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return new AuthResult(null, AuthFailureKind.MISSING_TOKEN, null);
        }
        String tokenHash = hashToken(rawToken.trim());
        Optional<AiRepository.NodeAuthRow> direct = repository.findNodeByTokenHash(tokenHash);
        if (direct.isPresent()) {
            AiRepository.NodeAuthRow auth = direct.get();
            String protocol = normalizeProtocol(auth.apiProtocol());
            if ("DISABLED".equalsIgnoreCase(auth.status())) {
                return new AuthResult(null, AuthFailureKind.DISABLED, auth.name(), protocol);
            }
            return new AuthResult(new ExecutorPrincipal(auth.id(), auth.name(), auth.status(),
                    protocol), null, auth.name(), protocol);
        }
        Optional<AiRepository.NodeAuthRow> previous =
                repository.findNodeByPreviousTokenHash(tokenHash);
        if (previous.isPresent()) {
            AiRepository.NodeAuthRow auth = previous.get();
            String protocol = normalizeProtocol(auth.apiProtocol());
            if ("DISABLED".equalsIgnoreCase(auth.status())) {
                return new AuthResult(null, AuthFailureKind.DISABLED, auth.name(), protocol);
            }
            OffsetDateTime expiresAt = auth.previousTokenExpiresAt();
            if (expiresAt != null && expiresAt.isAfter(OffsetDateTime.now(SHANGHAI))) {
                return new AuthResult(new ExecutorPrincipal(auth.id(), auth.name(),
                        auth.status(), protocol), null, auth.name(), protocol);
            }
            return new AuthResult(null, AuthFailureKind.TOKEN_ROTATED_EXPIRED, auth.name(),
                    protocol);
        }
        Optional<String> deletedName = repository.findDeletedNodeNameByTokenHash(tokenHash);
        if (deletedName.isPresent()) {
            return new AuthResult(null, AuthFailureKind.DELETED, deletedName.get());
        }
        return new AuthResult(null, AuthFailureKind.INVALID, null);
    }

    public static String normalizeProtocol(String raw) {
        return "REGENT".equalsIgnoreCase(raw) ? "REGENT" : "LEGACY";
    }

    /** REGENT 协议方言总开关（关闭后 REGENT 节点全部 401，用于回滚）。 */
    public boolean regentProtocolEnabled() {
        return properties.getExecutor().isRegentProtocolEnabled();
    }

    /**
     * REGENT 方言心跳：能力白名单解析 + agent 注册表同步 + 离线状态处理 +
     * 裸响应体 {@code {ok, serverTime, leaseSeconds, cancelJobIds, desiredConfig}}。
     */
    @org.springframework.transaction.annotation.Transactional(rollbackFor = Exception.class)
    public Map<String, Object> heartbeatRegent(ExecutorPrincipal principal,
            RegentDtos.HeartbeatRequest request, Instant now) {
        if (request != null && request.nodeId() != null && !request.nodeId().isBlank()
                && !String.valueOf(principal.nodeId()).equals(request.nodeId().trim())) {
            throw new RegentException(RegentErrorCode.NODE_MISMATCH,
                    "请求 nodeId 与令牌所属节点不一致");
        }
        Map<String, Object> sanitized = request == null ? null
                : AiExecutorCapabilityParser.sanitizeTopLevel(request.capabilities());
        String capabilitiesJson = sanitized == null || sanitized.isEmpty()
                ? null : repository.toJson(sanitized);
        Long appliedVersion = request == null ? null : request.appliedConfigVersion();
        if (appliedVersion != null && appliedVersion < 0) {
            appliedVersion = null;
        }
        String appliedJson = null;
        if (request != null && request.appliedConfig() != null) {
            appliedJson = repository.toJson(sanitizeAppliedConfig(request.appliedConfig()));
        }
        boolean offline = request != null && "OFFLINE".equalsIgnoreCase(request.status());
        ExecutorNode node = repository.heartbeatNodeWithMode(principal.nodeId(),
                capabilitiesJson, !offline, appliedVersion, appliedJson);
        if (offline) {
            repository.markNodeOffline(node.id());
            node = repository.findNodeById(node.id()).orElse(node);
        }
        if ("DISABLED".equalsIgnoreCase(node.status())) {
            throw new RegentException(RegentErrorCode.NODE_UNKNOWN, disabledMessage(node.name()));
        }
        Map<String, Object> effectiveCaps = sanitized == null ? Map.of() : sanitized;
        List<AgentCapability> agents = AiExecutorCapabilityParser.parseAgents(effectiveCaps);
        boolean aggregateCapabilities = effectiveCaps.get("agents") instanceof List<?> l && !l.isEmpty();
        if (!aggregateCapabilities && agents.isEmpty()) {
            String fallback = AiExecutorCapabilityParser.fallbackAgentIdFromNodeName(node.name());
            if (fallback != null) {
                Map<String, Object> synthetic = new LinkedHashMap<>(effectiveCaps);
                synthetic.put("agentId", fallback);
                agents = AiExecutorCapabilityParser.parseAgents(synthetic);
            }
        }
        repository.syncNodeAgents(node.id(), agents);
        int leaseSeconds = runtimeSettings.leaseSeconds();
        repository.renewLeasesForOwner(principal.nodeName(), leaseSeconds);
        List<String> cancelJobIds = repository
                .findCancelRequestedJobIdsForOwner(principal.nodeName()).stream()
                .map(String::valueOf).toList();
        OffsetDateTime nowOd = OffsetDateTime.ofInstant(
                now == null ? Instant.now() : now, SHANGHAI);
        long configVersion = Math.max(1L, node.configVersion());
        ExecutorDesiredConfig full = buildDesiredConfig(node, nowOd.toInstant());
        Map<String, Object> desired = new LinkedHashMap<>();
        desired.put("configVersion", configVersion);
        desired.put("maxConcurrency", full.maxConcurrency());
        desired.put("allowedStages", full.allowedStages());
        desired.put("drainMode", full.drainMode());
        desired.put("claimEnabled", full.claimEnabled());
        desired.put("status", full.status());
        if (full.agentClass() != null) {
            desired.put("class", full.agentClass());
        }
        // 保留旧字段，便于兼容与排障
        desired.put("scheduleWindow", full.scheduleWindow());
        desired.put("scheduleTimezone", full.scheduleTimezone());
        desired.put("nightAutoAdvance", full.nightAutoAdvance());
        desired.put("withinScheduleWindow", full.withinScheduleWindow());
        desired.put("runtimeConfig", full.runtimeConfig());
        desired.put("allowReleaseRuns", full.allowReleaseRuns());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("serverTime", nowOd);
        body.put("leaseSeconds", leaseSeconds);
        body.put("cancelJobIds", cancelJobIds);
        body.put("desiredConfig", desired);
        return body;
    }

    /** 记录心跳、续租该节点名下 RUNNING 任务、保存生效配置回传并返回取消信号与期望配置。 */
    public ExecutorHeartbeatResponse heartbeat(ExecutorPrincipal principal,
            ExecutorHeartbeatRequest request) {
        String capabilitiesJson = null;
        if (request != null && request.capabilities() != null) {
            capabilitiesJson = repository.toJson(request.capabilities());
        }
        Long appliedConfigVersion = request == null ? null : request.appliedConfigVersion();
        if (appliedConfigVersion != null && appliedConfigVersion < 0) {
            appliedConfigVersion = null;
        }
        String appliedConfigJson = null;
        if (request != null && request.appliedConfig() != null) {
            appliedConfigJson = repository.toJson(sanitizeAppliedConfig(request.appliedConfig()));
        }
        ExecutorNode node = (appliedConfigVersion == null && appliedConfigJson == null)
                ? repository.heartbeatNode(principal.nodeId(), capabilitiesJson, true)
                : repository.heartbeatNode(principal.nodeId(), capabilitiesJson, true,
                        appliedConfigVersion, appliedConfigJson);
        if ("DISABLED".equalsIgnoreCase(node.status())) {
            throw new BusinessException(ErrorCode.AI_EXECUTOR_UNAVAILABLE, "执行器已禁用");
        }
        int leaseSeconds = runtimeSettings.leaseSeconds();
        repository.renewLeasesForOwner(principal.nodeName(), leaseSeconds);
        List<Long> cancelJobIds =
                repository.findCancelRequestedJobIdsForOwner(principal.nodeName());
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        long configVersion = Math.max(1L, node.configVersion());
        String configEtag = AiNodePolicySupport.configEtag(node.id(), configVersion);
        ExecutorDesiredConfig desiredConfig = buildDesiredConfig(node, now.toInstant());
        return new ExecutorHeartbeatResponse(
                node.id(),
                node.name(),
                effectiveStatus(node),
                node.lastHeartbeatAt() == null ? now : node.lastHeartbeatAt(),
                cancelJobIds,
                leaseSeconds,
                runtimeSettings.heartbeatIntervalSeconds(),
                now,
                configVersion,
                configEtag,
                desiredConfig);
    }

    /** 构建下发给执行器的期望配置载荷（用于节点热加载）。 */
    public ExecutorDesiredConfig buildDesiredConfig(ExecutorNode node, Instant now) {
        int maxConcurrency = Math.max(1, node.maxConcurrency());
        String timezone = node.scheduleTimezone() == null || node.scheduleTimezone().isBlank()
                ? AiNodePolicySupport.DEFAULT_TIMEZONE : node.scheduleTimezone();
        boolean withinWindow = AiNodePolicySupport.isWithinWindow(
                node.scheduleWindow(), timezone, now);
        Map<String, Object> runtimeConfig = AiNodePolicySupport.withDefaultReasoningEffort(
                node.runtimeConfig());
        return new ExecutorDesiredConfig(
                maxConcurrency,
                node.scheduleWindow(),
                timezone,
                node.nightAutoAdvance(),
                node.drainMode(),
                withinWindow,
                runtimeConfig,
                node.allowReleaseRuns(),
                Math.max(1L, node.configVersion()),
                allowedStagesFor(node),
                claimEnabled(node, now),
                desiredStatus(node),
                effectiveClass(node));
    }

    /** desiredConfig.allowedStages：runtimeConfig.allowedStages 非空取之，否则平台启用阶段。 */
    public List<String> allowedStagesFor(ExecutorNode node) {
        List<String> configured = AiNodePolicySupport.allowedStages(
                node == null ? Map.of() : node.runtimeConfig());
        if (configured != null && !configured.isEmpty()) {
            return configured;
        }
        return AiModels.Stage.ORDER.stream().map(Enum::name).toList();
    }

    /** 期望状态：DISABLED > DRAINING(drainMode) > 有效上下线状态。 */
    public String desiredStatus(ExecutorNode node) {
        if (node == null) {
            return "OFFLINE";
        }
        if ("DISABLED".equalsIgnoreCase(node.status())) {
            return "DISABLED";
        }
        if (node.drainMode()) {
            return "DRAINING";
        }
        String effective = effectiveStatus(node);
        return "ONLINE".equalsIgnoreCase(effective) ? "ONLINE" : "OFFLINE";
    }

    /** claim 闸门：在线 && 未排空 && 非 inbox 队列 && 在时间窗口内。 */
    public boolean claimEnabled(ExecutorNode node, Instant now) {
        if (node == null) {
            return false;
        }
        String status = desiredStatus(node);
        if (!"ONLINE".equals(status)) {
            return false;
        }
        if (AiNodePolicySupport.isInboxQueueMode(node.runtimeConfig())) {
            return false;
        }
        return AiNodePolicySupport.isWithinWindow(node.scheduleWindow(), node.scheduleTimezone(),
                now == null ? Instant.now() : now);
    }

    /** 生效 class：节点级 agent_class 覆盖优先，否则取 capabilities 合法 class，无则 null。 */
    public String effectiveClass(ExecutorNode node) {
        if (node == null) {
            return null;
        }
        if (node.agentClass() != null && !node.agentClass().isBlank()) {
            return AiExecutorCapabilityParser.normalizeAgentClass(node.agentClass());
        }
        return AiExecutorCapabilityParser.capabilityClass(node.capabilities());
    }

    /** 节点有效并发上限 = min(节点 max_concurrency, 上报 maxConcurrency)；探测失败缺失不参与。 */
    public int effectiveMaxConcurrency(ExecutorNode node, List<ExecutorNodeAgent> agents) {
        int nodeMax = Math.max(1, node == null ? 1 : node.maxConcurrency());
        Map<String, Object> caps = node == null ? Map.of() : node.capabilities();
        Integer reported = null;
        Object top = caps.get("maxConcurrency");
        if (top instanceof Number n && n.intValue() > 0) {
            reported = n.intValue();
        }
        if (agents != null && !agents.isEmpty()) {
            for (ExecutorNodeAgent agent : agents) {
                if (!"ACTIVE".equalsIgnoreCase(agent.status())) {
                    continue;
                }
                if (agent.maxConcurrency() != null && agent.maxConcurrency() > 0) {
                    reported = reported == null ? agent.maxConcurrency()
                            : Math.min(reported, agent.maxConcurrency());
                }
            }
        }
        return reported == null ? nodeMax : Math.min(nodeMax, reported);
    }

    /** 过滤节点心跳上报配置中的敏感字段与疑似明文密钥值，避免任何密钥落库或透传到前端。 */
    private static Map<String, Object> sanitizeAppliedConfig(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank() || SENSITIVE_KEY_PATTERN.matcher(key).find()) {
                continue;
            }
            Object sanitized = sanitizeAppliedValue(entry.getValue());
            if (sanitized != null || entry.getValue() == null) {
                safe.put(key, sanitized);
            }
        }
        return safe;
    }

    private static Object sanitizeAppliedValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String str) {
            return AiNodePolicySupport.looksLikeSecretValue(str) ? null : str;
        }
        if (value instanceof Map<?, ?> nested) {
            Map<String, Object> nestedMap = new LinkedHashMap<>();
            for (Map.Entry<?, ?> nestedEntry : nested.entrySet()) {
                if (nestedEntry.getKey() != null) {
                    nestedMap.put(String.valueOf(nestedEntry.getKey()), nestedEntry.getValue());
                }
            }
            return sanitizeAppliedConfig(nestedMap);
        }
        if (value instanceof List<?> list) {
            return list.stream()
                    .map(AiExecutorRegistry::sanitizeAppliedValue)
                    .filter(Objects::nonNull)
                    .toList();
        }
        return value;
    }

    /** 预检用：是否存在可用执行器；生效模式为 LOCAL_MOCK 时恒可用。 */
    public boolean availableForPrecheck() {
        String mode = runtimeSettings.executorMode();
        if (mode == null || mode.isBlank()) {
            // 兼容测试中使用 mock 未返回模式的情况：回退旧环境判断，但只在无任何生效值时。
            if (properties.isLocalMock()) {
                return true;
            }
        } else if (AiModels.EXECUTOR_MODE_LOCAL_MOCK.equalsIgnoreCase(mode.trim())) {
            return true;
        }
        return repository.countAvailableExecutors(
                runtimeSettings.executorHeartbeatTimeoutSeconds()) > 0;
    }

    public List<ExecutorNodeResponse> listNodes() {
        return repository.listExecutorNodes().stream().map(this::toResponse).toList();
    }

    /** 有效状态：DISABLED 优先，其次手动覆盖，否则按心跳上报的原始状态。 */
    public String effectiveStatus(ExecutorNode node) {
        if (node == null) {
            return "OFFLINE";
        }
        if ("DISABLED".equalsIgnoreCase(node.status())) {
            return "DISABLED";
        }
        String override = node.manualOverride();
        if ("ONLINE".equalsIgnoreCase(override) || "OFFLINE".equalsIgnoreCase(override)) {
            return override.toUpperCase(Locale.ROOT);
        }
        return node.status();
    }

    /**
     * 有效在线判定：DISABLED 恒离线；手动覆盖优先（ONLINE 强制在线、OFFLINE 强制离线）；
     * 未覆盖时要求原始状态 ONLINE 且心跳在超时窗口内。
     */
    public boolean isOnline(ExecutorNode node) {
        if (node == null || "DISABLED".equalsIgnoreCase(node.status())) {
            return false;
        }
        String override = node.manualOverride();
        if ("ONLINE".equalsIgnoreCase(override)) {
            return true;
        }
        if ("OFFLINE".equalsIgnoreCase(override)) {
            return false;
        }
        if (node.lastHeartbeatAt() == null || !"ONLINE".equalsIgnoreCase(node.status())) {
            return false;
        }
        OffsetDateTime threshold = OffsetDateTime.now(SHANGHAI)
                .minusSeconds(runtimeSettings.executorHeartbeatTimeoutSeconds());
        return node.lastHeartbeatAt().isAfter(threshold);
    }

    public ExecutorNodeResponse toResponse(ExecutorNode node) {
        boolean canDelete = node.activeJobs() == 0
                && repository.countRunningJobsByOwner(node.name()) == 0L;
        int maxConcurrency = Math.max(1, node.maxConcurrency());
        String timezone = node.scheduleTimezone() == null || node.scheduleTimezone().isBlank()
                ? AiNodePolicySupport.DEFAULT_TIMEZONE : node.scheduleTimezone();
        boolean withinWindow = AiNodePolicySupport.isWithinWindow(
                node.scheduleWindow(), timezone, Instant.now());
        long configVersion = Math.max(1L, node.configVersion());
        String configEtag = AiNodePolicySupport.configEtag(node.id(), configVersion);
        boolean configSynced = Objects.equals(node.appliedConfigVersion(), configVersion);
        List<ExecutorNodeAgent> agents = repository.listNodeAgents(node.id());
        List<ExecutorNodeAgentView> agentViews = agents.stream()
                .map(a -> new ExecutorNodeAgentView(a.agentId(), a.model(), a.contextWindow(),
                        a.thinkingLevels(), a.defaultThinkingLevel(), a.agentClass(), a.adapter(),
                        a.transport(), a.stages(), a.maxConcurrency(), a.version(), a.status()))
                .toList();
        return new ExecutorNodeResponse(node.id(), node.name(), effectiveStatus(node),
                isOnline(node), node.lastHeartbeatAt(), node.activeJobs(),
                node.capabilities() == null ? Map.of() : node.capabilities(),
                node.status(), node.manualOverride(), node.manualOverrideBy(),
                node.manualOverrideAt(), node.manualOverrideReason(), true, canDelete,
                maxConcurrency, node.scheduleWindow(), timezone, withinWindow,
                node.nightAutoAdvance(), node.drainMode(),
                AiNodePolicySupport.withDefaultReasoningEffort(node.runtimeConfig()),
                configVersion, configEtag, node.appliedConfigVersion(),
                node.appliedConfig() == null ? Map.of() : node.appliedConfig(),
                configSynced, node.allowReleaseRuns(), normalizeProtocol(node.apiProtocol()),
                node.agentClass(), agentViews, effectiveMaxConcurrency(node, agents),
                node.lastClaimAt(), AiExecutorCapabilityParser.capabilityClass(node.capabilities()));
    }

    public String nodeName(long nodeId) {
        return repository.findNodeById(nodeId).map(ExecutorNode::name).orElse("unknown");
    }

    /**
     * 节点是否允许领取联合迭代发布运行（release run）：综合检查节点状态、手动覆盖、排空模式、
     * 执行模式、时间窗口、节点字段 {@code allowReleaseRuns}、{@code runtimeConfig} 发布运行开关
     * 以及节点级并发上限（共享普通任务与发布运行槽位）。
     */
    public boolean releaseRunsAllowed(ExecutorPrincipal principal) {
        return releaseRunsAllowedAt(principal, Instant.now());
    }

    /** 按指定时刻判定节点是否允许领取发布运行。 */
    public boolean releaseRunsAllowedAt(ExecutorPrincipal principal, Instant now) {
        if (principal == null) {
            return false;
        }
        Optional<ExecutorNode> nodeOpt = principal.nodeId() > 0
                ? repository.findNodeById(principal.nodeId())
                : Optional.empty();
        if (nodeOpt.isEmpty()) {
            String nodeName = principal.nodeName() == null ? null : principal.nodeName().trim();
            if (nodeName != null && !nodeName.isEmpty()) {
                nodeOpt = repository.findNodeByName(nodeName);
            }
        }
        if (nodeOpt.isEmpty()) {
            return false;
        }
        ExecutorNode node = nodeOpt.get();
        if ("DISABLED".equalsIgnoreCase(node.status())
                || "OFFLINE".equalsIgnoreCase(node.manualOverride())) {
            return false;
        }
        if (node.drainMode()) {
            return false;
        }
        if (AiNodePolicySupport.isInboxQueueMode(node.runtimeConfig())) {
            return false;
        }
        if (!AiNodePolicySupport.releaseRunsAllowed(node.allowReleaseRuns(), node.runtimeConfig())) {
            return false;
        }
        if (!AiNodePolicySupport.isWithinWindow(node.scheduleWindow(), node.scheduleTimezone(),
                now == null ? Instant.now() : now)) {
            return false;
        }
        int maxConcurrency = Math.max(1, node.maxConcurrency());
        long runningOnNode = repository.countRunningJobsByOwner(node.name());
        return runningOnNode < maxConcurrency;
    }

    /** 兼容旧调用：委托至 {@link #releaseRunsAllowed(ExecutorPrincipal)}。 */
    public boolean mergeRunsAllowed(ExecutorPrincipal principal) {
        return releaseRunsAllowed(principal);
    }

    /** 兼容旧调用：委托至 {@link #releaseRunsAllowedAt(ExecutorPrincipal, Instant)}。 */
    public boolean mergeRunsAllowedAt(ExecutorPrincipal principal, Instant now) {
        return releaseRunsAllowedAt(principal, now);
    }

    private AiTargetNodePinReconciler pinReconciler;

    /** 可选注入节点绑定对账器，用于离线清扫时联动释放失效绑定。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPinReconciler(AiTargetNodePinReconciler pinReconciler) {
        this.pinReconciler = pinReconciler;
    }

    /** 刷新各执行器节点活跃任务计数（含普通任务与合并集运行）。 */
    public void refreshActiveJobs() {
        repository.recomputeActiveJobs();
    }

    /** 定时清理：心跳超时节点置离线、重算活动任务数并联动释放失效节点绑定。 */
    public void sweepOffline() {
        repository.sweepOfflineExecutors(runtimeSettings.executorHeartbeatTimeoutSeconds());
        repository.recomputeActiveJobs();
        if (pinReconciler != null) {
            pinReconciler.reconcileAll("OFFLINE_SWEEP");
        }
    }
}
