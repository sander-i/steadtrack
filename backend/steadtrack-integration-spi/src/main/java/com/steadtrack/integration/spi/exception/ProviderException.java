package com.steadtrack.integration.spi.exception;

import java.util.Objects;

/**
 * 集成提供方统一运行时异常。
 */
public class ProviderException extends RuntimeException {

    /**
     * 表示未关联 HTTP 状态码的常量值。
     */
    public static final int NO_HTTP_STATUS = -1;

    private final ProviderErrorKind kind;
    private final int httpStatus;
    private final boolean retryable;
    private final String vendor;
    private final String rawErrorCode;

    /**
     * 构造不含根因异常的 {@link ProviderException}。
     *
     * @param kind 错误分类，不可为 {@code null}
     * @param message 异常描述消息
     * @param httpStatus 上游 HTTP 状态码，无则传 {@link #NO_HTTP_STATUS}
     * @param retryable 是否建议调用方重试
     * @param vendor 提供方厂商标识
     * @param rawErrorCode 上游原始错误码
     */
    public ProviderException(
            ProviderErrorKind kind,
            String message,
            int httpStatus,
            boolean retryable,
            String vendor,
            String rawErrorCode
    ) {
        this(kind, message, httpStatus, retryable, vendor, rawErrorCode, null);
    }

    /**
     * 构造包含根因异常的 {@link ProviderException}。
     *
     * @param kind 错误分类，不可为 {@code null}
     * @param message 异常描述消息
     * @param httpStatus 上游 HTTP 状态码，无则传 {@link #NO_HTTP_STATUS}
     * @param retryable 是否建议调用方重试
     * @param vendor 提供方厂商标识
     * @param rawErrorCode 上游原始错误码
     * @param cause 根因异常，可为 {@code null}
     */
    public ProviderException(
            ProviderErrorKind kind,
            String message,
            int httpStatus,
            boolean retryable,
            String vendor,
            String rawErrorCode,
            Throwable cause
    ) {
        super(message, cause);
        this.kind = Objects.requireNonNull(kind, "kind must not be null");
        this.httpStatus = httpStatus;
        this.retryable = retryable;
        this.vendor = vendor;
        this.rawErrorCode = rawErrorCode;
    }

    /**
     * 获取错误分类。
     *
     * @return 错误分类枚举
     */
    public ProviderErrorKind getKind() {
        return kind;
    }

    /**
     * 获取上游 HTTP 状态码，无则为 {@link #NO_HTTP_STATUS}。
     *
     * @return HTTP 状态码
     */
    public int getHttpStatus() {
        return httpStatus;
    }

    /**
     * 判断该错误是否可重试。
     *
     * @return 若可重试则返回 {@code true}
     */
    public boolean isRetryable() {
        return retryable;
    }

    /**
     * 获取提供方厂商标识。
     *
     * @return 厂商标识，可能为 {@code null}
     */
    public String getVendor() {
        return vendor;
    }

    /**
     * 获取上游原始错误码。
     *
     * @return 原始错误码，可能为 {@code null}
     */
    public String getRawErrorCode() {
        return rawErrorCode;
    }
}
