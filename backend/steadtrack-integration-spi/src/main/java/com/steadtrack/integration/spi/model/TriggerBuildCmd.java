package com.steadtrack.integration.spi.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 触发 CI/CD 构建命令。
 *
 * @param parameters 构建参数映射，不可变拷贝
 * @param idempotencyKey 幂等键
 * @param callbackUrl 构建回调地址，可为 {@code null}
 * @param callbackToken 回调校验令牌，可为 {@code null}
 */
public record TriggerBuildCmd(
        Map<String, Object> parameters,
        String idempotencyKey,
        String callbackUrl,
        String callbackToken
) {

    /**
     * 紧凑构造器：对构建参数映射执行不可变拷贝。
     */
    public TriggerBuildCmd {
        parameters = parameters == null || parameters.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
    }
}
