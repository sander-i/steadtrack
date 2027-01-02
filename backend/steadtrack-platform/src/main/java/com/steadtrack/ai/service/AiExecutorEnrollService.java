// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ExecutorEnrollCode;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreatedResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollEndpoints;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollGuideResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollResponse;
import com.steadtrack.ai.dto.RegentDtos;
import com.steadtrack.ai.protocol.RegentErrorCode;
import com.steadtrack.ai.protocol.RegentException;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.NotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * REMOTE_AGENT 执行器随机接入码与自助接入服务（STEADTRACK-40）。
 *
 * <p>管理员生成一次性/限次随机接入码，用户将接入接口与接入码直接发给
 * Claude Code CLI、ZCode、DeepSeek Harness、Antigravity 等 Agent 工具窗口，
 * 由工具调用 {@code POST /api/v1/ai/executor/enroll} 换取长期节点 Token 并上报首次心跳。</p>
 */
@Service
public class AiExecutorEnrollService {

    private static final String REGENT_HOSTNAME_GUIDANCE =
            "per-agent 和 aggregate 节点均在心跳的 capabilities.hostname 上报 os.hostname()。"
                    + "节点顶层和 agents[] 条目中的 hostname 均去除首尾空白，最多保留前 255 个字符，空白值忽略。";

    public static final String ENROLL_PATH = "/api/v1/ai/executor/enroll";
    public static final String ENROLL_GUIDE_PATH = "/api/v1/ai/executor/enroll/guide";
    public static final String ENROLL_DAEMON_SH_PATH = "/api/v1/ai/executor/enroll/daemon.sh";
    public static final String ENROLL_DAEMON_PS1_PATH = "/api/v1/ai/executor/enroll/daemon.ps1";
    public static final String HEARTBEAT_PATH = "/api/v1/ai/executor/heartbeat";
    public static final String CLAIM_PATH = "/api/v1/ai/executor/claim";
    public static final String EVENTS_PATH = "/api/v1/ai/executor/jobs/{id}/events";
    public static final String COMPLETE_PATH = "/api/v1/ai/executor/jobs/{id}/complete";
    public static final String FAIL_PATH = "/api/v1/ai/executor/jobs/{id}/fail";

    private static final int DEFAULT_TTL_MINUTES = 30;
    private static final int MIN_TTL_MINUTES = 5;
    private static final int MAX_TTL_MINUTES = 1440;
    private static final int DEFAULT_MAX_USES = 64;
    private static final int MAX_USES_LIMIT = 64;
    public static final String EVENTS_TOP_PATH = "/api/v1/ai/executor/events";
    public static final String COMPLETE_TOP_PATH = "/api/v1/ai/executor/complete";
    public static final String FAIL_TOP_PATH = "/api/v1/ai/executor/fail";
    private static final int DEFAULT_LIST_LIMIT = 50;
    private static final int NODE_TOKEN_BYTES = 32;
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    // 去除易混淆字符 0/O/1/I/L，便于人工核对与 Agent 工具无歧义传递。
    private static final char[] CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ".toCharArray();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final AiConfigService configService;
    private final AiRepository repository;
    private final AiRuntimeSettings runtimeSettings;
    private final AiAuditService auditService;
    private final String publicBaseUrl;
    private final AiProperties properties;

    @org.springframework.beans.factory.annotation.Autowired
    public AiExecutorEnrollService(AiConfigService configService, AiRepository repository,
            AiRuntimeSettings runtimeSettings, AiAuditService auditService,
            AiProperties properties,
            @Value("${steadtrack.public-base-url}") String publicBaseUrl) {
        this.configService = configService;
        this.repository = repository;
        this.runtimeSettings = runtimeSettings;
        this.auditService = auditService;
        this.properties = properties;
        this.publicBaseUrl = stripTrailingSlashes(publicBaseUrl);
    }

    /** 兼容单测旧构造（不注入 AiProperties 时使用默认配置）。 */
    public AiExecutorEnrollService(AiConfigService configService, AiRepository repository,
            AiRuntimeSettings runtimeSettings, AiAuditService auditService,
            String publicBaseUrl) {
        this(configService, repository, runtimeSettings, auditService, new AiProperties(),
                publicBaseUrl);
    }

