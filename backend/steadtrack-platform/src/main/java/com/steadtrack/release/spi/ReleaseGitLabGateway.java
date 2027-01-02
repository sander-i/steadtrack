// SPDX-License-Identifier: MIT
package com.steadtrack.release.spi;

import com.steadtrack.integration.spi.model.BranchSnapshot;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import java.util.List;

/**
 * 联合迭代发布 GitLab 交互网关 SPI。
 *
 * <p>约束：</p>
 * <ul>
 *   <li>任何实现严禁在日志、异常消息或返回值中泄露访问令牌或凭据；</li>
 *   <li>集成分支 {@code integration/<ji_id>/r<rev>} 在派生构建后即视为只读，
 *       仅在版本被取代或发布完成清理时由受控流程删除；</li>
 *   <li>合并操作必须强制支持 {@code expectedSourceSha} 与 {@code treeSha} 断言，
 *       确保“验证的是什么，发布的就是什么”。</li>
 * </ul>
 */
public interface ReleaseGitLabGateway {

    /**
     * 合并结果状态分类。
     */
    enum MergeResultStatus {
        MERGED,
        CONFLICT,
        PIPELINE_PENDING,
        SHA_MISMATCH,
        FAILED
    }

    /**
     * GitLab 分支快照。
     */
    record BranchInfo(
            String name,
            String headSha,
            String treeSha,
            boolean protectedBranch) {
    }

    /** 复用源码集成 SPI 的分支快照，另保留 GitLab 标出的默认分支。 */
    record BranchList(String defaultBranch, List<BranchSnapshot> branches) {
    }

    /** 按可选关键词查询远程分支，配置缺失或查询失败时抛出业务异常。 */
    BranchList listBranches(long projectId, String keyword);

    /**
     * GitLab Merge Request 快照。
     */
    record MrInfo(
            long iid,
            String url,
            String state,
            String sourceBranch,
            String targetBranch,
            String sourceSha,
            boolean hasConflicts,
            String detailedMergeStatus) {
    }

    /**
     * 创建或复用 Merge Request 请求参数。
     */
    record CreateMrCommand(
            long projectId,
            String sourceBranch,
            String targetBranch,
            String title,
            String description,
            boolean removeSourceBranch) {
    }

    /**
     * 创建/确保 Merge Request 结果。
     */
    record CreateMrResult(
            boolean success,
            MrInfo mr,
            boolean created,
            String message) {

        public static CreateMrResult ok(MrInfo mr, boolean created) {
            return new CreateMrResult(true, mr, created, null);
        }

        public static CreateMrResult failed(String message) {
            return new CreateMrResult(false, null, false, message);
        }
    }

    /**
     * 合并 Merge Request 请求参数。
     */
    record MergeMrCommand(
            long projectId,
            long mrIid,
            String expectedSourceSha,
            MergeStrategy mergeStrategy,
            boolean mergeWhenPipelineSucceeds,
            String commitMessage,
            boolean removeSourceBranch) {
    }

    /**
     * 合并调用结果。
     */
    record MergeResult(
            MergeResultStatus status,
            List<String> conflictFiles,
            boolean hasConflicts,
            String detailedMergeStatus,
            String mergeCommitSha,
            String mergeTreeSha,
            String message) {
    }

    /**
     * 提交间单文件差异摘要。
     */
    record FileDiffEntry(
            String oldPath,
            String newPath,
            boolean newFile,
            boolean deletedFile,
            boolean renamedFile,
            String diff) {
    }

    /**
     * 查询远端分支最新 HEAD 提交 SHA；分支不存在或未配置 GitLab 时返回 {@code null}。
     *
     * @param projectId SteadTrack 项目 ID
     * @param branchName 分支名（支持 {@code refs/heads/...} 或短分支名）
     * @return 40 位提交 SHA，不存在或不可用时返回 {@code null}
     */
    String getBranchHeadSha(long projectId, String branchName);

    /**
     * 查询指定提交对应的 Git tree SHA（等价于 {@code git rev-parse <sha>^{tree}}）。
     *
     * @param projectId SteadTrack 项目 ID
     * @param commitSha 提交 SHA
     * @return 40 位树对象 SHA，查询失败时返回 {@code null}
     */
    String getCommitTreeSha(long projectId, String commitSha);

    /**
     * 基于指定提交或引用创建远端分支。
     *
     * @param projectId SteadTrack 项目 ID
     * @param branchName 新分支名
     * @param refSha 起点提交 SHA 或引用
     * @return 创建后的分支快照
     */
    BranchInfo createBranch(long projectId, String branchName, String refSha);

    /**
     * 删除远端临时分支（如旧版本 {@code integration/*} 或已消费 {@code resolve/*} 分支）。
     *
     * @param projectId SteadTrack 项目 ID
     * @param branchName 分支名
     */
    void deleteBranch(long projectId, String branchName);

    /**
     * 查找已打开的 {@code sourceBranch -> targetBranch} Merge Request。
     *
     * @param projectId SteadTrack 项目 ID
     * @param sourceBranch 源分支名
     * @param targetBranch 目标分支名
     * @return 匹配的 MR 快照，不存在时返回 {@code null}
     */
    MrInfo findMergeRequest(long projectId, String sourceBranch, String targetBranch);

    /**
     * 创建或复用指向目标基线的 Merge Request。
     *
     * @param command 创建 MR 参数
     * @return 创建/复用结果
     */
    CreateMrResult createMergeRequest(CreateMrCommand command);

    /**
     * 关闭指定 Merge Request（用于旧 Revision 被取代或取消时）。
     *
     * @param projectId SteadTrack 项目 ID
     * @param mrIid GitLab MR IID
     * @param note 关闭附言
     */
    void closeMergeRequest(long projectId, long mrIid, String note);

    /**
     * 原子合入 Merge Request，强制校验期望源分支 SHA 与合并策略。
     *
     * @param command 合并请求参数
     * @return 合并结果（含合并后的 commit SHA 与 tree SHA）
     */
    MergeResult mergeMergeRequest(MergeMrCommand command);

    /**
     * 在指定提交上创建不可变 Git Tag（如 {@code release/JI-12-r3} 或 {@code rollback/JI-12}）。
     *
     * @param projectId SteadTrack 项目 ID
     * @param tagName 标签名
     * @param refSha 目标提交 SHA
     * @param message 标签附注信息
     */
    void createTag(long projectId, String tagName, String refSha, String message);

    /**
     * 获取两个提交之间的文件变更与 Diff 列表（用于冲突分析、敏感路径校验与审核展示）。
     *
     * @param projectId SteadTrack 项目 ID
     * @param fromSha 基准提交 SHA
     * @param toSha 目标提交 SHA
     * @return 文件差异条目列表
     */
    List<FileDiffEntry> getFileDiff(long projectId, String fromSha, String toSha);
}
