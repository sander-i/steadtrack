package com.steadtrack.integration.core.registry;

import com.steadtrack.integration.spi.capability.ProviderDescriptor;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import java.util.Locale;
import java.util.Objects;

/**
 * {@link ProviderRegistry} 的唯一索引键：{@code (domain, vendor, apiVersion)}。
 *
 * @param domain 领域分类
 * @param vendor 厂商标识（自动小写归一化）
 * @param apiVersion API 版本标识（自动小写归一化）
 */
public record ProviderKey(ProviderDomain domain, String vendor, String apiVersion) {

    /**
     * 紧凑构造校验与归一化。
     */
    public ProviderKey {
        Objects.requireNonNull(domain, "domain must not be null");
        vendor = normalize(vendor, "vendor");
        apiVersion = normalize(apiVersion, "apiVersion");
    }

    /**
     * 从 {@link ProviderDescriptor} 构建索引键。
     *
     * @param descriptor Provider 描述符
     * @return 索引键
     */
    public static ProviderKey of(ProviderDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor must not be null");
        return new ProviderKey(descriptor.domain(), descriptor.vendor(), descriptor.apiVersion());
    }

    private static String normalize(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return domain.name() + ":" + vendor + ":" + apiVersion;
    }
}
