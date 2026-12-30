// SPDX-License-Identifier: MIT
/**
 * 通知模块：站内通知的生成、查询、已读与清理（M3 N-01~N-04）。
 *
 * <p>允许依赖：{@code com.steadtrack.workitem}、{@code com.steadtrack.project}、
 * {@code com.steadtrack.user}、{@code com.steadtrack.common}。<br>
 * 禁止依赖：{@code com.steadtrack.auth}、{@code com.steadtrack.stats}。</p>
 *
 * <p>依赖方向的由来：通知生成需要读工作项（负责人/报告人）、校验项目成员
 * （{@code project_member}）、校验账号状态与通知偏好（user），
 * 而 workitem 只通过 {@code common.event} 单向发布事件，不反向依赖本模块。</p>
 */
package com.steadtrack.notification;
