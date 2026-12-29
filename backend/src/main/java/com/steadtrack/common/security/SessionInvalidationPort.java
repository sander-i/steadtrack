// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

/**
 * 会话失效端口：改密、停用、强制下线时吊销某用户全部 refresh 令牌。
 *
 * <p>接口声明在 {@code common}，实现由 {@code auth} 模块提供，保证
 * {@code user → common} 单向依赖（ArchUnit {@code ModuleDependencyTest}）。</p>
 */
public interface SessionInvalidationPort {

    /**
     * 吊销原因枚举值（与 {@code refresh_token.revoke_reason} CHECK 一致）。
     */
    enum Reason {
        /** 管理员停用账号。 */
        ADMIN,
        /** 密码被重置或修改。 */
        PASSWORD_CHANGED
    }

    /**
     * 吊销该用户全部有效 refresh 令牌。
     */
    void revokeAllOf(long userId, Reason reason);
}
