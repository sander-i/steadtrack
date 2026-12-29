// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseEventType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.dto.JointIterationDtos.RollbackJointIterationRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RollbackPayload;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseLifecycleListener;
import com.steadtrack.release.spi.ReleaseLifecycleListener.RolledBackEvent;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 联合迭代整体回滚编排服务。
 *
 * <p>核心职责：</p>
 * <ul>
 *   <li>校验目标集合处于 {@code PUBLISHED} 且存在未回滚的最新发布快照；</li>
 *   <li>含数据库迁移且未满足 Expand-Contract 兼容或标记 {@code FORWARD_FIX_ONLY} 时，
 *       强制拒绝盲目回滚并抛出 {@link ErrorCode#RELEASE_ROLLBACK_FORWARD_FIX_ONLY}；</li>
 *   <li>派发 {@code RELEASE_ROLLBACK} 原子作业并在完成后落库 {@code ROLLED_BACK}、
 *       {@code rollback_commit_sha}/{@code rollback_tag} 及通知生命周期监听器；</li>
 *   <li>提供回滚后安全二次重发防丢代码校验与重放指令生成（禁止直接重新合并曾被 revert 的旧分支）。</li>
 * </ul>
 */
@Service
public class ReleaseRollbackService {

    private static final Logger log = LoggerFactory.getLogger(ReleaseRollbackService.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private final ReleaseQueueRepository repository;
    private final ReleaseGitLabGateway gitLabGateway;
    private final ObjectMapper objectMapper;
    private final List<ReleaseLifecycleListener> lifecycleListeners;

    /**
     * 构造函数。
     *
     * @param repository 发布队列仓库
     * @param gitLabGateway GitLab 网关
     * @param objectMapper JSON 序列化器
     * @param lifecycleListeners 生命周期监听器列表（可空）
     */
    @Autowired
    public ReleaseRollbackService(
            ReleaseQueueRepository repository,
            ReleaseGitLabGateway gitLabGateway,
            ObjectMapper objectMapper,
            @Autowired(required = false) List<ReleaseLifecycleListener> lifecycleListeners) {
        this.repository = repository;
        this.gitLabGateway = gitLabGateway;
        this.objectMapper = objectMapper;
        this.lifecycleListeners = lifecycleListeners == null
                ? List.of() : List.copyOf(lifecycleListeners);
    }

    /**
     * 触发联合迭代集整体回滚结果。
     */
    public record RollbackDispatchResult(
            JointIteration jointIteration,
            ReleaseSnapshot snapshot,
            ReleaseRun run) {
    }

    /**
     * 回滚后二次重发防丢代码安全重放计划。
     */
    public record SafeReapplyPlan(
            boolean requiresReplay,
            long rolledBackSnapshotId,
            String rolledBackReleaseTag,
            String rollbackCommitSha,
            String latestBaseRef,
            String latestBaseSha,
            String itemKey,
            String recommendedBranch,
            String originalCommitSha,
            String warning,
            List<String> gitCommands) {
    }

    /**
     * 触发以联合迭代集为单位的整体回滚，校验迁移安全门禁并派发 {@code RELEASE_ROLLBACK} 作业。
     *
     * @param jiId 联合迭代集 ID
     * @param request 回滚请求
     * @param actorId 触发用户 ID
     * @return 派发结果（含快照与执行器运行作业）
     */
    @Transactional(rollbackFor = Exception.class)
    public RollbackDispatchResult triggerRollback(long jiId, RollbackJointIterationRequest request,
            long actorId) {
        // 固定锁序：joint_iteration -> joint_iteration_revision -> joint_iteration_release_snapshot
        JointIteration ji = repository.lockJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        if (ji.getStatus() != JointIterationStatus.PUBLISHED) {
            throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                    "仅 PUBLISHED 状态的联合迭代集允许触发整体回滚，当前状态：" + ji.getStatus().label());
        }

        ReleaseSnapshot snapshot = repository.lockReleaseSnapshotByJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_SNAPSHOT_NOT_FOUND,
                        "未找到联合迭代集 " + ji.getJointIterationKey() + " 的发布快照"));
        if (snapshot.isRolledBack()) {
            throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                    "该发布快照已完成回滚，禁止重复触发");
        }

        ManifestRevision rev = repository.findRevision(snapshot.getRevisionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
        List<JointIterationMember> members = repository.listMembers(rev.getId());

        // 含 DB 迁移且未满足 Expand-Contract 或标记 FORWARD_FIX_ONLY 时，强制拒绝盲目回滚
        enforceRollbackSafetyGate(snapshot, rev, members);

        boolean artifactOnly = request != null && Boolean.TRUE.equals(request.artifactOnly());
        String reason = request == null ? null : trimToNull(request.reason());
        if (reason == null) {
            reason = "用户触发联合迭代集 " + ji.getJointIterationKey() + " 整体回滚";
        }

        String targetArtifactRef = null;
        if (snapshot.getPreviousReleaseSnapshotId() != null) {
            targetArtifactRef = repository.findReleaseSnapshotById(
                            snapshot.getPreviousReleaseSnapshotId())
                    .map(ReleaseSnapshot::getReleaseArtifactRef)
                    .orElse(null);
        }

        ProjectReleasePolicy policy = repository.findProjectReleasePolicy(ji.getProjectId());
        String rollbackTag = "rollback/" + ji.getJointIterationKey();
        String rollbackBranch = artifactOnly
                ? null : "rollback/ji-" + jiId + "/" + Instant.now().getEpochSecond();

        RollbackPayload payload = new RollbackPayload(
                buildRepoContext(ji.getProjectId()),
                snapshot.getBaseRef(),
                snapshot.getReleaseCommitSha(),
                policy.getMergeStrategy(),
                snapshot.getRollbackMode(),
                artifactOnly,
                rollbackBranch,
                rollbackTag,
                targetArtifactRef,
                reason);

        Optional<ReleaseRun> activeRollback = repository.findActiveRunByType(
                jiId, rev.getId(), ReleaseRunType.RELEASE_ROLLBACK);
        if (activeRollback.isPresent()) {
            return new RollbackDispatchResult(ji, snapshot, activeRollback.get());
        }

        ReleaseRun run = new ReleaseRun();
        run.setJointIterationId(ji.getId());
        run.setRevisionId(rev.getId());
        run.setRevision(rev.getRevision());
        run.setProjectId(ji.getProjectId());
        run.setRunType(ReleaseRunType.RELEASE_ROLLBACK);
        run.setStatus(ReleaseRunStatus.QUEUED);
        run.setAttempt(1);
        run.setPayload(toMap(payload));
        // 带随机后缀配合局部活跃唯一索引，允许回滚失败后再次重试触发
        run.setIdempotencyKey("rollback-" + jiId + "-snap-" + snapshot.getId()
                + "-" + UUID.randomUUID());
        run.setCreatedBy(actorId);

        ReleaseRun savedRun = repository.insertRun(run);
        appendEvent(ji, rev, ReleaseEventType.ROLLBACK_STARTED, actorId,
                "触发整体回滚（方式：" + (artifactOnly ? "仅回切制品" : "制品回切 + 代码 revert") + "）",
                Map.of("runId", savedRun.getId(),
                        "snapshotId", snapshot.getId(),
                        "rollbackTag", rollbackTag,
                        "artifactOnly", artifactOnly));

        return new RollbackDispatchResult(ji, snapshot, savedRun);
    }

    /**
     * 完成整体回滚并更新快照、集合状态、审计流水与下游监听器。
     *
     * @param jiId 联合迭代集 ID
     * @param rollbackCommitSha 代码回滚提交 SHA（仅制品回切时可为空）
     * @param rollbackTag 回滚标签（为空时使用 {@code rollback/JI-<id>}）
     * @param restoredArtifactRef 恢复的稳定制品引用
     * @param reason 回滚原因
     * @param actorId 触发人用户 ID
     * @return 更新后的发布快照
     */
    @Transactional(rollbackFor = Exception.class)
    public ReleaseSnapshot completeRollback(long jiId, String rollbackCommitSha,
            String rollbackTag, String restoredArtifactRef, String reason, Long actorId) {
        JointIteration ji = repository.lockJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        ReleaseSnapshot snapshot = repository.lockReleaseSnapshotByJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_SNAPSHOT_NOT_FOUND));

        if (snapshot.isRolledBack() && ji.getStatus() == JointIterationStatus.ROLLED_BACK) {
            return snapshot;
        }

        String effectiveTag = Optional.ofNullable(trimToNull(rollbackTag))
                .orElse("rollback/" + ji.getJointIterationKey());
        String effectiveCommit = trimToNull(rollbackCommitSha);
        String effectiveArtifact = trimToNull(restoredArtifactRef);
        if (effectiveArtifact == null && snapshot.getPreviousReleaseSnapshotId() != null) {
            effectiveArtifact = repository.findReleaseSnapshotById(
                            snapshot.getPreviousReleaseSnapshotId())
                    .map(ReleaseSnapshot::getReleaseArtifactRef)
                    .orElse(null);
        }

        // 事务提交后再调用 GitLab 补打回滚标签，绝不持 DB 锁阻塞外部 HTTP
        if (effectiveCommit != null) {
            final long projectId = ji.getProjectId();
            final String jiKey = ji.getJointIterationKey();
            runAfterCommit(() -> {
                try {
                    gitLabGateway.createTag(projectId, effectiveTag, effectiveCommit,
                            "Rollback " + jiKey
                                    + (reason == null ? "" : ": " + reason));
                } catch (RuntimeException ex) {
                    log.warn("回滚打标签失败 jiId={} tag={} err={}",
                            jiId, effectiveTag, ex.getMessage());
                }
            });
        }

        repository.markReleaseSnapshotRolledBack(snapshot.getId(), effectiveCommit, effectiveTag,
                effectiveArtifact, reason, actorId);
        repository.markJointIterationRolledBack(jiId, actorId);
        repository.deactivateMembersByJointIteration(jiId);

        List<Long> workItemIds = repository.listWorkItemIdsByRevision(snapshot.getRevisionId());
        ReleaseSnapshot updated = repository.findReleaseSnapshotById(snapshot.getId())
                .orElse(snapshot);
        updated.setWorkItemIds(workItemIds);

        appendEvent(ji, null, ReleaseEventType.ROLLED_BACK, actorId,
                "联合迭代集 " + ji.getJointIterationKey() + " 已完成整体回滚（Tag: " + effectiveTag + "）",
                Map.of("snapshotId", snapshot.getId(),
                        "rollbackCommitSha", nullToEmpty(effectiveCommit),
                        "rollbackTag", effectiveTag,
                        "restoredArtifactRef", nullToEmpty(effectiveArtifact)));

        OffsetDateTime rolledBackAt = updated.getRolledBackAt() != null
                ? updated.getRolledBackAt() : OffsetDateTime.now(SHANGHAI);
        RolledBackEvent event = new RolledBackEvent(
                updated.getId(),
                ji.getId(),
                ji.getJointIterationKey(),
                ji.getProjectId(),
                ji.getProjectKey(),
                updated.getBaseRef(),
                updated.getRollbackMode(),
                effectiveCommit,
                effectiveTag,
                effectiveArtifact,
                reason,
                workItemIds,
                actorId,
                rolledBackAt);

        for (ReleaseLifecycleListener listener : lifecycleListeners) {
            try {
                listener.onJointIterationRolledBack(event);
            } catch (RuntimeException ex) {
                log.warn("回滚完成监听器回调失败 jiId={} listener={} err={}",
                        jiId, listener.getClass().getSimpleName(), ex.getMessage());
            }
        }
        return updated;
    }

    /**
     * 处理 {@code RELEASE_ROLLBACK} 作业执行失败事件（保留 {@code PUBLISHED} 状态并记录审计事件）。
     *
     * @param jiId 联合迭代集 ID
     * @param revisionId 版本 ID
     * @param errorCode 错误码
     * @param errorMessage 错误详情
     * @param actorId 操作人 ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void handleRollbackRunFailed(long jiId, long revisionId, String errorCode,
            String errorMessage, Long actorId) {
        JointIteration ji = repository.lockJointIteration(jiId).orElse(null);
        if (ji == null) {
            return;
        }
        ManifestRevision rev = repository.findRevision(revisionId).orElse(null);
        appendEvent(ji, rev, ReleaseEventType.ROLLBACK_FAILED, actorId,
                "整体回滚失败 [" + nullToEmpty(errorCode) + "]：" + nullToEmpty(errorMessage),
                Map.of("errorCode", nullToEmpty(errorCode)));
    }

    /**
     * 校验待入集/二次重发的工作项源提交是否曾被整体回滚（{@code git revert}）；
     * 若命中则禁止直接合并旧分支，抛出包含安全重放指引的业务异常或返回重放计划。
     *
     * @param workItemId 工作项 ID
     * @param itemKey 工作项编号
     * @param candidateSourceSha 候选源提交 SHA
     * @return 若曾被回滚且仍沿用旧分支提交则返回需要安全重放的计划，否则返回空
     */
    public Optional<SafeReapplyPlan> checkSafeReapplyRequirement(long workItemId, String itemKey,
            String candidateSourceSha) {
        Optional<ReleaseSnapshot> rolledBackOpt =
                repository.findLatestRolledBackSnapshotForWorkItem(workItemId);
        if (rolledBackOpt.isEmpty()) {
            return Optional.empty();
        }
        ReleaseSnapshot snap = rolledBackOpt.get();
        List<JointIterationMember> members = repository.listMembers(snap.getRevisionId());
        Optional<JointIterationMember> matched = members.stream()
                .filter(m -> m.getWorkItemId() == workItemId)
                .findFirst();
        if (matched.isEmpty()) {
            return Optional.empty();
        }
        JointIterationMember oldMember = matched.get();
        String normalizedCandidate = trimToNull(candidateSourceSha);
        // 仅当新提交 SHA 仍然等于曾被发布后又被 revert 的 sourceSha/effectiveSha 时，判定存在静默丢代码风险
        boolean reusingRevertedCommit = normalizedCandidate == null
                || normalizedCandidate.equalsIgnoreCase(oldMember.getSourceSha())
                || normalizedCandidate.equalsIgnoreCase(oldMember.getEffectiveSha());
        if (!reusingRevertedCommit) {
            return Optional.empty();
        }

        String latestBaseSha = Optional.ofNullable(
                        gitLabGateway.getBranchHeadSha(snap.getProjectId(), snap.getBaseRef()))
                .orElse(snap.getRollbackCommitSha());
        String safeItemKey = Optional.ofNullable(trimToNull(itemKey))
                .orElse(oldMember.getItemKey());
        return Optional.of(buildSafeReapplyPlan(snap, oldMember, safeItemKey, latestBaseSha));
    }

    /**
     * 为已回滚的联合迭代集生成全部成员的安全二次重发重放指令（防止 Git revert-merge 静默丢代码）。
     *
     * @param rolledBackJiId 已回滚的联合迭代集 ID
     * @return 每个成员的安全重放计划列表
     */
    public List<SafeReapplyPlan> generateSafeReapplyPlansForJointIteration(long rolledBackJiId) {
        ReleaseSnapshot snap = repository.findReleaseSnapshotByJointIteration(rolledBackJiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_SNAPSHOT_NOT_FOUND));
        if (!snap.isRolledBack()) {
            throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                    "仅已回滚的联合迭代集需要生成安全重放计划");
        }
        String latestBaseSha = Optional.ofNullable(
                        gitLabGateway.getBranchHeadSha(snap.getProjectId(), snap.getBaseRef()))
                .orElse(snap.getRollbackCommitSha());
        List<JointIterationMember> members = repository.listMembers(snap.getRevisionId());
        List<SafeReapplyPlan> plans = new ArrayList<>();
        for (JointIterationMember m : members) {
            plans.add(buildSafeReapplyPlan(snap, m, m.getItemKey(), latestBaseSha));
        }
        return plans;
    }

    // ------------------------------------------------------------------
    // 内部规则与辅助
    // ------------------------------------------------------------------

    private static void enforceRollbackSafetyGate(ReleaseSnapshot snapshot, ManifestRevision rev,
            List<JointIterationMember> members) {
        if (snapshot.getRollbackMode() == RollbackMode.FORWARD_FIX_ONLY) {
            throw new BusinessException(ErrorCode.RELEASE_ROLLBACK_FORWARD_FIX_ONLY,
                    "发布快照标记为 FORWARD_FIX_ONLY（含不可逆变更），禁止盲目回滚，请走向前修复流程");
        }
        boolean hasDbMigrationFile = members.stream()
                .filter(m -> m.getChangedFiles() != null)
                .flatMap(m -> m.getChangedFiles().stream())
                .anyMatch(ReleaseRollbackService::isDbMigrationPath);
        if (!hasDbMigrationFile && rev.getValidationReport() != null) {
            hasDbMigrationFile = Boolean.TRUE.equals(
                    rev.getValidationReport().get("containsDbMigration"));
        }
        if (hasDbMigrationFile) {
            boolean expandContractVerified = rev.getValidationReport() != null
                    && Boolean.TRUE.equals(rev.getValidationReport().get("expandContractVerified"));
            if (!expandContractVerified) {
                throw new BusinessException(ErrorCode.RELEASE_ROLLBACK_FORWARD_FIX_ONLY,
                        "本次发布包含数据库迁移文件且未通过 Expand-Contract 向后兼容校验，禁止盲目回滚");
            }
        }
    }

    private static boolean isDbMigrationPath(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.contains("/db/migration/")
                || normalized.startsWith("db/migration/")
                || (normalized.endsWith(".sql") && normalized.contains("migration"));
    }

    private static SafeReapplyPlan buildSafeReapplyPlan(ReleaseSnapshot snap,
            JointIterationMember oldMember, String itemKey, String latestBaseSha) {
        String baseTarget = Optional.ofNullable(trimToNull(latestBaseSha))
                .orElse(snap.getBaseRef());
        String baseShort = baseTarget.length() > 12 ? baseTarget.substring(0, 12) : baseTarget;
        String recommendedBranch = "reapply/" + itemKey.toLowerCase(Locale.ROOT)
                + "-from-" + baseShort;
        String origSha = oldMember.getSourceSha();
        List<String> commands = List.of(
                "git fetch origin",
                "git checkout -b " + recommendedBranch + " " + baseTarget,
                "git cherry-pick " + origSha + "  # 如原分支含多笔提交请使用范围 "
                        + snap.getBaseShaBeforeRelease() + ".." + origSha,
                "git push -u origin " + recommendedBranch);
        String warning = "严禁直接重新合并曾被回滚（" + snap.getRollbackTag() + "）的旧分支 `"
                + oldMember.getSourceBranch()
                + "`，否则 Git 将因共同祖先已包含原提交而静默丢弃代码。请基于最新基线重放生成新提交 SHA 后再入集。";
        return new SafeReapplyPlan(
                true,
                snap.getId(),
                snap.getReleaseTag(),
                snap.getRollbackCommitSha(),
                snap.getBaseRef(),
                latestBaseSha,
                itemKey,
                recommendedBranch,
                origSha,
                warning,
                commands);
    }

    private RepoContext buildRepoContext(long projectId) {
        Optional<ProjectWorkspaceInfo> wsOpt = repository.findProjectWorkspace(projectId);
        if (wsOpt.isEmpty()) {
            return new RepoContext("", "", null, null);
        }
        ProjectWorkspaceInfo ws = wsOpt.get();
        return new RepoContext(
                nullToEmpty(ws.repositoryUrl()),
                nullToEmpty(ws.gitlabProjectId()),
                trimToNull(ws.workspacePath()),
                trimToNull(ws.previewUrlTemplate()));
    }

    private void appendEvent(JointIteration ji, ManifestRevision rev, String eventType,
            Long actorId, String message, Map<String, Object> data) {
        JointIterationEvent event = new JointIterationEvent();
        event.setJointIterationId(ji.getId());
        event.setRevisionId(rev == null ? null : rev.getId());
        event.setRevision(rev == null ? null : rev.getRevision());
        event.setProjectId(ji.getProjectId());
        event.setEventType(eventType);
        event.setActorId(actorId);
        event.setMessage(message);
        event.setData(data == null ? Map.of() : data);
        repository.appendEvent(event);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(Object value) {
        return objectMapper.convertValue(value, LinkedHashMap.class);
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
