package com.steadtrack.integration.spi.model;

/**
 * 合并变更请求（MR/PR）命令。
 *
 * @param externalId 外部变更请求标识
 * @param expectedSourceSha 期望的源分支头提交 SHA（用于原子防竞态合并）
 * @param strategy 合并策略（例如 {@code "merge"}、{@code "squash"}、{@code "rebase"}）
 * @param mergeWhenChecksPass 是否在检查全部通过后自动合并
 * @param commitMessage 自定义合并提交说明，可为 {@code null}
 * @param removeSourceBranch 合并后是否删除源分支
 */
public record MergeChangeRequestCmd(
        String externalId,
        String expectedSourceSha,
        String strategy,
        boolean mergeWhenChecksPass,
        String commitMessage,
        boolean removeSourceBranch
) {
}
