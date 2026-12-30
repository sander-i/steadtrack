package com.steadtrack.integration.spi.model;

import com.steadtrack.integration.spi.http.CredentialSlot;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集成调用上下文。
 *
 * <p>仅携带脱敏后的连接配置与绑定配置，严禁包含任何明文密钥或令牌；认证材料统一由宿主通过
 * {@link CredentialSlot} 在出站边界注入。
 *
 * @param connectionKey 连接唯一标识，不可为空白
 * @param traceId 链路追踪标识，可为 {@code null}
 * @param projectId 关联项目 ID，可为 {@code null}
 * @param connectionConfig 连接级非敏感配置，不可变拷贝
 * @param bindingConfig 绑定级非敏感配置，不可变拷贝
 * @param credentialSlot 逻辑凭据槽位，{@code null} 默认为 {@link CredentialSlot#DEFAULT}
 * @param timeoutOverride 本次调用超时覆盖，可为 {@code null}
 */
public record IntegrationCallContext(
        String connectionKey,
        String traceId,
        Long projectId,
        Map<String, Object> connectionConfig,
        Map<String, Object> bindingConfig,
        CredentialSlot credentialSlot,
        Duration timeoutOverride
) {

    /**
     * 紧凑构造器：校验 {@code connectionKey} 非空白并对配置映射执行不可变拷贝。
     */
    public IntegrationCallContext {
        if (connectionKey == null || connectionKey.isBlank()) {
            throw new IllegalArgumentException("connectionKey must not be blank");
        }
        connectionKey = connectionKey.trim();
        connectionConfig = copyImmutableMap(connectionConfig);
        bindingConfig = copyImmutableMap(bindingConfig);
        credentialSlot = credentialSlot == null ? CredentialSlot.DEFAULT : credentialSlot;
    }

    private static Map<String, Object> copyImmutableMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
