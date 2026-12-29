// SPDX-License-Identifier: MIT
/**
 * 项目模块：项目 CRUD 与归档、成员与角色、状态配置、项目内编号序列。
 *
 * <p>允许依赖：{@code com.steadtrack.user}、{@code com.steadtrack.common}。<br>
 * 禁止依赖：{@code com.steadtrack.auth}、{@code com.steadtrack.workitem}、{@code com.steadtrack.stats}。</p>
 *
 * <p>通过 {@code com.steadtrack.project.api} 向 workitem/stats 暴露
 * ProjectAccessPort、SequencePort 等端口；P0 仅建立包边界。</p>
 */
package com.steadtrack.project;