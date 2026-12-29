// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.util.UUID;

/**
 * 令牌吊销查询端口（架构设计 §5.1.6）。
 *
 * <p>接口声明在 {@code common}，实现由 {@code auth} 模块提供（{@code AccessTokenRevocationService}），
 * 依赖方向保持 {@code auth → common}，ArchUnit 规则不违规。</p>
 */
public interface TokenRevocationPort {

    /**
     * access token 的 {@code jti} 是否已被吊销（登出黑名单）。
     */
    boolean isRevoked(UUID jti);

    /**
     * 用户当前令牌纪元；JWT 中的 {@code epoch} 与之不一致即失效。
     *
     * @return 用户不存在或已软删时返回 {@code -1}
     */
    int epochOf(long userId);
}
