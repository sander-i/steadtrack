package com.steadtrack.integration.spi.plugin;

import java.util.List;

/**
 * SteadTrack 外部集成插件入口 SPI。
 *
 * <p>每个插件实现可通过 JDK {@link java.util.ServiceLoader} 机制被宿主发现与加载。
 */
public interface SteadTrackProviderPlugin {

    /**
     * 使用宿主上下文初始化插件。
     *
     * @param hostContext 宿主提供的运行上下文
     */
    void initialize(PluginHostContext hostContext);

    /**
     * 返回本插件注册的全部集成提供方实例。
     *
     * @return 不可变的集成提供方列表
     */
    List<IntegrationProvider> getProviders();

    /**
     * 释放插件占用的资源并完成优雅停机。
     */
    void shutdown();
}
