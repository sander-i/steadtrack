// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

/**
 * API 令牌认证端口：由 {@code apitoken} 模块实现，供 common 层的认证过滤器调用，
 * 避免 {@code common → apitoken} 反向依赖。
 */
public interface ApiTokenAuthenticationPort {

    /** 令牌前缀：用于与 JWT access token 区分。 */
    String PREFIX = "steadtrack_pat_";

    /** 旧 Stride 品牌令牌前缀，仅用于兼容迁移前已签发的令牌。 */
    String LEGACY_PREFIX = "stride_pat_";

    /**
     * 校验令牌并返回身份与权限范围。
     *
     * @param rawToken 请求头中的明文令牌
     * @return 令牌所属用户与 scopes
     * @throws com.steadtrack.common.web.BusinessException 令牌无效 / 过期 / 吊销 / 账号不可用
     */
    ApiTokenIdentity authenticate(String rawToken);
}
