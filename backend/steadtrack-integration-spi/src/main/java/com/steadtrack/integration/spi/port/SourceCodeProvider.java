package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.model.BranchSnapshot;
import com.steadtrack.integration.spi.model.CommitSnapshot;
import com.steadtrack.integration.spi.model.ConnectionCheckResult;
import com.steadtrack.integration.spi.model.FileDiffEntry;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.model.RepositoryCoordinates;
import com.steadtrack.integration.spi.plugin.IntegrationProvider;

import java.util.List;

/**
 * 源码托管平台（SCM）核心只读端口。
 *
 * <p>引用写操作、变更请求与提交状态回写等可选能力通过独立能力接口按需实现。
 */
public interface SourceCodeProvider extends IntegrationProvider {

    /**
     * 探测连接可用性、已授权限与支持能力。
     *
     * @param ctx 集成调用上下文
     * @return 连接健康检查结果
     */
    ConnectionCheckResult testConnection(IntegrationCallContext ctx);

    /**
     * 获取指定分支当前头部快照。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param branchName 分支名称
     * @return 分支快照
     */
    BranchSnapshot getBranchHead(IntegrationCallContext ctx, RepositoryCoordinates repo, String branchName);

    /**
     * 获取指定提交详情快照。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param commitSha 提交 SHA
     * @return 提交快照
     */
    CommitSnapshot getCommit(IntegrationCallContext ctx, RepositoryCoordinates repo, String commitSha);

    /**
     * 比较两个引用之间的文件差异列表。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param baseRef 基准引用（分支、标签或提交 SHA）
     * @param headRef 目标引用（分支、标签或提交 SHA）
     * @return 文件差异条目列表
     */
    List<FileDiffEntry> compareDiff(IntegrationCallContext ctx, RepositoryCoordinates repo, String baseRef, String headRef);

    /**
     * 列出仓库分支快照列表。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @return 分支快照列表
     */
    List<BranchSnapshot> listBranches(IntegrationCallContext ctx, RepositoryCoordinates repo);
}
