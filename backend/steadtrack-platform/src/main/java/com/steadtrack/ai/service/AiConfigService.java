// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiExecutorNodeConfig;
import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.ConfigSource;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.ItemOverride;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.PrecheckCheck;
import com.steadtrack.ai.domain.AiModels.PrecheckOutcome;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfig;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.ProjectWorkspace;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.StageOverride;
import com.steadtrack.ai.dto.AiDtos.AgentPoolSummaryResponse;
import com.steadtrack.ai.dto.AiDtos.AiJobEventResponse;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.CustomProjectConfigResponse;
import com.steadtrack.ai.dto.AiDtos.EffectiveConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeTokenRotatedResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorNodeUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigResponse;
import com.steadtrack.ai.dto.AiDtos.GlobalConfigUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.ItemAiConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ItemConfigUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.ItemOverrideResponse;
import com.steadtrack.ai.dto.AiDtos.NodeManualOverrideRequest;
import com.steadtrack.ai.dto.AiDtos.PrecheckResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectConfigResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectConfigUpdateRequest;
import com.steadtrack.ai.dto.AiDtos.ProjectCronSettingResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.service.WorkItemQueryService;
import com.steadtrack.workitem.service.WorkItemQueryService.ItemContext;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 自动化配置服务：全局默认配置、项目继承/自定义、需求级覆盖与乐观锁版本控制
 * （STEADTRACK-31 §6/§8.4、STEADTRACK-34）。
 */
@Service
public class AiConfigService {

    private static final List<String> ALLOWED_ITEM_TYPES = List.of("REQUIREMENT", "BUG");

    private final AiProperties properties;
    private final AiRepository repository;
    private final AiExecutorRegistry executorRegistry;
    private final AiAuditService auditService;
    private final AiJobViewService jobViewService;
    private final AiPrecheckFingerprint fingerprint;
    private final PermissionService permissionService;
    private final WorkItemQueryService workItemQueryService;

    public AiConfigService(AiProperties properties, AiRepository repository,
            AiExecutorRegistry executorRegistry, AiAuditService auditService,
            AiJobViewService jobViewService, AiPrecheckFingerprint fingerprint,
            PermissionService permissionService, WorkItemQueryService workItemQueryService) {
        this.properties = properties;
        this.repository = repository;
        this.executorRegistry = executorRegistry;
        this.auditService = auditService;
        this.jobViewService = jobViewService;
        this.fingerprint = fingerprint;
        this.permissionService = permissionService;
        this.workItemQueryService = workItemQueryService;
    }

    /** 功能关闭时所有 AI 接口返回 7001。 */
    public void requireFeatureEnabled() {
        if (!properties.isEnabled()) {
            throw new BusinessException(ErrorCode.AI_DISABLED, ErrorCode.AI_DISABLED.message());
        }
    }

    /** 校验当前用户具备 MANAGE_PROJECT，否则 7005（403）。 */
    public void requireCanManage(Project project) {
        if (!permissionService.has(project.getKey(), ProjectPermission.MANAGE_PROJECT)) {
            throw new BusinessException(ErrorCode.AI_PERMISSION_DENIED, "无权限：需要项目负责人");
        }
    }

    public boolean canManage(Project project) {
        return permissionService.has(project.getKey(), ProjectPermission.MANAGE_PROJECT);
    }

    /** 项目已保存的原始配置（含 GLOBAL 模式下保留的自定义值）；无记录返回默认值。 */
    public ProjectConfig loadRawProjectConfig(long projectId) {
        return repository.findProjectConfig(projectId)
                .orElseGet(() -> ProjectConfig.defaults(projectId));
    }

    /** 兼容旧调用：返回项目已保存配置（未合并全局）；无记录返回默认值。 */
    public ProjectConfig loadProjectConfig(long projectId) {
        return loadRawProjectConfig(projectId);
    }

    public GlobalConfig loadGlobalConfig() {
        return repository.findGlobalConfig();
    }

    /** 项目生效配置：GLOBAL = 全局共享配置 + 项目仓库映射 + 项目启用开关；CUSTOM = 本项目整套配置。 */
    public ProjectConfig effectiveProjectConfig(long projectId) {
        ProjectConfig saved = loadRawProjectConfig(projectId);
        return resolveEffectiveProjectConfig(saved, repository.findGlobalConfig());
    }

    private ProjectConfig resolveEffectiveProjectConfig(ProjectConfig saved, GlobalConfig global) {
        ProjectConfig base;
        if (saved.configMode() != ProjectConfigMode.GLOBAL) {
            base = saved;
        } else {
            PrecheckRules globalRules = global.precheckRules() == null
                    ? PrecheckRules.defaults() : global.precheckRules();
            PrecheckRules savedRules = saved.precheckRules() == null
                    ? PrecheckRules.defaults() : saved.precheckRules();
            PrecheckRules mergedRules = new PrecheckRules(
                    globalRules.allowedTypes(),
                    globalRules.estimateThresholdHours(),
                    globalRules.childThreshold(),
                    globalRules.highRiskKeywords(),
                    globalRules.allowedChangeCategories(),
                    savedRules.repositoryUrl(),
                    savedRules.gitlabProjectId(),
                    savedRules.previewUrlTemplate());
            base = new ProjectConfig(
                    saved.projectId(),
                    saved.enabled(),
                    global.stages(),
                    global.autoAdvance(),
                    global.releaseRequireApproval(),
                    global.maxConcurrency(),
                    global.stageTimeoutSeconds(),
                    global.maxRetries(),
                    mergedRules,
                    saved.version(),
                    saved.updatedBy(),
                    saved.updatedAt(),
                    ProjectConfigMode.GLOBAL,
                    global.cronEnabled(),
                    global.cronExpression(),
                    global.defaultStage(),
                    global.defaultChangeCategory());
        }
        // STEADTRACK-38：项目工作区中非空的仓库映射字段覆盖预检规则；两种配置方式均生效。
        return applyWorkspaceMapping(base);
    }

    /** 工作区字段非空时覆盖对应预检规则字段；工作区为空字段保持原值（兼容旧数据）。 */
    private ProjectConfig applyWorkspaceMapping(ProjectConfig base) {
        Optional<ProjectWorkspace> found = repository.findProjectWorkspace(base.projectId());
        if (found == null || found.isEmpty()) {
            return base;
        }
        ProjectWorkspace workspace = found.get();
        PrecheckRules rules = base.precheckRules() == null
                ? PrecheckRules.defaults() : base.precheckRules();
        String repositoryUrl = nonBlankOr(rules.repositoryUrl(), workspace.repositoryUrl());
        String gitlabProjectId = nonBlankOr(rules.gitlabProjectId(),
                workspace.gitlabProjectId());
        String previewUrlTemplate = nonBlankOr(rules.previewUrlTemplate(),
                workspace.previewUrlTemplate());
        if (Objects.equals(repositoryUrl, rules.repositoryUrl())
                && Objects.equals(gitlabProjectId, rules.gitlabProjectId())
                && Objects.equals(previewUrlTemplate, rules.previewUrlTemplate())) {
            return base;
        }
        PrecheckRules merged = new PrecheckRules(
                rules.allowedTypes(),
                rules.estimateThresholdHours(),
                rules.childThreshold(),
                rules.highRiskKeywords(),
                rules.allowedChangeCategories(),
                repositoryUrl,
                gitlabProjectId,
                previewUrlTemplate);
        return new ProjectConfig(
                base.projectId(),
                base.enabled(),
                base.stages(),
                base.autoAdvance(),
                base.releaseRequireApproval(),
                base.maxConcurrency(),
                base.stageTimeoutSeconds(),
                base.maxRetries(),
                merged,
                base.version(),
                base.updatedBy(),
                base.updatedAt(),
                base.configMode(),
                base.cronEnabled(),
                base.cronExpression(),
                base.defaultStage(),
                base.defaultChangeCategory());
    }

