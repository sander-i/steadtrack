// SPDX-License-Identifier: MIT
/**
 * 工作项模块：需求/Bug/任务 CRUD、状态流转与事件、评论、父子关系、批量操作、筛选查询。
 *
 * <p>允许依赖：{@code com.steadtrack.project}、{@code com.steadtrack.user}、
 * {@code com.steadtrack.common}。<br>
 * 禁止依赖：{@code com.steadtrack.auth}、{@code com.steadtrack.stats}。</p>
 *
 * <p>通过 {@code com.steadtrack.workitem.api} 向 stats 暴露只读事实查询端口；P0 仅建立包边界。</p>
 */
package com.steadtrack.workitem;