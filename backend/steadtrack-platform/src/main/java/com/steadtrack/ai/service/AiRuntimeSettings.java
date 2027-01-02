// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.repository.AiRepository;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * 解析 AI 调度/执行运行时参数（STEADTRACK-37）。
 *
 * <p>全局配置中保存的运行参数优先；为空时回退到 {@link AiProperties} 环境变量/配置文件默认值。
 * 每次调用读取最新全局配置，因此管理员保存后无需重启即可生效。</p>
 */
@Component
public class AiRuntimeSettings {

    private final AiProperties properties;
    private final AiRepository repository;

    public AiRuntimeSettings(AiProperties properties, AiRepository repository) {
        this.properties = properties;
        this.repository = repository;
    }

    /** 运行参数生效值快照。 */
    public record Effective(
            int leaseSeconds,
            int heartbeatIntervalSeconds,
            int executorHeartbeatTimeoutSeconds,
            long pollIntervalMs,
            int maxGlobalConcurrency,
            boolean scheduleEnabled,
            long scheduleTickMs,
            int scheduleMaxSlotsPerProject,
            String executorMode) {

        /** 兼容旧构造（不含执行器模式）。 */
        public Effective(int leaseSeconds, int heartbeatIntervalSeconds,
                int executorHeartbeatTimeoutSeconds, long pollIntervalMs,
                int maxGlobalConcurrency, boolean scheduleEnabled, long scheduleTickMs,
                int scheduleMaxSlotsPerProject) {
            this(leaseSeconds, heartbeatIntervalSeconds, executorHeartbeatTimeoutSeconds,
                    pollIntervalMs, maxGlobalConcurrency, scheduleEnabled, scheduleTickMs,
                    scheduleMaxSlotsPerProject, AiModels.EXECUTOR_MODE_REMOTE_AGENT);
        }
    }

    public static Effective effective(RuntimeConfig override, AiProperties properties) {
        RuntimeConfig runtime = override == null ? RuntimeConfig.empty() : override;
        String fallbackMode = properties.getExecutor() == null
                ? null : properties.getExecutor().getMode();
        String executorMode = normalizeMode(runtime.executorMode());
        if (executorMode == null) {
            executorMode = normalizeMode(fallbackMode);
        }
        if (executorMode == null) {
            executorMode = AiModels.EXECUTOR_MODE_REMOTE_AGENT;
        }
        return new Effective(
                runtime.leaseSeconds() != null
                        ? runtime.leaseSeconds() : properties.getLeaseSeconds(),
                runtime.heartbeatIntervalSeconds() != null
                        ? runtime.heartbeatIntervalSeconds()
                        : properties.getHeartbeatIntervalSeconds(),
                runtime.executorHeartbeatTimeoutSeconds() != null
                        ? runtime.executorHeartbeatTimeoutSeconds()
                        : properties.getExecutorHeartbeatTimeoutSeconds(),
                runtime.pollIntervalMs() != null
                        ? runtime.pollIntervalMs() : properties.getPollIntervalMs(),
                runtime.maxGlobalConcurrency() != null
                        ? runtime.maxGlobalConcurrency()
                        : properties.getMaxGlobalConcurrency(),
                runtime.scheduleEnabled() != null
                        ? runtime.scheduleEnabled() : properties.isScheduleEnabled(),
                runtime.scheduleTickMs() != null
                        ? runtime.scheduleTickMs() : properties.getScheduleTickMs(),
                runtime.scheduleMaxSlotsPerProject() != null
                        ? runtime.scheduleMaxSlotsPerProject()
                        : properties.getScheduleMaxSlotsPerProject(),
                executorMode);
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    public Effective effective() {
        GlobalConfig global = repository.findGlobalConfig();
        RuntimeConfig override = global == null ? null : global.runtimeConfig();
        return effective(override, properties);
    }

    public int leaseSeconds() {
        return effective().leaseSeconds();
    }

    public int heartbeatIntervalSeconds() {
        return effective().heartbeatIntervalSeconds();
    }

    public int executorHeartbeatTimeoutSeconds() {
        return effective().executorHeartbeatTimeoutSeconds();
    }

    public long pollIntervalMs() {
        return effective().pollIntervalMs();
    }

    public int maxGlobalConcurrency() {
        return effective().maxGlobalConcurrency();
    }

    public boolean scheduleEnabled() {
        return effective().scheduleEnabled();
    }

    public long scheduleTickMs() {
        return effective().scheduleTickMs();
    }

    public int scheduleMaxSlotsPerProject() {
        return effective().scheduleMaxSlotsPerProject();
    }

    /** 生效执行器模式：全局配置覆盖优先，否则回退服务端环境变量默认值。 */
    public String executorMode() {
        return effective().executorMode();
    }
}
