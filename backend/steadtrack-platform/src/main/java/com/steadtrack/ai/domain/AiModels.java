// SPDX-License-Identifier: MIT
package com.steadtrack.ai.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * AI 自动化领域模型（STEADTRACK-31）。
 *
 * <p>使用不可变 record，JSONB 字段以 Map/List 表示；对外 DTO 见 {@link AiDtos}。</p>
 */
public final class AiModels {

    private AiModels() {
    }

    /** 固定阶段顺序：CODING → TESTING → ACCEPTANCE（RELEASE 仅保留用于兼容历史库表记录读取）。 */
    public enum Stage {
        CODING,
        TESTING,
        ACCEPTANCE,
        RELEASE;

        public static final List<Stage> ORDER = List.of(CODING, TESTING, ACCEPTANCE);

        public static Stage parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }

        public Stage next() {
            int idx = ORDER.indexOf(this);
            return idx >= 0 && idx + 1 < ORDER.size() ? ORDER.get(idx + 1) : null;
        }

        public String label() {
            return switch (this) {
                case CODING -> "AI 开发";
                case TESTING -> "AI 测试";
                case ACCEPTANCE -> "AI 验收";
                case RELEASE -> "AI 发布";
            };
        }
    }

    /** 任务状态。 */
    public enum JobStatus {
        PRECHECKING,
        QUEUED,
        RUNNING,
        WAITING_APPROVAL,
        WAITING_HUMAN,
        SUCCEEDED,
        FAILED,
        CANCELED;

        public static JobStatus parse(String raw) {
            return raw == null ? null : valueOf(raw);
        }

        /** 占用「同一工作项仅一个活动任务」唯一索引的状态。 */
        public boolean isActive() {
            return this == QUEUED || this == RUNNING || this == WAITING_APPROVAL;
        }

        public boolean isTerminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELED || this == WAITING_HUMAN;
        }

        /**
         * 是否允许人工指派 Agent 执行节点（对齐 STEADTRACK-44）。
         *
         * <p>排除处理中（RUNNING、WAITING_APPROVAL）与已完成（SUCCEEDED），
         * 覆盖 QUEUED、PRECHECKING、WAITING_HUMAN、FAILED、CANCELED 等待派发或需重跑状态。</p>
         */
        public boolean isAssignable() {
            return this != RUNNING && this != WAITING_APPROVAL && this != SUCCEEDED;
        }
    }

    public enum PrecheckResult {
        PASS,
        BLOCK
    }

    public enum CheckStatus {
        PASS,
        BLOCK
    }

    public enum ConfigSource {
        PROJECT_DEFAULT,
        ITEM_OVERRIDE
    }

    /** 项目配置方式：GLOBAL 继承全局 / CUSTOM 使用项目保存的整套自定义配置。 */
    public enum ProjectConfigMode {
        GLOBAL,
        CUSTOM;

        public static ProjectConfigMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }
    }

    /** 任务触发方式：MANUAL 手工触发/人工重试，SCHEDULED Cron 定时触发。 */
    public enum TriggerMode {
        MANUAL,
        SCHEDULED;

        public static TriggerMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return MANUAL;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return MANUAL;
            }
        }
    }

    public static final String DEFAULT_CRON_EXPRESSION = "0 0 2 * * *";
    public static final String DEFAULT_CRON_TIMEZONE = "Asia/Shanghai";
    public static final Stage DEFAULT_STAGE = Stage.CODING;
    public static final String DEFAULT_CHANGE_CATEGORY = "NEW_FEATURE_LOW_RISK";

    /** 执行器模式：远端 Agent 池 / 本地模拟执行器。 */
    public static final String EXECUTOR_MODE_REMOTE_AGENT = "REMOTE_AGENT";
    public static final String EXECUTOR_MODE_LOCAL_MOCK = "LOCAL_MOCK";

    /** 管理员可配置的运行时调度/执行参数；null 表示回退到环境变量默认值。 */
    public record RuntimeConfig(
            Integer leaseSeconds,
            Integer heartbeatIntervalSeconds,
            Integer executorHeartbeatTimeoutSeconds,
            Long pollIntervalMs,
            Integer maxGlobalConcurrency,
            Boolean scheduleEnabled,
            Long scheduleTickMs,
            Integer scheduleMaxSlotsPerProject,
            String executorMode) {

        /** 兼容 STEADTRACK-36/37 旧构造（未包含全局执行器模式）。 */
        public RuntimeConfig(Integer leaseSeconds, Integer heartbeatIntervalSeconds,
                Integer executorHeartbeatTimeoutSeconds, Long pollIntervalMs,
                Integer maxGlobalConcurrency, Boolean scheduleEnabled, Long scheduleTickMs,
                Integer scheduleMaxSlotsPerProject) {
            this(leaseSeconds, heartbeatIntervalSeconds, executorHeartbeatTimeoutSeconds,
                    pollIntervalMs, maxGlobalConcurrency, scheduleEnabled, scheduleTickMs,
                    scheduleMaxSlotsPerProject, null);
        }

        public static RuntimeConfig empty() {
            return new RuntimeConfig(null, null, null, null, null, null, null, null, null);
        }
    }

    /** 全局默认配置（单行）；初始值沿用现有 AI 默认值，Cron 默认关闭。 */
    public record GlobalConfig(
            long id,
            List<Stage> stages,
            boolean autoAdvance,
            boolean releaseRequireApproval,
            int maxConcurrency,
            int stageTimeoutSeconds,
            int maxRetries,
            PrecheckRules precheckRules,
            boolean cronEnabled,
            String cronExpression,
            Stage defaultStage,
            String defaultChangeCategory,
            long version,
            Long updatedBy,
            OffsetDateTime updatedAt,
            RuntimeConfig runtimeConfig) {

        public GlobalConfig(long id, List<Stage> stages, boolean autoAdvance,
                boolean releaseRequireApproval, int maxConcurrency, int stageTimeoutSeconds,
                int maxRetries, PrecheckRules precheckRules, boolean cronEnabled,
                String cronExpression, Stage defaultStage, String defaultChangeCategory,
                long version, Long updatedBy, OffsetDateTime updatedAt) {
            this(id, stages, autoAdvance, releaseRequireApproval, maxConcurrency,
                    stageTimeoutSeconds, maxRetries, precheckRules, cronEnabled, cronExpression,
                    defaultStage, defaultChangeCategory, version, updatedBy, updatedAt,
                    RuntimeConfig.empty());
        }

        public static GlobalConfig defaults() {
            return new GlobalConfig(1L, ProjectConfig.DEFAULT_STAGES, true, true, 1, 7200, 2,
                    PrecheckRules.defaults(), false, DEFAULT_CRON_EXPRESSION, DEFAULT_STAGE,
                    DEFAULT_CHANGE_CATEGORY, 0L, null, null, RuntimeConfig.empty());
        }
    }

    /** 需求级阶段覆盖三态。 */
    public enum StageOverride {
        INHERIT,
        ENABLED,
        DISABLED;

        public static StageOverride parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return INHERIT;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return INHERIT;
            }
        }
    }

    /** 预检规则（项目配置可维护）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrecheckRules(
            List<String> allowedTypes,
            BigDecimal estimateThresholdHours,
            int childThreshold,
            List<String> highRiskKeywords,
            List<String> allowedChangeCategories,
            String repositoryUrl,
            String gitlabProjectId,
            String previewUrlTemplate) {

        public static final List<String> DEFAULT_RISK_KEYWORDS = List.of(
                "认证", "鉴权", "权限", "登录", "密码", "支付", "计费", "扣费", "退款",
                "数据库迁移", "数据迁移", "schema 迁移", "核心架构", "架构调整", "安全漏洞",
                "数据删除", "删除数据", "不可逆", "跨项目接口", "跨项目调用");

        public static final List<String> DEFAULT_CHANGE_CATEGORIES = List.of(
                "ADD_FIELD", "PAGE_ADJUST", "NEW_FEATURE_LOW_RISK");

        public static PrecheckRules defaults() {
            return new PrecheckRules(
                    List.of("REQUIREMENT", "BUG"),
                    BigDecimal.valueOf(16),
                    5,
                    DEFAULT_RISK_KEYWORDS,
                    DEFAULT_CHANGE_CATEGORIES,
                    "",
                    "",
                    "");
        }

        /** 从 JSONB Map 宽容解析；缺失/类型非法字段回退默认值。 */
        public static PrecheckRules fromMap(Map<String, Object> raw) {
            PrecheckRules d = defaults();
            if (raw == null) {
                return d;
            }
            List<String> allowedTypes = stringList(raw.get("allowedTypes"), d.allowedTypes());
            List<String> keywords = stringList(raw.get("highRiskKeywords"), d.highRiskKeywords());
            List<String> categories =
                    stringList(raw.get("allowedChangeCategories"), d.allowedChangeCategories());
            BigDecimal threshold = decimal(raw.get("estimateThresholdHours"),
                    d.estimateThresholdHours());
            if (threshold.signum() < 0) {
                threshold = d.estimateThresholdHours();
            }
            int childThreshold = integer(raw.get("childThreshold"), d.childThreshold());
            if (childThreshold < 0) {
                childThreshold = d.childThreshold();
            }
            return new PrecheckRules(
                    allowedTypes,
                    threshold,
                    childThreshold,
                    keywords,
                    categories,
                    string(raw.get("repositoryUrl"), ""),
                    string(raw.get("gitlabProjectId"), ""),
                    string(raw.get("previewUrlTemplate"), ""));
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("allowedTypes", allowedTypes == null ? List.of() : allowedTypes);
            map.put("estimateThresholdHours", estimateThresholdHours);
            map.put("childThreshold", childThreshold);
            map.put("highRiskKeywords", highRiskKeywords == null ? List.of() : highRiskKeywords);
            map.put("allowedChangeCategories",
                    allowedChangeCategories == null ? List.of() : allowedChangeCategories);
            map.put("repositoryUrl", repositoryUrl == null ? "" : repositoryUrl);
            map.put("gitlabProjectId", gitlabProjectId == null ? "" : gitlabProjectId);
            map.put("previewUrlTemplate", previewUrlTemplate == null ? "" : previewUrlTemplate);
            return map;
        }

        public boolean mappingConfigured() {
            return notBlank(repositoryUrl) && notBlank(gitlabProjectId)
                    && notBlank(previewUrlTemplate);
        }

        private static boolean notBlank(String value) {
            return value != null && !value.isBlank();
        }

        private static String string(Object value, String fallback) {
            return value == null ? fallback : String.valueOf(value).trim();
        }

        private static List<String> stringList(Object value, List<String> fallback) {
            if (!(value instanceof List<?> list)) {
                return fallback;
            }
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                if (item != null) {
                    String text = String.valueOf(item).trim();
                    if (!text.isEmpty() && !result.contains(text)) {
                        result.add(text);
                    }
                }
            }
            return result;
        }

        private static BigDecimal decimal(Object value, BigDecimal fallback) {
            if (value == null) {
                return fallback;
            }
            try {
                return new BigDecimal(String.valueOf(value).trim());
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }

        private static int integer(Object value, int fallback) {
            if (value == null) {
                return fallback;
            }
            try {
                return new BigDecimal(String.valueOf(value).trim()).intValue();
            } catch (NumberFormatException ex) {
                return fallback;
            }
        }
    }

    /**
     * 项目级 AI 配置。
     *
     * <p>无记录时项目默认继承全局（enabled=false）。行内始终保留项目保存的自定义字段；
     * 当 {@code configMode=GLOBAL} 时这些字段不参与生效计算，仅用于切回 CUSTOM 时恢复。</p>
     */
    public record ProjectConfig(
            long projectId,
            boolean enabled,
            List<Stage> stages,
            boolean autoAdvance,
            boolean releaseRequireApproval,
            int maxConcurrency,
            int stageTimeoutSeconds,
            int maxRetries,
            PrecheckRules precheckRules,
            long version,
            Long updatedBy,
            OffsetDateTime updatedAt,
            ProjectConfigMode configMode,
            boolean cronEnabled,
            String cronExpression,
            Stage defaultStage,
            String defaultChangeCategory) {

        public static final List<Stage> DEFAULT_STAGES = List.of(
                Stage.CODING, Stage.TESTING, Stage.ACCEPTANCE);

        public static ProjectConfig defaults(long projectId) {
            return new ProjectConfig(projectId, false, DEFAULT_STAGES, true, true, 1, 7200, 2,
                    PrecheckRules.defaults(), 0L, null, null, ProjectConfigMode.GLOBAL, false,
                    DEFAULT_CRON_EXPRESSION, DEFAULT_STAGE, DEFAULT_CHANGE_CATEGORY);
        }

        /** 兼容旧构造（默认 CUSTOM + 默认 Cron/阶段/类别），供已有单测与历史调用使用。 */
        public ProjectConfig(long projectId, boolean enabled, List<Stage> stages,
                boolean autoAdvance, boolean releaseRequireApproval, int maxConcurrency,
                int stageTimeoutSeconds, int maxRetries, PrecheckRules precheckRules, long version,
                Long updatedBy, OffsetDateTime updatedAt) {
            this(projectId, enabled, stages, autoAdvance, releaseRequireApproval, maxConcurrency,
                    stageTimeoutSeconds, maxRetries, precheckRules, version, updatedBy, updatedAt,
                    ProjectConfigMode.CUSTOM, false, DEFAULT_CRON_EXPRESSION, DEFAULT_STAGE,
                    DEFAULT_CHANGE_CATEGORY);
        }

        /** 带配置方式与自定义默认值，但启用/阶段等仍使用传入值。 */
        public ProjectConfig withConfigMode(ProjectConfigMode mode) {
            return new ProjectConfig(projectId, enabled, stages, autoAdvance,
                    releaseRequireApproval, maxConcurrency, stageTimeoutSeconds, maxRetries,
                    precheckRules, version, updatedBy, updatedAt, mode, cronEnabled, cronExpression,
                    defaultStage, defaultChangeCategory);
        }
    }

    /** 需求级覆盖；enabled/stages 为 null 表示继承项目。 */
    public record ItemOverride(
            long itemId,
            long projectId,
            Boolean enabled,
            Map<String, StageOverride> stages,
            String reason,
            long version,
            Long updatedBy,
            OffsetDateTime updatedAt,
            boolean bugSafeConfirmed) {

        public ItemOverride(long itemId, long projectId, Boolean enabled,
                Map<String, StageOverride> stages, String reason, long version, Long updatedBy,
                OffsetDateTime updatedAt) {
            this(itemId, projectId, enabled, stages, reason, version, updatedBy, updatedAt, false);
        }

        public boolean hasAnyOverride() {
            if (Boolean.TRUE.equals(enabled) || Boolean.FALSE.equals(enabled)) {
                return true;
            }
            if (bugSafeConfirmed) {
                return true;
            }
            return stages != null && stages.values().stream()
                    .anyMatch(value -> value != null && value != StageOverride.INHERIT);
        }
    }

    /**
     * 生效配置 = 项目生效配置 + 需求级覆盖。
     *
     * <p>{@code enabled} 是最终生效值（项目总开关关闭时恒为 false）；来源保留是否有需求级覆盖。
     * 项目生效配置在 GLOBAL 模式下取全局配置 + 项目仓库映射，在 CUSTOM 模式下取项目保存的整套配置。</p>
     */
    public record EffectiveConfig(
            long projectId,
            boolean enabled,
            boolean projectEnabled,
            Boolean itemEnabledOverride,
            boolean itemOverridden,
            List<Stage> stages,
            ConfigSource source,
            Map<String, StageOverride> itemStageOverrides,
            boolean autoAdvance,
            boolean releaseRequireApproval,
            int maxConcurrency,
            int stageTimeoutSeconds,
            int maxRetries,
            PrecheckRules precheckRules,
            ProjectConfig projectConfig,
            ItemOverride itemOverride,
            ProjectConfigMode configMode,
            boolean cronEnabled,
            String cronExpression,
            Stage defaultStage,
            String defaultChangeCategory) {

        /** 兼容旧构造（16 参）：配置方式/定时字段从项目配置推导。 */
        public EffectiveConfig(long projectId, boolean enabled, boolean projectEnabled,
                Boolean itemEnabledOverride, boolean itemOverridden, List<Stage> stages,
                ConfigSource source, Map<String, StageOverride> itemStageOverrides,
                boolean autoAdvance, boolean releaseRequireApproval, int maxConcurrency,
                int stageTimeoutSeconds, int maxRetries, PrecheckRules precheckRules,
                ProjectConfig projectConfig, ItemOverride itemOverride) {
            this(projectId, enabled, projectEnabled, itemEnabledOverride, itemOverridden, stages,
                    source, itemStageOverrides, autoAdvance, releaseRequireApproval, maxConcurrency,
                    stageTimeoutSeconds, maxRetries, precheckRules, projectConfig, itemOverride,
                    projectConfig == null ? ProjectConfigMode.CUSTOM : projectConfig.configMode(),
                    projectConfig != null && projectConfig.cronEnabled(),
                    projectConfig == null || projectConfig.cronExpression() == null
                            ? DEFAULT_CRON_EXPRESSION : projectConfig.cronExpression(),
                    projectConfig == null || projectConfig.defaultStage() == null
                            ? DEFAULT_STAGE : projectConfig.defaultStage(),
                    projectConfig == null || projectConfig.defaultChangeCategory() == null
                            ? DEFAULT_CHANGE_CATEGORY : projectConfig.defaultChangeCategory());
        }

        public boolean stageEnabled(Stage stage) {
            return stages != null && stages.contains(stage);
        }
    }

    /** 单条预检结果。 */
    public record PrecheckCheck(
            String ruleKey,
            CheckStatus status,
            String message,
            Map<String, Object> evidence) {

        public static PrecheckCheck pass(String ruleKey, String message, Map<String, Object> evidence) {
            return new PrecheckCheck(ruleKey, CheckStatus.PASS, message,
                    evidence == null ? Map.of() : evidence);
        }

        public static PrecheckCheck block(String ruleKey, String message, Map<String, Object> evidence) {
            return new PrecheckCheck(ruleKey, CheckStatus.BLOCK, message,
                    evidence == null ? Map.of() : evidence);
        }
    }

    /** 一次预检的完整结果（含落库记录 ID）。 */
    public record PrecheckOutcome(
            Long id,
            PrecheckResult result,
            List<PrecheckCheck> checks,
            String ruleVersion,
            Map<String, Object> inputSnapshot,
            String stage,
            String changeCategory,
            Boolean bugSafeConfirmed,
            OffsetDateTime createdAt) {

        public List<PrecheckCheck> blocks() {
            return checks == null ? List.of() : checks.stream()
                    .filter(c -> c.status() == CheckStatus.BLOCK)
                    .toList();
        }
    }

    /** 任务。 */
    /** 任务目标执行节点硬绑定来源。 */
    public enum TargetNodePinSource {
        MANUAL_START,
        MANUAL_ASSIGN,
        MANUAL_TRANSFER,
        LEGACY_IMPLICIT;

        public static TargetNodePinSource parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }

        /** 是否为人工显式创建的硬绑定（可跨重试/审批恢复短暂保留）。 */
        public boolean isExplicitManual() {
            return this == MANUAL_START || this == MANUAL_ASSIGN || this == MANUAL_TRANSFER;
        }
    }

    /** 任务目标执行节点硬绑定元数据。 */
    public record TargetNodePin(
            String nodeName,
            TargetNodePinSource source,
            Long pinnedBy,
            OffsetDateTime pinnedAt,
            OffsetDateTime expiresAt,
            String reason) {

        public static TargetNodePin none() {
            return new TargetNodePin(null, null, null, null, null, null);
        }

        public static TargetNodePin manual(String nodeName, TargetNodePinSource source,
                Long pinnedBy, OffsetDateTime pinnedAt, OffsetDateTime expiresAt, String reason) {
            if (nodeName == null || nodeName.isBlank()) {
                return none();
            }
            if (source == null || !source.isExplicitManual()) {
                throw new IllegalArgumentException("显式人工绑定来源非法：" + source);
            }
            String trimmedReason = reason == null || reason.isBlank() ? null : reason.trim();
            return new TargetNodePin(nodeName.trim(), source, pinnedBy, pinnedAt, expiresAt,
                    trimmedReason);
        }

        public boolean isPresent() {
            return nodeName != null && !nodeName.isBlank();
        }

        public boolean isExplicitManual() {
            return isPresent() && source != null && source.isExplicitManual();
        }

        public boolean isExpired(OffsetDateTime now) {
            return expiresAt != null && now != null && !expiresAt.isAfter(now);
        }

        public String sourceName() {
            return source == null ? null : source.name();
        }
    }

    public record Job(
            long id,
            long projectId,
            long itemId,
            Stage stage,
            JobStatus status,
            int attempt,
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
            long createdBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            TriggerMode triggerMode,
            ProjectConfigMode configSource,
            boolean scheduledStart,
            String targetNodeName,
            Long mergeSetId,
            String targetNodePinSource,
            Long targetNodePinBy,
            OffsetDateTime targetNodePinAt,
            OffsetDateTime targetNodePinExpiresAt,
            String targetNodePinReason,
            String targetAgent,
            String thinkingLevel,
            String terminalKind,
            String terminalRequestHash,
            OffsetDateTime terminalAt,
            String retryAffinityNode,
            int retryAffinityCount,
            String assignedNodeName,
            OffsetDateTime assignedAt) {

        /** 兼容 V35 之前构造（未带 regent 协议扩展字段）。 */
        public Job(long id, long projectId, long itemId, Stage stage, JobStatus status, int attempt,
                String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
                String errorCode, String errorMessage, String leaseOwner,
                OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, long createdBy,
                OffsetDateTime createdAt, OffsetDateTime updatedAt, TriggerMode triggerMode,
                ProjectConfigMode configSource, boolean scheduledStart, String targetNodeName,
                Long mergeSetId, String targetNodePinSource, Long targetNodePinBy,
                OffsetDateTime targetNodePinAt, OffsetDateTime targetNodePinExpiresAt,
                String targetNodePinReason) {
            this(id, projectId, itemId, stage, status, attempt, idempotencyKey, payload, result,
                    errorCode, errorMessage, leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt,
                    cancelRequested, cancellationReason, startedAt, finishedAt, createdBy, createdAt,
                    updatedAt, triggerMode, configSource, scheduledStart, targetNodeName, mergeSetId,
                    targetNodePinSource, targetNodePinBy, targetNodePinAt, targetNodePinExpiresAt,
                    targetNodePinReason, null, null, null, null, null, null, 0, null, null);
        }

        /** 兼容 V27 之前构造（未带绑定元数据）。 */
        public Job(long id, long projectId, long itemId, Stage stage, JobStatus status, int attempt,
                String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
                String errorCode, String errorMessage, String leaseOwner,
                OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, long createdBy,
                OffsetDateTime createdAt, OffsetDateTime updatedAt, TriggerMode triggerMode,
                ProjectConfigMode configSource, boolean scheduledStart, String targetNodeName,
                Long mergeSetId) {
            this(id, projectId, itemId, stage, status, attempt, idempotencyKey, payload, result,
                    errorCode, errorMessage, leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt,
                    cancelRequested, cancellationReason, startedAt, finishedAt, createdBy, createdAt,
                    updatedAt, triggerMode, configSource, scheduledStart, targetNodeName, mergeSetId,
                    null, null, null, null, null);
        }

        /** 兼容 STEADTRACK-42 之前构造（未指定节点）。 */
        public Job(long id, long projectId, long itemId, Stage stage, JobStatus status, int attempt,
                String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
                String errorCode, String errorMessage, String leaseOwner,
                OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, long createdBy,
                OffsetDateTime createdAt, OffsetDateTime updatedAt, TriggerMode triggerMode,
                ProjectConfigMode configSource, boolean scheduledStart, String targetNodeName) {
            this(id, projectId, itemId, stage, status, attempt, idempotencyKey, payload, result,
                    errorCode, errorMessage, leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt,
                    cancelRequested, cancellationReason, startedAt, finishedAt, createdBy, createdAt,
                    updatedAt, triggerMode, configSource, scheduledStart, targetNodeName, null);
        }

        /** 兼容旧构造（未指定合并集）。 */
        public Job(long id, long projectId, long itemId, Stage stage, JobStatus status, int attempt,
                String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
                String errorCode, String errorMessage, String leaseOwner,
                OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, long createdBy,
                OffsetDateTime createdAt, OffsetDateTime updatedAt, TriggerMode triggerMode,
                ProjectConfigMode configSource, boolean scheduledStart) {
            this(id, projectId, itemId, stage, status, attempt, idempotencyKey, payload, result,
                    errorCode, errorMessage, leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt,
                    cancelRequested, cancellationReason, startedAt, finishedAt, createdBy, createdAt,
                    updatedAt, triggerMode, configSource, scheduledStart, null, null);
        }

        /** 兼容旧构造（历史手工任务）。 */
        public Job(long id, long projectId, long itemId, Stage stage, JobStatus status, int attempt,
                String idempotencyKey, Map<String, Object> payload, Map<String, Object> result,
                String errorCode, String errorMessage, String leaseOwner,
                OffsetDateTime leaseExpiresAt, OffsetDateTime heartbeatAt,
                OffsetDateTime nextAttemptAt, boolean cancelRequested, String cancellationReason,
                OffsetDateTime startedAt, OffsetDateTime finishedAt, long createdBy,
                OffsetDateTime createdAt, OffsetDateTime updatedAt) {
            this(id, projectId, itemId, stage, status, attempt, idempotencyKey, payload, result,
                    errorCode, errorMessage, leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt,
                    cancelRequested, cancellationReason, startedAt, finishedAt, createdBy, createdAt,
                    updatedAt, TriggerMode.MANUAL, null, false, null, null);
        }

        public Map<String, Object> payload() {
            return payload == null ? Map.of() : payload;
        }

        /** 返回替换 payload 后的副本，用于事务内更新 JSONB 载荷后同步内存视图。 */
        public Job withPayload(Map<String, Object> newPayload) {
            return new Job(id, projectId, itemId, stage, status, attempt, idempotencyKey,
                    newPayload, result, errorCode, errorMessage, leaseOwner, leaseExpiresAt,
                    heartbeatAt, nextAttemptAt, cancelRequested, cancellationReason, startedAt,
                    finishedAt, createdBy, createdAt, updatedAt, triggerMode, configSource,
                    scheduledStart, targetNodeName, mergeSetId, targetNodePinSource,
                    targetNodePinBy, targetNodePinAt, targetNodePinExpiresAt, targetNodePinReason,
                    targetAgent, thinkingLevel, terminalKind, terminalRequestHash, terminalAt,
                    retryAffinityNode, retryAffinityCount, assignedNodeName, assignedAt);
        }

        /** 返回替换 merge_set_id 后的副本。 */
        public Job withMergeSetId(Long newMergeSetId) {
            return new Job(id, projectId, itemId, stage, status, attempt, idempotencyKey,
                    payload, result, errorCode, errorMessage, leaseOwner, leaseExpiresAt,
                    heartbeatAt, nextAttemptAt, cancelRequested, cancellationReason, startedAt,
                    finishedAt, createdBy, createdAt, updatedAt, triggerMode, configSource,
                    scheduledStart, targetNodeName, newMergeSetId, targetNodePinSource,
                    targetNodePinBy, targetNodePinAt, targetNodePinExpiresAt, targetNodePinReason,
                    targetAgent, thinkingLevel, terminalKind, terminalRequestHash, terminalAt,
                    retryAffinityNode, retryAffinityCount, assignedNodeName, assignedAt);
        }

        /** 构造当前任务对应的硬绑定元数据对象。 */
        public TargetNodePin toTargetNodePin() {
            if (targetNodeName == null || targetNodeName.isBlank()) {
                return TargetNodePin.none();
            }
            return new TargetNodePin(targetNodeName.trim(),
                    TargetNodePinSource.parse(targetNodePinSource),
                    targetNodePinBy, targetNodePinAt, targetNodePinExpiresAt,
                    targetNodePinReason);
        }

        /** 当前任务是否带有人工显式创建的硬绑定。 */
        public boolean hasExplicitManualPin() {
            return toTargetNodePin().isExplicitManual();
        }

        public Map<String, Object> result() {
            return result == null ? Map.of() : result;
        }

        public String payloadString(String key) {
            Object value = payload().get(key);
            return value == null ? null : String.valueOf(value);
        }

        public boolean autoRetryable() {
            Object value = payload().get("autoRetryCount");
            return !(value instanceof Number n) || n.intValue() >= 0;
        }

        public int autoRetryCount() {
            Object value = payload().get("autoRetryCount");
            if (value instanceof Number n) {
                return n.intValue();
            }
            if (value != null) {
                try {
                    return Integer.parseInt(String.valueOf(value));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
            return 0;
        }
    }

    /** 任务/配置审计事件（只追加）。 */
    public record JobEvent(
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

        /** 兼容 V35 之前构造（无事件来源/执行器 seq）。 */
        public JobEvent(long id, Long jobId, Long projectId, int seq, String eventType,
                String message, Map<String, Object> data, OffsetDateTime createdAt) {
            this(id, jobId, projectId, seq, eventType, message, data, createdAt, "PLATFORM", null);
        }
    }

    /** 执行器节点（不包含 token_hash）；status 为心跳上报状态，manualOverride 为管理员强制覆盖。 */
    public record ExecutorNode(
            long id,
            String name,
            String status,
            Map<String, Object> capabilities,
            OffsetDateTime lastHeartbeatAt,
            int activeJobs,
            boolean online,
            String manualOverride,
            Long manualOverrideBy,
            OffsetDateTime manualOverrideAt,
            String manualOverrideReason,
            int maxConcurrency,
            String scheduleWindow,
            String scheduleTimezone,
            boolean nightAutoAdvance,
            boolean drainMode,
            Map<String, Object> runtimeConfig,
            long configVersion,
            Long appliedConfigVersion,
            Map<String, Object> appliedConfig,
            boolean allowReleaseRuns,
            String apiProtocol,
            String agentClass,
            OffsetDateTime lastClaimAt) {

        /** 兼容 V34 之前构造（无方言/分类/最近领取时间）。 */
        public ExecutorNode(long id, String name, String status,
                Map<String, Object> capabilities, OffsetDateTime lastHeartbeatAt, int activeJobs,
                boolean online, String manualOverride, Long manualOverrideBy,
                OffsetDateTime manualOverrideAt, String manualOverrideReason,
                int maxConcurrency, String scheduleWindow, String scheduleTimezone,
                boolean nightAutoAdvance, boolean drainMode, Map<String, Object> runtimeConfig,
                long configVersion, Long appliedConfigVersion, Map<String, Object> appliedConfig,
                boolean allowReleaseRuns) {
            this(id, name, status, capabilities, lastHeartbeatAt, activeJobs, online,
                    manualOverride, manualOverrideBy, manualOverrideAt, manualOverrideReason,
                    maxConcurrency, scheduleWindow, scheduleTimezone, nightAutoAdvance, drainMode,
                    runtimeConfig, configVersion, appliedConfigVersion, appliedConfig,
                    allowReleaseRuns, "LEGACY", null, null);
        }

        /** 兼容联合迭代发布引入 allowReleaseRuns 之前的 20 参构造。 */
        public ExecutorNode(long id, String name, String status,
                Map<String, Object> capabilities, OffsetDateTime lastHeartbeatAt, int activeJobs,
                boolean online, String manualOverride, Long manualOverrideBy,
                OffsetDateTime manualOverrideAt, String manualOverrideReason,
                int maxConcurrency, String scheduleWindow, String scheduleTimezone,
                boolean nightAutoAdvance, boolean drainMode, Map<String, Object> runtimeConfig,
                long configVersion, Long appliedConfigVersion, Map<String, Object> appliedConfig) {
            this(id, name, status, capabilities, lastHeartbeatAt, activeJobs, online,
                    manualOverride, manualOverrideBy, manualOverrideAt, manualOverrideReason,
                    maxConcurrency, scheduleWindow, scheduleTimezone, nightAutoAdvance, drainMode,
                    runtimeConfig, configVersion, appliedConfigVersion, appliedConfig, true,
                    "LEGACY", null, null);
        }

        /** 兼容 STEADTRACK-51 之前构造（含手动覆盖字段，平台化策略使用默认值）。 */
        public ExecutorNode(long id, String name, String status,
                Map<String, Object> capabilities, OffsetDateTime lastHeartbeatAt, int activeJobs,
                boolean online, String manualOverride, Long manualOverrideBy,
                OffsetDateTime manualOverrideAt, String manualOverrideReason) {
            this(id, name, status, capabilities, lastHeartbeatAt, activeJobs, online,
                    manualOverride, manualOverrideBy, manualOverrideAt, manualOverrideReason,
                    1, null, "Asia/Shanghai", false, false, Map.of(), 1L, null, Map.of(), true,
                    "LEGACY", null, null);
        }

        public ExecutorNode(long id, String name, String status,
                Map<String, Object> capabilities, OffsetDateTime lastHeartbeatAt, int activeJobs,
                boolean online) {
            this(id, name, status, capabilities, lastHeartbeatAt, activeJobs, online, null, null,
                    null, null);
        }
    }

    /** 心跳解析后的单 agent 白名单能力（仅含允许字段，未知键丢弃）。 */
    public record AgentCapability(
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
            Map<String, Object> raw) {
    }

    /** 节点上报的 agent 能力注册表条目（regen 平台对接 T-10，白名单解析后落库）。 */
    public record ExecutorNodeAgent(
            long id,
            long nodeId,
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
            String status,
            OffsetDateTime lastSeenAt,
            Map<String, Object> raw) {
    }

    /** 执行器节点自助接入码（STEADTRACK-40）：仅存 SHA-256 哈希，不包含明文。 */
    public record ExecutorEnrollCode(
            long id,
            String codePrefix,
            String defaultNodeName,
            String status,
            int maxUses,
            int usedCount,
            OffsetDateTime expiresAt,
            Long createdBy,
            Long usedByNodeId,
            String usedByNodeName,
            OffsetDateTime usedAt,
            OffsetDateTime createdAt) {
    }

    /**
     * 项目工作区配置（STEADTRACK-38）：代码目录、GitLab 仓库映射、默认基础分支与预览地址模板。
     *
     * <p>无记录时由服务层按项目默认值拼装响应，version=0。</p>
     */
    public record ProjectWorkspace(
            long id,
            long projectId,
            String name,
            String workspacePath,
            String repositoryUrl,
            String gitlabProjectId,
            String defaultBranch,
            String previewUrlTemplate,
            long version,
            Long updatedBy,
            OffsetDateTime updatedAt) {

        public static ProjectWorkspace defaults(long projectId, String fallbackName) {
            return new ProjectWorkspace(0L, projectId, fallbackName == null ? "" : fallbackName,
                    "", "", "", "", "", 0L, null, null);
        }
    }

    /** 默认高风险标记（跨项目联通/依赖）。 */
    public static final List<String> CROSS_PROJECT_MARKERS = List.of(
            "跨项目", "跨系统", "跨服务", "关联项目", "依赖项目", "其他项目", "项目间接口",
            "项目间调用", "cross-project", "cross project", "cross-system", "cross system");

    /** 大型需求描述标记。 */
    public static final List<String> EPIC_MARKERS = List.of(
            "大型需求", "史诗", "epic", "large requirement", "[epic]");

    /** 验收标准标记。 */
    public static final List<String> ACCEPTANCE_MARKERS = List.of(
            "验收标准", "验收条件", "acceptance criteria", "预期结果", "期望结果", "验收步骤");

    /** 允许的改动类别（固定枚举）。 */
    public static final Set<String> KNOWN_CHANGE_CATEGORIES = new LinkedHashSet<>(
            List.of("ADD_FIELD", "PAGE_ADJUST", "NEW_FEATURE_LOW_RISK"));

    /** 合并去重并保持顺序。 */
    public static Set<String> normalizedStages(List<Stage> stages) {
        Set<String> set = new LinkedHashSet<>();
        if (stages != null) {
            for (Stage stage : stages) {
                if (stage != null) {
                    set.add(stage.name());
                }
            }
        }
        return set;
    }
}
