// SPDX-License-Identifier: MIT
package com.steadtrack.release.spi;

import com.steadtrack.release.domain.ReleaseModels.DeliveryCandidate;
import java.util.List;

/**
 * 交付候选入池入口 SPI。
 *
 * <p>供 AI 自动化阶段（{@code ACCEPTANCE} 完成）及人工开发登记分支调用，
 * 将干净的源开发分支与不可变 {@code sourceSha} 写入发布内核候选池；
 * 若工作项已处于活跃联合迭代集内，仅同步更新候选元数据并标记 {@code SOURCE_UPDATED}，
 * 绝不静默漂移已锁定的清单版本。</p>
 */
public interface DeliveryCandidateIngress {

    /**
     * AI 验收通过后注册待集成交付单元命令。
     *
     * @param projectId 所属项目 ID
     * @param workItemId 工作项 ID
     * @param aiJobId 关联 AI 任务 ID
     * @param sourceBranch 源开发分支（如 {@code agent/STEADTRACK-43}）
     * @param sourceSha 完整 40 位源提交 SHA
     * @param changedFiles 规范化变更文件路径列表
     * @param acceptanceTestCommands 可复放的验收测试命令清单
     * @param acceptanceTestsRef 验收标准与测试结果引用摘要
     * @param requirementSpecRef 需求规格/工作项描述引用
     * @param actorId 触发/创建用户 ID
     */
    record AiCandidateCommand(
            long projectId,
            long workItemId,
            long aiJobId,
            String sourceBranch,
            String sourceSha,
            List<String> changedFiles,
            List<String> acceptanceTestCommands,
            String acceptanceTestsRef,
            String requirementSpecRef,
            Long actorId) {
    }

    /**
     * 人工开发登记待集成交付单元命令。
     *
     * @param projectId 所属项目 ID
     * @param workItemId 工作项 ID
     * @param submitterUserId 提交人用户 ID
     * @param sourceBranch 人工开发分支
     * @param sourceSha 源提交 SHA（为空时由服务端从 GitLab 解析分支当前 HEAD）
     * @param changedFiles 变更文件路径列表（可空）
     * @param acceptanceTestCommands 验收测试命令清单（可空）
     * @param acceptanceTestsRef 验收说明引用
     * @param requirementSpecRef 需求规格引用
     */
    record ManualCandidateCommand(
            long projectId,
            long workItemId,
            long submitterUserId,
            String sourceBranch,
            String sourceSha,
            List<String> changedFiles,
            List<String> acceptanceTestCommands,
            String acceptanceTestsRef,
            String requirementSpecRef) {
    }

    /**
     * 由 AI 自动化 {@code ACCEPTANCE} 阶段完成时注册或刷新候选交付单元。
     *
     * @param command AI 交付入池命令
     * @return 更新后的候选实体
     */
    DeliveryCandidate registerFromAiJob(AiCandidateCommand command);

    /**
     * 由人工开发者登记或刷新候选交付单元。
     *
     * @param command 人工交付入池命令
     * @return 更新后的候选实体
     */
    DeliveryCandidate registerManualCandidate(ManualCandidateCommand command);

    /**
     * 当工作项分支发生新提交时，若其正处于活跃联合迭代集，标记该成员 {@code SOURCE_UPDATED} 提示负责人显式同步。
     *
     * @param workItemId 工作项 ID
     * @param newSourceBranch 最新源分支名称
     * @param newSourceSha 最新源提交 SHA
     */
    void markSourceUpdatedIfActive(long workItemId, String newSourceBranch, String newSourceSha);
}
