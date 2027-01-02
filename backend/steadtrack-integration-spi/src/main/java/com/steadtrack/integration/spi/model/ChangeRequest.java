package com.steadtrack.integration.spi.model;

/**
 * 变更请求（MR/PR）快照模型。
 *
 * @param externalId 外部平台唯一标识（例如 iid 或 number 字符串）
 * @param displayRef 展示用短引用（例如 {@code "!42"} 或 {@code "#42"}）
 * @param webUrl 变更请求页面地址
 * @param state 归一化状态
 * @param sourceBranch 源分支名
 * @param targetBranch 目标分支名
 * @param sourceSha 源分支当前头部提交 SHA
 * @param hasConflicts 是否存在合并冲突
 * @param rawStatus 外部平台原始状态文本
 */
public record ChangeRequest(
        String externalId,
        String displayRef,
        String webUrl,
        String state,
        String sourceBranch,
        String targetBranch,
        String sourceSha,
        boolean hasConflicts,
        String rawStatus
) {
}
