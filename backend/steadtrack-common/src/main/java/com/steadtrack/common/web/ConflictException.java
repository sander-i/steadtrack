// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ErrorCode;

/**
 * 并发修改/状态冲突：默认错误码 {@link ErrorCode#CONCURRENT_MODIFICATION}（1011 / 409）。
 */
public class ConflictException extends BusinessException {

    public ConflictException(String message) {
        this(ErrorCode.CONCURRENT_MODIFICATION, message, null);
    }

    public ConflictException(ErrorCode errorCode, String message) {
        this(errorCode, message, null);
    }

    public ConflictException(ErrorCode errorCode, String message, Object payload) {
        super(errorCode, message, payload);
    }
}