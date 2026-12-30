package com.steadtrack.integration.spi.event;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 入站 Webhook 验签与归一化请求模型。
 *
 * <p>对请求头映射及 {@code rawBody} 字节数组执行防御性拷贝，避免外部调用方修改原始载荷。
 *
 * @param vendor 厂商标识
 * @param connectionKey 关联连接标识
 * @param headers 请求头多值映射，不可变拷贝
 * @param rawBody 原始请求体字节数组，防御性拷贝（{@code null} 归一化为空数组）
 * @param receivedAt 宿主接收时间戳
 */
public record WebhookVerifyRequest(
        String vendor,
        String connectionKey,
        Map<String, List<String>> headers,
        byte[] rawBody,
        Instant receivedAt
) {

    /**
     * 紧凑构造器：拷贝请求头与原始字节数组以确保不可变性。
     */
    public WebhookVerifyRequest {
        if (headers == null || headers.isEmpty()) {
            headers = Map.of();
        } else {
            Map<String, List<String>> copy = new LinkedHashMap<>();
            headers.forEach((key, values) -> copy.put(key, values == null ? List.of() : List.copyOf(values)));
            headers = Collections.unmodifiableMap(copy);
        }
        rawBody = rawBody == null ? new byte[0] : rawBody.clone();
    }

    /**
     * 返回原始请求体字节数组的独立副本，避免内部数组被外部篡改。
     *
     * @return 原始请求体字节副本
     */
    @Override
    public byte[] rawBody() {
        return rawBody.clone();
    }

    /**
     * {@link #rawBody()} 的语义化别名方法，返回字节数组副本。
     *
     * @return 原始请求体字节副本
     */
    public byte[] rawBodyCopy() {
        return rawBody.clone();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof WebhookVerifyRequest that)) {
            return false;
        }
        return Objects.equals(vendor, that.vendor)
                && Objects.equals(connectionKey, that.connectionKey)
                && Objects.equals(headers, that.headers)
                && Arrays.equals(rawBody, that.rawBody)
                && Objects.equals(receivedAt, that.receivedAt);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(vendor, connectionKey, headers, receivedAt);
        result = 31 * result + Arrays.hashCode(rawBody);
        return result;
    }

    @Override
    public String toString() {
        return "WebhookVerifyRequest["
                + "vendor=" + vendor
                + ", connectionKey=" + connectionKey
                + ", headers=" + headers
                + ", rawBodyLength=" + rawBody.length
                + ", receivedAt=" + receivedAt
                + ']';
    }
}
