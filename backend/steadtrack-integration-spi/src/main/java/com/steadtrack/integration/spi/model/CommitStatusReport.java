package com.steadtrack.integration.spi.model;

/**
 * 提交状态回写报告。
 *
 * @param state 状态值（例如 {@code "pending"}、{@code "success"}、{@code "failed"}）
 * @param context 状态检查上下文名称
 * @param description 状态简要描述
 * @param targetUrl 关联详情跳转地址
 */
public record CommitStatusReport(
        String state,
        String context,
        String description,
        String targetUrl
) {
}
