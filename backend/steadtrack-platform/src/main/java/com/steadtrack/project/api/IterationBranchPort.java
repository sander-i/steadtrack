// SPDX-License-Identifier: MIT
package com.steadtrack.project.api;

/**
 * 迭代基线分支校验端口：由 release 模块适配现有 GitLab 网关与项目仓库配置。
 */
public interface IterationBranchPort {

    /**
     * 项目是否已绑定仓库（repository_url 或 gitlab_project_id 非空）。
     */
    boolean repositoryConfigured(long projectId);

    /**
     * 查询分支 HEAD SHA；分支不存在、仓库未配置或查询失败时返回 null。
     */
    String resolveBranchHeadSha(long projectId, String branchName);
}
