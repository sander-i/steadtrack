package com.steadtrack.integration.spi.capability;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 集成提供方元数据描述符。
 *
 * <p>在构造时执行必填校验、{@code vendor} 与 {@code apiVersion} 小写归一化，并对集合进行不可变拷贝。
 *
 * @param domain 所属领域，不可为 {@code null}
 * @param vendor 厂商标识（去首尾空白并转小写），不可为空白
 * @param apiVersion API 版本标识（去首尾空白并转小写），不可为空白
 * @param displayName 面向用户的展示名称，不可为空白
 * @param capabilities 声明支持的能力集合，{@code null} 默认为空集合
 * @param connectionConfigSchemaJson 连接配置 JSON Schema，{@code null} 默认为 {@code "{}"}
 * @param bindingConfigSchemaJson 绑定配置 JSON Schema，{@code null} 默认为 {@code "{}"}
 */
public record ProviderDescriptor(
        ProviderDomain domain,
        String vendor,
        String apiVersion,
        String displayName,
        Set<ProviderCapability> capabilities,
        String connectionConfigSchemaJson,
        String bindingConfigSchemaJson
) {

    /**
     * 紧凑构造器：校验必填字段、归一化标识并保证集合不可变。
     */
    public ProviderDescriptor {
        Objects.requireNonNull(domain, "domain must not be null");
        vendor = normalizeRequired(vendor, "vendor");
        apiVersion = normalizeRequired(apiVersion, "apiVersion");
        displayName = requireNonBlank(displayName, "displayName");
        capabilities = capabilities == null ? Set.of() : Set.copyOf(capabilities);
        connectionConfigSchemaJson = connectionConfigSchemaJson == null ? "{}" : connectionConfigSchemaJson;
        bindingConfigSchemaJson = bindingConfigSchemaJson == null ? "{}" : bindingConfigSchemaJson;
    }

    /**
     * 判断该提供方是否声明了指定能力。
     *
     * @param capability 待检查的能力
     * @return 若包含则返回 {@code true}，否则返回 {@code false}
     */
    public boolean supports(ProviderCapability capability) {
        return capability != null && capabilities.contains(capability);
    }

    private static String normalizeRequired(String value, String fieldName) {
        return requireNonBlank(value, fieldName).toLowerCase(Locale.ROOT);
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }
}
