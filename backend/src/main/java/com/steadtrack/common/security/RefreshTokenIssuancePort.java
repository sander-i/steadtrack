// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

/**
 * refresh 令牌签发端口：改密后为当前设备重新签发令牌族。
 *
 * <p>接口声明在 {@code common}，实现由 {@code auth} 模块提供，保证
 * {@code user → common} 单向依赖（ArchUnit {@code ModuleDependencyTest}）。</p>
 */
public interface RefreshTokenIssuancePort {

    /**
     * 为用户签发新的 refresh 令牌族（一次登录一条链）。
     *
     * @param userId    用户 ID
     * @param userAgent 客户端 User-Agent，可空
     * @param ip        客户端 IP，可空
     * @return 明文令牌（只用于写 httpOnly Cookie）
     */
    String issueNewFamily(long userId, String userAgent, String ip);

    /**
     * refresh 令牌在 Cookie 中的存活秒数。
     */
    long ttlSeconds();
}
