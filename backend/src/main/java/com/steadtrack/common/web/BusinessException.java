// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ErrorCode;

/**
 * 业务异常基类：携带错误码与可选错误上下文。
 *
 * <p>{@code payload} 会原样放入 {@code ApiResponse.data}，例如 409 冲突时的当前版本信息。</p>
 *
 * <p>极少数场景需要「错误码不变但 HTTP 状态不同」（如 3021 在创建状态时为 400，
 * 在「项目缺少可用待办状态」时按阶段计划要求返回 409），通过
 * {@code httpStatusOverride} 显式覆盖；普通异常保持 {@link ErrorCode#httpStatus()}。</p>
 */
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;
    private final transient Object payload;
    private final Integer httpStatusOverride;

    public BusinessException(ErrorCode errorCode) {
        this(errorCode, errorCode.message(), null, null);
    }

    public BusinessException(ErrorCode errorCode, String message) {
        this(errorCode, message, null, null);
    }

    public BusinessException(ErrorCode errorCode, String message, Object payload) {
        this(errorCode, message, payload, null);
    }

    public BusinessException(ErrorCode errorCode, String message, Object payload,
            Integer httpStatusOverride) {
        super(message);
        this.errorCode = errorCode;
        this.payload = payload;
        this.httpStatusOverride = httpStatusOverride;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public Object getPayload() {
        return payload;
    }

    /**
     * 显式覆盖的 HTTP 状态；{@code null} 表示使用错误码自带状态。
     */
    public Integer getHttpStatusOverride() {
        return httpStatusOverride;
    }
}