package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.model.CommitStatusReport;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.model.RepositoryCoordinates;

/**
 * SCM 提交状态回写可选能力接口（对应 {@link com.steadtrack.integration.spi.capability.ProviderCapability#COMMIT_STATUS}）。
 */
public interface ScmCommitStatusCapability {

    /**
     * 向指定提交回写检查状态报告。
     *
     * @param ctx 集成调用上下文
     * @param repo 仓库坐标
     * @param commitSha 目标提交 SHA
     * @param report 提交状态报告
     */
    void publishCommitStatus(
            IntegrationCallContext ctx,
            RepositoryCoordinates repo,
            String commitSha,
            CommitStatusReport report
    );
}
