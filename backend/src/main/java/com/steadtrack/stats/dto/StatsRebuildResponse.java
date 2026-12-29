// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import java.util.List;

/**
 * 手动重建响应（HTTP 202，返回时已同步执行完成）。
 */
public record StatsRebuildResponse(int calcVersion, List<RebuildProjectResult> projects) {
}