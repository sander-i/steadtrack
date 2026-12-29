// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ErrorCode;

/**
 * 请求参数/业务规则不满足：默认错误码 {@link ErrorCode#VALIDATION_FAILED}（1001 / 400）。
 *
 * <p>模块内更精确的 4 位错误码（如 3004、4005）应显式传入，避免通用码被专用语义借用。</p>
 */
public class BadRequestException extends BusinessException {

    public BadRequestException(String message) {
        this(ErrorCode.VALIDATION_FAILED, message);
    }

    public BadRequestException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }
}