package com.steadtrack.integration.spi.plugin;

import com.steadtrack.integration.spi.capability.ProviderDescriptor;

/**
 * 所有领域集成提供方端口的顶层接口。
 */
public interface IntegrationProvider {

    /**
     * 返回当前提供方的元数据与能力描述符。
     *
     * @return 提供方描述符
     */
    ProviderDescriptor descriptor();
}
