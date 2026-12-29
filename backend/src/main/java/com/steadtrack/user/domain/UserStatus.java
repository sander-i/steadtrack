// SPDX-License-Identifier: MIT
package com.steadtrack.user.domain;

/**
 * 账号状态（V1 CHECK 约束取值）。
 */
public enum UserStatus {
    /** 正常，可登录。 */
    ACTIVE,
    /** 停用，不可登录，历史数据保留。 */
    DISABLED
}
