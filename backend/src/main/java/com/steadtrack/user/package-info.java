// SPDX-License-Identifier: MIT
/**
 * 用户模块：账号 CRUD（系统管理员）、个人资料、用户查询端口。
 *
 * <p>允许依赖：{@code com.steadtrack.common}。<br>
 * 禁止依赖：{@code com.steadtrack.auth}、{@code com.steadtrack.project}、
 * {@code com.steadtrack.workitem}、{@code com.steadtrack.stats}。</p>
 *
 * <p>对外只通过 {@code com.steadtrack.user.api} 暴露查询端口与 DTO；P0 仅建立包边界。</p>
 */
package com.steadtrack.user;