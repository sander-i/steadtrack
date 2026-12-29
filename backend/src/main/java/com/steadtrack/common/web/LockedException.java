// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ErrorCode;

/**
 * 资源锁定：默认错误码 {@link ErrorCode#ACCOUNT_LOCKED}（2003 / 423）。
 */
public class LockedException extends BusinessException {

    public LockedException(String message) {
        this(ErrorCode.ACCOUNT_LOCKED, message);
    }

    public LockedException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }

    /**
     * 携带附加载荷（如 423 的 {@code retryAfterSeconds}），放入 {@code ApiResponse.data}。
     */
    public LockedException(ErrorCode errorCode, String message, Object payload) {
        super(errorCode, message, payload);
    }
}