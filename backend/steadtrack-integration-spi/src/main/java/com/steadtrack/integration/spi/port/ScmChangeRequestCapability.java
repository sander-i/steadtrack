package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.model.ChangeRequest;
import com.steadtrack.integration.spi.model.CreateChangeRequestCmd;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.model.MergeChangeRequestCmd;
import com.steadtrack.integration.spi.model.MergeOutcome;
import com.steadtrack.integration.spi.model.RepositoryCoordinates;

import java.util.Optional;

/**
 * SCM 变更请求（MR/PR）可选能力接口（对应 {@link com.steadtrack.integration.spi.capability.ProviderCapability#CHANGE_REQUEST}）。
 */
public interface ScmChangeRequestCapability {

    /**
     * 查询指定源分支到目标分支的开启中变更请求。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param sourceBranch 源分支名称
     * @param targetBranch 目标分支名称
     * @return 若存在则返回对应变更请求，否则返回 {@link Optional#empty()}
     */
    Optional<ChangeRequest> findOpenChangeRequest(
            IntegrationCallContext ctx,
            RepositoryCoordinates repo,
            String sourceBranch,
            String targetBranch
    );

    /**
     * 创建新的变更请求，若已存在同源同目标开启中的变更请求则幂等复用。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param cmd 创建变更请求命令
     * @return 创建或复用的变更请求
     */
    ChangeRequest createOrReuseChangeRequest(
            IntegrationCallContext ctx,
            RepositoryCoordinates repo,
            CreateChangeRequestCmd cmd
    );

    /**
     * 关闭指定变更请求。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param externalId 外部变更请求标识
     */
    void closeChangeRequest(IntegrationCallContext ctx, RepositoryCoordinates repo, String externalId);

    /**
     * 合并指定变更请求。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param cmd 合并命令（可携带期望源头 SHA 以保障原子性）
     * @return 合并操作结果
     */
    MergeOutcome mergeChangeRequest(
            IntegrationCallContext ctx,
            RepositoryCoordinates repo,
            MergeChangeRequestCmd cmd
    );
}
