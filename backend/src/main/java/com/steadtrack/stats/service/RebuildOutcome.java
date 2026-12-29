// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

/**
 * 单项目统计重建结果（内部模型，manual 接口再映射为响应 DTO）。
 *
 * @param projectKey    项目 key
 * @param projectName   项目名称
 * @param intervalRows  区间写入行数
 * @param durationMs    耗时（毫秒）
 * @param success       是否成功
 * @param errorSummary  失败摘要（成功时为 null）
 */
public record RebuildOutcome(String projectKey, String projectName, long intervalRows,
        long durationMs, boolean success, String errorSummary) {
}