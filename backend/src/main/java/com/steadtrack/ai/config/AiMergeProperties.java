// SPDX-License-Identifier: MIT
package com.steadtrack.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 合并集配置（STEADTRACK-99）：绑定 {@code steadtrack.ai.merge.*}。
 *
 * <p>默认值遵循需求文档与共享契约；未配置时即可按默认策略工作。</p>
 */
@Component
@ConfigurationProperties(prefix = "steadtrack.ai.merge")
public class AiMergeProperties {

    /** 合并集功能总开关（steadtrack.ai.merge.set-enabled），已废弃，保留只读兼容绑定。 */
    @Deprecated(forRemoval = true)
    private boolean setEnabled = true;

    /** 捕获冲突时是否自动创建合并集，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private boolean autoMergeSetOnConflict = true;

    /** 合并集冲突时是否允许 AI 自动解决，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private boolean setAutoResolveConflict = true;

    /** 单成员冲突自动解决最大尝试次数，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private int setMaxConflictResolutionAttempts = 2;

    /** 合并集嵌套最大深度，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private int setMaxDepth = 4;

    /** 单个合并集最大成员数，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private int setMaxMembers = 20;

    /** 合并集叶子任务最大数量，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private int setMaxLeafTasks = 30;

    /** 是否要求验证通过才能合并，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private boolean setRequireRetest = true;

    /** 是否要求发布审批，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private boolean setRequireReapproval = true;

    /** 合并闸门模式，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private String mergeGateMode = "optimistic";

    /** 短租约 TTL 秒数，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private int mergeGateTtlSeconds = 30;

    /** 验证前是否先同步最新基线，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private boolean syncBeforeTest = true;

    /** 发布前是否执行预检，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private boolean preflightBeforeRelease = true;

    /** 同步基线策略，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private String syncStrategy = "merge";

    /** 改动重叠处理，已废弃，保留配置兼容绑定。 */
    @Deprecated(forRemoval = true)
    private String overlapMode = "warn";

    /** GitLab 基础地址（空字符串表示未配置）。 */
    private String gitlabBaseUrl = "";

    /** GitLab 访问令牌（绝不写日志）。 */
    private String gitlabToken = "";

    /**
     * GitLab 专用 CA 证书文件路径（PEM，可空）。配置后仅作用于 GitLab 网关的 TLS 信任，
     * 不改动 JVM 全局 truststore。
     */
    private String gitlabCaCert = "";

    public boolean isSetEnabled() {
        return setEnabled;
    }

    public void setSetEnabled(boolean setEnabled) {
        this.setEnabled = setEnabled;
    }

    public boolean isAutoMergeSetOnConflict() {
        return autoMergeSetOnConflict;
    }

    public void setAutoMergeSetOnConflict(boolean autoMergeSetOnConflict) {
        this.autoMergeSetOnConflict = autoMergeSetOnConflict;
    }

    public boolean isSetAutoResolveConflict() {
        return setAutoResolveConflict;
    }

    public void setSetAutoResolveConflict(boolean setAutoResolveConflict) {
        this.setAutoResolveConflict = setAutoResolveConflict;
    }

    public int getSetMaxConflictResolutionAttempts() {
        return setMaxConflictResolutionAttempts;
    }

    public void setSetMaxConflictResolutionAttempts(int setMaxConflictResolutionAttempts) {
        this.setMaxConflictResolutionAttempts = Math.max(0, setMaxConflictResolutionAttempts);
    }

    public int getSetMaxDepth() {
        return setMaxDepth;
    }

    public void setSetMaxDepth(int setMaxDepth) {
        this.setMaxDepth = setMaxDepth;
    }

    public int getSetMaxMembers() {
        return setMaxMembers;
    }

    public void setSetMaxMembers(int setMaxMembers) {
        this.setMaxMembers = setMaxMembers;
    }

    public int getSetMaxLeafTasks() {
        return setMaxLeafTasks;
    }

    public void setSetMaxLeafTasks(int setMaxLeafTasks) {
        this.setMaxLeafTasks = setMaxLeafTasks;
    }

    public boolean isSetRequireRetest() {
        return setRequireRetest;
    }

    public void setSetRequireRetest(boolean setRequireRetest) {
        this.setRequireRetest = setRequireRetest;
    }

    public boolean isSetRequireReapproval() {
        return setRequireReapproval;
    }

    public void setSetRequireReapproval(boolean setRequireReapproval) {
        this.setRequireReapproval = setRequireReapproval;
    }

    public String getMergeGateMode() {
        return mergeGateMode;
    }

    public void setMergeGateMode(String mergeGateMode) {
        this.mergeGateMode = mergeGateMode;
    }

    public int getMergeGateTtlSeconds() {
        return mergeGateTtlSeconds;
    }

    public void setMergeGateTtlSeconds(int mergeGateTtlSeconds) {
        this.mergeGateTtlSeconds = mergeGateTtlSeconds;
    }

    public boolean isSyncBeforeTest() {
        return syncBeforeTest;
    }

    public void setSyncBeforeTest(boolean syncBeforeTest) {
        this.syncBeforeTest = syncBeforeTest;
    }

    public boolean isPreflightBeforeRelease() {
        return preflightBeforeRelease;
    }

    public void setPreflightBeforeRelease(boolean preflightBeforeRelease) {
        this.preflightBeforeRelease = preflightBeforeRelease;
    }

    public String getSyncStrategy() {
        return syncStrategy;
    }

    public void setSyncStrategy(String syncStrategy) {
        this.syncStrategy = syncStrategy;
    }

    public String getOverlapMode() {
        return overlapMode;
    }

    public void setOverlapMode(String overlapMode) {
        this.overlapMode = overlapMode;
    }

    public String getGitlabBaseUrl() {
        return gitlabBaseUrl;
    }

    public void setGitlabBaseUrl(String gitlabBaseUrl) {
        this.gitlabBaseUrl = gitlabBaseUrl;
    }

    public String getGitlabToken() {
        return gitlabToken;
    }

    public void setGitlabToken(String gitlabToken) {
        this.gitlabToken = gitlabToken;
    }

    public String getGitlabCaCert() {
        return gitlabCaCert;
    }

    public void setGitlabCaCert(String gitlabCaCert) {
        this.gitlabCaCert = gitlabCaCert;
    }

    /** 归一化后的闸门模式：只识别 short_lease，其余一律回退 optimistic。 */
    public String normalizedMergeGateMode() {
        if (mergeGateMode != null && "short_lease".equalsIgnoreCase(mergeGateMode.trim())) {
            return "short_lease";
        }
        return "optimistic";
    }

    public boolean isShortLeaseGate() {
        return "short_lease".equals(normalizedMergeGateMode());
    }

    /** 短租约 TTL（秒），限制在 1..300 之间，默认 30。 */
    public int effectiveMergeGateTtlSeconds() {
        if (mergeGateTtlSeconds < 1) {
            return 30;
        }
        return Math.min(mergeGateTtlSeconds, 300);
    }

    /** GitLab 是否已配置（baseUrl 与 token 均非空白）。 */
    public boolean gitlabConfigured() {
        return gitlabBaseUrl != null && !gitlabBaseUrl.isBlank()
                && gitlabToken != null && !gitlabToken.isBlank();
    }
}
