// SPDX-License-Identifier: MIT
package com.steadtrack.ai.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * AI 自动化对外 DTO（STEADTRACK-31）。
 *
 * <p>所有请求记录均忽略未知字段；对外 Long 由全局 Jackson 配置输出为字符串。</p>
 */
public final class AiDtos {

    private AiDtos() {
    }

    // ------------------------------------------------------------------
    // 配置
    // ------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProjectConfigUpdateRequest(
            Boolean enabled,
            List<String> stages,
            Boolean autoAdvance,
            Boolean releaseRequireApproval,
            Integer maxConcurrency,
            Integer stageTimeoutSeconds,
            Integer maxRetries,
            PrecheckRules precheckRules,
            String configMode,
            Boolean cronEnabled,
            String cronExpression,
            String defaultStage,
            String defaultChangeCategory) {

        /** 兼容 STEADTRACK-31 旧请求（未传配置方式与定时字段）。 */
        public ProjectConfigUpdateRequest(Boolean enabled, List<String> stages, Boolean autoAdvance,
                Boolean releaseRequireApproval, Integer maxConcurrency, Integer stageTimeoutSeconds,
                Integer maxRetries, PrecheckRules precheckRules) {
            this(enabled, stages, autoAdvance, releaseRequireApproval, maxConcurrency,
                    stageTimeoutSeconds, maxRetries, precheckRules, null, null, null, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ItemConfigUpdateRequest(
            Boolean enabled,
            Map<String, String> stages,
            String reason,
            Boolean bugSafeConfirmed) {

        public ItemConfigUpdateRequest(Boolean enabled, Map<String, String> stages, String reason) {
            this(enabled, stages, reason, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GlobalConfigUpdateRequest(
            List<String> stages,
            Boolean autoAdvance,
            Boolean releaseRequireApproval,
            Integer maxConcurrency,
            Integer stageTimeoutSeconds,
            Integer maxRetries,
            PrecheckRules precheckRules,
            Boolean cronEnabled,
            String cronExpression,
            String defaultStage,
            String defaultChangeCategory,
            Integer leaseSeconds,
            Integer heartbeatIntervalSeconds,
            Integer executorHeartbeatTimeoutSeconds,
            Long pollIntervalMs,
            Integer maxGlobalConcurrency,
            Boolean scheduleEnabled,
            Long scheduleTickMs,
            Integer scheduleMaxSlotsPerProject,
            String executorMode) {

        /** 兼容 STEADTRACK-36/37 旧请求（不含全局执行器模式）。 */
        public GlobalConfigUpdateRequest(List<String> stages, Boolean autoAdvance,
                Boolean releaseRequireApproval, Integer maxConcurrency,
                Integer stageTimeoutSeconds, Integer maxRetries, PrecheckRules precheckRules,
                Boolean cronEnabled, String cronExpression, String defaultStage,
                String defaultChangeCategory, Integer leaseSeconds,
                Integer heartbeatIntervalSeconds, Integer executorHeartbeatTimeoutSeconds,
                Long pollIntervalMs, Integer maxGlobalConcurrency, Boolean scheduleEnabled,
                Long scheduleTickMs, Integer scheduleMaxSlotsPerProject) {
            this(stages, autoAdvance, releaseRequireApproval, maxConcurrency,
                    stageTimeoutSeconds, maxRetries, precheckRules, cronEnabled, cronExpression,
                    defaultStage, defaultChangeCategory, leaseSeconds, heartbeatIntervalSeconds,
                    executorHeartbeatTimeoutSeconds, pollIntervalMs, maxGlobalConcurrency,
                    scheduleEnabled, scheduleTickMs, scheduleMaxSlotsPerProject, null);
        }

        /** 兼容旧请求（不含可配置运行时字段）。 */
        public GlobalConfigUpdateRequest(List<String> stages, Boolean autoAdvance,
                Boolean releaseRequireApproval, Integer maxConcurrency,
                Integer stageTimeoutSeconds, Integer maxRetries, PrecheckRules precheckRules,
                Boolean cronEnabled, String cronExpression, String defaultStage,
                String defaultChangeCategory) {
            this(stages, autoAdvance, releaseRequireApproval, maxConcurrency,
                    stageTimeoutSeconds, maxRetries, precheckRules, cronEnabled, cronExpression,
                    defaultStage, defaultChangeCategory, null, null, null, null, null, null, null,
                    null, null);
        }
    }

    /** 新增执行器节点（系统管理员）。token 仅用于计算哈希，服务端不会回显或记录。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorNodeCreateRequest(
            String name,
            String token,
            Map<String, Object> capabilities,
            Integer maxConcurrency,
            String scheduleWindow,
            String scheduleTimezone,
            Boolean nightAutoAdvance,
            Boolean drainMode,
            Map<String, Object> runtimeConfig,
            @JsonAlias("allowMergeRuns") Boolean allowReleaseRuns,
            String apiProtocol,
            String agentClass) {

        /** 兼容联合迭代发布引入 allowReleaseRuns 之前的 9 参请求构造。 */
        public ExecutorNodeCreateRequest(String name, String token,
                Map<String, Object> capabilities, Integer maxConcurrency, String scheduleWindow,
                String scheduleTimezone, Boolean nightAutoAdvance, Boolean drainMode,
                Map<String, Object> runtimeConfig) {
            this(name, token, capabilities, maxConcurrency, scheduleWindow, scheduleTimezone,
                    nightAutoAdvance, drainMode, runtimeConfig, null, null, null);
        }

        /** 兼容联合迭代发布引入 allowReleaseRuns 之前、未含 regent 方言字段的请求构造。 */
        public ExecutorNodeCreateRequest(String name, String token,
                Map<String, Object> capabilities, Integer maxConcurrency, String scheduleWindow,
                String scheduleTimezone, Boolean nightAutoAdvance, Boolean drainMode,
                Map<String, Object> runtimeConfig, Boolean allowReleaseRuns) {
            this(name, token, capabilities, maxConcurrency, scheduleWindow, scheduleTimezone,
                    nightAutoAdvance, drainMode, runtimeConfig, allowReleaseRuns, null, null);
        }

        /** 兼容 STEADTRACK-51 之前请求构造。 */
        public ExecutorNodeCreateRequest(String name, String token,
                Map<String, Object> capabilities) {
            this(name, token, capabilities, null, null, null, null, null, null, null, null, null);
        }
    }

    /** 更新执行器节点（系统管理员）；字段为 null 表示保持不变；token 非空时轮换哈希。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorNodeUpdateRequest(
            String name,
            String token,
            Map<String, Object> capabilities,
            Boolean enabled,
            Integer maxConcurrency,
            String scheduleWindow,
            String scheduleTimezone,
            Boolean nightAutoAdvance,
            Boolean drainMode,
            Map<String, Object> runtimeConfig,
            @JsonAlias("allowMergeRuns") Boolean allowReleaseRuns,
            String apiProtocol,
            String agentClass) {

        /** 兼容联合迭代发布引入 allowReleaseRuns 之前的 10 参请求构造。 */
        public ExecutorNodeUpdateRequest(String name, String token,
                Map<String, Object> capabilities, Boolean enabled, Integer maxConcurrency,
                String scheduleWindow, String scheduleTimezone, Boolean nightAutoAdvance,
                Boolean drainMode, Map<String, Object> runtimeConfig) {
            this(name, token, capabilities, enabled, maxConcurrency, scheduleWindow,
                    scheduleTimezone, nightAutoAdvance, drainMode, runtimeConfig, null, null, null);
        }

        /** 兼容未含 regent 方言字段的请求构造。 */
        public ExecutorNodeUpdateRequest(String name, String token,
                Map<String, Object> capabilities, Boolean enabled, Integer maxConcurrency,
                String scheduleWindow, String scheduleTimezone, Boolean nightAutoAdvance,
                Boolean drainMode, Map<String, Object> runtimeConfig, Boolean allowReleaseRuns) {
            this(name, token, capabilities, enabled, maxConcurrency, scheduleWindow,
                    scheduleTimezone, nightAutoAdvance, drainMode, runtimeConfig, allowReleaseRuns,
                    null, null);
        }

        /** 兼容 STEADTRACK-51 之前请求构造。 */
        public ExecutorNodeUpdateRequest(String name, String token,
                Map<String, Object> capabilities, Boolean enabled) {
            this(name, token, capabilities, enabled, null, null, null, null, null, null, null,
                    null, null);
        }
    }

    /** 管理员轮换节点 token 响应：新 token 仅此一次返回，旧 token 进入宽限期。 */
    public record ExecutorNodeTokenRotatedResponse(
            long nodeId,
            String nodeName,
            String token,
            OffsetDateTime issuedAt,
            OffsetDateTime previousTokenExpiresAt) {
    }

    /** 管理员强制下线请求。status 仅支持 OFFLINE，取消覆盖使用 DELETE。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NodeManualOverrideRequest(
            String status,
            String reason) {
    }

    /** 生成执行器自助接入码请求（系统管理员，STEADTRACK-40）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorEnrollCodeCreateRequest(
            String nodeName,
            Integer ttlMinutes,
            Integer maxUses) {
    }

    /** 创建接入码响应：code 明文与 promptText 仅此次返回，永不再次回显。 */
    public record ExecutorEnrollCodeCreatedResponse(
            long id,
            String code,
            String codePrefix,
            String defaultNodeName,
            String status,
            int maxUses,
            int usedCount,
            OffsetDateTime expiresAt,
            OffsetDateTime createdAt,
            String steadtrackBaseUrl,
            String enrollUrl,
            String guideUrl,
            String promptText) {
    }

    /** 接入码列表条目（脱敏，不含明文与哈希）。 */
    public record ExecutorEnrollCodeResponse(
            long id,
            String codePrefix,
            String defaultNodeName,
            String status,
            int maxUses,
            int usedCount,
            Long usedByNodeId,
            String usedByNodeName,
            OffsetDateTime usedAt,
            OffsetDateTime expiresAt,
            Long createdBy,
            OffsetDateTime createdAt) {
    }

    /** Agent 工具自助接入请求（免 JWT，凭随机接入码兑换长期节点 Token）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorEnrollRequest(
            String code,
            String nodeName,
            String client,
            String hostname,
            String platform,
            String version,
            Map<String, Object> capabilities) {
    }

    /** 接入成功后返回的执行器回调端点集合。 */
    public record ExecutorEnrollEndpoints(
            String heartbeat,
            String claim,
            String events,
            String complete,
            String fail) {
    }

    /** 自助接入响应：nodeToken 仅此一次返回。 */
    public record ExecutorEnrollResponse(
            long nodeId,
            String nodeName,
            String nodeToken,
            String steadtrackBaseUrl,
            ExecutorEnrollEndpoints endpoints,
            int heartbeatIntervalSeconds,
            int leaseSeconds,
            String envSnippet,
            String daemonShUrl,
            String daemonPs1Url) {

        /** 兼容旧调用（不含守护脚本地址）。 */
        public ExecutorEnrollResponse(long nodeId, String nodeName, String nodeToken,
                String steadtrackBaseUrl, ExecutorEnrollEndpoints endpoints,
                int heartbeatIntervalSeconds, int leaseSeconds, String envSnippet) {
            this(nodeId, nodeName, nodeToken, steadtrackBaseUrl, endpoints, heartbeatIntervalSeconds,
                    leaseSeconds, envSnippet, null, null);
        }
    }

    /** 自描述接入指南响应：方便 Agent 工具直接读取并按协议完成接入。 */
    public record ExecutorEnrollGuideResponse(
            String mode,
            String description,
            List<String> supportedClients,
            String enrollEndpoint,
            String guideEndpoint,
            String daemonShEndpoint,
            String daemonPs1Endpoint,
            ExecutorEnrollEndpoints executorEndpoints,
            Map<String, Object> requestSchema,
            List<String> steps) {
    }

    /** 项目保存的自定义配置（GLOBAL 模式下仍完整返回，便于前端只读/切换展示）。 */
    public record CustomProjectConfigResponse(
            List<String> stages,
            boolean autoAdvance,
            boolean releaseRequireApproval,
            int maxConcurrency,
            int stageTimeoutSeconds,
            int maxRetries,
            PrecheckRules precheckRules,
            boolean cronEnabled,
            String cronExpression,
            String defaultStage,
            String defaultChangeCategory) {
    }

    /** 全局配置页「项目自定义触发频率一览」条目。 */
    public record ProjectCronSettingResponse(
            long projectId,
            String projectKey,
            String projectName,
            String configMode,
            String effectiveSource,
            boolean enabled,
            boolean cronEnabled,
            String cronExpression,
            String cronDescription,
            Long updatedBy,
            String updatedByName,
            OffsetDateTime updatedAt) {
    }

    public record GlobalConfigResponse(
            boolean featureEnabled,
            boolean editable,
            List<String> stages,
            boolean autoAdvance,
            boolean releaseRequireApproval,
            int maxConcurrency,
            int stageTimeoutSeconds,
            int maxRetries,
            PrecheckRules precheckRules,
            boolean cronEnabled,
            String cronExpression,
            String defaultStage,
            String defaultChangeCategory,
            long version,
            Long updatedBy,
            String updatedByName,
            OffsetDateTime updatedAt,
            List<ProjectCronSettingResponse> projectCronSettings,
            ExecutorConfigResponse executorConfig,
            List<ExecutorNodeResponse> executorNodes,
            AgentPoolSummaryResponse agentPoolSummary,
            List<ProjectWorkspaceResponse> projectWorkspaces) {

        /** 兼容旧调用（不含项目工作区列表）。 */
        public GlobalConfigResponse(boolean featureEnabled, boolean editable, List<String> stages,
                boolean autoAdvance, boolean releaseRequireApproval, int maxConcurrency,
                int stageTimeoutSeconds, int maxRetries, PrecheckRules precheckRules,
                boolean cronEnabled, String cronExpression, String defaultStage,
                String defaultChangeCategory, long version, Long updatedBy,
                String updatedByName, OffsetDateTime updatedAt,
                List<ProjectCronSettingResponse> projectCronSettings,
                ExecutorConfigResponse executorConfig, List<ExecutorNodeResponse> executorNodes,
                AgentPoolSummaryResponse agentPoolSummary) {
            this(featureEnabled, editable, stages, autoAdvance, releaseRequireApproval,
                    maxConcurrency, stageTimeoutSeconds, maxRetries, precheckRules, cronEnabled,
                    cronExpression, defaultStage, defaultChangeCategory, version, updatedBy,
                    updatedByName, updatedAt, projectCronSettings, executorConfig, executorNodes,
                    agentPoolSummary, List.of());
        }
    }

    /** 项目工作区更新请求（STEADTRACK-38）；字段均按字符串提交，服务端负责 trim、校验与配对约束。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProjectWorkspaceUpdateRequest(
            String name,
            String workspacePath,
            String repositoryUrl,
            String gitlabProjectId,
            String defaultBranch,
            String previewUrlTemplate) {
    }

    /** 项目工作区响应（STEADTRACK-38）。 */
    public record ProjectWorkspaceResponse(
            long projectId,
            String projectKey,
            String projectName,
            String name,
            String workspacePath,
            String repositoryUrl,
            String gitlabProjectId,
            String defaultBranch,
            String previewUrlTemplate,
            boolean hasRepositoryLink,
            boolean hasPreviewTemplate,
            boolean repositoryMappingComplete,
            long version,
            Long updatedBy,
            String updatedByName,
            OffsetDateTime updatedAt) {
    }

    /** 全局配置页展示的只读执行器/调度运行参数（不含任何 token 或哈希）。 */
    public record ExecutorConfigResponse(
            String mode,
            String defaultNodeName,
            boolean serviceTokenConfigured,
            int configuredNodeCount,
            int leaseSeconds,
            int heartbeatIntervalSeconds,
            int executorHeartbeatTimeoutSeconds,
            long pollIntervalMs,
            int maxGlobalConcurrency,
            boolean scheduleEnabled,
            long scheduleTickMs,
            int scheduleMaxSlotsPerProject,
            boolean localMock,
            boolean editable) {

        public ExecutorConfigResponse(String mode, String defaultNodeName,
                boolean serviceTokenConfigured, int configuredNodeCount, int leaseSeconds,
                int heartbeatIntervalSeconds, int executorHeartbeatTimeoutSeconds,
                long pollIntervalMs, int maxGlobalConcurrency, boolean scheduleEnabled,
                long scheduleTickMs, int scheduleMaxSlotsPerProject, boolean localMock) {
            this(mode, defaultNodeName, serviceTokenConfigured, configuredNodeCount,
                    leaseSeconds, heartbeatIntervalSeconds, executorHeartbeatTimeoutSeconds,
                    pollIntervalMs, maxGlobalConcurrency, scheduleEnabled, scheduleTickMs,
                    scheduleMaxSlotsPerProject, localMock, false);
        }
    }

    /** 执行器 Agent 池聚合摘要，由 executorNodes 实时计算。 */
    public record AgentPoolSummaryResponse(
            int total,
            int online,
            int offline,
            int activeJobs) {
    }

    /** 跨项目任务池数量概览（当前筛选范围，与各任务池视图/状态标签口径严格一致）。 */
    public record AiJobPoolSummaryResponse(
            @JsonSerialize(using = RawLongSerializer.class) long pending,
            @JsonSerialize(using = RawLongSerializer.class) long processing,
            @JsonSerialize(using = RawLongSerializer.class) long completed,
            @JsonSerialize(using = RawLongSerializer.class) long exception,
            @JsonSerialize(using = RawLongSerializer.class) long total,
            @JsonSerialize(using = RawLongSerializer.class) long active,
            @JsonSerialize(using = RawLongSerializer.class) long waitingApproval) {

        /** 兼容既有 5 参构造（active 由 pending + processing 推导，waitingApproval 默认 0）。 */
        public AiJobPoolSummaryResponse(long pending, long processing, long completed,
                long exception, long total) {
            this(pending, processing, completed, exception, total,
                    pending + processing, 0L);
        }
    }

    /** 节点上报的 agent 能力视图（来自 ai_executor_node_agent 白名单解析结果）。 */
    public record ExecutorNodeAgentView(
            String agentId,
            String model,
            Integer contextWindow,
            List<String> thinkingLevels,
            String defaultThinkingLevel,
            String agentClass,
            String adapter,
            String transport,
            List<String> stages,
            Integer maxConcurrency,
            String version,
            String status) {
    }

    public record ExecutorNodeResponse(
            long id,
            String name,
            String status,
            boolean online,
            OffsetDateTime lastHeartbeatAt,
            int activeJobs,
            Map<String, Object> capabilities,
            String heartbeatStatus,
            String manualOverride,
            Long manualOverrideBy,
            OffsetDateTime manualOverrideAt,
            String manualOverrideReason,
            boolean tokenConfigured,
            boolean canDelete,
            int maxConcurrency,
            String scheduleWindow,
            String scheduleTimezone,
            boolean withinScheduleWindow,
            boolean nightAutoAdvance,
            boolean drainMode,
            Map<String, Object> runtimeConfig,
            long configVersion,
            String configEtag,
            Long appliedConfigVersion,
            Map<String, Object> appliedConfig,
            boolean configSynced,
            boolean allowReleaseRuns,
            String apiProtocol,
            String agentClass,
            List<ExecutorNodeAgentView> agents,
            Integer effectiveMaxConcurrency,
            OffsetDateTime lastClaimAt,
            String suggestedClass) {

        /** 兼容旧调用：保留 allowMergeRuns 序列化只读别名。 */
        @JsonGetter("allowMergeRuns")
        public boolean allowMergeRuns() {
            return allowReleaseRuns;
        }

        /** 兼容 regent 节点字段引入之前的 27 参构造。 */
        public ExecutorNodeResponse(long id, String name, String status, boolean online,
                OffsetDateTime lastHeartbeatAt, int activeJobs, Map<String, Object> capabilities,
                String heartbeatStatus, String manualOverride, Long manualOverrideBy,
                OffsetDateTime manualOverrideAt, String manualOverrideReason,
                boolean tokenConfigured, boolean canDelete, int maxConcurrency,
                String scheduleWindow, String scheduleTimezone, boolean withinScheduleWindow,
                boolean nightAutoAdvance, boolean drainMode, Map<String, Object> runtimeConfig,
                long configVersion, String configEtag, Long appliedConfigVersion,
                Map<String, Object> appliedConfig, boolean configSynced,
                boolean allowReleaseRuns) {
            this(id, name, status, online, lastHeartbeatAt, activeJobs, capabilities,
                    heartbeatStatus, manualOverride, manualOverrideBy, manualOverrideAt,
                    manualOverrideReason, tokenConfigured, canDelete, maxConcurrency,
                    scheduleWindow, scheduleTimezone, withinScheduleWindow, nightAutoAdvance,
                    drainMode, runtimeConfig, configVersion, configEtag, appliedConfigVersion,
                    appliedConfig, configSynced, allowReleaseRuns, "LEGACY", null, List.of(),
                    maxConcurrency, null, null);
        }

        /** 兼容联合迭代发布引入 allowReleaseRuns 之前的 26 参构造。 */
        public ExecutorNodeResponse(long id, String name, String status, boolean online,
                OffsetDateTime lastHeartbeatAt, int activeJobs, Map<String, Object> capabilities,
                String heartbeatStatus, String manualOverride, Long manualOverrideBy,
                OffsetDateTime manualOverrideAt, String manualOverrideReason,
                boolean tokenConfigured, boolean canDelete, int maxConcurrency,
                String scheduleWindow, String scheduleTimezone, boolean withinScheduleWindow,
                boolean nightAutoAdvance, boolean drainMode, Map<String, Object> runtimeConfig,
                long configVersion, String configEtag, Long appliedConfigVersion,
                Map<String, Object> appliedConfig, boolean configSynced) {
            this(id, name, status, online, lastHeartbeatAt, activeJobs, capabilities,
                    heartbeatStatus, manualOverride, manualOverrideBy, manualOverrideAt,
                    manualOverrideReason, tokenConfigured, canDelete, maxConcurrency,
                    scheduleWindow, scheduleTimezone, withinScheduleWindow, nightAutoAdvance,
                    drainMode, runtimeConfig, configVersion, configEtag, appliedConfigVersion,
                    appliedConfig, configSynced, true);
        }

        /** 兼容 STEADTRACK-38/40/42 旧构造（14 参，未含节点平台化配置字段）。 */
        public ExecutorNodeResponse(long id, String name, String status, boolean online,
                OffsetDateTime lastHeartbeatAt, int activeJobs, Map<String, Object> capabilities,
                String heartbeatStatus, String manualOverride, Long manualOverrideBy,
                OffsetDateTime manualOverrideAt, String manualOverrideReason,
                boolean tokenConfigured, boolean canDelete) {
            this(id, name, status, online, lastHeartbeatAt, activeJobs, capabilities,
                    heartbeatStatus, manualOverride, manualOverrideBy, manualOverrideAt,
                    manualOverrideReason, tokenConfigured, canDelete, 1, null, "Asia/Shanghai",
                    true, false, false, Map.of(), 1L, "\"node-" + id + "-v1\"", null, Map.of(),
                    false, true);
        }

        /** 兼容 STEADTRACK-36/37 旧构造（已含手动覆盖字段）。 */
        public ExecutorNodeResponse(long id, String name, String status, boolean online,
                OffsetDateTime lastHeartbeatAt, int activeJobs, Map<String, Object> capabilities,
                String heartbeatStatus, String manualOverride, Long manualOverrideBy,
                OffsetDateTime manualOverrideAt, String manualOverrideReason) {
            this(id, name, status, online, lastHeartbeatAt, activeJobs, capabilities,
                    heartbeatStatus, manualOverride, manualOverrideBy, manualOverrideAt,
                    manualOverrideReason, true, activeJobs == 0);
        }

        public ExecutorNodeResponse(long id, String name, String status, boolean online,
                OffsetDateTime lastHeartbeatAt, int activeJobs, Map<String, Object> capabilities) {
            this(id, name, status, online, lastHeartbeatAt, activeJobs, capabilities, status,
                    null, null, null, null, true, activeJobs == 0);
        }
    }

    public record AiJobEventResponse(
            long id,
            Long jobId,
            Long projectId,
            int seq,
            String eventType,
            String message,
            Map<String, Object> data,
            OffsetDateTime createdAt,
            String source,
            Integer executorSeq) {

        /** 兼容 regent 协议引入前的事件响应构造。 */
        public AiJobEventResponse(long id, Long jobId, Long projectId, int seq,
                String eventType, String message, Map<String, Object> data,
                OffsetDateTime createdAt) {
            this(id, jobId, projectId, seq, eventType, message, data, createdAt, "PLATFORM",
                    null);
        }
    }

    public record ProjectConfigResponse(
            long projectId,
            String projectKey,
            String projectName,
            boolean featureEnabled,
            boolean enabled,
            List<String> stages,
            boolean autoAdvance,
            boolean releaseRequireApproval,
            int maxConcurrency,
            int stageTimeoutSeconds,
            int maxRetries,
            PrecheckRules precheckRules,
            long version,
            Long updatedBy,
            String updatedByName,
            OffsetDateTime updatedAt,
            List<ExecutorNodeResponse> executorNodes,
            List<AiJobEventResponse> recentChanges,
            String configMode,
            String effectiveSource,
            boolean cronEnabled,
            String cronExpression,
            String defaultStage,
            String defaultChangeCategory,
            CustomProjectConfigResponse customConfig) {
    }

    public record ItemOverrideResponse(
            long itemId,
            long projectId,
            Boolean enabled,
            Map<String, String> stages,
            String reason,
            boolean hasOverride,
            long version,
            Long updatedBy,
            OffsetDateTime updatedAt,
            boolean bugSafeConfirmed) {
    }

    public record EffectiveConfigResponse(
            long projectId,
            boolean enabled,
            boolean projectEnabled,
            Boolean itemEnabledOverride,
            boolean itemOverridden,
            List<String> stages,
            String source,
            Map<String, String> itemStageOverrides,
            boolean autoAdvance,
            boolean releaseRequireApproval,
            int maxConcurrency,
            int stageTimeoutSeconds,
            int maxRetries,
            PrecheckRules precheckRules) {
    }

    // ------------------------------------------------------------------
    // 预检
    // ------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrecheckRequest(
            String stage,
            String changeCategory,
            Boolean bugSafeConfirmed) {
    }

    public record PrecheckResponse(
            Long id,
            AiModels.PrecheckResult result,
            List<AiModels.PrecheckCheck> checks,
            String ruleVersion,
            Map<String, Object> inputSnapshot,
            String stage,
            String changeCategory,
            Boolean bugSafeConfirmed,
            OffsetDateTime createdAt,
            boolean stale) {
    }

    // ------------------------------------------------------------------
    // 任务
    // ------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TriggerRequest(
            String stage,
            String changeCategory,
            Boolean bugSafeConfirmed,
            String idempotencyKey,
            Boolean skipPrerequisites,
            String targetNode,
            String targetAgent,
            String thinkingLevel) {

        /** 兼容 STEADTRACK-42 之前请求（未传指定执行节点）。 */
        public TriggerRequest(String stage, String changeCategory, Boolean bugSafeConfirmed,
                String idempotencyKey, Boolean skipPrerequisites) {
            this(stage, changeCategory, bugSafeConfirmed, idempotencyKey, skipPrerequisites, null,
                    null, null);
        }

        /** 兼容 regent 目标/思考等级引入之前请求。 */
        public TriggerRequest(String stage, String changeCategory, Boolean bugSafeConfirmed,
                String idempotencyKey, Boolean skipPrerequisites, String targetNode) {
            this(stage, changeCategory, bugSafeConfirmed, idempotencyKey, skipPrerequisites,
                    targetNode, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RetryRequest(
            String feedback,
            String idempotencyKey,
            Boolean includeAbsoluteDocPaths) {

        /** 兼容未支持 prompt 绝对路径补充模式的重试请求。 */
        public RetryRequest(String feedback, String idempotencyKey) {
            this(feedback, idempotencyKey, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CancelRequest(String reason) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ArchiveRequest(String reason) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TakeoverRequest(String reason) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ApproveReleaseRequest(String note) {
    }

    /** 任务关联的 BUG 修复单摘要（STEADTRACK-73）。 */
    public record LinkedBugSummary(
            long itemId,
            String itemKey,
            String projectKey,
            String title,
            String stateName,
            String stateCategory,
            boolean closed) {
    }

    /** 相似异常任务条目（STEADTRACK-73）。 */
    public record SimilarErrorJobItem(
            long id,
            long projectId,
            String projectKey,
            String projectName,
            long itemId,
            String itemKey,
            String itemTitle,
            String itemType,
            String stage,
            String stageLabel,
            String status,
            String errorCode,
            String errorSummary,
            String leaseOwner,
            OffsetDateTime occurredAt,
            OffsetDateTime createdAt,
            boolean current,
            boolean defaultSelected,
            boolean hasOpenLinkedBug,
            List<LinkedBugSummary> linkedBugs) {
    }

    /** 相似异常单查询响应（STEADTRACK-73）。 */
    public record SimilarErrorsResponse(
            long jobId,
            long projectId,
            String projectKey,
            String projectName,
            String stage,
            String stageLabel,
            String errorCode,
            String errorFingerprint,
            String normalizedSummary,
            String suggestedTitle,
            String suggestedDescription,
            String suggestedSeverity,
            String suggestedPriority,
            boolean canCreateBug,
            boolean canTakeover,
            boolean hasOpenLinkedBug,
            List<LinkedBugSummary> openLinkedBugs,
            List<SimilarErrorJobItem> similarJobs) {
    }

    /** 从异常单创建 BUG 修复单请求（STEADTRACK-73）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateBugFromJobRequest(
            String title,
            String description,
            String severity,
            String priority,
            List<Long> linkJobIds,
            Boolean takeoverLinked,
            String idempotencyKey) {
    }

    /** 将异常单追加关联至同项目既有 BUG 修复单请求（STEADTRACK-73）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LinkBugToJobsRequest(
            String bugItemKey,
            List<Long> linkJobIds,
            Boolean takeoverLinked) {
    }

    /** 创建或追加关联 BUG 修复单响应（STEADTRACK-73）。 */
    public record CreateBugFromJobResponse(
            LinkedBugSummary bug,
            List<Long> linkedJobIds,
            List<Long> takenOverJobIds,
            String errorFingerprint,
            boolean idempotentReplay) {
    }

    /** BUG 工作项关联的 AI 异常任务清单响应（STEADTRACK-73）。 */
    public record LinkedAiJobsResponse(
            String bugItemKey,
            String bugStateName,
            String bugStateCategory,
            boolean bugCompleted,
            boolean canManageAi,
            int retryableCount,
            List<AiJobResponse> jobs) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AssignNodeRequest(
            String targetNode,
            String reason,
            String idempotencyKey) {

        /** 兼容未传幂等键的构造。 */
        public AssignNodeRequest(String targetNode, String reason) {
            this(targetNode, reason, null);
        }
    }

    /** 运行中/排队中任务节点转移请求（STEADTRACK-83）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TransferRequest(
            String targetNode,
            String reason,
            String idempotencyKey) {

        public TransferRequest(String targetNode, String reason) {
            this(targetNode, reason, null);
        }
    }

    /** 任务所属合并集摘要（AiJobResponse.mergeSet）。 */
    public record AiMergeSetSummary(
            long id,
            String setKey,
            String status,
            String branchName,
            String baseBranch,
            String mrUrl,
            Long supersededBySetId) {
    }

    public record AiJobResponse(
            long id,
            long projectId,
            String projectKey,
            long itemId,
            String itemKey,
            String stage,
            String stageLabel,
            String status,
            int attempt,
            int retryCount,
            String idempotencyKey,
            Map<String, Object> payload,
            Map<String, Object> result,
            String errorCode,
            String errorMessage,
            String leaseOwner,
            OffsetDateTime leaseExpiresAt,
            OffsetDateTime heartbeatAt,
            OffsetDateTime nextAttemptAt,
            boolean cancelRequested,
            String cancellationReason,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            Long elapsedSeconds,
            Long createdBy,
            String createdByName,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            boolean active,
            boolean canCancel,
            boolean canRetry,
            boolean canTakeover,
            boolean canApproveRelease,
            boolean waitingHuman,
            String eventSummary,
            int eventCount,
            List<AiJobEventResponse> events,
            String projectName,
            String itemType,
            String itemTitle,
            String triggerMode,
            String configSource,
            String targetNode,
            boolean canAssign,
            List<LinkedBugSummary> linkedBugs,
            Long mergeSetId,
            AiMergeSetSummary mergeSet,
            boolean inMergeSet,
            boolean canMerge,
            String targetAgent,
            String thinkingLevel,
            Map<String, Object> regentResult) {

        /** 兼容 regent 目标字段引入之前的响应构造。 */
        public AiJobResponse(long id, long projectId, String projectKey, long itemId,
                String itemKey, String stage, String stageLabel, String status, int attempt,
                int retryCount, String idempotencyKey, Map<String, Object> payload,
                Map<String, Object> result, String errorCode, String errorMessage,
                String leaseOwner, OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, Long elapsedSeconds,
                Long createdBy, String createdByName, OffsetDateTime createdAt,
                OffsetDateTime updatedAt, boolean active, boolean canCancel, boolean canRetry,
                boolean canTakeover, boolean canApproveRelease, boolean waitingHuman,
                String eventSummary, int eventCount, List<AiJobEventResponse> events,
                String projectName, String itemType, String itemTitle, String triggerMode,
                String configSource, String targetNode, boolean canAssign,
                List<LinkedBugSummary> linkedBugs, Long mergeSetId, AiMergeSetSummary mergeSet,
                boolean inMergeSet, boolean canMerge) {
            this(id, projectId, projectKey, itemId, itemKey, stage, stageLabel, status, attempt,
                    retryCount, idempotencyKey, payload, result, errorCode, errorMessage,
                    leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt, cancelRequested,
                    cancellationReason, startedAt, finishedAt, elapsedSeconds, createdBy,
                    createdByName, createdAt, updatedAt, active, canCancel, canRetry, canTakeover,
                    canApproveRelease, waitingHuman, eventSummary, eventCount, events,
                    projectName, itemType, itemTitle, triggerMode, configSource, targetNode,
                    canAssign, linkedBugs, mergeSetId, mergeSet, inMergeSet, canMerge, null, null,
                    null);
        }

        /** 兼容 STEADTRACK-99 之前响应构造（不含合并集字段）。 */
        public AiJobResponse(long id, long projectId, String projectKey, long itemId,
                String itemKey, String stage, String stageLabel, String status, int attempt,
                int retryCount, String idempotencyKey, Map<String, Object> payload,
                Map<String, Object> result, String errorCode, String errorMessage,
                String leaseOwner, OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, Long elapsedSeconds,
                Long createdBy, String createdByName, OffsetDateTime createdAt,
                OffsetDateTime updatedAt, boolean active, boolean canCancel, boolean canRetry,
                boolean canTakeover, boolean canApproveRelease, boolean waitingHuman,
                String eventSummary, int eventCount, List<AiJobEventResponse> events,
                String projectName, String itemType, String itemTitle, String triggerMode,
                String configSource, String targetNode, boolean canAssign,
                List<LinkedBugSummary> linkedBugs) {
            this(id, projectId, projectKey, itemId, itemKey, stage, stageLabel, status, attempt,
                    retryCount, idempotencyKey, payload, result, errorCode, errorMessage,
                    leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt, cancelRequested,
                    cancellationReason, startedAt, finishedAt, elapsedSeconds, createdBy,
                    createdByName, createdAt, updatedAt, active, canCancel, canRetry, canTakeover,
                    canApproveRelease, waitingHuman, eventSummary, eventCount, events,
                    projectName, itemType, itemTitle, triggerMode, configSource, targetNode,
                    canAssign, linkedBugs, null, null, false, false);
        }

        /** 兼容 STEADTRACK-82 之前响应构造（含 canAssign，不含关联 BUG 列表）。 */
        public AiJobResponse(long id, long projectId, String projectKey, long itemId,
                String itemKey, String stage, String stageLabel, String status, int attempt,
                int retryCount, String idempotencyKey, Map<String, Object> payload,
                Map<String, Object> result, String errorCode, String errorMessage,
                String leaseOwner, OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, Long elapsedSeconds,
                Long createdBy, String createdByName, OffsetDateTime createdAt,
                OffsetDateTime updatedAt, boolean active, boolean canCancel, boolean canRetry,
                boolean canTakeover, boolean canApproveRelease, boolean waitingHuman,
                String eventSummary, int eventCount, List<AiJobEventResponse> events,
                String projectName, String itemType, String itemTitle, String triggerMode,
                String configSource, String targetNode, boolean canAssign) {
            this(id, projectId, projectKey, itemId, itemKey, stage, stageLabel, status, attempt,
                    retryCount, idempotencyKey, payload, result, errorCode, errorMessage,
                    leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt, cancelRequested,
                    cancellationReason, startedAt, finishedAt, elapsedSeconds, createdBy,
                    createdByName, createdAt, updatedAt, active, canCancel, canRetry, canTakeover,
                    canApproveRelease, waitingHuman, eventSummary, eventCount, events,
                    projectName, itemType, itemTitle, triggerMode, configSource, targetNode,
                    canAssign, List.of());
        }

        /** 兼容 STEADTRACK-73 / STEADTRACK-44 之前不含 canAssign 与关联 BUG 列表的响应构造。 */
        public AiJobResponse(long id, long projectId, String projectKey, long itemId,
                String itemKey, String stage, String stageLabel, String status, int attempt,
                int retryCount, String idempotencyKey, Map<String, Object> payload,
                Map<String, Object> result, String errorCode, String errorMessage,
                String leaseOwner, OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, Long elapsedSeconds,
                Long createdBy, String createdByName, OffsetDateTime createdAt,
                OffsetDateTime updatedAt, boolean active, boolean canCancel, boolean canRetry,
                boolean canTakeover, boolean canApproveRelease, boolean waitingHuman,
                String eventSummary, int eventCount, List<AiJobEventResponse> events,
                String projectName, String itemType, String itemTitle, String triggerMode,
                String configSource, String targetNode) {
            this(id, projectId, projectKey, itemId, itemKey, stage, stageLabel, status, attempt,
                    retryCount, idempotencyKey, payload, result, errorCode, errorMessage,
                    leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt, cancelRequested,
                    cancellationReason, startedAt, finishedAt, elapsedSeconds, createdBy,
                    createdByName, createdAt, updatedAt, active, canCancel, canRetry, canTakeover,
                    canApproveRelease, waitingHuman, eventSummary, eventCount, events,
                    projectName, itemType, itemTitle, triggerMode, configSource, targetNode,
                    false, List.of());
        }

        /** 兼容 STEADTRACK-42 之前响应构造。 */
        public AiJobResponse(long id, long projectId, String projectKey, long itemId,
                String itemKey, String stage, String stageLabel, String status, int attempt,
                int retryCount, String idempotencyKey, Map<String, Object> payload,
                Map<String, Object> result, String errorCode, String errorMessage,
                String leaseOwner, OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, Long elapsedSeconds,
                Long createdBy, String createdByName, OffsetDateTime createdAt,
                OffsetDateTime updatedAt, boolean active, boolean canCancel, boolean canRetry,
                boolean canTakeover, boolean canApproveRelease, boolean waitingHuman,
                String lastEventSummary, int eventCount, List<AiJobEventResponse> events,
                String projectName, String itemType, String itemTitle, String triggerMode,
                String configSource) {
            this(id, projectId, projectKey, itemId, itemKey, stage, stageLabel, status, attempt,
                    retryCount, idempotencyKey, payload, result, errorCode, errorMessage,
                    leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt, cancelRequested,
                    cancellationReason, startedAt, finishedAt, elapsedSeconds, createdBy,
                    createdByName, createdAt, updatedAt, active, canCancel, canRetry, canTakeover,
                    canApproveRelease, waitingHuman, lastEventSummary, eventCount, events,
                    projectName, itemType, itemTitle, triggerMode, configSource, null,
                    false, List.of());
        }
    }

    public record ItemAiConfigResponse(
            boolean featureEnabled,
            long projectId,
            String projectKey,
            String projectName,
            long itemId,
            String itemKey,
            String itemType,
            boolean bugSafeConfirmed,
            boolean canManage,
            long version,
            long projectVersion,
            EffectiveConfigResponse effective,
            ProjectConfigResponse projectConfig,
            ItemOverrideResponse itemOverride,
            PrecheckResponse latestPrecheck,
            Map<String, AiJobResponse> latestByStage,
            AiJobResponse activeJob,
            List<AiJobEventResponse> recentConfigChanges) {
    }

    // ------------------------------------------------------------------
    // 内部执行器接口
    // ------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorHeartbeatRequest(
            Map<String, Object> capabilities,
            String status,
            Long appliedConfigVersion,
            Map<String, Object> appliedConfig,
            String nodeId) {

        /** 兼容 STEADTRACK-51 之前心跳请求（老节点不携带已生效配置版本）。 */
        public ExecutorHeartbeatRequest(Map<String, Object> capabilities, String status) {
            this(capabilities, status, null, null, null);
        }

        /** 兼容未带 nodeId 的旧心跳请求构造。 */
        public ExecutorHeartbeatRequest(Map<String, Object> capabilities, String status,
                Long appliedConfigVersion, Map<String, Object> appliedConfig) {
            this(capabilities, status, appliedConfigVersion, appliedConfig, null);
        }
    }

    /** 服务端通过心跳下发给节点的期望配置（供节点热加载）。 */
    public record ExecutorDesiredConfig(
            int maxConcurrency,
            String scheduleWindow,
            String scheduleTimezone,
            boolean nightAutoAdvance,
            boolean drainMode,
            boolean withinScheduleWindow,
            Map<String, Object> runtimeConfig,
            boolean allowReleaseRuns,
            Long configVersion,
            List<String> allowedStages,
            Boolean claimEnabled,
            String status,
            @com.fasterxml.jackson.annotation.JsonProperty("class")
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String agentClass) {

        /** 兼容旧调用：保留 allowMergeRuns 序列化只读别名。 */
        @JsonGetter("allowMergeRuns")
        public boolean allowMergeRuns() {
            return allowReleaseRuns;
        }

        /** 兼容引入 allowReleaseRuns 之前的 7 参构造。 */
        public ExecutorDesiredConfig(int maxConcurrency, String scheduleWindow,
                String scheduleTimezone, boolean nightAutoAdvance, boolean drainMode,
                boolean withinScheduleWindow, Map<String, Object> runtimeConfig) {
            this(maxConcurrency, scheduleWindow, scheduleTimezone, nightAutoAdvance, drainMode,
                    withinScheduleWindow, runtimeConfig, true, null, null, null, null, null);
        }

        /** 兼容未含 regent 超集字段的 8 参构造。 */
        public ExecutorDesiredConfig(int maxConcurrency, String scheduleWindow,
                String scheduleTimezone, boolean nightAutoAdvance, boolean drainMode,
                boolean withinScheduleWindow, Map<String, Object> runtimeConfig,
                boolean allowReleaseRuns) {
            this(maxConcurrency, scheduleWindow, scheduleTimezone, nightAutoAdvance, drainMode,
                    withinScheduleWindow, runtimeConfig, allowReleaseRuns, null, null, null, null,
                    null);
        }
    }

    public record ExecutorHeartbeatResponse(
            long nodeId,
            String nodeName,
            String status,
            OffsetDateTime heartbeatAt,
            List<Long> cancelJobIds,
            int leaseSeconds,
            int heartbeatIntervalSeconds,
            OffsetDateTime serverTime,
            long configVersion,
            String configEtag,
            ExecutorDesiredConfig desiredConfig) {

        /** 兼容 STEADTRACK-51 之前心跳响应构造。 */
        public ExecutorHeartbeatResponse(long nodeId, String nodeName, String status,
                OffsetDateTime heartbeatAt, List<Long> cancelJobIds, int leaseSeconds,
                int heartbeatIntervalSeconds, OffsetDateTime serverTime) {
            this(nodeId, nodeName, status, heartbeatAt, cancelJobIds, leaseSeconds,
                    heartbeatIntervalSeconds, serverTime, 1L, "\"node-" + nodeId + "-v1\"",
                    new ExecutorDesiredConfig(1, null, "Asia/Shanghai", false, false, true,
                            Map.of()));
        }
    }

    public record ExecutorJobResponse(
            long id,
            long projectId,
            String projectKey,
            long itemId,
            String itemKey,
            String itemType,
            String itemTitle,
            String itemDescription,
            String stage,
            int attempt,
            String status,
            Map<String, Object> payload,
            Map<String, Object> result,
            String leaseOwner,
            OffsetDateTime leaseExpiresAt,
            OffsetDateTime heartbeatAt,
            boolean cancelRequested,
            String cancellationReason,
            OffsetDateTime startedAt,
            String targetNode) {

        /** 兼容 STEADTRACK-42 之前执行器响应构造。 */
        public ExecutorJobResponse(long id, long projectId, String projectKey, long itemId,
                String itemKey, String itemType, String itemTitle, String itemDescription,
                String stage, int attempt, String status, Map<String, Object> payload,
                Map<String, Object> result, String leaseOwner, OffsetDateTime leaseExpiresAt,
                OffsetDateTime heartbeatAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt) {
            this(id, projectId, projectKey, itemId, itemKey, itemType, itemTitle, itemDescription,
                    stage, attempt, status, payload, result, leaseOwner, leaseExpiresAt,
                    heartbeatAt, cancelRequested, cancellationReason, startedAt, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorEventRequest(
            String eventType,
            String message,
            Map<String, Object> data) {
    }

    public record ExecutorEventResponse(
            long jobId,
            int seq,
            boolean cancelRequested,
            OffsetDateTime leaseExpiresAt) {
    }

    /** 执行器阶段完成回调请求；工时字段均可选，向后兼容未上报的旧版执行器。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorCompleteRequest(
            Map<String, Object> result,
            String summary,
            String logTail,
            Long actualSeconds,
            BigDecimal baseEstimatedHours,
            BigDecimal bufferHours,
            String attemptKey) {

        /** 兼容旧调用（未上报工时字段）。 */
        public ExecutorCompleteRequest(Map<String, Object> result, String summary,
                String logTail) {
            this(result, summary, logTail, null, null, null, null);
        }

        /** 兼容上报工时数值、未显式指定 attemptKey 的调用。 */
        public ExecutorCompleteRequest(Map<String, Object> result, String summary,
                String logTail, Long actualSeconds, BigDecimal baseEstimatedHours,
                BigDecimal bufferHours) {
            this(result, summary, logTail, actualSeconds, baseEstimatedHours, bufferHours, null);
        }
    }

    public record ExecutorCompleteResponse(
            long jobId,
            String status,
            String stage,
            Long nextJobId,
            boolean waitingHuman,
            boolean idempotentReplay) {
    }

    /** 执行器阶段失败回调请求；工时字段均可选，向后兼容未上报的旧版执行器。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExecutorFailRequest(
            String errorCode,
            String errorMessage,
            String logTail,
            Boolean retryable,
            Long actualSeconds,
            BigDecimal baseEstimatedHours,
            BigDecimal bufferHours,
            String attemptKey) {

        /** 兼容旧调用（未上报工时字段）。 */
        public ExecutorFailRequest(String errorCode, String errorMessage, String logTail,
                Boolean retryable) {
            this(errorCode, errorMessage, logTail, retryable, null, null, null, null);
        }

        /** 兼容上报工时数值、未显式指定 attemptKey 的调用。 */
        public ExecutorFailRequest(String errorCode, String errorMessage, String logTail,
                Boolean retryable, Long actualSeconds, BigDecimal baseEstimatedHours,
                BigDecimal bufferHours) {
            this(errorCode, errorMessage, logTail, retryable, actualSeconds, baseEstimatedHours,
                    bufferHours, null);
        }
    }

    public record ExecutorFailResponse(
            long jobId,
            String status,
            String stage,
            int attempt,
            OffsetDateTime nextAttemptAt,
            boolean idempotentReplay) {
    }
}
