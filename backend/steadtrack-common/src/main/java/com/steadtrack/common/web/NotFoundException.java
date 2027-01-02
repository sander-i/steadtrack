// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ErrorCode;

/**
 * 资源不存在：默认错误码 {@link ErrorCode#RESOURCE_NOT_FOUND}（1003 / 404）。
 */
public class NotFoundException extends BusinessException {

    public NotFoundException(String message) {
        this(ErrorCode.RESOURCE_NOT_FOUND, message);
    }

    public NotFoundException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }
}