    /** 请求是否携带任一 LEGACY 扩展字段（client/hostname/platform/version/capabilities）。 */
    public boolean isLegacyEnrollRequest(ExecutorEnrollRequest request) {
        if (request == null) {
            return false;
        }
        return (request.client() != null && !request.client().isBlank())
                || (request.hostname() != null && !request.hostname().isBlank())
                || (request.platform() != null && !request.platform().isBlank())
                || (request.version() != null && !request.version().isBlank())
                || (request.capabilities() != null && !request.capabilities().isEmpty());
    }

    /** 生成新的随机接入码（仅系统管理员）；明文码与 promptText 仅此次返回。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorEnrollCodeCreatedResponse createEnrollCode(
            ExecutorEnrollCodeCreateRequest request, SteadTrackPrincipal principal, String baseUrl) {
        configService.requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可生成执行器接入码");

        String defaultNodeName = normalizeOptionalNodeName(request == null ? null : request.nodeName());
        int ttlMinutes = normalizeTtlMinutes(request == null ? null : request.ttlMinutes());
        int maxUses = normalizeMaxUses(request == null ? null : request.maxUses());

        String plainCode = generateEnrollCode();
        String codeHash = AiExecutorRegistry.hashToken(normalizeCode(plainCode));
        String codePrefix = plainCode.substring(0, Math.min(plainCode.length(), 11)) + "…";
        OffsetDateTime expiresAt = OffsetDateTime.now(SHANGHAI).plusMinutes(ttlMinutes);

        ExecutorEnrollCode created = repository.insertEnrollCode(
                codeHash, codePrefix, defaultNodeName, maxUses, expiresAt, principal.userId());

        String normalizedBase = normalizeBaseUrl(baseUrl);
        String enrollUrl = normalizedBase + ENROLL_PATH;
        String guideUrl = normalizedBase + ENROLL_GUIDE_PATH;
        String promptText = buildPromptText(normalizedBase, enrollUrl, guideUrl, plainCode,
                defaultNodeName, expiresAt);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("enrollCodeId", created.id());
        data.put("codePrefix", created.codePrefix());
        data.put("defaultNodeName", created.defaultNodeName());
        data.put("maxUses", created.maxUses());
        data.put("expiresAt", created.expiresAt().toString());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_ENROLL_CODE_CREATED",
                "生成执行器自助接入码（" + created.codePrefix() + "）", data);

        return new ExecutorEnrollCodeCreatedResponse(
                created.id(),
                plainCode,
                created.codePrefix(),
                created.defaultNodeName(),
                created.status(),
                created.maxUses(),
                created.usedCount(),
                created.expiresAt(),
                created.createdAt(),
                normalizedBase,
                enrollUrl,
                guideUrl,
                promptText);
    }

    /** 列出近期接入码记录（仅系统管理员，不含明文与哈希）。 */
    @Transactional(readOnly = true)
    public List<ExecutorEnrollCodeResponse> listEnrollCodes(SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可查看执行器接入码");
        return repository.listEnrollCodes(DEFAULT_LIST_LIMIT).stream()
                .map(AiExecutorEnrollService::toResponse)
                .toList();
    }

    /** 撤销指定未使用接入码（仅系统管理员）。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorEnrollCodeResponse revokeEnrollCode(long id, SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可撤销执行器接入码");
        ExecutorEnrollCode existing = repository.findEnrollCodeById(id)
                .orElseThrow(() -> new NotFoundException("接入码不存在：" + id));
        if (!"ACTIVE".equalsIgnoreCase(existing.status())) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "仅生效中的接入码可撤销，当前状态：" + existing.status());
        }
        ExecutorEnrollCode revoked = repository.revokeEnrollCode(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                        "接入码状态已变更，无法撤销"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("enrollCodeId", revoked.id());
        data.put("codePrefix", revoked.codePrefix());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_ENROLL_CODE_REVOKED",
                "撤销执行器自助接入码（" + revoked.codePrefix() + "）", data);
        return toResponse(revoked);
    }

    /** Agent 工具自助接入（免 JWT，LEGACY 方言）：校验随机接入码，自动创建节点并签发高熵 Token。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorEnrollResponse enroll(ExecutorEnrollRequest request, String baseUrl) {
        return enrollInternal(request, baseUrl, false);
    }

    /** regent 自助接入（REGENT 方言）：裸响应 {nodeId, nodeName, token, issuedAt}。 */
    @Transactional(rollbackFor = Exception.class)
    public RegentDtos.EnrollResponse enrollRegent(ExecutorEnrollRequest request, String baseUrl) {
        ExecutorEnrollResponse legacy = enrollInternal(request, baseUrl, true);
        return new RegentDtos.EnrollResponse(String.valueOf(legacy.nodeId()), legacy.nodeName(),
                legacy.nodeToken(), OffsetDateTime.now(SHANGHAI));
    }

