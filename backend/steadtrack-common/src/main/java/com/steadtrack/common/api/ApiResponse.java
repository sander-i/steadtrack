// SPDX-License-Identifier: MIT
package com.steadtrack.common.api;

import java.util.Objects;

/**
 * 统一响应信封：{@code {code, message, data, traceId}}。
 *
 * <p>成功时 {@code code = 0}；业务失败时 {@code code} 为 4 位错误码，
 * HTTP 状态与业务语义一致（见 {@link ErrorCode}）。</p>
 *
 * @param <T> 业务数据类型
 */
public record ApiResponse<T>(int code, String message, T data, String traceId) {

    /**
     * 成功响应，traceId 取自当前 MDC。
     */
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(ErrorCode.SUCCESS.code(), ErrorCode.SUCCESS.message(), data,
                com.steadtrack.common.util.TraceIds.current());
    }

    /**
     * 无数据成功响应。
     */
    public static ApiResponse<Void> ok() {
        return ok(null);
    }

    /**
     * 错误响应，使用错误码的默认消息。
     */
    public static ApiResponse<Void> error(ErrorCode errorCode) {
        return error(errorCode, errorCode.message());
    }

    /**
     * 错误响应，允许覆盖消息。
     */
    public static ApiResponse<Void> error(ErrorCode errorCode, String message) {
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        return new ApiResponse<>(errorCode.code(), message, null,
                com.steadtrack.common.util.TraceIds.current());
    }
}