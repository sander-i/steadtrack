package com.steadtrack.integration.spi.http;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 受宿主治理的出站 HTTP 请求描述。
 *
 * <p>插件只能提供相对路径与逻辑 {@link CredentialSlot}，由宿主统一负责基准地址拼接、凭据注入、
 * 限流熔断、超时控制、响应大小限制与敏感信息脱敏。
 *
 * @param method HTTP 方法（自动转为大写），不可为空白
 * @param relativePath 相对请求路径，不可为空白
 * @param queryParams 查询参数键值对，不可变拷贝
 * @param headers 附加请求头键值对，不可变拷贝
 * @param body 请求体文本，可为 {@code null}
 * @param contentType 请求体 {@code Content-Type}，可为 {@code null}
 * @param credentialSlot 逻辑凭据槽位，{@code null} 默认为 {@link CredentialSlot#DEFAULT}
 * @param idempotent 是否为幂等请求（决定宿主重试策略）
 * @param timeoutOverride 单次请求超时覆盖，可为 {@code null}
 * @param maxResponseBytesOverride 单次请求最大响应字节数覆盖，非正数表示使用宿主默认值
 */
public record GovernedHttpRequest(
        String method,
        String relativePath,
        Map<String, String> queryParams,
        Map<String, String> headers,
        String body,
        String contentType,
        CredentialSlot credentialSlot,
        boolean idempotent,
        Duration timeoutOverride,
        int maxResponseBytesOverride
) {

    /**
     * 紧凑构造器：校验必填字段并对集合进行不可变拷贝。
     */
    public GovernedHttpRequest {
        if (method == null || method.isBlank()) {
            throw new IllegalArgumentException("method must not be blank");
        }
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("relativePath must not be blank");
        }
        method = method.trim().toUpperCase(Locale.ROOT);
        relativePath = relativePath.trim();
        queryParams = queryParams == null ? Map.of() : Map.copyOf(queryParams);
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        credentialSlot = credentialSlot == null ? CredentialSlot.DEFAULT : credentialSlot;
    }

    /**
     * 创建 GET 请求（默认幂等）。
     *
     * @param relativePath 相对路径
     * @return GET 请求实例
     */
    public static GovernedHttpRequest get(String relativePath) {
        return builder("GET", relativePath).idempotent(true).build();
    }

    /**
     * 创建 GET 请求并附带查询参数（默认幂等）。
     *
     * @param relativePath 相对路径
     * @param queryParams 查询参数
     * @return GET 请求实例
     */
    public static GovernedHttpRequest get(String relativePath, Map<String, String> queryParams) {
        return builder("GET", relativePath).queryParams(queryParams).idempotent(true).build();
    }

    /**
     * 创建 POST 请求。
     *
     * @param relativePath 相对路径
     * @param body 请求体
     * @param contentType 内容类型
     * @return POST 请求实例
     */
    public static GovernedHttpRequest post(String relativePath, String body, String contentType) {
        return builder("POST", relativePath).body(body).contentType(contentType).build();
    }

    /**
     * 创建 PUT 请求（默认幂等）。
     *
     * @param relativePath 相对路径
     * @param body 请求体
     * @param contentType 内容类型
     * @return PUT 请求实例
     */
    public static GovernedHttpRequest put(String relativePath, String body, String contentType) {
        return builder("PUT", relativePath).body(body).contentType(contentType).idempotent(true).build();
    }

    /**
     * 创建 DELETE 请求（默认幂等）。
     *
     * @param relativePath 相对路径
     * @return DELETE 请求实例
     */
    public static GovernedHttpRequest delete(String relativePath) {
        return builder("DELETE", relativePath).idempotent(true).build();
    }

    /**
     * 创建请求构建器。
     *
     * @param method HTTP 方法
     * @param relativePath 相对路径
     * @return 构建器实例
     */
    public static Builder builder(String method, String relativePath) {
        return new Builder(method, relativePath);
    }

    /**
     * {@link GovernedHttpRequest} 构建器。
     */
    public static final class Builder {

        private final String method;
        private final String relativePath;
        private final Map<String, String> queryParams = new LinkedHashMap<>();
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String body;
        private String contentType;
        private CredentialSlot credentialSlot = CredentialSlot.DEFAULT;
        private boolean idempotent;
        private Duration timeoutOverride;
        private int maxResponseBytesOverride;

        private Builder(String method, String relativePath) {
            this.method = method;
            this.relativePath = relativePath;
        }

        /**
         * 添加单个查询参数。
         *
         * @param key 参数名
         * @param value 参数值
         * @return 当前构建器
         */
        public Builder queryParam(String key, String value) {
            this.queryParams.put(key, value);
            return this;
        }

        /**
         * 批量添加查询参数。
         *
         * @param params 参数映射
         * @return 当前构建器
         */
        public Builder queryParams(Map<String, String> params) {
            if (params != null) {
                this.queryParams.putAll(params);
            }
            return this;
        }

        /**
         * 添加单个请求头。
         *
         * @param name 请求头名
         * @param value 请求头值
         * @return 当前构建器
         */
        public Builder header(String name, String value) {
            this.headers.put(name, value);
            return this;
        }

        /**
         * 批量添加请求头。
         *
         * @param headers 请求头映射
         * @return 当前构建器
         */
        public Builder headers(Map<String, String> headers) {
            if (headers != null) {
                this.headers.putAll(headers);
            }
            return this;
        }

        /**
         * 设置请求体。
         *
         * @param body 请求体文本
         * @return 当前构建器
         */
        public Builder body(String body) {
            this.body = body;
            return this;
        }

        /**
         * 设置请求体内容类型。
         *
         * @param contentType {@code Content-Type} 值
         * @return 当前构建器
         */
        public Builder contentType(String contentType) {
            this.contentType = contentType;
            return this;
        }

        /**
         * 设置逻辑凭据槽位。
         *
         * @param credentialSlot 凭据槽位
         * @return 当前构建器
         */
        public Builder credentialSlot(CredentialSlot credentialSlot) {
            this.credentialSlot = credentialSlot;
            return this;
        }

        /**
         * 设置是否为幂等请求。
         *
         * @param idempotent 幂等标识
         * @return 当前构建器
         */
        public Builder idempotent(boolean idempotent) {
            this.idempotent = idempotent;
            return this;
        }

        /**
         * 设置超时覆盖。
         *
         * @param timeoutOverride 超时时间
         * @return 当前构建器
         */
        public Builder timeoutOverride(Duration timeoutOverride) {
            this.timeoutOverride = timeoutOverride;
            return this;
        }

        /**
         * 设置最大响应字节数覆盖。
         *
         * @param maxResponseBytesOverride 最大字节数
         * @return 当前构建器
         */
        public Builder maxResponseBytesOverride(int maxResponseBytesOverride) {
            this.maxResponseBytesOverride = maxResponseBytesOverride;
            return this;
        }

        /**
         * 构建不可变 {@link GovernedHttpRequest} 实例。
         *
         * @return 请求实例
         */
        public GovernedHttpRequest build() {
            return new GovernedHttpRequest(
                    method,
                    relativePath,
                    queryParams,
                    headers,
                    body,
                    contentType,
                    credentialSlot,
                    idempotent,
                    timeoutOverride,
                    maxResponseBytesOverride
            );
        }
    }
}
