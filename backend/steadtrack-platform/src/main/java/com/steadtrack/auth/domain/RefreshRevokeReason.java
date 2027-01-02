// SPDX-License-Identifier: MIT
package com.steadtrack.auth.domain;

/**
 * refresh token 吊销原因（V1 CHECK 约束取值）。
 */
public enum RefreshRevokeReason {
    LOGOUT,
    ROTATED,
    REUSE,
    ADMIN,
    PASSWORD_CHANGED,
    EXPIRED
}
