// SPDX-License-Identifier: MIT
package com.steadtrack.ai.protocol;

/**
 * REGENT 协议业务异常：由 {@code RegentExceptionHandler} 直接输出
 * {@code {"error":{"code":"...","message":"..."}}}，不经过 {@code ApiResponse} 包装。
 */
public class RegentException extends RuntimeException {

    private final RegentErrorCode errorCode;
    private final Integer retryAfterSeconds;

    public RegentException(RegentErrorCode errorCode, String message) {
        this(errorCode, message, null);
    }

    public RegentException(RegentErrorCode errorCode, String message, Integer retryAfterSeconds) {
        super(message == null ? errorCode.defaultMessage() : message);
        this.errorCode = errorCode;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public RegentErrorCode errorCode() {
        return errorCode;
    }

    public Integer retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
