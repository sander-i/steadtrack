// SPDX-License-Identifier: MIT
/**
 * 认证模块：登录、refresh token 轮换与复用检测、登出、access token 吊销、登录失败锁定。
 *
 * <p>允许依赖：{@code com.steadtrack.user}、{@code com.steadtrack.common}。<br>
 * 禁止依赖：{@code com.steadtrack.project}、{@code com.steadtrack.workitem}、{@code com.steadtrack.stats}。</p>
 *
 * <p>P0 仅建立包边界，不包含业务代码（P1 实现 FR-AUTH-01/02/03）。</p>
 */
package com.steadtrack.auth;