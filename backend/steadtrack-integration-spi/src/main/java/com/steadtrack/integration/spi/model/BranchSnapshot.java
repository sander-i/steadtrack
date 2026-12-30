package com.steadtrack.integration.spi.model;

/**
 * 代码分支快照信息。
 *
 * @param name 分支名称
 * @param headSha 分支最新提交 SHA
 * @param treeSha 最新提交对应的 Tree SHA，可能为 {@code null}
 * @param protectedBranch 是否为受保护分支
 */
public record BranchSnapshot(
        String name,
        String headSha,
        String treeSha,
        boolean protectedBranch
) {
}
