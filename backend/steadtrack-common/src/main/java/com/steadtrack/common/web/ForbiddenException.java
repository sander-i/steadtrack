// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ErrorCode;

/**
 * 无权限：默认错误码 {@link ErrorCode#FORBIDDEN}（2009 / 403）。
 */
public class ForbiddenException extends BusinessException {

    public ForbiddenException(String message) {
        this(ErrorCode.FORBIDDEN, message);
    }

    public ForbiddenException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }
}