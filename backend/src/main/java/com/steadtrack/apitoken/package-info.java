// SPDX-License-Identifier: MIT
/**
 * Agent API 令牌模块：签发、列表、吊销与鉴权。
 *
 * <p>依赖：common（安全抽象、响应封装）+ user（用户查询端口）。
 * 认证过滤器位于 {@code common.security}，通过 {@code ApiTokenAuthenticationPort}
 * 反向调用本模块的实现。</p>
 */
package com.steadtrack.apitoken;
