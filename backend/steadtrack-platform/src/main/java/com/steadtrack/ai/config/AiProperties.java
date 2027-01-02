// SPDX-License-Identifier: MIT
package com.steadtrack.ai.config;

import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 自动化配置（STEADTRACK-31）。
 *
 * <p>功能总开关默认关闭（{@code STEADTRACK_AI_ENABLED=false}），关闭时所有 AI 业务接口返回
 * 7001。执行器默认 {@code REMOTE_AGENT}；本地/测试可使用 {@code LOCAL_MOCK}。</p>
 */
@Component
@ConfigurationProperties(prefix = "steadtrack.ai")
public class AiProperties {

    /** 功能总开关，默认 false。 */
    private boolean enabled = false;

    /** 调度轮询间隔毫秒。 */
    private long pollIntervalMs = 2000;

    /** 租约时长秒，默认 60。 */
    private int leaseSeconds = 60;

    /** 续租间隔秒，默认 15。 */
    private int heartbeatIntervalSeconds = 15;

    /** 执行器心跳超时秒；超过后视为离线。 */
    private int executorHeartbeatTimeoutSeconds = 45;

    /** 自动重试指数退避基数秒（第 n 次重试等待 base * 2^(n-1)）。 */
    private int retryBackoffSeconds = 30;

    /** 自动重试退避表（秒，逗号分隔）；配置后优先于指数退避基数，越界取末值。 */
    private String retryBackoffScheduleSeconds = "30,120,600";

    /** 任务/事件历史保留天数，默认 180。 */
    private int retentionDays = 180;

    /** 配置审计保留天数，默认 365（不少于 1 年）。 */
    private int configAuditRetentionDays = 365;

    /** 全局最大并发运行任务数（项目内并发仍受项目配置约束）。 */
    private int maxGlobalConcurrency = 10;

    /** Cron 定时调度开关（总开关关闭时同样不运行）。 */
    private boolean scheduleEnabled = true;

    /** Cron 调度轮询间隔毫秒。 */
    private long scheduleTickMs = 1000;

    /** 单个项目单次扫描窗口最多处理的 Cron 槽位数，防止异常表达式/长时间停顿拖垮实例。 */
    private int scheduleMaxSlotsPerProject = 10;

    /**
     * 单条任务链允许的最大自动交接续接次数（HANDOFF.md 续接任务数），默认 5。
     * 小于等于 0 表示不允许自动续接（首次交接即转等待人工）。
     */
    private int handoffMaxCount = 5;

    /** 执行器相关配置。 */
    private Executor executor = new Executor();

    /** 节点硬绑定生命周期配置。 */
    private Pin pin = new Pin();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getPollIntervalMs() {
        return pollIntervalMs;
    }

