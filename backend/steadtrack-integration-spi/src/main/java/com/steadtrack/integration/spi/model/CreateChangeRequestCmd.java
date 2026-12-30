package com.steadtrack.integration.spi.model;

/**
 * 创建变更请求（MR/PR）命令。
 *
 * @param sourceBranch 源分支名称
 * @param targetBranch 目标分支名称
 * @param title 标题
 * @param description 描述正文
 * @param removeSourceBranch 合并后是否删除源分支
 */
public record CreateChangeRequestCmd(
        String sourceBranch,
        String targetBranch,
        String title,
        String description,
        boolean removeSourceBranch
) {
}