    private static String nonBlankOr(String fallback, String preferred) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred.trim();
        }
        return fallback == null ? "" : fallback;
    }

    /** 项目工作区默认分支；未配置或为空时返回 fallback（通常为 main 或原 payload 值）。 */
    public String projectBaseBranch(long projectId, String fallback) {
        Optional<ProjectWorkspace> found = repository.findProjectWorkspace(projectId);
        if (found != null && found.isPresent()) {
            String branch = found.get().defaultBranch();
            if (branch != null && !branch.isBlank()) {
                return branch.trim();
            }
        }
        return fallback;
    }

    /** 项目工作区路径；未配置或为空时返回 null（payload 不写入该字段）。 */
    public String projectWorkspacePath(long projectId) {
        Optional<ProjectWorkspace> found = repository.findProjectWorkspace(projectId);
        if (found != null && found.isPresent()) {
            String path = found.get().workspacePath();
            if (path != null && !path.isBlank()) {
                return path.trim();
            }
        }
        return null;
    }

    /** 项目生效配置 + 需求级覆盖 → 生效配置。 */
    public EffectiveConfig effective(long projectId, long itemId) {
        ProjectConfig projectConfig = effectiveProjectConfig(projectId);
        ItemOverride itemOverride = repository.findItemOverride(itemId).orElse(null);
        Boolean itemEnabled = itemOverride == null ? null : itemOverride.enabled();
        boolean enabled = projectConfig.enabled() && (itemEnabled == null || itemEnabled);

        Set<Stage> stages = new LinkedHashSet<>(projectConfig.stages());
        Map<String, StageOverride> itemOverrides = new LinkedHashMap<>();
        if (itemOverride != null && itemOverride.stages() != null) {
            itemOverrides.putAll(itemOverride.stages());
            for (Stage stage : Stage.ORDER) {
                StageOverride override = itemOverride.stages().get(stage.name());
                if (override == StageOverride.ENABLED) {
                    stages.add(stage);
                } else if (override == StageOverride.DISABLED) {
                    stages.remove(stage);
                }
            }
        }
        List<Stage> orderedStages = Stage.ORDER.stream().filter(stages::contains).toList();
        boolean overridden = itemOverride != null && itemOverride.hasAnyOverride();
        return new EffectiveConfig(
                projectId,
                enabled,
                projectConfig.enabled(),
                itemEnabled,
                overridden,
                orderedStages,
                overridden ? ConfigSource.ITEM_OVERRIDE : ConfigSource.PROJECT_DEFAULT,
                itemOverrides,
                projectConfig.autoAdvance(),
                projectConfig.releaseRequireApproval(),
                projectConfig.maxConcurrency(),
                projectConfig.stageTimeoutSeconds(),
                projectConfig.maxRetries(),
                projectConfig.precheckRules(),
                projectConfig,
                itemOverride,
                projectConfig.configMode(),
                projectConfig.cronEnabled(),
                projectConfig.cronExpression(),
                projectConfig.defaultStage(),
                projectConfig.defaultChangeCategory());
    }

    // ------------------------------------------------------------------
    // 全局配置
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public GlobalConfigResponse getGlobalConfig(SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        GlobalConfig global = repository.findGlobalConfig();
        return toGlobalConfigResponse(principal, global);
    }

    @Transactional(rollbackFor = Exception.class)
    public GlobalConfigResponse updateGlobalConfig(long expectedVersion,
            GlobalConfigUpdateRequest request, SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        if (principal == null || !principal.systemAdmin()) {
            throw new BusinessException(ErrorCode.AI_PERMISSION_DENIED,
                    "无权限：仅系统管理员可编辑全局 AI 自动化配置");
        }
        if (expectedVersion < 0) {
            throw new BadRequestException("配置版本号非法");
        }
        GlobalConfig current = repository.findGlobalConfig();
        GlobalConfigUpdateRequest req = request == null
                ? new GlobalConfigUpdateRequest(null, null, null, null, null, null, null, null,
                        null, null, null)
                : request;
        List<Stage> stages = req.stages() == null
                ? current.stages() : normalizeStages(req.stages());
        boolean autoAdvance = req.autoAdvance() == null ? current.autoAdvance() : req.autoAdvance();
        boolean releaseRequireApproval = req.releaseRequireApproval() == null
                ? current.releaseRequireApproval() : req.releaseRequireApproval();
        int maxConcurrency = req.maxConcurrency() == null
                ? current.maxConcurrency() : req.maxConcurrency();
        int stageTimeoutSeconds = req.stageTimeoutSeconds() == null
                ? current.stageTimeoutSeconds() : req.stageTimeoutSeconds();
        int maxRetries = req.maxRetries() == null ? current.maxRetries() : req.maxRetries();
        validateRanges(maxConcurrency, stageTimeoutSeconds, maxRetries);
        PrecheckRules rules = req.precheckRules() == null
                ? withoutProjectMapping(current.precheckRules())
                : withoutProjectMapping(normalizeRules(req.precheckRules()));
        Stage defaultStage = resolveDefaultStage(stages, current.defaultStage(),
                req.defaultStage());
        String defaultChangeCategory = resolveDefaultCategory(rules,
                current.defaultChangeCategory(), req.defaultChangeCategory());
        boolean cronEnabled = req.cronEnabled() == null
                ? current.cronEnabled() : req.cronEnabled();
        String cronExpression = AiCronSupport.normalize(req.cronExpression(), cronEnabled,
                current.cronExpression());
        RuntimeConfig currentRuntime = current.runtimeConfig() == null
                ? RuntimeConfig.empty() : current.runtimeConfig();
        Integer leaseSeconds = req.leaseSeconds() != null
                ? req.leaseSeconds() : currentRuntime.leaseSeconds();
        Integer heartbeatIntervalSeconds = req.heartbeatIntervalSeconds() != null
                ? req.heartbeatIntervalSeconds() : currentRuntime.heartbeatIntervalSeconds();
        Integer executorHeartbeatTimeoutSeconds = req.executorHeartbeatTimeoutSeconds() != null
                ? req.executorHeartbeatTimeoutSeconds()
                : currentRuntime.executorHeartbeatTimeoutSeconds();
        Long pollIntervalMs = req.pollIntervalMs() != null
                ? req.pollIntervalMs() : currentRuntime.pollIntervalMs();
        Integer maxGlobalConcurrency = req.maxGlobalConcurrency() != null
                ? req.maxGlobalConcurrency() : currentRuntime.maxGlobalConcurrency();
        Boolean scheduleEnabled = req.scheduleEnabled() != null
                ? req.scheduleEnabled() : currentRuntime.scheduleEnabled();
        Long scheduleTickMs = req.scheduleTickMs() != null
                ? req.scheduleTickMs() : currentRuntime.scheduleTickMs();
        Integer scheduleMaxSlotsPerProject = req.scheduleMaxSlotsPerProject() != null
                ? req.scheduleMaxSlotsPerProject() : currentRuntime.scheduleMaxSlotsPerProject();
        String executorMode = currentRuntime.executorMode();
        if (req.executorMode() != null) {
            String normalizedMode = req.executorMode().trim().toUpperCase(Locale.ROOT);
            if (!AiModels.EXECUTOR_MODE_REMOTE_AGENT.equals(normalizedMode)
                    && !AiModels.EXECUTOR_MODE_LOCAL_MOCK.equals(normalizedMode)) {
                throw new BadRequestException("执行器模式仅支持 REMOTE_AGENT 或 LOCAL_MOCK");
            }
            executorMode = normalizedMode;
        }
        validateRuntimeRanges(leaseSeconds, heartbeatIntervalSeconds,
                executorHeartbeatTimeoutSeconds, pollIntervalMs, maxGlobalConcurrency,
                scheduleTickMs, scheduleMaxSlotsPerProject);
        RuntimeConfig runtimeConfig = new RuntimeConfig(leaseSeconds, heartbeatIntervalSeconds,
                executorHeartbeatTimeoutSeconds, pollIntervalMs, maxGlobalConcurrency,
                scheduleEnabled, scheduleTickMs, scheduleMaxSlotsPerProject, executorMode);

        long actorId = principal.userId();
        GlobalConfig updated = new GlobalConfig(1L, stages, autoAdvance, releaseRequireApproval,
                maxConcurrency, stageTimeoutSeconds, maxRetries, rules, cronEnabled,
                cronExpression, defaultStage, defaultChangeCategory, current.version(), actorId,
                null, runtimeConfig);
        boolean ok = repository.updateGlobalConfig(updated, expectedVersion);
        if (!ok) {
            long actualVersion = repository.findGlobalConfig().version();
            throw versionConflict(actualVersion, expectedVersion);
        }
        GlobalConfig after = repository.findGlobalConfig();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", actorId);
        data.put("beforeVersion", expectedVersion);
        data.put("version", after.version());
        data.put("executorMode", after.runtimeConfig() == null
                ? null : after.runtimeConfig().executorMode());
        data.put("config", configSnapshot(after));
        auditService.appendGlobalConfigEvent("GLOBAL_CONFIG_UPDATED",
                "更新全局 AI 自动化配置（版本 " + after.version() + "）", data);
        return toGlobalConfigResponse(principal, after);
    }

    private static void validateRuntimeRanges(Integer leaseSeconds,
            Integer heartbeatIntervalSeconds, Integer executorHeartbeatTimeoutSeconds,
            Long pollIntervalMs, Integer maxGlobalConcurrency, Long scheduleTickMs,
            Integer scheduleMaxSlotsPerProject) {
        if (leaseSeconds != null && (leaseSeconds < 5 || leaseSeconds > 3600)) {
            throw new BadRequestException("租约时长需在 5–3600 秒之间");
        }
        if (heartbeatIntervalSeconds != null
                && (heartbeatIntervalSeconds < 1 || heartbeatIntervalSeconds > 3600)) {
            throw new BadRequestException("心跳间隔需在 1–3600 秒之间");
        }
        if (executorHeartbeatTimeoutSeconds != null
                && (executorHeartbeatTimeoutSeconds < 5 || executorHeartbeatTimeoutSeconds > 3600)) {
            throw new BadRequestException("执行器心跳超时需在 5–3600 秒之间");
        }
        if (pollIntervalMs != null && (pollIntervalMs < 500 || pollIntervalMs > 3600000)) {
            throw new BadRequestException("调度轮询间隔需在 500–3600000 毫秒之间");
        }
        if (maxGlobalConcurrency != null
                && (maxGlobalConcurrency < 1 || maxGlobalConcurrency > 100)) {
            throw new BadRequestException("全局最大并发数需在 1–100 之间");
        }
        if (scheduleTickMs != null && (scheduleTickMs < 500 || scheduleTickMs > 3600000)) {
            throw new BadRequestException("Cron 调度轮询间隔需在 500–3600000 毫秒之间");
        }
        if (scheduleMaxSlotsPerProject != null
                && (scheduleMaxSlotsPerProject < 1 || scheduleMaxSlotsPerProject > 1000)) {
            throw new BadRequestException("单项目单次最大槽位数需在 1–1000 之间");
        }
    }

    private void requireSystemAdmin(SteadTrackPrincipal principal, String message) {
        if (principal == null || !principal.systemAdmin()) {
            throw new BusinessException(ErrorCode.AI_PERMISSION_DENIED, message);
        }
    }

    private AiTargetNodePinReconciler pinReconciler;

    /** 可选注入节点绑定对账器，在节点手动下线/禁用/删除时立即释放排队中硬绑定。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPinReconciler(AiTargetNodePinReconciler pinReconciler) {
        this.pinReconciler = pinReconciler;
    }

    /** 管理员手动强制执行器节点下线（覆盖心跳自检）；强制上线已移除，离线节点只能由真实心跳恢复在线。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorNodeResponse updateNodeManualOverride(long nodeId,
            NodeManualOverrideRequest request, SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可手动设置执行器节点上下线");
        String status = request == null || request.status() == null
                ? "" : request.status().trim().toUpperCase(Locale.ROOT);
        if ("ONLINE".equals(status)) {
            throw new BadRequestException("强制上线功能已移除，离线节点只能通过自身心跳恢复在线");
        }
        if (!"OFFLINE".equals(status)) {
            throw new BadRequestException("手动节点状态仅支持 OFFLINE（强制下线）");
        }
        String reason = request == null || request.reason() == null
                ? null : request.reason().trim();
        if (reason != null && reason.isEmpty()) {
            reason = null;
        }
        if (reason != null && reason.length() > 500) {
            throw new BadRequestException("手动覆盖原因不能超过 500 字符");
        }
        ExecutorNode existing = repository.findNodeById(nodeId)
                .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
        if ("DISABLED".equalsIgnoreCase(existing.status())) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "已禁用节点不可手动上下线");
        }
        ExecutorNode updated = repository.updateNodeManualOverride(nodeId, status,
                        principal.userId(), reason)
                .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("nodeId", updated.id());
        data.put("nodeName", updated.name());
        data.put("manualOverride", updated.manualOverride());
        data.put("heartbeatStatus", updated.status());
        data.put("reason", updated.manualOverrideReason());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_OVERRIDE_UPDATED",
                "管理员强制设置执行器节点「" + updated.name() + "」下线", data);
        if (pinReconciler != null) {
            pinReconciler.reconcileForNode(updated.name(), "NODE_MANUAL_OFFLINE",
                    "NODE_MANUAL_OFFLINE",
                    "执行器节点 " + updated.name() + " 已被手动下线，已自动释放为由任意在线节点领取");
        }
        return executorRegistry.toResponse(updated);
    }

    /** 取消执行器节点手动覆盖，恢复心跳自检。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorNodeResponse clearNodeManualOverride(long nodeId, SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可取消执行器节点手动覆盖");
        ExecutorNode existing = repository.findNodeById(nodeId)
                .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
        ExecutorNode updated = repository.clearNodeManualOverride(nodeId)
                .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("nodeId", updated.id());
        data.put("nodeName", updated.name());
        data.put("previousManualOverride", existing.manualOverride());
        data.put("heartbeatStatus", updated.status());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_OVERRIDE_CLEARED",
                "取消执行器节点「" + updated.name() + "」手动覆盖，恢复心跳自检", data);
        return executorRegistry.toResponse(updated);
    }

    /** 新增执行器节点（仅系统管理员）；token 仅计算 SHA-256 哈希，不回显、不写日志或审计。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorNodeResponse createExecutorNode(ExecutorNodeCreateRequest request,
            SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可新增执行器节点");
        if (request == null) {
            throw new BadRequestException("请求体不能为空");
        }
        String name = requireNodeName(request.name());
        String token = requireNodeToken(request.token());
        boolean hasPlatformFields = request.maxConcurrency() != null
                || request.scheduleWindow() != null
                || request.scheduleTimezone() != null
                || request.nightAutoAdvance() != null
                || request.drainMode() != null
                || request.runtimeConfig() != null
                || request.allowReleaseRuns() != null;
        int maxConcurrency = AiNodePolicySupport.validateMaxConcurrency(
                request.maxConcurrency(), 1);
        String scheduleWindow = AiNodePolicySupport.normalizeScheduleWindow(
                request.scheduleWindow());
        String scheduleTimezone = AiNodePolicySupport.normalizeTimezone(
                request.scheduleTimezone());
        boolean nightAutoAdvance = Boolean.TRUE.equals(request.nightAutoAdvance());
        boolean drainMode = Boolean.TRUE.equals(request.drainMode());
        Map<String, Object> runtimeConfig = AiNodePolicySupport.normalizeRuntimeConfig(
                request.runtimeConfig());
        boolean allowReleaseRuns = request.allowReleaseRuns() == null
                || request.allowReleaseRuns();
        String apiProtocol = normalizeApiProtocol(request.apiProtocol(), "LEGACY");
        String agentClass = normalizeAgentClassInput(request.agentClass(), false);

        Optional<ExecutorNode> duplicate = repository.findNodeByName(name);
        if (duplicate != null && duplicate.isPresent()) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "执行器节点名称已存在：" + name);
        }
        int maxNodes = properties.getExecutor().getMaxNodes();
        if (maxNodes > 0 && repository.countExecutorNodes() >= maxNodes) {
            throw new ConflictException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "执行器节点数量已达上限 " + maxNodes + "（NODE_QUOTA_EXCEEDED）");
        }
        String tokenHash = AiExecutorRegistry.hashToken(token);
        ExecutorNode created;
        try {
            created = repository.insertExecutorNodeFull(name, tokenHash,
                    request.capabilities() == null ? Map.of() : request.capabilities(),
                    maxConcurrency, scheduleWindow, scheduleTimezone, nightAutoAdvance,
                    drainMode, runtimeConfig, allowReleaseRuns, apiProtocol, agentClass);
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "执行器节点名称或 Token 已被占用");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("nodeId", created.id());
        data.put("nodeName", created.name());
        data.put("status", created.status());
        data.put("maxConcurrency", created.maxConcurrency());
        data.put("scheduleWindow", created.scheduleWindow());
        data.put("nightAutoAdvance", created.nightAutoAdvance());
        data.put("drainMode", created.drainMode());
        data.put("allowReleaseRuns", created.allowReleaseRuns());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_CREATED",
                "新增执行器节点「" + created.name() + "」", data);
        return executorRegistry.toResponse(created);
    }

    /** 更新执行器节点（仅系统管理员）：支持改名、轮换 Token、能力、启用/禁用以及平台化调度策略。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorNodeResponse updateExecutorNode(long nodeId,
            ExecutorNodeUpdateRequest request, SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可更新执行器节点");
        ExecutorNode existing = repository.findNodeById(nodeId)
                .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
        ExecutorNodeUpdateRequest req = request == null
                ? new ExecutorNodeUpdateRequest(null, null, null, null) : request;
        String name = req.name() == null ? null : requireNodeName(req.name());
        if (name != null && !name.equals(existing.name())) {
            if (repository.countRunningJobsByOwner(existing.name()) > 0L) {
                throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                        "执行器节点存在运行中的任务，无法改名");
            }
            Optional<ExecutorNode> duplicate = repository.findNodeByName(name);
            if (duplicate != null && duplicate.isPresent()
                    && duplicate.get().id() != existing.id()) {
                throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                        "执行器节点名称已存在：" + name);
            }
        }
        String tokenHash = null;
        boolean tokenRotated = false;
        if (req.token() != null && !req.token().trim().isEmpty()) {
            String token = requireNodeToken(req.token());
            tokenHash = AiExecutorRegistry.hashToken(token);
            tokenRotated = true;
        }
        Map<String, Object> capabilities = req.capabilities();
        boolean capabilitiesUpdated = capabilities != null;
        String status = null;
        boolean clearManualOverride = false;
        if (Boolean.FALSE.equals(req.enabled())) {
            status = "DISABLED";
            clearManualOverride = true;
        } else if (Boolean.TRUE.equals(req.enabled())
                && "DISABLED".equalsIgnoreCase(existing.status())) {
            status = "OFFLINE";
        }

        boolean hasPlatformFields = req.maxConcurrency() != null
                || req.scheduleWindow() != null
                || req.scheduleTimezone() != null
                || req.nightAutoAdvance() != null
                || req.drainMode() != null
                || req.runtimeConfig() != null
                || req.allowReleaseRuns() != null;
        Integer maxConcurrency = req.maxConcurrency() == null
                ? null : AiNodePolicySupport.validateMaxConcurrency(req.maxConcurrency(),
                        existing.maxConcurrency());
        boolean updateScheduleWindow = req.scheduleWindow() != null;
        String scheduleWindow = updateScheduleWindow
                ? AiNodePolicySupport.normalizeScheduleWindow(req.scheduleWindow()) : null;
        String scheduleTimezone = req.scheduleTimezone() == null
                ? null : AiNodePolicySupport.normalizeTimezone(req.scheduleTimezone());
        Boolean nightAutoAdvance = req.nightAutoAdvance();
        Boolean drainMode = req.drainMode();
        Map<String, Object> runtimeConfig = req.runtimeConfig() == null
                ? null : AiNodePolicySupport.normalizeRuntimeConfig(req.runtimeConfig());
        Boolean allowReleaseRuns = req.allowReleaseRuns();

        ExecutorNode updated;
        try {
            if (allowReleaseRuns != null) {
                updated = repository.updateExecutorNode(nodeId, name, tokenHash, capabilities,
                                status, clearManualOverride, maxConcurrency, updateScheduleWindow,
                                scheduleWindow, scheduleTimezone, nightAutoAdvance, drainMode,
                                runtimeConfig, true, allowReleaseRuns)
                        .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
            } else if (hasPlatformFields) {
                updated = repository.updateExecutorNode(nodeId, name, tokenHash, capabilities,
                                status, clearManualOverride, maxConcurrency, updateScheduleWindow,
                                scheduleWindow, scheduleTimezone, nightAutoAdvance, drainMode,
                                runtimeConfig, true)
                        .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
            } else {
                updated = repository.updateExecutorNode(nodeId, name, tokenHash, capabilities,
                                status, clearManualOverride)
                        .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
            }
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "执行器节点名称或 Token 已被占用");
        }
        String protoInput = req.apiProtocol() == null ? null
                : normalizeApiProtocol(req.apiProtocol(), null);
        String classInput = normalizeAgentClassInput(req.agentClass(), true);
        if (protoInput != null || classInput != SENTINEL_UNCHANGED) {
            String nextClass = classInput == SENTINEL_UNCHANGED ? null : classInput;
            boolean classChanged = classInput != SENTINEL_UNCHANGED;
            updated = repository.updateExecutorNodeProtocol(nodeId, protoInput,
                            classChanged, nextClass, classChanged || protoInput != null)
                    .orElse(updated);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("nodeId", updated.id());
        data.put("nodeName", updated.name());
        data.put("previousName", existing.name());
        data.put("tokenRotated", tokenRotated);
        data.put("capabilitiesUpdated", capabilitiesUpdated);
        data.put("previousStatus", existing.status());
        data.put("status", updated.status());
        data.put("enabled", !"DISABLED".equalsIgnoreCase(updated.status()));
        data.put("maxConcurrency", updated.maxConcurrency());
        data.put("scheduleWindow", updated.scheduleWindow());
        data.put("nightAutoAdvance", updated.nightAutoAdvance());
        data.put("drainMode", updated.drainMode());
        data.put("allowReleaseRuns", updated.allowReleaseRuns());
        data.put("configVersion", updated.configVersion());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_UPDATED",
                "更新执行器节点「" + updated.name() + "」", data);
        if ("DISABLED".equalsIgnoreCase(updated.status()) && pinReconciler != null) {
            pinReconciler.reconcileForNode(updated.name(), "NODE_DISABLED",
                    "NODE_DISABLED",
                    "执行器节点 " + updated.name() + " 已被禁用，已自动释放为由任意在线节点领取");
        }
        return executorRegistry.toResponse(updated);
    }

    /** 删除执行器节点（仅系统管理员）；存在 RUNNING 任务时拒绝。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorNodeResponse deleteExecutorNode(long nodeId, SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可删除执行器节点");
        ExecutorNode existing = repository.findNodeById(nodeId)
                .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
        if (repository.countRunningJobsByOwner(existing.name()) > 0L) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "执行器节点存在运行中的任务，无法删除");
        }
        if (repository.deleteExecutorNodeWithTombstone(nodeId).isEmpty()) {
            throw new NotFoundException("执行器节点不存在：" + nodeId);
        }
        if (pinReconciler != null) {
            pinReconciler.reconcileForNode(existing.name(), "NODE_DELETED",
                    "NODE_MISSING",
                    "执行器节点 " + existing.name() + " 已被删除，已自动释放为由任意在线节点领取");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("nodeId", existing.id());
        data.put("nodeName", existing.name());
        data.put("status", existing.status());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_DELETED",
                "删除执行器节点「" + existing.name() + "」", data);
        return executorRegistry.toResponse(existing);
    }

    /** 轮换节点 token（T-08）：返回一次性新 token，旧 token 进入宽限期。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorNodeTokenRotatedResponse rotateNodeToken(long nodeId,
            SteadTrackPrincipal principal) {
        requireFeatureEnabled();
        requireSystemAdmin(principal, "无权限：仅系统管理员可轮换执行器节点 Token");
        ExecutorNode existing = repository.findNodeById(nodeId)
                .orElseThrow(() -> new NotFoundException("执行器节点不存在：" + nodeId));
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String newToken = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String newHash = AiExecutorRegistry.hashToken(newToken);
        OffsetDateTime now = OffsetDateTime.now(java.time.ZoneOffset.ofHours(8));
        OffsetDateTime graceUntil = now.plusSeconds(
                Math.max(0, properties.getExecutor().getTokenGraceSeconds()));
        repository.rotateNodeToken(nodeId, newHash, existingHash(existing.id()), graceUntil);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", principal.userId());
        data.put("nodeId", existing.id());
        data.put("nodeName", existing.name());
        data.put("previousTokenExpiresAt", graceUntil.toString());
        auditService.appendGlobalConfigEvent("AI_EXECUTOR_NODE_TOKEN_ROTATED",
                "轮换执行器节点「" + existing.name() + "」的 Token", data);
        return new ExecutorNodeTokenRotatedResponse(existing.id(), existing.name(), newToken,
                now, graceUntil);
    }

    private String existingHash(long nodeId) {
        return repository.findNodeTokenHash(nodeId).orElseThrow(
                () -> new NotFoundException("执行器节点不存在：" + nodeId));
    }

    private static final String SENTINEL_UNCHANGED = "\u0000UNCHANGED";

    private static String normalizeApiProtocol(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"LEGACY".equals(value) && !"REGENT".equals(value)) {
            throw new BadRequestException("apiProtocol 仅支持 LEGACY 或 REGENT");
        }
        return value;
    }

    /** agentClass 入参：boundary=false(create) 时 null/空视为未设置；true(update) 时 null=不变、空=清除。 */
    private static String normalizeAgentClassInput(String raw, boolean update) {
        if (raw == null) {
            return update ? SENTINEL_UNCHANGED : null;
        }
        if (raw.isBlank()) {
            return update ? null : null;
        }
        String normalized = AiExecutorCapabilityParser.normalizeAgentClass(raw);
        if (normalized == null) {
            throw new BadRequestException("agentClass 仅支持 main/assistant/subagent/subtask");
        }
        return normalized;
    }

    private static String requireNodeName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new BadRequestException("执行器节点名称不能为空");
        }
        String name = raw.trim();
        if (name.length() > 64) {
            throw new BadRequestException("执行器节点名称不能超过 64 字符");
        }
        return name;
    }

    private static String requireNodeToken(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new BadRequestException("执行器 Token 不能为空");
        }
        String token = raw.trim();
        if (token.length() < 16 || token.length() > 256) {
            throw new BadRequestException("执行器 Token 长度需在 16–256 字符之间");
        }
        return token;
    }

    private GlobalConfigResponse toGlobalConfigResponse(SteadTrackPrincipal principal,
            GlobalConfig global) {
        boolean admin = principal != null && principal.systemAdmin();
        long userId = principal == null ? 0L : principal.userId();
        List<ProjectCronSettingResponse> settings = listProjectCronSettings(admin, userId, global);
        List<ExecutorNodeResponse> nodes = executorRegistry.listNodes();
        if (nodes == null) {
            nodes = List.of();
        }
        List<ProjectWorkspaceResponse> workspaces = admin
                ? listProjectWorkspaces() : List.of();
        return new GlobalConfigResponse(
                true,
                admin,
                global.stages().stream().map(Enum::name).toList(),
                global.autoAdvance(),
                global.releaseRequireApproval(),
                global.maxConcurrency(),
                global.stageTimeoutSeconds(),
                global.maxRetries(),
                global.precheckRules(),
                global.cronEnabled(),
                global.cronExpression(),
                global.defaultStage() == null ? null : global.defaultStage().name(),
                global.defaultChangeCategory(),
                global.version(),
                global.updatedBy(),
                displayNameOrNull(global.updatedBy()),
                global.updatedAt(),
                settings,
                toExecutorConfigResponse(global, admin),
                nodes,
                toAgentPoolSummary(nodes),
                workspaces);
    }

    /** 管理员全局配置页：所有未删除项目的工作区列表（无记录返回默认值）。 */
    private List<ProjectWorkspaceResponse> listProjectWorkspaces() {
        List<AiRepository.ProjectWorkspaceRow> rows = repository.listProjectWorkspaceRows();
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<ProjectWorkspaceResponse> result = new ArrayList<>(rows.size());
        for (AiRepository.ProjectWorkspaceRow row : rows) {
            result.add(ProjectWorkspaceService.toResponse(row));
        }
        return result;
    }

    /** 执行器/调度运行参数生效值；仅暴露配置开关与数值，绝不包含 token 或哈希。 */
    private ExecutorConfigResponse toExecutorConfigResponse(GlobalConfig global,
            boolean editable) {
        AiProperties.Executor executor = properties.getExecutor();
        List<AiExecutorNodeConfig.NodeEntry> entries = AiExecutorNodeConfig.resolve(executor);
        AiRuntimeSettings.Effective effective =
                AiRuntimeSettings.effective(global.runtimeConfig(), properties);
        String mode = effective.executorMode();
        return new ExecutorConfigResponse(
                mode,
                executor.getNodeName(),
                !entries.isEmpty(),
                entries.size(),
                effective.leaseSeconds(),
                effective.heartbeatIntervalSeconds(),
                effective.executorHeartbeatTimeoutSeconds(),
                effective.pollIntervalMs(),
                effective.maxGlobalConcurrency(),
                effective.scheduleEnabled(),
                effective.scheduleTickMs(),
                effective.scheduleMaxSlotsPerProject(),
                AiModels.EXECUTOR_MODE_LOCAL_MOCK.equalsIgnoreCase(mode),
                editable);
    }

    private static AgentPoolSummaryResponse toAgentPoolSummary(List<ExecutorNodeResponse> nodes) {
        int online = 0;
        int activeJobs = 0;
        for (ExecutorNodeResponse node : nodes) {
            if (node.online()) {
                online++;
            }
            activeJobs += node.activeJobs();
        }
        int total = nodes.size();
        return new AgentPoolSummaryResponse(total, online, total - online, activeJobs);
    }

    /** 全局配置页「项目自定义触发频率一览」：普通用户仅见所属项目，管理员见全部未删除项目。 */
    private List<ProjectCronSettingResponse> listProjectCronSettings(boolean admin, long userId,
            GlobalConfig global) {
        List<ProjectCronSettingResponse> result = new ArrayList<>();
        for (AiRepository.ProjectConfigRow row : repository.listProjectConfigRows(admin, userId)) {
            ProjectConfig saved = row.config() == null
                    ? ProjectConfig.defaults(row.projectId()) : row.config();
            boolean inherited = saved.configMode() == ProjectConfigMode.GLOBAL;
            boolean cronEnabled = inherited ? global.cronEnabled() : saved.cronEnabled();
            String cronExpression = inherited ? global.cronExpression() : saved.cronExpression();
            Long updatedBy = inherited ? global.updatedBy() : saved.updatedBy();
            String updatedByName = inherited
                    ? displayNameOrNull(global.updatedBy())
                    : row.updatedByName();
            java.time.OffsetDateTime updatedAt = inherited ? global.updatedAt() : saved.updatedAt();
            result.add(new ProjectCronSettingResponse(
                    row.projectId(),
                    row.projectKey(),
                    row.projectName(),
                    saved.configMode().name(),
                    saved.configMode().name(),
                    saved.enabled(),
                    cronEnabled,
                    cronExpression,
                    AiCronSupport.describe(cronExpression),
                    updatedBy,
                    updatedByName,
                    updatedAt));
        }
        return result;
    }

    private String displayNameOrNull(Long userId) {
        return userId == null ? null : auditService.displayName(userId);
    }

    // ------------------------------------------------------------------
    // 项目配置
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ProjectConfigResponse getProjectConfig(String projectKey) {
        requireFeatureEnabled();
        Project project = workItemQueryService.requireProject(projectKey);
        requireCanManage(project);
        ProjectConfig raw = loadRawProjectConfig(project.getId());
        ProjectConfig effective = resolveEffectiveProjectConfig(raw, repository.findGlobalConfig());
        return toProjectConfigResponse(project, raw, effective);
    }

    @Transactional(rollbackFor = Exception.class)
    public ProjectConfigResponse updateProjectConfig(String projectKey, long expectedVersion,
            ProjectConfigUpdateRequest request, long actorId) {
        requireFeatureEnabled();
        Project project = workItemQueryService.requireProject(projectKey);
        requireCanManage(project);
        workItemQueryService.requireActive(project);
        ProjectConfig current = repository.findProjectConfig(project.getId()).orElse(null);
        ProjectConfig baseCustom = current == null
                ? ProjectConfig.defaults(project.getId()) : current;
        if (expectedVersion < 0) {
            throw new BadRequestException("配置版本号非法");
        }
        ProjectConfigUpdateRequest req = request == null
                ? new ProjectConfigUpdateRequest(null, null, null, null, null, null, null, null,
                        null, null, null, null, null)
                : request;
        ProjectConfigMode requestedMode = ProjectConfigMode.parse(req.configMode());
        if (req.configMode() != null && !req.configMode().isBlank() && requestedMode == null) {
            throw new BadRequestException("配置方式仅支持 GLOBAL / CUSTOM");
        }
        // 旧客户端不传 configMode：已有记录保持原方式；无记录沿用 V16 行为创建 CUSTOM。
        ProjectConfigMode mode;
        if (requestedMode != null) {
            mode = requestedMode;
        } else {
            mode = current == null ? ProjectConfigMode.CUSTOM : baseCustom.configMode();
        }

        ProjectConfig updated;
        if (mode == ProjectConfigMode.GLOBAL) {
            // 某些前端会回传整份表单；即便不生效，也需在保存前拒绝非法字段。
            validateSuppliedFieldsIgnoredInGlobal(req, baseCustom);
            // 继承全局：仅启用开关与项目级仓库映射可改，其余自定义字段原样保留。
            boolean enabled = req.enabled() == null ? baseCustom.enabled() : req.enabled();
            PrecheckRules savedRules = baseCustom.precheckRules() == null
                    ? PrecheckRules.defaults() : baseCustom.precheckRules();
            PrecheckRules rules = req.precheckRules() == null
                    ? savedRules : mergeProjectMapping(savedRules, req.precheckRules());
            updated = new ProjectConfig(
                    project.getId(),
                    enabled,
                    baseCustom.stages(),
                    baseCustom.autoAdvance(),
                    baseCustom.releaseRequireApproval(),
                    baseCustom.maxConcurrency(),
                    baseCustom.stageTimeoutSeconds(),
                    baseCustom.maxRetries(),
                    rules,
                    baseCustom.version(),
                    actorId,
                    null,
                    ProjectConfigMode.GLOBAL,
                    baseCustom.cronEnabled(),
                    baseCustom.cronExpression(),
                    baseCustom.defaultStage(),
                    baseCustom.defaultChangeCategory());
        } else {
            // 自定义：整套配置生效，未传字段沿用已保存自定义值（切回时恢复原值）。
            boolean enabled = req.enabled() == null ? baseCustom.enabled() : req.enabled();
            List<Stage> stages = req.stages() == null
                    ? normalizeSavedStages(baseCustom.stages()) : normalizeStages(req.stages());
            boolean autoAdvance = req.autoAdvance() == null
                    ? baseCustom.autoAdvance() : req.autoAdvance();
            boolean releaseRequireApproval = req.releaseRequireApproval() == null
                    ? baseCustom.releaseRequireApproval() : req.releaseRequireApproval();
            int maxConcurrency = req.maxConcurrency() == null
                    ? baseCustom.maxConcurrency() : req.maxConcurrency();
            int stageTimeoutSeconds = req.stageTimeoutSeconds() == null
                    ? baseCustom.stageTimeoutSeconds() : req.stageTimeoutSeconds();
            int maxRetries = req.maxRetries() == null
                    ? baseCustom.maxRetries() : req.maxRetries();
            validateRanges(maxConcurrency, stageTimeoutSeconds, maxRetries);
            PrecheckRules rules = req.precheckRules() == null
                    ? (baseCustom.precheckRules() == null
                            ? PrecheckRules.defaults() : baseCustom.precheckRules())
                    : normalizeRules(req.precheckRules());
            Stage defaultStage = resolveDefaultStage(stages, baseCustom.defaultStage(),
                    req.defaultStage());
            String defaultChangeCategory = resolveDefaultCategory(rules,
                    baseCustom.defaultChangeCategory(), req.defaultChangeCategory());
            boolean cronEnabled = req.cronEnabled() == null
                    ? baseCustom.cronEnabled() : req.cronEnabled();
            String cronExpression = AiCronSupport.normalize(req.cronExpression(), cronEnabled,
                    baseCustom.cronExpression());
            updated = new ProjectConfig(
                    project.getId(),
                    enabled,
                    stages,
                    autoAdvance,
                    releaseRequireApproval,
                    maxConcurrency,
                    stageTimeoutSeconds,
                    maxRetries,
                    rules,
                    baseCustom.version(),
                    actorId,
                    null,
                    ProjectConfigMode.CUSTOM,
                    cronEnabled,
                    cronExpression,
                    defaultStage,
                    defaultChangeCategory);
        }

        boolean ok = repository.upsertProjectConfig(updated, expectedVersion);
        if (!ok) {
            long actualVersion = loadRawProjectConfig(project.getId()).version();
            throw versionConflict(actualVersion, expectedVersion);
        }
        ProjectConfig afterRaw = loadRawProjectConfig(project.getId());
        GlobalConfig global = repository.findGlobalConfig();
        ProjectConfig afterEffective = resolveEffectiveProjectConfig(afterRaw, global);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", actorId);
        data.put("projectId", project.getId());
        data.put("projectKey", project.getKey());
        data.put("beforeVersion", expectedVersion);
        data.put("version", afterRaw.version());
        data.put("configMode", afterRaw.configMode().name());
        data.put("mode", afterRaw.configMode().name());
        data.put("config", configSnapshot(afterEffective));
        data.put("effective", configSnapshot(afterEffective));
        data.put("custom", configSnapshot(afterRaw));
        var event = auditService.appendConfigEvent(project.getId(), "CONFIG_UPDATED",
                "更新项目 AI 自动化配置（版本 " + afterRaw.version() + "，方式 "
                        + afterRaw.configMode().name() + "）", data);
        String actorName = auditService.displayName(actorId);
        auditService.notifyProjectMembers(project, actorId,
                AiAuditService.dedupeKey("ai:config", event.id()),
                "AI 自动化配置已更新：" + project.getName(),
                actorName + " 更新了项目 AI 自动化配置（版本 " + afterRaw.version()
                        + "，方式 " + afterRaw.configMode().name() + "）",
                "/projects/" + project.getKey() + "/settings?tab=ai");
        return toProjectConfigResponse(project, afterRaw, afterEffective);
    }

    // ------------------------------------------------------------------
    // 需求级配置
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ItemAiConfigResponse getItemConfig(String itemKey) {
        requireFeatureEnabled();
        ItemContext context = workItemQueryService.requireContext(itemKey);
        Project project = context.project();
        WorkItem item = context.item();
        workItemQueryService.requireMember(project);
        workItemQueryService.requirePermission(project, ProjectPermission.VIEW);
        return buildItemConfigResponse(project, item);
    }

    @Transactional(rollbackFor = Exception.class)
    public ItemAiConfigResponse updateItemConfig(String itemKey, long expectedVersion,
            ItemConfigUpdateRequest request, long actorId) {
        requireFeatureEnabled();
        ItemContext context = workItemQueryService.requireContext(itemKey);
        Project project = context.project();
        WorkItem item = context.item();
        workItemQueryService.requireMember(project);
        requireCanManage(project);
        workItemQueryService.requireActive(project);
        if ("TASK".equalsIgnoreCase(item.getType())) {
            throw new BusinessException(ErrorCode.AI_TRIGGER_NOT_ALLOWED,
                    "TASK 类型工作项不支持 AI 自动化配置");
        }
        ItemOverride current = repository.findItemOverride(item.getId()).orElse(null);
        if (expectedVersion < 0) {
            throw new BadRequestException("配置版本号非法");
        }
        ItemConfigUpdateRequest req = request == null
                ? new ItemConfigUpdateRequest(null, null, null, null) : request;
        Boolean enabled = req.enabled();
        normalizeStageOverrides(req.stages());
        String reason = req.reason() == null ? null : req.reason().trim();
        if (reason != null && reason.length() > 500) {
            throw new BadRequestException("覆盖原因不能超过 500 字");
        }
        if (reason != null && reason.isEmpty()) {
            reason = null;
        }
        boolean bugSafeConfirmed = req.bugSafeConfirmed() == null
                ? (current != null && current.bugSafeConfirmed()) : req.bugSafeConfirmed();
        ItemOverride updated = new ItemOverride(
                item.getId(), project.getId(), enabled, normalizeStageOverrides(req.stages()),
                reason, current == null ? 0 : current.version(), actorId, null,
                bugSafeConfirmed);
        boolean ok = repository.upsertItemOverride(updated, expectedVersion);
        if (!ok) {
            long actual = repository.findItemOverride(item.getId())
                    .map(ItemOverride::version).orElse(0L);
            throw versionConflict(actual, expectedVersion);
        }
        ItemOverride after = repository.findItemOverride(item.getId()).orElse(updated);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", actorId);
        data.put("itemId", item.getId());
        data.put("itemKey", item.getItemKey());
        data.put("projectId", project.getId());
        data.put("beforeVersion", expectedVersion);
        data.put("version", after.version());
        data.put("enabled", after.enabled());
        data.put("stages", after.stages());
        data.put("reason", after.reason());
        data.put("bugSafeConfirmed", after.bugSafeConfirmed());
        var event = auditService.appendConfigEvent(project.getId(), "ITEM_CONFIG_UPDATED",
                "更新需求级 AI 自动化覆盖：" + item.getItemKey() + "（版本 " + after.version() + "）",
                data);
        String oldSummary = current == null ? "无覆盖" : overrideSummary(current);
        String newSummary = overrideSummary(after);
        auditService.appendWorkItemEvent(item.getId(), "ai_config_override", oldSummary,
                newSummary, actorId);
        auditService.addComment(item.getId(), actorId,
                "已更新需求级 AI 自动化覆盖（" + item.getItemKey() + "）：" + newSummary
                        + (after.reason() == null ? "" : "；原因：" + after.reason()));
        auditService.notifyJobStakeholders(project, item, actorId,
                AiAuditService.dedupeKey("ai:item-config", event.id()),
                "需求 AI 自动化覆盖已更新：" + item.getItemKey(),
                auditService.displayName(actorId) + " 更新了 " + item.getItemKey()
                        + " 的 AI 自动化覆盖：" + newSummary);
        return buildItemConfigResponse(project, item);
    }

    // ------------------------------------------------------------------
    // 响应组装
    // ------------------------------------------------------------------

    private ItemAiConfigResponse buildItemConfigResponse(Project project, WorkItem item) {
        EffectiveConfig effective = effective(project.getId(), item.getId());
        ProjectConfig raw = loadRawProjectConfig(project.getId());
        ProjectConfigResponse projectConfig =
                toProjectConfigResponse(project, raw, effective.projectConfig());
        ItemOverride override = effective.itemOverride();
        ItemOverrideResponse overrideResponse = toItemOverrideResponse(item, override);
        boolean bugSafeConfirmed = override != null && override.bugSafeConfirmed();
        PrecheckResponse latest = repository.findLatestPrecheck(item.getId())
                .map(outcome -> toPrecheckResponse(outcome,
                        fingerprint.isStale(item, outcome.inputSnapshot())))
                .orElse(null);
        Map<String, AiJobResponse> latestByStage = new LinkedHashMap<>();
        for (Map.Entry<Stage, Job> entry : repository.findLatestJobByStage(item.getId()).entrySet()) {
            latestByStage.put(entry.getKey().name(),
                    jobViewService.toResponse(entry.getValue(), project, item, false));
        }
        AiJobResponse active = repository.findActiveJobForItem(item.getId())
                .map(job -> jobViewService.toResponse(job, project, item, true))
                .orElse(null);
        List<AiJobEventResponse> recentConfigChanges = repository
                .listRecentProjectEvents(project.getId(), true, 20).stream()
                .map(jobViewService::toEvent).toList();
        return new ItemAiConfigResponse(
                true,
                project.getId(),
                project.getKey(),
                project.getName(),
                item.getId(),
                item.getItemKey(),
                item.getType(),
                bugSafeConfirmed,
                canManage(project),
                override == null ? 0L : override.version(),
                effective.projectConfig().version(),
                toEffectiveResponse(effective),
                projectConfig,
                overrideResponse,
                latest,
                latestByStage,
                active,
                recentConfigChanges);
    }

    private ProjectConfigResponse toProjectConfigResponse(Project project, ProjectConfig raw,
            ProjectConfig effective) {
        List<ExecutorNodeResponse> nodes = executorRegistry.listNodes();
        List<AiJobEventResponse> recent = repository
                .listRecentProjectEvents(project.getId(), true, 20).stream()
                .map(jobViewService::toEvent).toList();
        Long updatedBy = raw.updatedBy();
        String updatedByName = displayNameOrNull(updatedBy);
        return new ProjectConfigResponse(
                project.getId(),
                project.getKey(),
                project.getName(),
                true,
                effective.enabled(),
                effective.stages().stream().map(Enum::name).toList(),
                effective.autoAdvance(),
                effective.releaseRequireApproval(),
                effective.maxConcurrency(),
                effective.stageTimeoutSeconds(),
                effective.maxRetries(),
                effective.precheckRules(),
                raw.version(),
                updatedBy,
                updatedByName,
                raw.updatedAt(),
                nodes,
                recent,
                effective.configMode().name(),
                effective.configMode().name(),
                effective.cronEnabled(),
                effective.cronExpression(),
                effective.defaultStage() == null ? null : effective.defaultStage().name(),
                effective.defaultChangeCategory(),
                toCustomProjectConfigResponse(raw));
    }

    private static CustomProjectConfigResponse toCustomProjectConfigResponse(ProjectConfig config) {
        return new CustomProjectConfigResponse(
                config.stages() == null ? List.of()
                        : config.stages().stream().map(Enum::name).toList(),
                config.autoAdvance(),
                config.releaseRequireApproval(),
                config.maxConcurrency(),
                config.stageTimeoutSeconds(),
                config.maxRetries(),
                config.precheckRules(),
                config.cronEnabled(),
                config.cronExpression(),
                config.defaultStage() == null ? null : config.defaultStage().name(),
                config.defaultChangeCategory());
    }

    private static EffectiveConfigResponse toEffectiveResponse(EffectiveConfig c) {
        Map<String, String> overrides = new LinkedHashMap<>();
        c.itemStageOverrides().forEach((k, v) -> overrides.put(k, v.name()));
        return new EffectiveConfigResponse(
                c.projectId(),
                c.enabled(),
                c.projectEnabled(),
                c.itemEnabledOverride(),
                c.itemOverridden(),
                c.stages().stream().map(Enum::name).toList(),
                c.source().name(),
                overrides,
                c.autoAdvance(),
                c.releaseRequireApproval(),
                c.maxConcurrency(),
                c.stageTimeoutSeconds(),
                c.maxRetries(),
                c.precheckRules());
    }

    private static ItemOverrideResponse toItemOverrideResponse(WorkItem item, ItemOverride override) {
        if (override == null) {
            return new ItemOverrideResponse(item.getId(), item.getProjectId(), null, Map.of(),
                    null, false, 0L, null, null, false);
        }
        Map<String, String> stages = new LinkedHashMap<>();
        if (override.stages() != null) {
            override.stages().forEach((k, v) -> stages.put(k, v.name()));
        }
        return new ItemOverrideResponse(override.itemId(), override.projectId(), override.enabled(),
                stages, override.reason(), override.hasAnyOverride(), override.version(),
                override.updatedBy(), override.updatedAt(), override.bugSafeConfirmed());
    }

    public static PrecheckResponse toPrecheckResponse(PrecheckOutcome outcome, boolean stale) {
        List<PrecheckCheck> checks = outcome.checks() == null ? List.of() : outcome.checks();
        return new PrecheckResponse(
                outcome.id(),
                outcome.result(),
                checks,
                outcome.ruleVersion(),
                outcome.inputSnapshot() == null ? Map.of() : outcome.inputSnapshot(),
                outcome.stage(),
                outcome.changeCategory(),
                outcome.bugSafeConfirmed(),
                outcome.createdAt(),
                stale);
    }

    /** 供审计/评论使用的可读覆盖摘要。 */
    public static String overrideSummary(ItemOverride override) {
        if (override == null) {
            return "继承项目默认";
        }
        List<String> parts = new ArrayList<>();
        if (override.enabled() != null) {
            parts.add("总开关=" + (override.enabled() ? "启用" : "关闭"));
        }
        if (override.stages() != null) {
            override.stages().forEach((stage, value) -> {
                if (value != null && value != StageOverride.INHERIT) {
                    parts.add(stage + "=" + (value == StageOverride.ENABLED ? "启用" : "关闭"));
                }
            });
        }
        if (override.bugSafeConfirmed()) {
            parts.add("BUG安全确认=是");
        }
        if (parts.isEmpty()) {
            return "全部继承项目默认";
        }
        return "需求级覆盖[" + String.join("，", parts) + "]";
    }

    private static Map<String, Object> configSnapshot(GlobalConfig config) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("stages", config.stages().stream().map(Enum::name).toList());
        map.put("autoAdvance", config.autoAdvance());
        map.put("releaseRequireApproval", config.releaseRequireApproval());
        map.put("maxConcurrency", config.maxConcurrency());
        map.put("stageTimeoutSeconds", config.stageTimeoutSeconds());
        map.put("maxRetries", config.maxRetries());
        map.put("precheckRules", config.precheckRules() == null
                ? Map.of() : config.precheckRules().toMap());
        map.put("cronEnabled", config.cronEnabled());
        map.put("cronExpression", config.cronExpression());
        map.put("defaultStage", config.defaultStage() == null
                ? null : config.defaultStage().name());
        map.put("defaultChangeCategory", config.defaultChangeCategory());
        RuntimeConfig runtime = config.runtimeConfig() == null
                ? RuntimeConfig.empty() : config.runtimeConfig();
        Map<String, Object> runtimeMap = new LinkedHashMap<>();
        runtimeMap.put("leaseSeconds", runtime.leaseSeconds());
        runtimeMap.put("heartbeatIntervalSeconds", runtime.heartbeatIntervalSeconds());
        runtimeMap.put("executorHeartbeatTimeoutSeconds",
                runtime.executorHeartbeatTimeoutSeconds());
        runtimeMap.put("pollIntervalMs", runtime.pollIntervalMs());
        runtimeMap.put("maxGlobalConcurrency", runtime.maxGlobalConcurrency());
        runtimeMap.put("scheduleEnabled", runtime.scheduleEnabled());
        runtimeMap.put("scheduleTickMs", runtime.scheduleTickMs());
        runtimeMap.put("scheduleMaxSlotsPerProject", runtime.scheduleMaxSlotsPerProject());
        runtimeMap.put("executorMode", runtime.executorMode());
        map.put("runtimeConfig", runtimeMap);
        map.put("executorMode", runtime.executorMode());
        return map;
    }

    private static Map<String, Object> configSnapshot(ProjectConfig config) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", config.enabled());
        map.put("configMode", config.configMode() == null ? null : config.configMode().name());
        map.put("stages", config.stages().stream().map(Enum::name).toList());
        map.put("autoAdvance", config.autoAdvance());
        map.put("releaseRequireApproval", config.releaseRequireApproval());
        map.put("maxConcurrency", config.maxConcurrency());
        map.put("stageTimeoutSeconds", config.stageTimeoutSeconds());
        map.put("maxRetries", config.maxRetries());
        map.put("precheckRules", config.precheckRules() == null
                ? Map.of() : config.precheckRules().toMap());
        map.put("cronEnabled", config.cronEnabled());
        map.put("cronExpression", config.cronExpression());
        map.put("defaultStage", config.defaultStage() == null
                ? null : config.defaultStage().name());
        map.put("defaultChangeCategory", config.defaultChangeCategory());
        return map;
    }

    // ------------------------------------------------------------------
    // 校验与归一化
    // ------------------------------------------------------------------

    private List<Stage> normalizeStages(List<String> raw) {
        Set<Stage> set = new LinkedHashSet<>();
        boolean sawRelease = false;
        if (raw != null) {
            for (String value : raw) {
                Stage stage = Stage.parse(value);
                if (stage == null) {
                    throw new BadRequestException("无效的阶段：" + value);
                }
                if (stage == Stage.RELEASE) {
                    sawRelease = true;
                    continue;
                }
                set.add(stage);
            }
        }
        List<Stage> ordered = Stage.ORDER.stream().filter(set::contains).toList();
        if (ordered.isEmpty()) {
            if (sawRelease) {
                throw new BadRequestException(
                        "RELEASE 阶段已停用，请使用项目「发布」台，并至少启用一个开发阶段");
            }
            throw new BadRequestException("至少启用一个 AI 阶段");
        }
        return ordered;
    }

    private List<Stage> normalizeSavedStages(List<Stage> saved) {
        if (saved == null || saved.isEmpty()) {
            return ProjectConfig.DEFAULT_STAGES;
        }
        List<Stage> ordered = Stage.ORDER.stream().filter(saved::contains).toList();
        return ordered.isEmpty() ? ProjectConfig.DEFAULT_STAGES : ordered;
    }

    /**
     * GLOBAL 模式下不落库的自定义字段若随请求回传，仍按 CUSTOM 口径校验格式与合法性，
     * 避免非法 Cron/阶段/类别静默通过；未传字段不校验，确保切换模式的最小请求可用。
     */
    private void validateSuppliedFieldsIgnoredInGlobal(ProjectConfigUpdateRequest req,
            ProjectConfig baseCustom) {
        if (req.maxConcurrency() != null || req.stageTimeoutSeconds() != null
                || req.maxRetries() != null) {
            validateRanges(
                    req.maxConcurrency() == null ? baseCustom.maxConcurrency() : req.maxConcurrency(),
                    req.stageTimeoutSeconds() == null
                            ? baseCustom.stageTimeoutSeconds() : req.stageTimeoutSeconds(),
                    req.maxRetries() == null ? baseCustom.maxRetries() : req.maxRetries());
        }
        List<Stage> requestedStages = req.stages() == null ? null : normalizeStages(req.stages());
        PrecheckRules requestedRules = req.precheckRules() == null
                ? null : normalizeRules(req.precheckRules());
        resolveDefaultStage(
                requestedStages == null ? normalizeSavedStages(baseCustom.stages())
                        : requestedStages,
                baseCustom.defaultStage(), req.defaultStage());
        resolveDefaultCategory(
                requestedRules != null ? requestedRules
                        : (baseCustom.precheckRules() == null
                                ? PrecheckRules.defaults() : baseCustom.precheckRules()),
                baseCustom.defaultChangeCategory(), req.defaultChangeCategory());
        if (req.cronExpression() != null || req.cronEnabled() != null) {
            AiCronSupport.normalize(req.cronExpression(),
                    req.cronEnabled() == null ? baseCustom.cronEnabled() : req.cronEnabled(),
                    baseCustom.cronExpression());
        }
    }

    private static void validateRanges(int maxConcurrency, int stageTimeoutSeconds,
            int maxRetries) {
        if (maxConcurrency < 1 || maxConcurrency > 50) {
            throw new BadRequestException("项目最大并发数需在 1–50 之间");
        }
        if (stageTimeoutSeconds < 60 || stageTimeoutSeconds > 86400) {
            throw new BadRequestException("单阶段超时需在 60–86400 秒之间");
        }
        if (maxRetries < 0 || maxRetries > 10) {
            throw new BadRequestException("最大重试次数需在 0–10 之间");
        }
    }

    private static Stage resolveDefaultStage(List<Stage> stages, Stage current,
            String rawDefaultStage) {
        if (rawDefaultStage != null && !rawDefaultStage.isBlank()) {
            Stage requested = Stage.parse(rawDefaultStage);
            if (requested == null) {
                throw new BadRequestException("无效的默认启动阶段：" + rawDefaultStage);
            }
            if (requested == Stage.RELEASE) {
                throw new BadRequestException("RELEASE 阶段已停用，不可作为默认启动阶段");
            }
            if (!stages.contains(requested)) {
                throw new BadRequestException("默认启动阶段必须位于已启用阶段中：" + requested.name());
            }
            return requested;
        }
        if (current != null && stages.contains(current)) {
            return current;
        }
        return stages.get(0);
    }

    private static String resolveDefaultCategory(PrecheckRules rules, String current,
            String rawDefaultCategory) {
        List<String> allowed = rules.allowedChangeCategories() == null
                ? List.of() : rules.allowedChangeCategories().stream()
                        .map(c -> c == null ? "" : c.trim().toUpperCase(java.util.Locale.ROOT))
                        .filter(c -> !c.isEmpty()).toList();
        if (rawDefaultCategory != null && !rawDefaultCategory.isBlank()) {
            String upper = rawDefaultCategory.trim().toUpperCase(java.util.Locale.ROOT);
            if (!AiModels.KNOWN_CHANGE_CATEGORIES.contains(upper)) {
                throw new BadRequestException("无效的默认改动类别：" + rawDefaultCategory);
            }
            if (!allowed.contains(upper)) {
                throw new BadRequestException("默认改动类别必须位于允许改动类别中：" + upper);
            }
            return upper;
        }
        String fallback = current == null ? null
                : current.trim().toUpperCase(java.util.Locale.ROOT);
        if (fallback != null && allowed.contains(fallback)) {
            return fallback;
        }
        if (allowed.contains(AiModels.DEFAULT_CHANGE_CATEGORY)) {
            return AiModels.DEFAULT_CHANGE_CATEGORY;
        }
        if (allowed.isEmpty()) {
            throw new BadRequestException("至少允许一种改动类别");
        }
        return allowed.get(0);
    }

    private Map<String, StageOverride> normalizeStageOverrides(Map<String, String> raw) {
        Map<String, StageOverride> result = new LinkedHashMap<>();
        if (raw == null) {
            return result;
        }
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            Stage stage = Stage.parse(entry.getKey());
            if (stage == null) {
                throw new BadRequestException("无效的阶段：" + entry.getKey());
            }
            String value = entry.getValue();
            if (value != null && !value.isBlank()) {
                String upper = value.trim().toUpperCase(java.util.Locale.ROOT);
                if (!upper.equals("INHERIT") && !upper.equals("ENABLED")
                        && !upper.equals("DISABLED")) {
                    throw new BadRequestException("无效的阶段覆盖值：" + value);
                }
                result.put(stage.name(), StageOverride.valueOf(upper));
            } else {
                result.put(stage.name(), StageOverride.INHERIT);
            }
        }
        return result;
    }

    private PrecheckRules normalizeRules(PrecheckRules raw) {
        PrecheckRules defaults = PrecheckRules.defaults();
        List<String> allowedTypes = raw.allowedTypes() == null
                ? defaults.allowedTypes() : normalizeAllowedTypes(raw.allowedTypes());
        BigDecimal threshold = raw.estimateThresholdHours() == null
                ? defaults.estimateThresholdHours() : raw.estimateThresholdHours();
        if (threshold.signum() < 0 || threshold.compareTo(BigDecimal.valueOf(10000)) > 0) {
            throw new BadRequestException("预估工时阈值需在 0–10000 小时之间");
        }
        int childThreshold = raw.childThreshold();
        if (childThreshold < 0 || childThreshold > 1000) {
            throw new BadRequestException("子项数阈值需在 0–1000 之间");
        }
        List<String> keywords = raw.highRiskKeywords() == null
                ? defaults.highRiskKeywords() : normalizeKeywords(raw.highRiskKeywords());
        List<String> categories = raw.allowedChangeCategories() == null
                ? defaults.allowedChangeCategories()
                : normalizeCategories(raw.allowedChangeCategories());
        String repositoryUrl = trimToEmpty(raw.repositoryUrl(), 500, "代码仓库地址");
        String gitlabProjectId = trimToEmpty(raw.gitlabProjectId(), 500, "GitLab 项目标识");
        String previewUrlTemplate = trimToEmpty(raw.previewUrlTemplate(), 500, "预览地址模板");
        return new PrecheckRules(allowedTypes, threshold, childThreshold, keywords, categories,
                repositoryUrl, gitlabProjectId, previewUrlTemplate);
    }

    /** 全局配置不维护仓库映射：仅保留共享预检规则。 */
    private static PrecheckRules withoutProjectMapping(PrecheckRules rules) {
        PrecheckRules base = rules == null ? PrecheckRules.defaults() : rules;
        return new PrecheckRules(base.allowedTypes(), base.estimateThresholdHours(),
                base.childThreshold(), base.highRiskKeywords(), base.allowedChangeCategories(),
                "", "", "");
    }

    /** 继承全局时，项目请求只更新仓库映射 3 字段，其余已保存自定义规则原样保留。 */
    private static PrecheckRules mergeProjectMapping(PrecheckRules saved, PrecheckRules incoming) {
        PrecheckRules base = saved == null ? PrecheckRules.defaults() : saved;
        return new PrecheckRules(base.allowedTypes(), base.estimateThresholdHours(),
                base.childThreshold(), base.highRiskKeywords(), base.allowedChangeCategories(),
                trimToEmpty(incoming.repositoryUrl(), 500, "代码仓库地址"),
                trimToEmpty(incoming.gitlabProjectId(), 500, "GitLab 项目标识"),
                trimToEmpty(incoming.previewUrlTemplate(), 500, "预览地址模板"));
    }

    private List<String> normalizeAllowedTypes(List<String> raw) {
        Set<String> set = new LinkedHashSet<>();
        for (String value : raw) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String upper = value.trim().toUpperCase(java.util.Locale.ROOT);
            if (!ALLOWED_ITEM_TYPES.contains(upper)) {
                throw new BadRequestException("允许类型仅支持 REQUIREMENT / BUG：" + value);
            }
            set.add(upper);
        }
        if (set.isEmpty()) {
            throw new BadRequestException("至少允许一种工作项类型");
        }
        return List.copyOf(set);
    }

    private List<String> normalizeKeywords(List<String> raw) {
        if (raw.size() > 200) {
            throw new BadRequestException("高风险关键词最多 200 个");
        }
        Set<String> set = new LinkedHashSet<>();
        for (String value : raw) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String trimmed = value.trim();
            if (trimmed.length() > 100) {
                throw new BadRequestException("单个高风险关键词不能超过 100 字");
            }
            set.add(trimmed);
        }
        return List.copyOf(set);
    }

    private List<String> normalizeCategories(List<String> raw) {
        Set<String> set = new LinkedHashSet<>();
        for (String value : raw) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String upper = value.trim().toUpperCase(java.util.Locale.ROOT);
            if (!AiModels.KNOWN_CHANGE_CATEGORIES.contains(upper)) {
                throw new BadRequestException("不支持的改动类别：" + value);
            }
            set.add(upper);
        }
        return List.copyOf(set);
    }

    private static String trimToEmpty(String value, int maxLength, String label) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.length() > maxLength) {
            throw new BadRequestException(label + "不能超过 " + maxLength + " 字符");
        }
        return trimmed;
    }

    private static BusinessException versionConflict(long actual, long expected) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("currentVersion", actual);
        payload.put("expectedVersion", expected);
        return new BusinessException(ErrorCode.AI_CONFIG_VERSION_CONFLICT,
                "配置版本冲突，请刷新后重试", payload);
    }

    /** 供预检服务使用：阶段排序标准化。 */
    public static List<Stage> orderedStages(java.util.Collection<Stage> stages) {
        if (stages == null) {
            return List.of();
        }
        return stages.stream().distinct()
                .sorted(Comparator.comparingInt(Stage.ORDER::indexOf)).toList();
    }
}
