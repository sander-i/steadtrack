// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.ExecutorEnrollCode;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreatedResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollEndpoints;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollGuideResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollResponse;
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
    private static final int DEFAULT_MAX_USES = 1;
    private static final int MAX_USES_LIMIT = 20;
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

    public AiExecutorEnrollService(AiConfigService configService, AiRepository repository,
            AiRuntimeSettings runtimeSettings, AiAuditService auditService,
            @Value("${steadtrack.public-base-url}") String publicBaseUrl) {
        this.configService = configService;
        this.repository = repository;
        this.runtimeSettings = runtimeSettings;
        this.auditService = auditService;
        this.publicBaseUrl = stripTrailingSlashes(publicBaseUrl);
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

    /** Agent 工具自助接入（免 JWT）：校验随机接入码，自动创建节点并签发高熵 Token。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorEnrollResponse enroll(ExecutorEnrollRequest request, String baseUrl) {
        configService.requireFeatureEnabled();
        if (request == null || request.code() == null || request.code().isBlank()) {
            throw new BadRequestException("接入码不能为空");
        }
        String normalizedCode = normalizeCode(request.code());
        String codeHash = AiExecutorRegistry.hashToken(normalizedCode);

        ExecutorEnrollCode code = repository.findEnrollCodeByHashForUpdate(codeHash)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID,
                        "接入码无效或不存在"));

        if ("REVOKED".equalsIgnoreCase(code.status())) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID, "接入码已被撤销");
        }
        if ("USED".equalsIgnoreCase(code.status()) || code.usedCount() >= code.maxUses()) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "接入码已达到最大使用次数");
        }
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        if (code.expiresAt() != null && !code.expiresAt().isAfter(now)) {
            repository.markEnrollCodeExpired(code.id());
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID, "接入码已过期，请重新生成");
        }

        String nodeName = resolveNodeName(request, code);
        Optional<ExecutorNode> duplicate = repository.findNodeByName(nodeName);
        if (duplicate != null && duplicate.isPresent()) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "执行器节点名称已存在：" + nodeName + "，请指定其他 nodeName");
        }

        Map<String, Object> capabilities = buildInitialCapabilities(request);
        String nodeToken = generateNodeToken();
        String nodeTokenHash = AiExecutorRegistry.hashToken(nodeToken);

        ExecutorNode createdNode;
        try {
            createdNode = repository.insertExecutorNode(nodeName, nodeTokenHash, capabilities);
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "执行器节点名称已被占用：" + nodeName);
        }

        repository.markEnrollCodeUsed(code.id(), createdNode.id())
                .orElseThrow(() -> new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                        "接入码状态已变更，请重试"));

        String normalizedBase = normalizeBaseUrl(baseUrl);
        int heartbeatInterval = runtimeSettings.heartbeatIntervalSeconds();
        int leaseSeconds = runtimeSettings.leaseSeconds();
        ExecutorEnrollEndpoints endpoints = buildEndpoints();
        String daemonShUrl = normalizedBase + ENROLL_DAEMON_SH_PATH;
        String daemonPs1Url = normalizedBase + ENROLL_DAEMON_PS1_PATH;
        String clientHint = trimOrNull(request.client(), 64);
        String envSnippet = String.join("\n",
                "STEADTRACK_BASE_URL=" + normalizedBase,
                "STEADTRACK_EXECUTOR_NODE_NAME=" + createdNode.name(),
                "STEADTRACK_EXECUTOR_TOKEN=" + nodeToken,
                "HEARTBEAT_INTERVAL_SECONDS=" + heartbeatInterval,
                "STEADTRACK_CLIENT=" + (clientHint == null ? "heartbeat-daemon" : clientHint),
                "TLS_VERIFY=true",
                "GIT_SSL_VERIFY=true");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enrollCodeId", code.id());
        data.put("codePrefix", code.codePrefix());
        data.put("nodeId", createdNode.id());
        data.put("nodeName", createdNode.name());
        data.put("client", clientHint);
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_ENROLLED",
                "Agent 工具通过接入码自动接入节点「" + createdNode.name() + "」", data);

        return new ExecutorEnrollResponse(
                createdNode.id(),
                createdNode.name(),
                nodeToken,
                normalizedBase,
                endpoints,
                heartbeatInterval,
                leaseSeconds,
                envSnippet,
                daemonShUrl,
                daemonPs1Url);
    }

    /** 返回自描述接入指南 JSON，方便 Agent 工具自动理解接入协议与后台守护配置。 */
    public ExecutorEnrollGuideResponse buildGuide(String baseUrl) {
        String normalizedBase = normalizeBaseUrl(baseUrl);
        String daemonShUrl = normalizedBase + ENROLL_DAEMON_SH_PATH;
        String daemonPs1Url = normalizedBase + ENROLL_DAEMON_PS1_PATH;
        Map<String, Object> requestSchema = new LinkedHashMap<>();
        requestSchema.put("code", "必填，管理员生成的一次性/限次随机接入码");
        requestSchema.put("nodeName", "可选，1–64 字符；未传时使用预设节点名或 hostname");
        requestSchema.put("client", "可选，如 claude-code-cli / zcode / deepseek-harness / antigravity");
        requestSchema.put("hostname", "可选，当前主机名");
        requestSchema.put("platform", "可选，如 windows-amd64 / linux-amd64 / darwin-arm64");
        requestSchema.put("version", "可选，执行器或工具版本号");
        requestSchema.put("capabilities", "可选，JSON 对象，例如 {\"stages\":[\"CODING\",\"TESTING\"]}");

        List<String> steps = List.of(
                "1. 使用 POST " + normalizedBase + ENROLL_PATH
                        + " 提交 JSON（至少包含 code 字段，推荐同时携带 nodeName、client、hostname、platform）。",
                "2. 从响应 data 中保存一次性返回的 nodeToken、nodeName、steadtrackBaseUrl 与 envSnippet。",
                "3. 将 envSnippet 写入本机私有配置 ~/.steadtrack-executor/config.env（Windows：%USERPROFILE%\\.steadtrack-executor\\config.env；Linux/macOS：chmod 600），不要提交到代码仓库。",
                "4. 使用 Authorization: Bearer <nodeToken> 调用 POST "
                        + normalizedBase + HEARTBEAT_PATH + " 验证首次心跳成功。",
                "5. 在本机配置后台常驻心跳/执行器守护进程（防止超时自动下线）："
                        + "若本机已有完整 steadtrack-ai-executor，请配置为后台常驻服务；否则下载轻量化守护脚本"
                        + "（Windows: " + daemonPs1Url + "，Linux/macOS: " + daemonShUrl + "）并配置开机/登录自启"
                        + "（Windows 计划任务 / Linux systemd --user 或 nohup+@reboot cron / macOS launchd），"
                        + "确认进程运行且日志出现 heartbeat ok。");

        return new ExecutorEnrollGuideResponse(
                "PULL_ENROLL",
                "SteadTrack 远程 Agent 节点自助接入协议：凭接入接口 + 随机接入码自动注册节点、换取长期 Bearer Token，并配置后台常驻心跳守护进程。",
                List.of("Claude Code CLI", "ZCode", "DeepSeek Harness", "Antigravity"),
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
        String nodeHint = defaultNodeName == null ? "自动使用本机 hostname" : defaultNodeName;
        String daemonShUrl = baseUrl + ENROLL_DAEMON_SH_PATH;
        String daemonPs1Url = baseUrl + ENROLL_DAEMON_PS1_PATH;
        return String.join("\n",
                "请帮我将当前设备环境自动接入到 SteadTrack 的 AI 自动化执行器节点池，并配置后台常驻心跳守护进程（避免节点超时自动下线）：",
                "- 接入接口：POST " + enrollUrl,
                "- 接入指南：GET " + guideUrl,
                "- 守护脚本（Windows）：GET " + daemonPs1Url,
                "- 守护脚本（Linux/macOS）：GET " + daemonShUrl,
                "- 随机接入码：" + plainCode,
                "- 建议节点名：" + nodeHint,
                "- 有效期至：" + expiresAt,
                "",
                "请按以下步骤完成：",
                "1. 调用 POST " + enrollUrl + "，携带 JSON：{ \"code\": \"" + plainCode
                        + "\", \"nodeName\": \"<节点名>\", \"client\": \"<当前工具名>\", \"hostname\": \"<主机名>\", \"platform\": \"<系统平台>\" }。",
                "2. 将响应中的 envSnippet 写入本机私有配置（Windows：%USERPROFILE%\\.steadtrack-executor\\config.env；Linux/macOS：~/.steadtrack-executor/config.env 并 chmod 600），不要提交到 Git。",
                "3. 先使用 nodeToken 调用一次 POST " + baseUrl + HEARTBEAT_PATH + " 验证首次心跳上线。",
                "4. 配置后台常驻心跳/执行器守护进程：",
                "   - 若本机已安装 steadtrack-ai-executor，优先配置其为后台常驻服务；",
                "   - 否则下载对应平台守护脚本（Windows 保存为 %USERPROFILE%\\.steadtrack-executor\\daemon.ps1 并注册开机/登录后台计划任务或隐藏窗口启动；Linux 保存为 ~/.steadtrack-executor/daemon.sh 并配置 systemd --user 服务或 nohup + @reboot cron；macOS 配置 launchd LaunchAgent）。",
                "5. 确认守护进程正在后台运行、日志持续输出 heartbeat ok，并向我汇报节点名、服务/计划任务名、PID 与日志路径。");
    }
}
