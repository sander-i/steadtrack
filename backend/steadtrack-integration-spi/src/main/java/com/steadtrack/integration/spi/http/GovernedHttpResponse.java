package com.steadtrack.integration.spi.http;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 受宿主治理的出站 HTTP 响应结果。
 *
 * @param statusCode HTTP 状态码
 * @param headers 响应头多值映射，不可变拷贝
 * @param body 响应体文本，可能为 {@code null}
 * @param durationMs 本次请求耗时（毫秒）
 */
public record GovernedHttpResponse(
        int statusCode,
        Map<String, List<String>> headers,
        String body,
        long durationMs
) {

    /**
     * 紧凑构造器：对响应头及其值列表执行不可变拷贝。
     */
    public GovernedHttpResponse {
        if (headers == null || headers.isEmpty()) {
            headers = Map.of();
        } else {
            Map<String, List<String>> copy = new LinkedHashMap<>();
            headers.forEach((key, values) -> copy.put(key, values == null ? List.of() : List.copyOf(values)));
            headers = Collections.unmodifiableMap(copy);
        }
    }

    /**
     * 判断响应状态码是否位于成功区间 {@code [200, 299]}。
     *
     * @return 若成功则返回 {@code true}
     */
    public boolean isSuccessful() {
        return statusCode >= 200 && statusCode <= 299;
    }

    /**
     * 按忽略大小写的方式获取指定响应头的第一个值。
     *
     * @param name 响应头名称
     * @return 第一个响应头值，不存在或为空时返回 {@link Optional#empty()}
     */
    public Optional<String> firstHeaderIgnoreCase(String name) {
        if (name == null || headers.isEmpty()) {
            return Optional.empty();
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                List<String> values = entry.getValue();
                if (values != null && !values.isEmpty()) {
                    return Optional.ofNullable(values.get(0));
                }
            }
        }
        return Optional.empty();
    }
}
