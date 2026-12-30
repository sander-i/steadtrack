package com.steadtrack.provider.tck;

import com.steadtrack.integration.spi.capability.ProviderDescriptor;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import com.steadtrack.integration.spi.plugin.IntegrationProvider;

/**
 * SteadTrack 外部集成插件契约测试支持基类（Phase 0 骨架）。
 *
 * <p>Phase 2/3 起所有 SCM / CI/CD / Doc / Notify 插件须继承或复用本工具完成统一契约校验。</p>
 */
public final class ProviderContractSupport {

    private ProviderContractSupport() {
    }

    /**
     * 校验 Provider 描述符满足平台注册基础契约。
     *
     * @param provider 待校验 Provider 实例
     * @param expectedDomain 期望所属领域
     */
    public static void assertValidDescriptor(IntegrationProvider provider, ProviderDomain expectedDomain) {
        if (provider == null) {
            throw new AssertionError("provider must not be null");
        }
        ProviderDescriptor descriptor = provider.descriptor();
        if (descriptor == null || descriptor.domain() != expectedDomain) {
            throw new AssertionError("expected a provider descriptor for " + expectedDomain);
        }
        requireText("vendor", descriptor.vendor());
        requireText("apiVersion", descriptor.apiVersion());
        requireText("displayName", descriptor.displayName());
        requireText("connectionConfigSchemaJson", descriptor.connectionConfigSchemaJson());
        requireText("bindingConfigSchemaJson", descriptor.bindingConfigSchemaJson());
    }

    private static void requireText(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new AssertionError(name + " must not be blank");
        }
    }
}
