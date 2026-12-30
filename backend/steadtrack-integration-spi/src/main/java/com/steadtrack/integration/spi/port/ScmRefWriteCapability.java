package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.model.BranchSnapshot;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.model.RepositoryCoordinates;

/**
 * SCM 引用写操作可选能力接口（对应 {@link com.steadtrack.integration.spi.capability.ProviderCapability#REF_WRITE}）。
 */
public interface ScmRefWriteCapability {

    /**
     * 基于指定起点创建新分支。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param branchName 新分支名称
     * @param startPoint 起点引用（分支、标签或提交 SHA）
     * @return 新创建分支的快照
     */
    BranchSnapshot createBranch(
            IntegrationCallContext ctx,
            RepositoryCoordinates repo,
            String branchName,
            String startPoint
    );

    /**
     * 删除指定分支。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param branchName 待删除分支名称
     */
    void deleteBranch(IntegrationCallContext ctx, RepositoryCoordinates repo, String branchName);

    /**
     * 在指定引用上创建标签。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param tagName 标签名称
     * @param targetRef 目标引用（分支或提交 SHA）
     * @param message 标签附注说明，可为 {@code null}
     */
    void createTag(
            IntegrationCallContext ctx,
            RepositoryCoordinates repo,
            String tagName,
            String targetRef,
            String message
    );
}