    public void setPollIntervalMs(long pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    public int getLeaseSeconds() {
        return leaseSeconds;
    }

    public void setLeaseSeconds(int leaseSeconds) {
        this.leaseSeconds = leaseSeconds;
    }

    public int getHeartbeatIntervalSeconds() {
        return heartbeatIntervalSeconds;
    }

    public void setHeartbeatIntervalSeconds(int heartbeatIntervalSeconds) {
        this.heartbeatIntervalSeconds = heartbeatIntervalSeconds;
    }

    public int getExecutorHeartbeatTimeoutSeconds() {
        return executorHeartbeatTimeoutSeconds;
    }

    public void setExecutorHeartbeatTimeoutSeconds(int executorHeartbeatTimeoutSeconds) {
        this.executorHeartbeatTimeoutSeconds = executorHeartbeatTimeoutSeconds;
    }

    public int getRetryBackoffSeconds() {
        return retryBackoffSeconds;
    }

    public void setRetryBackoffSeconds(int retryBackoffSeconds) {
        this.retryBackoffSeconds = retryBackoffSeconds;
    }

    public String getRetryBackoffScheduleSeconds() {
        return retryBackoffScheduleSeconds;
    }

    public void setRetryBackoffScheduleSeconds(String retryBackoffScheduleSeconds) {
        this.retryBackoffScheduleSeconds = retryBackoffScheduleSeconds;
    }

    /**
     * 解析退避表（秒）；未配置或非法时回退到 {@code retryBackoffSeconds * 2^n}。
     */
    public java.util.List<Long> retryBackoffSchedule() {
        String raw = retryBackoffScheduleSeconds == null ? "" : retryBackoffScheduleSeconds.trim();
        if (!raw.isEmpty()) {
            java.util.List<Long> list = new java.util.ArrayList<>();
            for (String part : raw.split("[,;\\s]+")) {
                if (part.isBlank()) {
                    continue;
                }
                try {
                    long value = Long.parseLong(part.trim());
                    if (value >= 0) {
                        list.add(value);
                    }
                } catch (NumberFormatException ignored) {
                    // 忽略非法片段，全部非法时回退指数退避
                }
            }
            if (!list.isEmpty()) {
                return java.util.List.copyOf(list);
            }
        }
        java.util.List<Long> fallback = new java.util.ArrayList<>();
        long base = Math.max(0, retryBackoffSeconds);
        for (int n = 0; n < 6; n++) {
            fallback.add(Math.min(86400L, base * (1L << n)));
        }
        return java.util.List.copyOf(fallback);
    }

    public int getRetentionDays() {
        return retentionDays;
    }

    public void setRetentionDays(int retentionDays) {
        this.retentionDays = retentionDays;
    }

    public int getConfigAuditRetentionDays() {
        return configAuditRetentionDays;
    }

    public void setConfigAuditRetentionDays(int configAuditRetentionDays) {
        this.configAuditRetentionDays = configAuditRetentionDays;
    }

    public int getMaxGlobalConcurrency() {
        return maxGlobalConcurrency;
    }

    public void setMaxGlobalConcurrency(int maxGlobalConcurrency) {
        this.maxGlobalConcurrency = maxGlobalConcurrency;
    }

    public boolean isScheduleEnabled() {
        return scheduleEnabled;
    }

    public void setScheduleEnabled(boolean scheduleEnabled) {
        this.scheduleEnabled = scheduleEnabled;
    }

    public long getScheduleTickMs() {
        return scheduleTickMs;
    }

    public void setScheduleTickMs(long scheduleTickMs) {
        this.scheduleTickMs = scheduleTickMs;
    }

    public int getScheduleMaxSlotsPerProject() {
        return scheduleMaxSlotsPerProject;
    }

    public void setScheduleMaxSlotsPerProject(int scheduleMaxSlotsPerProject) {
        this.scheduleMaxSlotsPerProject = scheduleMaxSlotsPerProject;
    }

    public int getHandoffMaxCount() {
        return handoffMaxCount;
    }

    public void setHandoffMaxCount(int handoffMaxCount) {
        this.handoffMaxCount = handoffMaxCount;
    }

    public Executor getExecutor() {
        return executor;
    }

    public void setExecutor(Executor executor) {
        this.executor = executor;
    }

    public Pin getPin() {
        return pin;
    }

    public void setPin(Pin pin) {
        this.pin = pin == null ? new Pin() : pin;
    }

    /** 是否使用内置本地模拟执行器（仅用于本地/测试；不执行真实命令）。 */
    public boolean isLocalMock() {
        return "LOCAL_MOCK".equalsIgnoreCase(executor.getMode());
    }

    /** 执行器模式。 */
    public static class Executor {

        /** REMOTE_AGENT（默认）或 LOCAL_MOCK。 */
        private String mode = "REMOTE_AGENT";

        /** 可选 Service Token 引导：非空时启动阶段哈希入库并注册节点（不记录明文日志）。 */
        private String token = "";

        /** 引导节点名。 */
        private String nodeName = "default";

        /**
         * 多节点引导配置：逗号/分号/换行分隔的 {@code name=token} 列表（STEADTRACK-35）。
         * 与旧 {@code token + node-name} 可同时存在，nodes 条目优先；解析规则见
         * {@link AiExecutorNodeConfig}。
         */
        private String nodes = "";

        /** 本地 mock 阶段模拟耗时毫秒。 */
        private long mockDelayMs = 0;

        /** 本地 mock 未收到 previewUrlTemplate 时使用的回退模板（由配置注入）。 */
        private String mockPreviewUrlTemplate = "";

        /** REGENT 方言总开关（默认 true；关闭后 REGENT 节点全部按 401 拒绝，用于回滚）。 */
        private boolean regentProtocolEnabled = true;

        /** 节点池上限（未删除节点总数），默认 64。 */
        private int maxNodes = 64;

        /** 单节点 claim 最小间隔毫秒，默认 1000。 */
        private long claimMinIntervalMs = 1000;

        /** Idempotency-Key 去重窗口小时数，默认 24。 */
        private int idempotencyTtlHours = 24;

        /** token 轮换后旧 token 宽限秒数，默认 300。 */
        private int tokenGraceSeconds = 300;

        /** 单批事件条数上限，默认 100。 */
        private int eventMaxBatch = 100;

        /** 单条事件字符上限，默认 4000。 */
        private int eventMaxChars = 4000;

        /** 终态 summary 截断上限，默认 16000。 */
        private int summaryMax = 16000;

        /** 终态 logTail 截断上限，默认 8000。 */
        private int logTailMax = 8000;

        /** 终态 errorMessage 截断上限，默认 4000。 */
        private int errmsgMax = 4000;

        /** prompt 大小上限字节，默认 65536。 */
        private int promptMaxBytes = 65536;

        /** payload.inputs / result 大小上限字节，默认 262144。 */
        private int payloadMaxBytes = 262144;

        public String getMode() {
            return mode == null ? "REMOTE_AGENT" : mode.trim().toUpperCase(Locale.ROOT);
        }

        public void setMode(String mode) {
            this.mode = mode;
        }

        public String getToken() {
            return token;
        }

        public void setToken(String token) {
            this.token = token;
        }

        public String getNodeName() {
            return nodeName == null || nodeName.isBlank() ? "default" : nodeName.trim();
        }

        public void setNodeName(String nodeName) {
            this.nodeName = nodeName;
        }

        public String getNodes() {
            return nodes;
        }

        public void setNodes(String nodes) {
            this.nodes = nodes;
        }

        public long getMockDelayMs() {
            return mockDelayMs;
        }

        public void setMockDelayMs(long mockDelayMs) {
            this.mockDelayMs = mockDelayMs;
        }

        public String getMockPreviewUrlTemplate() {
            return mockPreviewUrlTemplate;
        }

        public void setMockPreviewUrlTemplate(String mockPreviewUrlTemplate) {
            this.mockPreviewUrlTemplate = mockPreviewUrlTemplate;
        }

        public boolean isRegentProtocolEnabled() {
            return regentProtocolEnabled;
        }

        public void setRegentProtocolEnabled(boolean regentProtocolEnabled) {
            this.regentProtocolEnabled = regentProtocolEnabled;
        }

        public int getMaxNodes() {
            return maxNodes;
        }

        public void setMaxNodes(int maxNodes) {
            this.maxNodes = maxNodes;
        }

        public long getClaimMinIntervalMs() {
            return claimMinIntervalMs;
        }

        public void setClaimMinIntervalMs(long claimMinIntervalMs) {
            this.claimMinIntervalMs = claimMinIntervalMs;
        }

        public int getIdempotencyTtlHours() {
            return idempotencyTtlHours;
        }

        public void setIdempotencyTtlHours(int idempotencyTtlHours) {
            this.idempotencyTtlHours = idempotencyTtlHours;
        }

        public int getTokenGraceSeconds() {
            return tokenGraceSeconds;
        }

        public void setTokenGraceSeconds(int tokenGraceSeconds) {
            this.tokenGraceSeconds = tokenGraceSeconds;
        }

        public int getEventMaxBatch() {
            return eventMaxBatch;
        }

        public void setEventMaxBatch(int eventMaxBatch) {
            this.eventMaxBatch = eventMaxBatch;
        }

        public int getEventMaxChars() {
            return eventMaxChars;
        }

        public void setEventMaxChars(int eventMaxChars) {
            this.eventMaxChars = eventMaxChars;
        }

        public int getSummaryMax() {
            return summaryMax;
        }

        public void setSummaryMax(int summaryMax) {
            this.summaryMax = summaryMax;
        }

        public int getLogTailMax() {
            return logTailMax;
        }

        public void setLogTailMax(int logTailMax) {
            this.logTailMax = logTailMax;
        }

        public int getErrmsgMax() {
            return errmsgMax;
        }

        public void setErrmsgMax(int errmsgMax) {
            this.errmsgMax = errmsgMax;
        }

        public int getPromptMaxBytes() {
            return promptMaxBytes;
        }

        public void setPromptMaxBytes(int promptMaxBytes) {
            this.promptMaxBytes = promptMaxBytes;
        }

        public int getPayloadMaxBytes() {
            return payloadMaxBytes;
        }

        public void setPayloadMaxBytes(int payloadMaxBytes) {
            this.payloadMaxBytes = payloadMaxBytes;
        }
    }

    /** 节点硬绑定（target_node_name）生命周期配置。 */
    public static class Pin {

        /** 人工显式节点绑定默认 TTL 秒数，默认 24 小时；<=0 表示不自动设置到期时间。 */
        private long defaultTtlSeconds = 86400;

        /** 目标节点因心跳超时进入离线后的释放宽限秒数，默认 60 秒。 */
        private long offlineGraceSeconds = 60;

        public long getDefaultTtlSeconds() {
            return defaultTtlSeconds;
        }

        public void setDefaultTtlSeconds(long defaultTtlSeconds) {
            this.defaultTtlSeconds = defaultTtlSeconds;
        }

        public long getOfflineGraceSeconds() {
            return offlineGraceSeconds;
        }

        public void setOfflineGraceSeconds(long offlineGraceSeconds) {
            this.offlineGraceSeconds = Math.max(0L, offlineGraceSeconds);
        }
    }
}
