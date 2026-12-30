// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * JWT 配置绑定骨架（P0 只做配置绑定，不实现签发/校验过滤器；P1 再落地）。
 *
 * <p>对应 {@code application.yml} 的 {@code steadtrack.jwt.*}，生产必须通过
 * {@code STEADTRACK_JWT_SECRET} 注入 HS256 密钥（≥ 32 字节）。</p>
 *
 * @param secret     HS256 密钥
 * @param accessTtl  access token 有效期
 * @param refreshTtl refresh token 有效期
 */
@ConfigurationProperties(prefix = "steadtrack.jwt")
public record JwtProperties(String secret, Duration accessTtl, Duration refreshTtl) {
}