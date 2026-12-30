package com.steadtrack.integration.core.registry;

import com.steadtrack.integration.spi.capability.ProviderCapability;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 插件运行期状态快照视图。
 *
 * @param pluginId 插件 ID
 * @param version 插件版本
 * @param sha256 插件包 SHA-256 摘要
 * @param loadedAt 加载时间
 * @param providers 该插件注册的 Provider 摘要列表
 */
public record PluginRuntimeStatus(
        String pluginId,
        String version,
        String sha256,
        Instant loadedAt,
        List<ProviderStatus> providers) {

    /**
     * 单个 Provider 状态视图。
     *
     * @param domain 领域
     * @param vendor 厂商
     * @param apiVersion API 版本
     * @param displayName 显示名称
     * @param capabilities 能力集合
     * @param inFlightCalls 当前在途调用数
     * @param draining 是否正在排空
     */
    public record ProviderStatus(
            ProviderDomain domain,
            String vendor,
            String apiVersion,
            String displayName,
            Set<ProviderCapability> capabilities,
            int inFlightCalls,
            boolean draining) {
    }

    /**
     * 热加载单次操作报告。
     *
     * @param loadedPlugins 成功加载或保持在线的插件 ID 列表
     * @param reloadedPlugins 本次发生热切换的插件 ID 列表
     * @param rejectedFiles 被拒绝加载的文件名与原因
     * @param drainedCleanly 被替换旧插件是否全部在超时前优雅排空
     */
    public record ReloadReport(
            List<String> loadedPlugins,
            List<String> reloadedPlugins,
            List<String> rejectedFiles,
            boolean drainedCleanly) {
    }
}