    private static RegentException regentError(RegentErrorCode code, String message) {
        return new RegentException(code, message);
    }

    private ExecutorEnrollResponse enrollInternal(ExecutorEnrollRequest request, String baseUrl,
            boolean regentDialect) {
        configService.requireFeatureEnabled();
        if (request == null || request.code() == null || request.code().isBlank()) {
            if (regentDialect) {
                throw regentError(RegentErrorCode.INVALID_REQUEST, "接入码不能为空（code）");
            }
            throw new BadRequestException("接入码不能为空");
        }
        String normalizedCode = normalizeCode(request.code());
        String codeHash = AiExecutorRegistry.hashToken(normalizedCode);

        ExecutorEnrollCode code = repository.findEnrollCodeByHashForUpdate(codeHash)
                .orElseThrow(() -> regentDialect
                        ? regentError(RegentErrorCode.NODE_UNKNOWN,
                                "接入码无效或不存在，请向管理员申请新的接入码")
                        : new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID,
                                "接入码无效或不存在"));

        if ("REVOKED".equalsIgnoreCase(code.status())) {
            throw regentDialect
                    ? regentError(RegentErrorCode.NODE_UNKNOWN, "接入码已被撤销，请向管理员申请新的接入码")
                    : new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID, "接入码已被撤销");
        }
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        if ("EXPIRED".equalsIgnoreCase(code.status())
                || (code.expiresAt() != null && !code.expiresAt().isAfter(now))) {
            repository.markEnrollCodeExpired(code.id());
            throw regentDialect
                    ? regentError(RegentErrorCode.NODE_UNKNOWN, "接入码已过期，请重新生成")
                    : new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID, "接入码已过期，请重新生成");
        }

        String nodeName = resolveNodeName(request, code);

        // 同接入码 + 同 nodeName 幂等：复用 nodeId，签发新 token，旧 token 进入宽限期。
        Optional<Long> boundNodeId = repository.findEnrollmentNodeIdByCode(code.id(), nodeName);
        if (boundNodeId.isPresent()) {
            ExecutorNode existingNode = repository.findNodeById(boundNodeId.get())
                    .orElseThrow(() -> regentDialect
                            ? regentError(RegentErrorCode.NODE_UNKNOWN,
                                    AiExecutorRegistry.deletedMessage(nodeName))
                            : new NotFoundException("执行器节点不存在：" + boundNodeId.get()));
            if ("DISABLED".equalsIgnoreCase(existingNode.status())) {
                throw regentDialect
                        ? regentError(RegentErrorCode.NODE_MISMATCH,
                                AiExecutorRegistry.disabledMessage(existingNode.name()))
                        : new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                                "执行节点已禁用：" + existingNode.name());
            }
            String newToken = generateNodeToken();
            OffsetDateTime graceUntil = now.plusSeconds(
                    Math.max(0, properties.getExecutor().getTokenGraceSeconds()));
            String existingHash = repository.findNodeTokenHash(existingNode.id()).orElse(null);
            repository.refreshNodeToken(existingNode.id(),
                    AiExecutorRegistry.hashToken(newToken), existingHash, graceUntil);
            auditNodeEnrollment(code, existingNode, request, true);
            return buildEnrollResponse(existingNode, newToken, code, baseUrl, request);
        }

        if (code.usedCount() >= code.maxUses() || "USED".equalsIgnoreCase(code.status())) {
            throw regentDialect
                    ? regentError(RegentErrorCode.NODE_QUOTA_EXCEEDED,
                            "接入码已达到最大使用次数（maxUses=" + code.maxUses() + "）")
                    : new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                            "接入码已达到最大使用次数");
        }

        int maxNodes = properties.getExecutor().getMaxNodes();
        if (maxNodes > 0 && repository.countExecutorNodes() >= maxNodes) {
            throw regentDialect
                    ? regentError(RegentErrorCode.NODE_QUOTA_EXCEEDED,
                            "节点池已达上限（max-nodes=" + maxNodes + "）")
                    : new ConflictException(ErrorCode.AI_JOB_STATE_CONFLICT,
                            "执行器节点数量已达上限 " + maxNodes);
        }

        Optional<ExecutorNode> duplicate = repository.findNodeByName(nodeName);
        if (duplicate != null && duplicate.isPresent()) {
            throw regentDialect
                    ? regentError(RegentErrorCode.NODE_NAME_CONFLICT,
                            "节点名称已被占用：" + nodeName)
                    : new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                            "执行器节点名称已存在：" + nodeName + "，请指定其他 nodeName");
        }

        Map<String, Object> capabilities = regentDialect
                ? AiExecutorCapabilityParser.sanitizeTopLevel(request.capabilities())
                : buildInitialCapabilities(request);
        String nodeToken = generateNodeToken();
        String nodeTokenHash = AiExecutorRegistry.hashToken(nodeToken);

        ExecutorNode createdNode;
        try {
            createdNode = regentDialect
                    ? repository.insertExecutorNodeWithProtocol(nodeName, nodeTokenHash,
                            capabilities, "REGENT", null)
                    : repository.insertExecutorNode(nodeName, nodeTokenHash, capabilities);
        } catch (DataIntegrityViolationException ex) {
            throw regentDialect
                    ? regentError(RegentErrorCode.NODE_NAME_CONFLICT, "节点名称已被占用：" + nodeName)
                    : new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                            "执行器节点名称已被占用：" + nodeName);
        }

        repository.insertEnrollRedemption(code.id(), createdNode.id());
        repository.incrementEnrollCodeUsed(code.id(), createdNode.id())
                .orElseThrow(() -> new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                        "接入码状态已变更，请重试"));

        auditNodeEnrollment(code, createdNode, request, false);
        return buildEnrollResponse(createdNode, nodeToken, code, baseUrl, request);
    }

    private void auditNodeEnrollment(ExecutorEnrollCode code, ExecutorNode node,
            ExecutorEnrollRequest request, boolean reissue) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enrollCodeId", code.id());
        data.put("codePrefix", code.codePrefix());
        data.put("nodeId", node.id());
        data.put("nodeName", node.name());
        data.put("client", trimOrNull(request.client(), 64));
        data.put("tokenReissued", reissue);
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_ENROLLED",
                (reissue ? "节点通过接入码重新签发 token「" : "通过接入码自动接入节点「")
                        + node.name() + "」", data);
    }

    private ExecutorEnrollResponse buildEnrollResponse(ExecutorNode node, String nodeToken,
            ExecutorEnrollCode code, String baseUrl, ExecutorEnrollRequest request) {
        String normalizedBase = normalizeBaseUrl(baseUrl);
        int heartbeatInterval = runtimeSettings.heartbeatIntervalSeconds();
        int leaseSeconds = runtimeSettings.leaseSeconds();
        ExecutorEnrollEndpoints endpoints = buildEndpoints();
        String daemonShUrl = normalizedBase + ENROLL_DAEMON_SH_PATH;
        String daemonPs1Url = normalizedBase + ENROLL_DAEMON_PS1_PATH;
        String clientHint = trimOrNull(request.client(), 64);
        String envSnippet = String.join("\n",
                "STEADTRACK_BASE_URL=" + normalizedBase,
                "STEADTRACK_EXECUTOR_NODE_NAME=" + node.name(),
                "STEADTRACK_EXECUTOR_TOKEN=" + nodeToken,
                "HEARTBEAT_INTERVAL_SECONDS=" + heartbeatInterval,
                "STEADTRACK_CLIENT=" + (clientHint == null ? "regent" : clientHint),
                "TLS_VERIFY=true",
                "GIT_SSL_VERIFY=true");
        return new ExecutorEnrollResponse(
                node.id(),
                node.name(),
                nodeToken,
                normalizedBase,
                endpoints,
                heartbeatInterval,
                leaseSeconds,
                envSnippet,
                daemonShUrl,
                daemonPs1Url);
    }

    /** 返回自描述接入指南 JSON（面向 regent 维护者，同时保留 LEGACY 接入说明）。 */
    public ExecutorEnrollGuideResponse buildGuide(String baseUrl) {
        String normalizedBase = normalizeBaseUrl(baseUrl);
        String daemonShUrl = normalizedBase + ENROLL_DAEMON_SH_PATH;
        String daemonPs1Url = normalizedBase + ENROLL_DAEMON_PS1_PATH;
        Map<String, Object> requestSchema = new LinkedHashMap<>();
        requestSchema.put("code", "必填，管理员生成的可复用接入码（默认最多绑定 64 个不同节点，TTL 默认 30 分钟可配至 1440）");
        requestSchema.put("nodeName", "可选，1–64 字符；per-agent 节点建议命名 <prefix>-<host>-<instance>-<agentId>");
        requestSchema.put("capabilities", "regent 心跳可选字段，注册时请省略。节点顶层和 agents[] 条目共用白名单 13 字段"
                + "（agentId/model/contextWindow/thinkingLevels/defaultThinkingLevel/class/adapter/transport/"
                + "stages/maxConcurrency/version/platform/hostname），未知键丢弃。");
        requestSchema.put("client / hostname / platform / version", "可选；携带任一 LEGACY 扩展字段时按旧 Agent 工具协议返回 ApiResponse 信封并建 LEGACY 节点（deprecated）");

        List<String> steps = List.of(
                "1. 使用 POST " + normalizedBase + ENROLL_PATH
                        + " 提交 JSON（至少包含 code，推荐携带 nodeName；不带 client/hostname/platform/version/capabilities 即为 regent 方言，返回裸 JSON {nodeId, nodeName, token, issuedAt}）。",
                "2. 保存一次性返回的 token（长期有效，仅存哈希；重新 enroll 会返回同一 nodeId 并签发新 token，旧 token 保留 5 分钟宽限）。",
                "3. 使用 Authorization: Bearer <token> 调用 POST " + normalizedBase + HEARTBEAT_PATH
                        + "，请求体可带 capabilities/status/appliedConfigVersion/appliedConfig。" + REGENT_HOSTNAME_GUIDANCE
                        + "响应 desiredConfig 含 configVersion/maxConcurrency/allowedStages/drainMode/claimEnabled/status/class。",
                "4. 心跳 status=OFFLINE 表示节点主动下线（保留节点与 token，可再次 ONLINE 恢复）；心跳超时 3×15s=45s 平台自动判离线。",
                "5. 任务协议：POST " + CLAIM_PATH + "（空队列 204 无体，有任务裸 JSON，单节点最小间隔 1s，超出 429+Retry-After）；"
                        + "POST " + EVENTS_TOP_PATH + "（批量事件 {nodeId,jobId,events}）；POST " + COMPLETE_TOP_PATH
                        + "；POST " + FAIL_TOP_PATH + "；GET /api/v1/ai/executor/jobs/{jobId} 只读对账。",
                "6. 所有请求建议携带 Idempotency-Key 头（24h 内按 (nodeId, endpoint, key) 幂等；同键不同请求体 409 IDEMPOTENCY_CONFLICT）；错误体统一 {\"error\":{\"code\",\"message\"}}。",
                "7. 认证失败统一 401 NODE_UNKNOWN：令牌缺失/无效/已吊销/轮换过期/节点禁用/节点已删除五种 message 分别提示；regent 应保持绑定、停止 claim 并指数退避，不要自动 enroll。",
                "8. 接入码可复用：一个接入码可注册多个节点（per-agent 每个 agent 一个节点，或一个 aggregate 节点通过 capabilities.agents[] 上报多个 agent）；节点池上限默认 64。",
                "9. 旧 Agent 工具直连（LEGACY，使用 ApiResponse 信封、/jobs/{id}/events|complete|fail、HANDOFF.md 自动续接）标记 deprecated，仅保留兼容；守护脚本 " + daemonShUrl + " / " + daemonPs1Url + " 仅服务 LEGACY 心跳。");

        return new ExecutorEnrollGuideResponse(
                "PULL_ENROLL",
                "SteadTrack 执行器接入协议（regent 方言为主，旧 Agent 工具 LEGACY 兼容保留）：凭随机接入码注册节点、换取长期 Bearer Token，并按 REGENT 线格式心跳/领单/上报事件与终态。",
                List.of("regent", "Claude Code CLI (deprecated)", "ZCode (deprecated)",
                        "DeepSeek Harness (deprecated)", "Antigravity (deprecated)"),
                normalizedBase + ENROLL_PATH,
                normalizedBase + ENROLL_GUIDE_PATH,
                daemonShUrl,
                daemonPs1Url,
                buildEndpoints(),
                requestSchema,
                steps);
    }

    /** 读取内置心跳守护脚本资源（sh 或 ps1）。 */
    public String loadDaemonScript(String kind) {
        String resourcePath = switch (kind) {
            case "sh" -> "/enroll/daemon.sh";
            case "ps1" -> "/enroll/daemon.ps1";
            default -> throw new NotFoundException("不支持的守护脚本类型：" + kind);
        };
        try (InputStream in = AiExecutorEnrollService.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new NotFoundException("守护脚本资源不存在：" + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("读取守护脚本失败：" + resourcePath, ex);
        }
    }

    private static ExecutorEnrollEndpoints buildEndpoints() {
        return new ExecutorEnrollEndpoints(
                HEARTBEAT_PATH, CLAIM_PATH, EVENTS_PATH, COMPLETE_PATH, FAIL_PATH);
    }

    private static ExecutorEnrollCodeResponse toResponse(ExecutorEnrollCode code) {
        return new ExecutorEnrollCodeResponse(
                code.id(),
                code.codePrefix(),
                code.defaultNodeName(),
                code.status(),
                code.maxUses(),
                code.usedCount(),
                code.usedByNodeId(),
                code.usedByNodeName(),
                code.usedAt(),
                code.expiresAt(),
                code.createdBy(),
                code.createdAt());
    }

    private static void requireSystemAdmin(SteadTrackPrincipal principal, String message) {
        if (principal == null || !principal.systemAdmin()) {
            throw new BusinessException(ErrorCode.AI_PERMISSION_DENIED, message);
        }
    }

    private static String normalizeOptionalNodeName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64) {
            throw new BadRequestException("预设节点名称不能超过 64 字符");
        }
        return trimmed;
    }

    private static int normalizeTtlMinutes(Integer raw) {
        if (raw == null) {
            return DEFAULT_TTL_MINUTES;
        }
        if (raw < MIN_TTL_MINUTES || raw > MAX_TTL_MINUTES) {
            throw new BadRequestException("接入码有效期需在 " + MIN_TTL_MINUTES
                    + "–" + MAX_TTL_MINUTES + " 分钟之间");
        }
        return raw;
    }

    private static int normalizeMaxUses(Integer raw) {
        if (raw == null) {
            return DEFAULT_MAX_USES;
        }
        if (raw < 1 || raw > MAX_USES_LIMIT) {
            throw new BadRequestException("接入码最大使用次数需在 1–" + MAX_USES_LIMIT + " 之间");
        }
        return raw;
    }

    private static String resolveNodeName(ExecutorEnrollRequest request, ExecutorEnrollCode code) {
        String candidate = trimOrNull(request.nodeName(), 64);
        if (candidate == null) {
            candidate = trimOrNull(code.defaultNodeName(), 64);
        }
        if (candidate == null) {
            candidate = trimOrNull(request.hostname(), 64);
        }
        if (candidate == null) {
            candidate = "agent-" + randomSegment(6).toLowerCase(Locale.ROOT);
        }
        return candidate;
    }

    private static Map<String, Object> buildInitialCapabilities(ExecutorEnrollRequest request) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (request.capabilities() != null && !request.capabilities().isEmpty()) {
            merged.putAll(request.capabilities());
        }
        putIfPresent(merged, "client", trimOrNull(request.client(), 64));
        putIfPresent(merged, "hostname", trimOrNull(request.hostname(), 128));
        putIfPresent(merged, "platform", trimOrNull(request.platform(), 64));
        putIfPresent(merged, "version", trimOrNull(request.version(), 64));
        return merged;
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !target.containsKey(key)) {
            target.put(key, value);
        }
    }

    private static String trimOrNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return publicBaseUrl;
        }
        return stripTrailingSlashes(baseUrl);
    }

    private static String stripTrailingSlashes(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String normalizeCode(String raw) {
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String generateEnrollCode() {
        return "STEADTRACK-" + randomSegment(4) + "-" + randomSegment(4)
                + "-" + randomSegment(4) + "-" + randomSegment(4);
    }

    private static String randomSegment(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(CODE_ALPHABET[SECURE_RANDOM.nextInt(CODE_ALPHABET.length)]);
        }
        return sb.toString();
    }

    private static String generateNodeToken() {
        byte[] bytes = new byte[NODE_TOKEN_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String buildPromptText(String baseUrl, String enrollUrl, String guideUrl,
            String plainCode, String defaultNodeName, OffsetDateTime expiresAt) {
        String nodeHint = defaultNodeName == null ? "按 <prefix>-<host>-<instance>-<agentId> 命名" : defaultNodeName;
        return String.join("\n",
                "请将本机 regent 执行器接入 SteadTrack 平台（接入码可复用，一个接入码可注册多个节点，默认节点池上限 64）：",
                "- 接入接口：POST " + enrollUrl,
                "- 接入指南：GET " + guideUrl,
                "- 接入码：" + plainCode,
                "- 建议节点名：" + nodeHint,
                "- 接入码有效期至：" + expiresAt,
                "",
                "请在 regent 配置中填写：",
                "1. steadtrack.enabled=true",
                "2. steadtrack.base_url=" + baseUrl,
                "3. steadtrack.enroll.code=" + plainCode,
                "4. steadtrack.enroll.agents=<白名单 agentId 列表>；per-agent 部署为每个 agent 单独 enroll 一个节点，aggregate 部署在一个节点上报 capabilities.agents[]",
                "",
                "按以下顺序启动：",
                "- 调用 POST " + enrollUrl + "，请求体只带 {code, nodeName}（不要带 client/hostname/platform/version/capabilities，即走 regent 方言），拿到裸响应 {nodeId, nodeName, token, issuedAt}；同一 (接入码, 节点名) 重复 enroll 会返回同一 nodeId 并签发新 token（旧 token 5 分钟宽限）。token 长期有效，请写入本机私有配置，不要提交到 Git。",
                "- 使用 Authorization: Bearer <token> 调用 POST " + baseUrl + HEARTBEAT_PATH + " 上线，capabilities 仅上报白名单 13 字段（agentId/model/contextWindow/thinkingLevels/defaultThinkingLevel/class/adapter/transport/stages/maxConcurrency/version/platform/hostname），不要上报 bin/args/env/路径。",
                "- " + REGENT_HOSTNAME_GUIDANCE,
                "- 按 desiredConfig（configVersion/maxConcurrency/allowedStages/drainMode/claimEnabled/status/class）热加载；所有请求携带 Idempotency-Key；401 NODE_UNKNOWN 时停止 claim 并按 401/403 分类记录，不要自动重新 enroll。",
                "- 任务链路：POST " + CLAIM_PATH + " 领单（空 204）→ POST " + EVENTS_TOP_PATH
                        + " 批量事件 → POST " + COMPLETE_TOP_PATH + " 或 POST " + FAIL_TOP_PATH
                        + " 回执；payload.prompt 原样作为任务 goal 不改写；result 按 {status,summary,artifacts,checks,remaining,handoff_hint} 组织。",
                "- 确认心跳正常、日志出现 desiredConfig 后向我汇报节点名、节点数、运行方式与日志路径。");
    }
}
