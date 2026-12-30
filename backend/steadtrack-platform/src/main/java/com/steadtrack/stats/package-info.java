// SPDX-License-Identifier: MIT
/**
 * 统计模块：重建 fact_state_interval 与 stat_daily、月度/年度/周期/逾期报表、CSV 导出。
 *
 * <p>允许依赖：{@code com.steadtrack.workitem}（只读）、{@code com.steadtrack.project}（只读视图）、
 * {@code com.steadtrack.user}、{@code com.steadtrack.common}。<br>
 * 禁止依赖：{@code com.steadtrack.auth}。</p>
 *
 * <p>不得写入 workitem/project 的表；P0 仅建立包边界。</p>
 */
package com.steadtrack.stats;