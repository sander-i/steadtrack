// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

/**
 * 手动重建请求：{@code projectKey} 省略表示全部 ACTIVE 项目。
 */
public record StatsRebuildRequest(String projectKey) {
}