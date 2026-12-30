// SPDX-License-Identifier: MIT
package com.steadtrack.release.spi;

import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 联合迭代发布生命周期回调 SPI。
 *
 * <p>供 {@code com.steadtrack.ai}、{@code com.steadtrack.workitem} 或通知模块订阅发布内核事件，
 * 在保持 {@code com.steadtrack.release} 内核独立的前提下完成跨模块联动收口（例如批量更新工作项状态、
 * 写入发布快照评论、关闭旧单任务 MR、回滚重开工作项等）。</p>
 */
public interface ReleaseLifecycleListener {

    /**
     * 联合迭代集原子发布成功事件。
     *
     * @param snapshotId 发布快照 ID
     * @param jointIterationId 联合迭代集 ID
     * @param jointIterationKey 联合迭代集业务键（如 {@code JI-12}）
     * @param projectId 所属项目 ID
     * @param projectKey 所属项目 Key
     * @param frozenRevision 已发布的清单版本号
     * @param baseRef 目标基线引用
     * @param releaseCommitSha 原子发布提交 SHA
     * @param verifiedTreeSha 树对象校验 SHA
     * @param releaseTag 发布标签
     * @param releaseArtifactRef 生产制品引用
     * @param workItemIds 包含的全部工作项 ID 列表
     * @param publishedBy 发布触发人/审批人用户 ID
     * @param publishedAt 发布完成时间
     */
    record PublishedEvent(
            long snapshotId,
            long jointIterationId,
            String jointIterationKey,
            long projectId,
            String projectKey,
            int frozenRevision,
            String baseRef,
            String releaseCommitSha,
            String verifiedTreeSha,
            String releaseTag,
            String releaseArtifactRef,
            List<Long> workItemIds,
            Long publishedBy,
            OffsetDateTime publishedAt) {
    }

    /**
     * 联合迭代集整体回滚完成事件。
     *
     * @param snapshotId 原发布快照 ID
     * @param jointIterationId 联合迭代集 ID
     * @param jointIterationKey 联合迭代集业务键
     * @param projectId 所属项目 ID
     * @param projectKey 所属项目 Key
     * @param baseRef 目标基线引用
     * @param rollbackMode 回滚模式
     * @param rollbackCommitSha 回滚提交 SHA（仅制品回切时可为空）
     * @param rollbackTag 回滚标签
     * @param rollbackArtifactRef 回滚后恢复的稳定制品引用
     * @param reason 回滚原因
     * @param workItemIds 受影响的成员工作项 ID 列表
     * @param rolledBackBy 触发回滚用户 ID
     * @param rolledBackAt 回滚完成时间
     */
    record RolledBackEvent(
            long snapshotId,
            long jointIterationId,
            String jointIterationKey,
            long projectId,
            String projectKey,
            String baseRef,
            RollbackMode rollbackMode,
            String rollbackCommitSha,
            String rollbackTag,
            String rollbackArtifactRef,
            String reason,
            List<Long> workItemIds,
            Long rolledBackBy,
            OffsetDateTime rolledBackAt) {
    }

    /**
     * 成员状态变更事件（冲突命中、依赖失效、源分支更新等）。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param jointIterationKey 联合迭代集业务键
     * @param projectId 所属项目 ID
     * @param revision 清单版本号
     * @param workItemId 成员工作项 ID
     * @param itemKey 工作项编号
     * @param memberStatus 最新成员状态
     * @param conflictFiles 冲突文件列表（无冲突为空列表）
     * @param latestSourceSha 源分支最新 SHA（源分支更新事件时非空）
     * @param detail 可读说明
     */
    record MemberStateEvent(
            long jointIterationId,
            String jointIterationKey,
            long projectId,
            int revision,
            long workItemId,
            String itemKey,
            MemberStatus memberStatus,
            List<String> conflictFiles,
            String latestSourceSha,
            String detail) {
    }

    /**
     * 联合迭代集发布成功回调。
     *
     * @param event 发布成功事件载荷
     */
    default void onJointIterationPublished(PublishedEvent event) {
    }

    /**
     * 联合迭代集整体回滚回调。
     *
     * @param event 整体回滚事件载荷
     */
    default void onJointIterationRolledBack(RolledBackEvent event) {
    }

    /**
     * 成员冲突、依赖失效或源分支更新回调。
     *
     * @param event 成员状态事件载荷
     */
    default void onMemberConflictOrUpdated(MemberStateEvent event) {
    }
}
