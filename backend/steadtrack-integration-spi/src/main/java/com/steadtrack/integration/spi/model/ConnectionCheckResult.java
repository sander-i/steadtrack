package com.steadtrack.integration.spi.model;

import com.steadtrack.integration.spi.capability.ProviderCapability;

import java.util.Set;

/**
 * 集成连接健康检查结果。
 *
 * @param healthy 连接是否健康可用
 * @param status 状态标识（例如 {@code "OK"}、{@code "AUTH_FAILED"}）
 * @param message 面向排查或展示的说明信息
 * @param grantedScopes 已授予的权限范围集合，不可变拷贝
 * @param missingScopes 缺失的必需权限范围集合，不可变拷贝
 * @param detectedCapabilities 实际探测到的能力集合，不可变拷贝
 * @param latencyMs 探测耗时（毫秒）
 */
public record ConnectionCheckResult(
        boolean healthy,
        String status,
        String message,
        Set<String> grantedScopes,
        Set<String> missingScopes,
        Set<ProviderCapability> detectedCapabilities,
        long latencyMs
) {

    /**
     * 紧凑构造器：保证集合字段不可变且不为 {@code null}。
     */
    public ConnectionCheckResult {
        grantedScopes = grantedScopes == null ? Set.of() : Set.copyOf(grantedScopes);
        missingScopes = missingScopes == null ? Set.of() : Set.copyOf(missingScopes);
        detectedCapabilities = detectedCapabilities == null ? Set.of() : Set.copyOf(detectedCapabilities);
    }
}
