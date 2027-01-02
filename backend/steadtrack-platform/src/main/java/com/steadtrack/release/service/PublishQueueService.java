// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.QueueDriftPolicy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseEventType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.dto.JointIterationDtos.PublishQueueEntry;
import com.steadtrack.release.dto.JointIterationDtos.PublishQueueResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PublishPayload;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PublishResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectInfo;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.spi.PublishQueueAdvanceEvent;
import com.steadtrack.release.spi.ReleaseArtifactPromotionPort;
import com.steadtrack.release.spi.ReleaseArtifactPromotionPort.PromotionRequest;
import com.steadtrack.release.spi.ReleaseArtifactPromotionPort.PromotionResult;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseGitLabGateway.MergeMrCommand;
import com.steadtrack.release.spi.ReleaseGitLabGateway.MergeResult;
import com.steadtrack.release.spi.ReleaseGitLabGateway.MergeResultStatus;
import com.steadtrack.release.spi.ReleaseLifecycleListener;
import com.steadtrack.release.spi.ReleaseLifecycleListener.PublishedEvent;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 联合迭代串行发布队列与原子发布服务。
 *
 * <p>核心并发安全与不可妥协不变量：</p>
 * <ul>
 *   <li><b>全服务唯一锁序</b>：永远先获取 {@code lockBranchPublishQueue(projectId, normalizeBaseRef(baseRef))}，
 *       再锁定 {@code joint_iteration -> joint_iteration_revision -> joint_iteration_run -> release_snapshot}，
 *       彻底消除 AB-BA 死锁；</li>
 *   <li><b>短事务隔离</b>：外部 GitLab HTTP 探测、合并及分支/Tag 清理均置于 DB 事务锁外或
 *       {@code afterCommit()} 中执行，防止网络阻塞持锁；</li>
 *   <li><b>树哈希强校验</b>：断言远端 {@code base_ref} HEAD 与合并后 {@code release_commit^{tree} == verified_tree_sha}，
 *       失配立即阻断并安全退回队列状态；</li>
 *   <li><b>队列自动推进与防雪崩</b>：队头退出/失败/取消后立即推进下一个 {@code QUEUED} 集合；
 *       基线前进时统一委托 {@link JointIterationService#bumpRevision} 派生 {@code r+1} 并通过专列
 *       {@code inherited_baseline_risk_level} 防护高风险提级。</li>
 * </ul>
 */
@Service
public class PublishQueueService {

    private static final Logger log = LoggerFactory.getLogger(PublishQueueService.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private final ReleaseQueueRepository repository;
    private final ReleaseGitLabGateway gitLabGateway;
    private final ConflictResolutionService conflictResolutionService;
    private final JointIterationService jointIterationService;
    private final ObjectMapper objectMapper;
    private final List<ReleaseLifecycleListener> lifecycleListeners;
    private final ReleaseArtifactPromotionPort artifactPromotionPort;
    private final String targetEnvironment;
    private final TransactionTemplate txTemplate;

    /**
     * 主构造函数（Spring 自动装配）。
     */
    @Autowired
    public PublishQueueService(
            ReleaseQueueRepository repository,
            ReleaseGitLabGateway gitLabGateway,
            ConflictResolutionService conflictResolutionService,
            JointIterationService jointIterationService,
            ObjectMapper objectMapper,
            @Autowired(required = false) List<ReleaseLifecycleListener> lifecycleListeners,
            @Autowired(required = false) PlatformTransactionManager transactionManager,
            @Autowired(required = false) ReleaseArtifactPromotionPort artifactPromotionPort,
            @Value("${steadtrack.release.artifact-promote.target-environment:production}")
            String targetEnvironment) {
        this.repository = repository;
        this.gitLabGateway = gitLabGateway;
        this.conflictResolutionService = conflictResolutionService;
        this.jointIterationService = jointIterationService;
        this.objectMapper = objectMapper;
        this.lifecycleListeners = lifecycleListeners == null
                ? List.of() : List.copyOf(lifecycleListeners);
        this.artifactPromotionPort = artifactPromotionPort;
        this.targetEnvironment = targetEnvironment == null || targetEnvironment.isBlank()
                ? "production" : targetEnvironment.trim();
        if (transactionManager != null) {
            TransactionTemplate tpl = new TransactionTemplate(transactionManager);
            tpl.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.txTemplate = tpl;
        } else {
            this.txTemplate = null;
        }
    }

    /**
     * 兼容构造器（供无显式事务管理器的单元测试直接调用）。
     */
    public PublishQueueService(
            ReleaseQueueRepository repository,
            ReleaseGitLabGateway gitLabGateway,
            ConflictResolutionService conflictResolutionService,
            JointIterationService jointIterationService,
            ObjectMapper objectMapper,
            List<ReleaseLifecycleListener> lifecycleListeners) {
        this(repository, gitLabGateway, conflictResolutionService, jointIterationService,
                objectMapper, lifecycleListeners, null, null, "production");
    }

    /**
     * 带制品晋升端口的测试构造器。
     */
    public PublishQueueService(
            ReleaseQueueRepository repository,
            ReleaseGitLabGateway gitLabGateway,
            ConflictResolutionService conflictResolutionService,
            JointIterationService jointIterationService,
            ObjectMapper objectMapper,
            List<ReleaseLifecycleListener> lifecycleListeners,
            ReleaseArtifactPromotionPort artifactPromotionPort,
            String targetEnvironment) {
        this(repository, gitLabGateway, conflictResolutionService, jointIterationService,
                objectMapper, lifecycleListeners, null, artifactPromotionPort, targetEnvironment);
    }

    private record PublishPreemptContext(
            JointIteration ji,
            ManifestRevision rev,
            ProjectReleasePolicy policy) {
    }

    private record PublishAbortOutcome(
            ErrorCode errorCode,
            String message) {
    }

    /**
     * 审批冻结门禁并可选立即入串行发布队列。
     *
     * <p>远端 {@code base_ref} HEAD 探测在获取 DB 事务锁前完成，入队后遵循统一锁序并自动尝试推进队头。</p>
     *
     * @param jiId 联合迭代集 ID
     * @param requestedRevision 目标清单版本号（为空时使用集合 {@code currentRevision}）
     * @param enqueueImmediately 是否立即入发布队列（默认 {@code true}）
     * @param note 审批备注
     * @param actorId 审批操作人 ID
     * @return 更新后的联合迭代集实体
     */
    public JointIteration freezeAndEnqueue(long jiId, Integer requestedRevision,
            Boolean enqueueImmediately, String note, long actorId) {
        if (actorId <= 0L) {
            throw new BusinessException(ErrorCode.RELEASE_APPROVAL_REQUIRED,
                    "冻结发布必须由有效操作人执行审批");
        }
        // 1. 事务外无锁读取基线信息并执行外部 GitLab HTTP 基线校验，不阻塞队列锁
        JointIteration probe = repository.findJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(probe.getBaseRef());
        int probeRevNum = requestedRevision != null ? requestedRevision : probe.getCurrentRevision();
        ManifestRevision probeRev = repository.findRevisionByNumber(jiId, probeRevNum)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
        String remoteHead = gitLabGateway.getBranchHeadSha(probe.getProjectId(), normalizedBaseRef);
        if (remoteHead != null && !remoteHead.equalsIgnoreCase(probeRev.getBaseSha())) {
            throw new BusinessException(ErrorCode.RELEASE_BASE_SHA_DRIFT,
                    "目标基线分支已前进至 " + abbreviate(remoteHead)
                            + "，当前清单基线为 " + abbreviate(probeRev.getBaseSha())
                            + "，请先拉齐基线并重验");
        }

        // 2. 短事务内遵循唯一锁序：lockBranchPublishQueue -> joint_iteration -> revision
        boolean enqueue = enqueueImmediately == null || enqueueImmediately;
        return executeInTx(() -> {
            repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
            JointIteration ji = lockJointIterationAndVerifyBranch(
                    jiId, probe.getProjectId(), normalizedBaseRef);
            if (ji.getStatus() != JointIterationStatus.DRAFT
                    && ji.getStatus() != JointIterationStatus.ACTIVE
                    && ji.getStatus() != JointIterationStatus.FROZEN) {
                throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                        "当前联合迭代集状态为 " + ji.getStatus().label() + "，不允许冻结审批");
            }

            int targetRevNum = requestedRevision != null
                    ? requestedRevision : ji.getCurrentRevision();
            ManifestRevision revSnapshot = repository.findRevisionByNumber(jiId, targetRevNum)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
            ManifestRevision rev = repository.lockRevision(revSnapshot.getId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));

            boolean alreadyFrozen = rev.getStatus() == ManifestRevisionStatus.FROZEN
                    && ji.getStatus() == JointIterationStatus.FROZEN;
            if (!alreadyFrozen) {
                conflictResolutionService.validateFreezable(rev.getId());
            }

            RiskLevel effectiveRisk =
                    RiskLevel.max(rev.getRuleRiskLevel(), rev.getSuggestedRiskLevel());
            if (effectiveRisk.severity() > rev.getRiskLevel().severity()) {
                throw new BusinessException(ErrorCode.RELEASE_RISK_DOWNGRADE_FORBIDDEN,
                        "检测到清单风险等级被非授权降级，已阻断冻结");
            }
            ProjectReleasePolicy policy = repository.findProjectReleasePolicy(ji.getProjectId());
            if (effectiveRisk == RiskLevel.LOW && policy.isRequireApprovalForLowRisk()
                    && actorId <= 0L) {
                throw new BusinessException(ErrorCode.RELEASE_APPROVAL_REQUIRED);
            }

            repository.updateRevisionFrozen(rev.getId(), actorId, trimToNull(note));

            JointIterationStatus targetJiStatus = enqueue
                    ? JointIterationStatus.QUEUED : JointIterationStatus.FROZEN;
            Integer queuePos = enqueue
                    ? repository.nextQueuePosition(ji.getProjectId(), normalizedBaseRef) : null;
            OffsetDateTime enqueuedAt = enqueue ? OffsetDateTime.now(SHANGHAI) : null;
            repository.updateJointIterationFrozenState(jiId, targetJiStatus, rev.getRevision(),
                    queuePos, enqueuedAt, actorId);

            appendEvent(ji, rev, ReleaseEventType.FROZEN_AND_ENQUEUED, actorId,
                    enqueue ? "审批冻结清单 r" + rev.getRevision() + " 并进入发布队列第 " + queuePos + " 位"
                            : "审批冻结清单 r" + rev.getRevision(),
                    Map.of("revision", rev.getRevision(), "riskLevel", effectiveRisk.name(),
                            "enqueued", enqueue,
                            "queuePosition", queuePos == null ? 0 : queuePos));

            if (enqueue) {
                dispatchNextPublishIfIdleLocked(ji.getProjectId(), normalizedBaseRef, actorId);
            }
            return repository.findJointIteration(jiId).orElse(ji);
        });
    }

    /**
     * 解冻并退出串行发布队列；出队后立即触发推进同分支下一排队集合。
     *
     * @param jiId 联合迭代集 ID
     * @param reason 解冻原因
     * @param actorId 操作人 ID
     * @return 更新后的联合迭代集实体
     */
    @Transactional(rollbackFor = Exception.class)
    public JointIteration unfreeze(long jiId, String reason, long actorId) {
        JointIteration probe = repository.findJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(probe.getBaseRef());

        // 唯一锁序：lockBranchPublishQueue -> joint_iteration -> revision
        repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
        JointIteration ji = lockJointIterationAndVerifyBranch(
                jiId, probe.getProjectId(), normalizedBaseRef);
        if (ji.getStatus() == JointIterationStatus.PUBLISHING) {
            throw new BusinessException(ErrorCode.RELEASE_QUEUE_LOCK_BUSY,
                    "联合迭代集正在发布中，禁止解冻");
        }
        if (ji.getStatus() != JointIterationStatus.FROZEN
                && ji.getStatus() != JointIterationStatus.QUEUED) {
            throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                    "仅 FROZEN 或 QUEUED 状态允许解冻，当前状态：" + ji.getStatus().label());
        }

        if (ji.getFrozenRevision() != null) {
            Optional<ManifestRevision> revOpt =
                    repository.findRevisionByNumber(jiId, ji.getFrozenRevision());
            if (revOpt.isPresent()) {
                ManifestRevision rev = repository.lockRevision(revOpt.get().getId()).orElse(null);
                if (rev != null && rev.getStatus() == ManifestRevisionStatus.FROZEN) {
                    repository.updateRevisionStatus(rev.getId(), ManifestRevisionStatus.READY, null);
                }
            }
        }
        repository.cancelQueuedRunsByType(jiId, ReleaseRunType.RELEASE_PUBLISH);
        repository.updateJointIterationFrozenState(jiId, JointIterationStatus.ACTIVE,
                null, null, null, actorId);
        repository.resequencePublishQueue(ji.getProjectId(), normalizedBaseRef);

        String msg = trimToNull(reason) == null
                ? "已解冻并退出发布队列" : "已解冻并退出发布队列：" + trimToNull(reason);
        appendEvent(ji, null, ReleaseEventType.UNFROZEN_DEQUEUED, actorId, msg, Map.of());

        // 出队释放空位后，推进同分支下一个 QUEUED 集合
        dispatchNextPublishIfIdleLocked(ji.getProjectId(), normalizedBaseRef, actorId);
        return repository.findJointIteration(jiId).orElse(ji);
    }

    /**
     * 监听联合迭代集取消或变更退回产生的队列推进事件，在事务提交后检查并推进下一个 {@code QUEUED} 集合。
     *
     * @param event 发布队列推进通知事件
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPublishQueueAdvance(PublishQueueAdvanceEvent event) {
        if (event == null || event.projectId() <= 0L
                || event.baseRef() == null || event.baseRef().isBlank()) {
            return;
        }
        try {
            dispatchNextPublishIfIdle(event.projectId(), event.baseRef(), null);
        } catch (RuntimeException ex) {
            log.warn("响应 PublishQueueAdvanceEvent 推进队列失败 projectId={} baseRef={} reason={} err={}",
                    event.projectId(), event.baseRef(), event.reason(), ex.getMessage());
        }
    }

    /**
     * 若项目目标基线发布队列当前空闲，则自动锁定队头 {@code QUEUED} 集合进入 {@code PUBLISHING}
     * 并派发 {@code RELEASE_PUBLISH} 原子作业。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     * @param actorId 触发人 ID
     * @return 新派发的发布作业（队列为空或已有发布中集合时返回空）
     */
    public Optional<ReleaseRun> dispatchNextPublishIfIdle(long projectId, String baseRef,
            Long actorId) {
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(baseRef);
        return executeInTx(() -> dispatchNextPublishIfIdleLocked(
                projectId, normalizedBaseRef, actorId));
    }

    /**
     * 已持有分支队列锁时推进队头（严禁在此锁内发起阻塞型 GitLab HTTP 请求）。
     */
    private Optional<ReleaseRun> dispatchNextPublishIfIdleLocked(long projectId,
            String normalizedBaseRef, Long actorId) {
        repository.lockBranchPublishQueue(projectId, normalizedBaseRef);
        if (repository.findPublishingByBranch(projectId, normalizedBaseRef).isPresent()) {
            return Optional.empty();
        }
        List<JointIteration> queued = repository.listQueuedByBranch(projectId, normalizedBaseRef);
        if (queued.isEmpty()) {
            return Optional.empty();
        }
        JointIteration headSnapshot = queued.get(0);
        JointIteration head = repository.lockJointIteration(headSnapshot.getId()).orElse(null);
        if (head == null || head.getStatus() != JointIterationStatus.QUEUED
                || head.getFrozenRevision() == null) {
            return Optional.empty();
        }
        ManifestRevision revSnapshot = repository.findRevisionByNumber(
                head.getId(), head.getFrozenRevision()).orElse(null);
        if (revSnapshot == null) {
            return Optional.empty();
        }
        ManifestRevision rev = repository.lockRevision(revSnapshot.getId()).orElse(null);
        if (rev == null || rev.getStatus() != ManifestRevisionStatus.FROZEN) {
            return Optional.empty();
        }

        // 若该版本尚有活跃 RELEASE_PUBLISH run 则不重复派发
        Optional<ReleaseRun> existingRun = repository.findActiveRunByType(
                head.getId(), rev.getId(), ReleaseRunType.RELEASE_PUBLISH);
        if (existingRun.isPresent()) {
            repository.markJointIterationPublishing(head.getId(), actorId);
            return existingRun;
        }

        repository.markJointIterationPublishing(head.getId(), actorId);
        ProjectReleasePolicy policy = repository.findProjectReleasePolicy(projectId);
        ReleaseRun run = buildPublishRun(head, rev, policy, actorId);
        ReleaseRun saved = repository.insertRun(run);
        appendEvent(head, rev, ReleaseEventType.PUBLISH_STARTED, actorId,
                "获取目标分支发布锁，开始原子发布 r" + rev.getRevision(),
                Map.of("runId", saved.getId(), "baseSha", rev.getBaseSha(),
                        "expectedTreeSha", nullToEmpty(rev.getVerifiedTreeSha())));
        return Optional.of(saved);
    }

    /**
     * 通过服务端直调 GitLab 网关完成原子发布（三段式短事务：抢锁 -> 事务外 GitLab HTTP -> 校验落库及 afterCommit 清理）。
     *
     * @param jiId 联合迭代集 ID
     * @param actorId 操作人 ID
     * @return 不可变发布快照
     */
    public ReleaseSnapshot executeAtomicPublishViaGateway(long jiId, long actorId) {
        JointIteration probe = repository.findJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(probe.getBaseRef());

        // 短事务 1：抢占分支发布互斥锁并标记 PUBLISHING
        PublishPreemptContext ctx = executeInTx(() -> {
            repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
            JointIteration ji = lockJointIterationAndVerifyBranch(
                    jiId, probe.getProjectId(), normalizedBaseRef);
            if (ji.getStatus() != JointIterationStatus.FROZEN
                    && ji.getStatus() != JointIterationStatus.QUEUED
                    && ji.getStatus() != JointIterationStatus.PUBLISHING) {
                throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                        "当前状态不允许执行原子发布：" + ji.getStatus().label());
            }
            if (ji.getFrozenRevision() == null) {
                throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE, "缺少已冻结版本号");
            }
            Optional<JointIteration> otherPublishing =
                    repository.findPublishingByBranch(ji.getProjectId(), normalizedBaseRef);
            if (otherPublishing.isPresent() && otherPublishing.get().getId() != jiId) {
                throw new BusinessException(ErrorCode.RELEASE_QUEUE_LOCK_BUSY,
                        "当前分支正在发布 " + otherPublishing.get().getJointIterationKey());
            }

            ManifestRevision revSnapshot = repository
                    .findRevisionByNumber(jiId, ji.getFrozenRevision())
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
            ManifestRevision rev = repository.lockRevision(revSnapshot.getId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));

            if (rev.getMrIid() == null || rev.getVerifiedTreeSha() == null
                    || rev.getVerifiedTreeSha().isBlank()) {
                throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                        "缺少集成分支 MR 或已验证 treeSha，无法执行原子发布");
            }
            if (ji.getStatus() != JointIterationStatus.PUBLISHING) {
                repository.markJointIterationPublishing(jiId, actorId);
            }
            ProjectReleasePolicy policy = repository.findProjectReleasePolicy(ji.getProjectId());
            return new PublishPreemptContext(ji, rev, policy);
        });

        JointIteration ji = ctx.ji();
        ManifestRevision rev = ctx.rev();
        ProjectReleasePolicy policy = ctx.policy();

        // 事务外执行外部 GitLab HTTP 调用（不持有数据库连接或行锁）
        String remoteHead = gitLabGateway.getBranchHeadSha(ji.getProjectId(), normalizedBaseRef);
        if (remoteHead != null && !remoteHead.equalsIgnoreCase(rev.getBaseSha())) {
            String msg = "原子发布前检测到目标基线分支已前进：期望 " + abbreviate(rev.getBaseSha())
                    + "，远端当前为 " + abbreviate(remoteHead);
            abortPublishInShortTx(jiId, rev.getId(), ji.getProjectId(), normalizedBaseRef,
                    actorId, ErrorCode.RELEASE_BASE_SHA_DRIFT, msg);
            throw new BusinessException(ErrorCode.RELEASE_BASE_SHA_DRIFT, msg);
        }

        String releaseTag = buildReleaseTag(ji, rev);
        MergeResult mergeResult = gitLabGateway.mergeMergeRequest(new MergeMrCommand(
                ji.getProjectId(),
                rev.getMrIid(),
                rev.getIntegrationHeadSha(),
                policy.getMergeStrategy(),
                false,
                "Release " + ji.getJointIterationKey() + " r" + rev.getRevision(),
                false));
        if (mergeResult.status() == MergeResultStatus.SHA_MISMATCH) {
            String msg = "集成候选分支头提交变化：" + nullToEmpty(mergeResult.message());
            abortPublishInShortTx(jiId, rev.getId(), ji.getProjectId(), normalizedBaseRef,
                    actorId, ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
            throw new BusinessException(ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
        }
        if (mergeResult.status() != MergeResultStatus.MERGED
                || mergeResult.mergeCommitSha() == null
                || mergeResult.mergeCommitSha().isBlank()) {
            String msg = "GitLab 原子合入失败：" + nullToEmpty(mergeResult.message());
            abortPublishInShortTx(jiId, rev.getId(), ji.getProjectId(), normalizedBaseRef,
                    actorId, ErrorCode.RELEASE_GITLAB_ERROR, msg);
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, msg);
        }

        String releaseCommitSha = mergeResult.mergeCommitSha();
        String actualTreeSha = trimToNull(mergeResult.mergeTreeSha());
        if (actualTreeSha == null) {
            actualTreeSha = gitLabGateway.getCommitTreeSha(ji.getProjectId(), releaseCommitSha);
        }
        final String verifiedActualTree = actualTreeSha;

        // 短事务 2a：仅执行树哈希断言；若失配在短事务内退回后抛出
        PublishAbortOutcome[] abortHolder = new PublishAbortOutcome[1];
        executeInTx(() -> {
            repository.lockBranchPublishQueue(ji.getProjectId(), normalizedBaseRef);
            JointIteration lockedJi = lockJointIterationAndVerifyBranch(
                    jiId, ji.getProjectId(), normalizedBaseRef);
            ManifestRevision lockedRev = repository.lockRevision(rev.getId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));

            if (verifiedActualTree == null
                    || !verifiedActualTree.equalsIgnoreCase(lockedRev.getVerifiedTreeSha())) {
                String msg = "发布提交树哈希校验失败：期望 "
                        + abbreviate(lockedRev.getVerifiedTreeSha())
                        + "，实际 " + abbreviate(verifiedActualTree);
                abortPublishLocked(lockedJi, lockedRev, actorId,
                        ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
                abortHolder[0] = new PublishAbortOutcome(ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
            }
            return null;
        });
        if (abortHolder[0] != null) {
            throw new BusinessException(abortHolder[0].errorCode(), abortHolder[0].message());
        }

        // 事务外创建发布 Tag：Tag 失败不得写入 PUBLISHED 快照，保留未完成/可重试状态与事件
        String tagMessage = "Joint iteration release " + ji.getJointIterationKey()
                + " r" + rev.getRevision();
        try {
            gitLabGateway.createTag(ji.getProjectId(), releaseTag, releaseCommitSha, tagMessage);
        } catch (RuntimeException ex) {
            String msg = "创建发布 Tag " + releaseTag + " 失败："
                    + safeErrorMessage(ex);
            recordPublishTagFailure(jiId, rev.getId(), ji.getProjectId(), normalizedBaseRef,
                    actorId, releaseTag, releaseCommitSha, verifiedActualTree, null, msg);
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, msg);
        }

        // 事务外晋升制品：未配置端口或失败时 fail closed，不得落 PUBLISHED 快照
        PromotionOutcome promotion = promoteArtifactOrThrow(jiId, rev.getId(), ji.getProjectId(),
                normalizedBaseRef, actorId, rev.getArtifactRef(), releaseTag, releaseCommitSha,
                verifiedActualTree, true);

        // 短事务 2b：Tag 与制品晋升均已成功，落库 PUBLISHED 快照并完成发布收尾
        ReleaseSnapshot saved = executeInTx(() -> {
            repository.lockBranchPublishQueue(ji.getProjectId(), normalizedBaseRef);
            JointIteration lockedJi = lockJointIterationAndVerifyBranch(
                    jiId, ji.getProjectId(), normalizedBaseRef);
            ManifestRevision lockedRev = repository.lockRevision(rev.getId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
            if (lockedRev.getStatus() == ManifestRevisionStatus.PUBLISHED) {
                return repository.findReleaseSnapshotByJointIteration(jiId)
                        .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
            }
            if (lockedRev.getStatus() != ManifestRevisionStatus.FROZEN) {
                throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                        "清单版本状态不允许收口发布：" + lockedRev.getStatus());
            }
            return finalizePublishedSnapshotLocked(
                    lockedJi, lockedRev, releaseCommitSha, verifiedActualTree,
                    releaseTag, promotion.promotedArtifactRef(), promotion.deploymentReceipt(),
                    actorId);
        });
        return saved;
    }

    private record PromotionOutcome(String promotedArtifactRef, String deploymentReceipt) {
    }

    /**
     * 调用制品晋升端口并校验结果；未配置实现、返回不完整或抛异常均 fail closed。
     *
     * @param recordFailureInTx 是否在失败时记录可重试事件（网关路径需要；执行器路径由上层失败处理落库）
     */
    private PromotionOutcome promoteArtifactOrThrow(long jiId, long revisionId, long projectId,
            String normalizedBaseRef, Long actorId, String artifactRef, String releaseTag,
            String releaseCommitSha, String verifiedTreeSha, boolean recordFailureInTx) {
        String safeArtifact = trimToNull(artifactRef);
        String safeTag = trimToNull(releaseTag);
        String safeSha = trimToNull(releaseCommitSha);
        String failure;
        if (safeArtifact == null) {
            failure = "缺少已验证的构建产物引用，无法执行制品晋升";
        } else if (artifactPromotionPort == null) {
            failure = "未配置制品晋升适配器（ReleaseArtifactPromotionPort），发布已阻断";
        } else {
            try {
                PromotionResult result = artifactPromotionPort.promote(new PromotionRequest(
                        safeArtifact, safeTag, safeSha, targetEnvironment));
                String promotedRef = result == null ? null : trimToNull(result.promotedArtifactRef());
                String receipt = result == null ? null : trimToNull(result.deploymentReceipt());
                if (promotedRef == null || receipt == null) {
                    failure = "制品晋升适配器未返回生产制品引用或部署回执";
                } else {
                    return new PromotionOutcome(promotedRef, receipt);
                }
            } catch (RuntimeException ex) {
                failure = "制品晋升失败：" + safeErrorMessage(ex);
            }
        }
        String msg = failure.length() > 400 ? failure.substring(0, 400) : failure;
        if (recordFailureInTx) {
            recordPublishFailure(jiId, revisionId, projectId, normalizedBaseRef, actorId,
                    ReleaseEventType.PUBLISH_PROMOTE_FAILED, releaseTag, releaseCommitSha,
                    verifiedTreeSha, safeArtifact, msg);
        }
        throw new BusinessException(ErrorCode.RELEASE_ARTIFACT_PROMOTION_FAILED, msg);
    }

    /**
     * 发布 Tag 失败后的安全重试：只补打 Tag 并完成 PUBLISHED 快照收尾，绝不重复 merge MR。
     *
     * @param jiId 联合迭代集 ID
     * @param actorId 操作人 ID
     * @return 不可变发布快照
     */
    public ReleaseSnapshot retryPublishTagAndFinalize(long jiId, Long actorId) {
        JointIteration probe = repository.findJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        if (probe.getStatus() != JointIterationStatus.PUBLISHING) {
            throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                    "仅待完成 Tag 收尾的发布中集合允许重试，当前状态：" + probe.getStatus().label());
        }
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(probe.getBaseRef());

        List<JointIterationEvent> events = repository.listEvents(jiId);
        JointIterationEvent failureEvent = null;
        for (JointIterationEvent e : events) {
            if (ReleaseEventType.PUBLISH_TAG_FAILED.equals(e.getEventType())
                    || ReleaseEventType.PUBLISH_PROMOTE_FAILED.equals(e.getEventType())) {
                failureEvent = e;
            }
        }
        if (failureEvent == null || failureEvent.getData() == null) {
            throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                    "未找到待重试的发布 Tag 失败记录");
        }
        Map<String, Object> data = failureEvent.getData();
        long revisionId = failureEvent.getRevisionId() != null
                ? failureEvent.getRevisionId()
                : repository.findRevisionByNumber(jiId, probe.getFrozenRevision() == null
                                ? probe.getCurrentRevision() : probe.getFrozenRevision())
                        .map(ManifestRevision::getId)
                        .orElseThrow(() -> new BusinessException(
                                ErrorCode.RELEASE_REVISION_NOT_FOUND));
        String releaseCommitSha = textValue(data.get("releaseCommitSha"));
        String verifiedTreeSha = textValue(data.get("verifiedTreeSha"));
        if (releaseCommitSha == null || verifiedTreeSha == null) {
            throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                    "发布 Tag 失败记录缺少提交或树哈希信息，无法重试收尾");
        }
        ManifestRevision probeRev = repository.findRevision(revisionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
        String releaseTag = Optional.ofNullable(textValue(data.get("releaseTag")))
                .orElseGet(() -> buildReleaseTag(probe, probeRev));
        String artifactRef = Optional.ofNullable(textValue(data.get("artifactRef")))
                .orElse(probeRev.getArtifactRef());
        String tagMessage = "Joint iteration release " + probe.getJointIterationKey()
                + " r" + probeRev.getRevision();

        try {
            gitLabGateway.createTag(probe.getProjectId(), releaseTag, releaseCommitSha,
                    tagMessage);
        } catch (RuntimeException ex) {
            String msg = "重试创建发布 Tag " + releaseTag + " 失败：" + safeErrorMessage(ex);
            recordPublishTagFailure(jiId, revisionId, probe.getProjectId(), normalizedBaseRef,
                    actorId, releaseTag, releaseCommitSha, verifiedTreeSha, artifactRef, msg);
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, msg);
        }

        PromotionOutcome promotion = promoteArtifactOrThrow(jiId, revisionId,
                probe.getProjectId(), normalizedBaseRef, actorId, artifactRef, releaseTag,
                releaseCommitSha, verifiedTreeSha, true);

        return executeInTx(() -> {
            repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
            JointIteration lockedJi = lockJointIterationAndVerifyBranch(
                    jiId, probe.getProjectId(), normalizedBaseRef);
            ManifestRevision lockedRev = repository.lockRevision(revisionId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
            if (lockedRev.getStatus() == ManifestRevisionStatus.PUBLISHED) {
                return repository.findReleaseSnapshotByJointIteration(jiId)
                        .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
            }
            if (lockedRev.getStatus() != ManifestRevisionStatus.FROZEN) {
                throw new BusinessException(ErrorCode.RELEASE_INVALID_STATE,
                        "清单版本状态不允许收口发布：" + lockedRev.getStatus());
            }
            if (!verifiedTreeSha.equalsIgnoreCase(trimToNull(lockedRev.getVerifiedTreeSha()))) {
                throw new BusinessException(ErrorCode.RELEASE_TREE_SHA_MISMATCH,
                        "重试收尾前校验树哈希失配，拒绝继续发布");
            }
            return finalizePublishedSnapshotLocked(
                    lockedJi, lockedRev, releaseCommitSha, verifiedTreeSha,
                    releaseTag, promotion.promotedArtifactRef(), promotion.deploymentReceipt(),
                    actorId);
        });
    }

    private void recordPublishTagFailure(long jiId, long revisionId, long projectId,
            String normalizedBaseRef, Long actorId, String releaseTag, String releaseCommitSha,
            String verifiedTreeSha, String artifactRef, String failureMessage) {
        recordPublishFailure(jiId, revisionId, projectId, normalizedBaseRef, actorId,
                ReleaseEventType.PUBLISH_TAG_FAILED, releaseTag, releaseCommitSha,
                verifiedTreeSha, artifactRef, failureMessage);
    }

    private void recordPublishFailure(long jiId, long revisionId, long projectId,
            String normalizedBaseRef, Long actorId, String eventType, String releaseTag,
            String releaseCommitSha, String verifiedTreeSha, String artifactRef,
            String failureMessage) {
        executeInTx(() -> {
            repository.lockBranchPublishQueue(projectId, normalizedBaseRef);
            JointIteration lockedJi = repository.lockJointIteration(jiId).orElse(null);
            ManifestRevision lockedRev = repository.lockRevision(revisionId).orElse(null);
            if (lockedJi == null || lockedRev == null) {
                return null;
            }
            if (lockedRev.getStatus() == ManifestRevisionStatus.PUBLISHED) {
                return null;
            }
            repository.updateRevisionStatus(lockedRev.getId(), ManifestRevisionStatus.FROZEN,
                    failureMessage);
            appendEvent(lockedJi, lockedRev, eventType, actorId,
                    failureMessage,
                    Map.of("releaseCommitSha", nullToEmpty(releaseCommitSha),
                            "verifiedTreeSha", nullToEmpty(verifiedTreeSha),
                            "releaseTag", nullToEmpty(releaseTag),
                            "artifactRef", nullToEmpty(
                                    artifactRef != null ? artifactRef
                                            : lockedRev.getArtifactRef()),
                            "targetEnvironment", targetEnvironment,
                            "failureReason", nullToEmpty(failureMessage),
                            "retryable", true));
            return null;
        });
    }

    private static String textValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String safeErrorMessage(RuntimeException ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        return message.length() > 400 ? message.substring(0, 400) : message;
    }


    /**
     * 执行器完成 {@code RELEASE_PUBLISH} 作业后的树哈希强校验与发布收口。
     *
     * @param jiId 联合迭代集 ID
     * @param revisionId 清单版本 ID
     * @param publishResult 执行器回传结果
     * @param actorId 触发/审批人 ID
     * @return 不可变发布快照
     */
    public ReleaseSnapshot completePublishFromExecutor(long jiId, long revisionId,
            PublishResult publishResult, Long actorId) {
        JointIteration probe = repository.findJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(probe.getBaseRef());

        // 事务外预先探测远端提交树哈希（如有需要），避免持锁发 HTTP
        String preFetchedRemoteTree = null;
        if (publishResult != null && publishResult.published()
                && trimToNull(publishResult.releaseCommitSha()) != null) {
            preFetchedRemoteTree = gitLabGateway.getCommitTreeSha(
                    probe.getProjectId(), publishResult.releaseCommitSha().trim());
        }
        final String remoteTreeSha = preFetchedRemoteTree;

        PublishAbortOutcome[] abortHolder = new PublishAbortOutcome[1];
        String[] meta = new String[4];
        boolean[] alreadyPublished = new boolean[1];
        ReleaseSnapshot[] existingSnapshot = new ReleaseSnapshot[1];
        executeInTx(() -> {
            repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
            JointIteration ji = lockJointIterationAndVerifyBranch(
                    jiId, probe.getProjectId(), normalizedBaseRef);
            ManifestRevision rev = repository.lockRevision(revisionId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));

            if (rev.getStatus() == ManifestRevisionStatus.PUBLISHED) {
                alreadyPublished[0] = true;
                existingSnapshot[0] = repository.findReleaseSnapshotByJointIteration(jiId)
                        .orElse(null);
                return null;
            }

            if (publishResult == null || !publishResult.published()
                    || trimToNull(publishResult.releaseCommitSha()) == null) {
                String msg = "执行器未返回有效的发布提交 SHA";
                abortPublishLocked(ji, rev, actorId, ErrorCode.RELEASE_GITLAB_ERROR, msg);
                abortHolder[0] = new PublishAbortOutcome(ErrorCode.RELEASE_GITLAB_ERROR, msg);
                return null;
            }

            String releaseCommitSha = publishResult.releaseCommitSha().trim();
            String expectedTree = trimToNull(rev.getVerifiedTreeSha());
            if (expectedTree == null) {
                String msg = "冻结清单版本缺少 verified_tree_sha，禁止发布";
                abortPublishLocked(ji, rev, actorId, ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
                abortHolder[0] = new PublishAbortOutcome(ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
                return null;
            }

            String reportedTree = trimToNull(publishResult.verifiedTreeSha());
            if (reportedTree == null || !expectedTree.equalsIgnoreCase(reportedTree)) {
                String msg = "发布提交树哈希与已验证树哈希不匹配：期望 " + abbreviate(expectedTree)
                        + "，回传 " + abbreviate(reportedTree);
                abortPublishLocked(ji, rev, actorId, ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
                abortHolder[0] = new PublishAbortOutcome(ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
                return null;
            }
            if (remoteTreeSha != null && !expectedTree.equalsIgnoreCase(remoteTreeSha)) {
                String msg = "远端发布提交树哈希校验失配：期望 " + abbreviate(expectedTree)
                        + "，远端 " + abbreviate(remoteTreeSha);
                abortPublishLocked(ji, rev, actorId, ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
                abortHolder[0] = new PublishAbortOutcome(ErrorCode.RELEASE_TREE_SHA_MISMATCH, msg);
                return null;
            }

            String releaseTag = Optional.ofNullable(trimToNull(publishResult.releaseTag()))
                    .orElseGet(() -> buildReleaseTag(ji, rev));
            String artifactRef = Optional.ofNullable(trimToNull(publishResult.artifactRef()))
                    .orElse(rev.getArtifactRef());
            meta[0] = releaseCommitSha;
            meta[1] = reportedTree;
            meta[2] = releaseTag;
            meta[3] = artifactRef;
            return null;
        });

        if (abortHolder[0] != null) {
            throw new BusinessException(abortHolder[0].errorCode(), abortHolder[0].message());
        }
        if (alreadyPublished[0]) {
            if (existingSnapshot[0] == null) {
                throw new BusinessException(ErrorCode.RELEASE_NOT_FOUND);
            }
            return existingSnapshot[0];
        }

        // 事务外通过晋升端口完成制品晋升；未配置或失败即 fail closed
        PromotionOutcome promotion = promoteArtifactOrThrow(jiId, revisionId,
                probe.getProjectId(), normalizedBaseRef, actorId, meta[3], meta[2], meta[0],
                meta[1], false);

        return executeInTx(() -> {
            repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
            JointIteration ji = lockJointIterationAndVerifyBranch(
                    jiId, probe.getProjectId(), normalizedBaseRef);
            ManifestRevision rev = repository.lockRevision(revisionId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));
            if (rev.getStatus() == ManifestRevisionStatus.PUBLISHED) {
                return repository.findReleaseSnapshotByJointIteration(jiId)
                        .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
            }
            return finalizePublishedSnapshotLocked(
                    ji, rev, meta[0], meta[1], meta[2], promotion.promotedArtifactRef(),
                    promotion.deploymentReceipt(),
                    actorId != null ? actorId : rev.getApprovedBy());
        });
    }

    /**
     * 处理执行器 {@code RELEASE_PUBLISH} 失败后的队列锁释放、状态退回并推进下一个排队集合。
     *
     * @param jiId 联合迭代集 ID
     * @param revisionId 版本 ID
     * @param errorCode 错误码
     * @param errorMessage 错误详情
     * @param actorId 操作人 ID
     */
    public void handlePublishRunFailed(long jiId, long revisionId, String errorCode,
            String errorMessage, Long actorId) {
        JointIteration probe = repository.findJointIteration(jiId).orElse(null);
        if (probe == null) {
            return;
        }
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(probe.getBaseRef());
        executeInTx(() -> {
            repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
            JointIteration ji = repository.lockJointIteration(jiId).orElse(null);
            if (ji == null) {
                return null;
            }
            ManifestRevision rev = repository.lockRevision(revisionId).orElse(null);
            if (ji.getStatus() == JointIterationStatus.PUBLISHING) {
                repository.updateJointIterationFrozenState(jiId, JointIterationStatus.ACTIVE,
                        null, null, null, actorId);
                if (rev != null && rev.getStatus() == ManifestRevisionStatus.FROZEN) {
                    repository.updateRevisionStatus(rev.getId(), ManifestRevisionStatus.READY,
                            errorMessage);
                }
                repository.resequencePublishQueue(ji.getProjectId(), normalizedBaseRef);
            }
            appendEvent(ji, rev, ReleaseEventType.PUBLISH_FAILED, actorId,
                    "原子发布失败 [" + nullToEmpty(errorCode) + "]：" + nullToEmpty(errorMessage),
                    Map.of("errorCode", nullToEmpty(errorCode)));

            dispatchNextPublishIfIdleLocked(ji.getProjectId(), normalizedBaseRef, actorId);
            return null;
        });
    }

    /**
     * 队头发布成功后，处理同 {@code (project_id, base_ref)} 队列中后续集合的基线漂移（防雪崩策略）。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线分支
     * @param newBaseSha 刚刚合入后的基线最新提交 SHA
     * @param actorId 触发人 ID
     */
    public void handleQueueDriftAfterPublish(long projectId, String baseRef, String newBaseSha,
            Long actorId) {
        if (trimToNull(newBaseSha) == null) {
            return;
        }
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(baseRef);
        executeInTx(() -> {
            handleQueueDriftAfterPublishLocked(projectId, normalizedBaseRef, newBaseSha, actorId);
            return null;
        });
    }

    /**
     * 在 {@code AUTO_REVERIFY_INHERIT} 模式下，接收新版本重验结果并决定自动继承审批或移出队列。
     *
     * @param jiId 联合迭代集 ID
     * @param revisionId 新版本 ID
     * @param allPassed 预检与验证是否全部通过
     * @param newRiskLevel 新版本最终风险等级
     * @param previousFrozenRiskLevel 原冻结版本基线风险等级
     * @param actorId 操作人 ID
     */
    public void applyAutoReverifyOutcome(long jiId, long revisionId, boolean allPassed,
            RiskLevel newRiskLevel, RiskLevel previousFrozenRiskLevel, Long actorId) {
        JointIteration probe = repository.findJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(probe.getBaseRef());

        executeInTx(() -> {
            repository.lockBranchPublishQueue(probe.getProjectId(), normalizedBaseRef);
            JointIteration ji = lockJointIterationAndVerifyBranch(
                    jiId, probe.getProjectId(), normalizedBaseRef);
            ManifestRevision rev = repository.lockRevision(revisionId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));

            RiskLevel baselineRisk = previousFrozenRiskLevel != null
                    ? previousFrozenRiskLevel
                    : Optional.ofNullable(rev.getInheritedBaselineRiskLevel()).orElse(RiskLevel.LOW);
            boolean escalatedToHigh = newRiskLevel == RiskLevel.HIGH
                    && baselineRisk != RiskLevel.HIGH;
            boolean hasUnresolved = repository.countUnresolvedOrInvalidatedMembers(revisionId) > 0L;
            boolean hasUnapprovedHigh = repository.countUnapprovedHighRiskResolutions(revisionId) > 0L;

            if (allPassed && !escalatedToHigh && !hasUnresolved && !hasUnapprovedHigh
                    && ji.getStatus() == JointIterationStatus.QUEUED) {
                repository.updateRevisionFrozen(revisionId, rev.getApprovedBy(),
                        "基线前进自动重验通过，继承原冻结审批");
                repository.updateJointIterationRevisionAndState(jiId, JointIterationStatus.QUEUED,
                        rev.getRevision(), rev.getRevision(), ji.getQueuePosition(),
                        ji.getEnqueuedAt(), actorId);
                appendEvent(ji, rev, ReleaseEventType.FROZEN_AND_ENQUEUED, actorId,
                        "r" + rev.getRevision() + " 自动重验通过，无新冲突与新增高风险，自动继承审批保留在发布队列",
                        Map.of("inherited", true, "revision", rev.getRevision()));
                dispatchNextPublishIfIdleLocked(ji.getProjectId(), normalizedBaseRef, actorId);
                return null;
            }

            // 不满足自动继承条件：移出队列退回 ACTIVE 等待人工或 AI 介入，并推进下一个排队集合
            repository.updateJointIterationRevisionAndState(jiId, JointIterationStatus.ACTIVE,
                    rev.getRevision(), null, null, null, actorId);
            repository.resequencePublishQueue(ji.getProjectId(), normalizedBaseRef);
            appendEvent(ji, rev, ReleaseEventType.QUEUE_DRIFT_REJECTED, actorId,
                    "基线前进后 r" + rev.getRevision() + " 存在冲突、验证未通过或新增 HIGH 风险，已移出发布队列待重新处理",
                    Map.of("allPassed", allPassed, "escalatedToHigh", escalatedToHigh));
            dispatchNextPublishIfIdleLocked(ji.getProjectId(), normalizedBaseRef, actorId);
            return null;
        });
    }

    /**
     * 查询项目指定目标分支的串行发布队列状态视图（支持短分支名如 {@code main} 自动规范化为 {@code refs/heads/main}）。
     *
     * @param projectKey 项目 Key
     * @param baseRef 目标基线分支（为空时取项目策略默认基线）
     * @return 串行发布队列响应
     */
    public PublishQueueResponse getPublishQueue(String projectKey, String baseRef) {
        ProjectInfo project = repository.findProjectByKey(projectKey)
                .orElseThrow(() -> new BusinessException(ErrorCode.PROJECT_NOT_FOUND));
        ProjectReleasePolicy policy = repository.findProjectReleasePolicy(project.id());
        String rawBaseRef = Optional.ofNullable(trimToNull(baseRef))
                .orElse(policy.getDefaultBaseRef());
        String effectiveBaseRef = ManifestRevisionRules.normalizeBaseRef(rawBaseRef);
        String latestBaseSha = gitLabGateway.getBranchHeadSha(project.id(), effectiveBaseRef);

        PublishQueueEntry publishing =
                repository.findPublishingByBranch(project.id(), effectiveBaseRef)
                        .map(ji -> toQueueEntry(ji, latestBaseSha))
                        .orElse(null);
        List<PublishQueueEntry> queued =
                repository.listQueuedByBranch(project.id(), effectiveBaseRef)
                        .stream()
                        .map(ji -> toQueueEntry(ji, latestBaseSha))
                        .toList();

        return new PublishQueueResponse(project.id(), project.key(), effectiveBaseRef,
                latestBaseSha, publishing, queued);
    }

    // ------------------------------------------------------------------
    // 内部核心辅助
    // ------------------------------------------------------------------

    private void handleQueueDriftAfterPublishLocked(long projectId, String normalizedBaseRef,
            String newBaseSha, Long actorId) {
        repository.lockBranchPublishQueue(projectId, normalizedBaseRef);
        repository.resequencePublishQueue(projectId, normalizedBaseRef);
        List<JointIteration> queuedList =
                repository.listQueuedByBranch(projectId, normalizedBaseRef);
        if (queuedList.isEmpty()) {
            return;
        }
        boolean anyEvicted = false;
        for (JointIteration queuedSnapshot : queuedList) {
            JointIteration queued = repository.lockJointIteration(queuedSnapshot.getId())
                    .orElse(null);
            if (queued == null || queued.getStatus() != JointIterationStatus.QUEUED) {
                continue;
            }
            int currentRevNum = queued.getFrozenRevision() != null
                    ? queued.getFrozenRevision() : queued.getCurrentRevision();
            ManifestRevision oldRevSnapshot = repository.findRevisionByNumber(
                    queued.getId(), currentRevNum).orElse(null);
            if (oldRevSnapshot == null) {
                continue;
            }
            ManifestRevision oldRev = repository.lockRevision(oldRevSnapshot.getId()).orElse(null);
            if (oldRev == null || newBaseSha.equalsIgnoreCase(oldRev.getBaseSha())) {
                continue;
            }
            if (handleSingleQueueDriftLocked(queued, oldRev, newBaseSha, actorId)) {
                anyEvicted = true;
            }
        }
        if (anyEvicted) {
            repository.resequencePublishQueue(projectId, normalizedBaseRef);
            dispatchNextPublishIfIdleLocked(projectId, normalizedBaseRef, actorId);
        }
    }

    private ReleaseSnapshot finalizePublishedSnapshotLocked(JointIteration ji, ManifestRevision rev,
            String releaseCommitSha, String verifiedTreeSha, String releaseTag,
            String artifactRef, String deploymentReceipt, Long actorId) {
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(ji.getBaseRef());
        Optional<ReleaseSnapshot> previous = repository.findLatestStableSnapshot(
                ji.getProjectId(), normalizedBaseRef, null);
        RollbackMode rollbackMode = resolveRollbackMode(rev);

        ReleaseSnapshot snapshot = new ReleaseSnapshot();
        snapshot.setJointIterationId(ji.getId());
        snapshot.setRevisionId(rev.getId());
        snapshot.setFrozenRevision(rev.getRevision());
        snapshot.setProjectId(ji.getProjectId());
        snapshot.setBaseRef(normalizedBaseRef);
        snapshot.setBaseShaBeforeRelease(rev.getBaseSha());
        snapshot.setManifestHash(rev.getManifestHash());
        snapshot.setReleaseCommitSha(releaseCommitSha);
        snapshot.setVerifiedTreeSha(verifiedTreeSha);
        snapshot.setReleaseTag(releaseTag);
        snapshot.setReleaseArtifactRef(artifactRef);
        snapshot.setPreviousReleaseSnapshotId(previous.map(ReleaseSnapshot::getId).orElse(null));
        snapshot.setRollbackMode(rollbackMode);
        snapshot.setPublishedBy(actorId);

        ReleaseSnapshot savedSnapshot = repository.insertReleaseSnapshot(snapshot);
        List<Long> workItemIds = repository.listWorkItemIdsByRevision(rev.getId());
        savedSnapshot.setWorkItemIds(workItemIds);

        repository.updateRevisionStatus(rev.getId(), ManifestRevisionStatus.PUBLISHED, null);
        repository.markJointIterationPublished(ji.getId(), savedSnapshot.getId(), actorId);
        repository.deactivateMembersByJointIteration(ji.getId());
        repository.markCandidatesReleasedByRevision(rev.getId());

        appendEvent(ji, rev, ReleaseEventType.PUBLISHED, actorId,
                "联合迭代集 " + ji.getJointIterationKey() + " r" + rev.getRevision()
                        + " 原子发布成功（Tag: " + releaseTag + "）",
                Map.of("snapshotId", savedSnapshot.getId(),
                        "releaseCommitSha", releaseCommitSha,
                        "verifiedTreeSha", verifiedTreeSha,
                        "releaseTag", releaseTag,
                        "releaseArtifactRef", nullToEmpty(artifactRef),
                        "deploymentReceipt", nullToEmpty(deploymentReceipt),
                        "rollbackMode", rollbackMode.name()));

        // 预先收集待清理的 MR 与分支列表，并在事务提交后异步/同步清理，避免锁内调 GitLab HTTP
        CleanupTargets cleanupTargets = collectCleanupTargets(ji, rev);
        runAfterCommit(() -> executeCleanupTargets(ji.getId(), ji.getProjectId(),
                ji.getJointIterationKey(), rev.getRevision(), cleanupTargets));

        PublishedEvent event = new PublishedEvent(
                savedSnapshot.getId(),
                ji.getId(),
                ji.getJointIterationKey(),
                ji.getProjectId(),
                ji.getProjectKey(),
                rev.getRevision(),
                normalizedBaseRef,
                releaseCommitSha,
                verifiedTreeSha,
                releaseTag,
                artifactRef,
                workItemIds,
                actorId,
                savedSnapshot.getPublishedAt());
        for (ReleaseLifecycleListener listener : lifecycleListeners) {
            try {
                listener.onJointIterationPublished(event);
            } catch (RuntimeException ex) {
                log.warn("发布成功监听器回调失败 jiId={} listener={} err={}",
                        ji.getId(), listener.getClass().getSimpleName(), ex.getMessage());
            }
        }

        handleQueueDriftAfterPublishLocked(
                ji.getProjectId(), normalizedBaseRef, releaseCommitSha, actorId);
        return savedSnapshot;
    }

    private void abortPublishInShortTx(long jiId, long revId, long projectId,
            String normalizedBaseRef, Long actorId, ErrorCode errorCode, String message) {
        executeInTx(() -> {
            repository.lockBranchPublishQueue(projectId, normalizedBaseRef);
            JointIteration ji = repository.lockJointIteration(jiId).orElse(null);
            ManifestRevision rev = repository.lockRevision(revId).orElse(null);
            if (ji != null && rev != null) {
                abortPublishLocked(ji, rev, actorId, errorCode, message);
            }
            return null;
        });
    }

    private void abortPublishLocked(JointIteration ji, ManifestRevision rev, Long actorId,
            ErrorCode errorCode, String message) {
        String normalizedBaseRef = ManifestRevisionRules.normalizeBaseRef(ji.getBaseRef());
        repository.updateJointIterationFrozenState(ji.getId(), JointIterationStatus.ACTIVE,
                null, null, null, actorId);
        repository.updateRevisionStatus(rev.getId(), ManifestRevisionStatus.VALIDATION_FAILED,
                message);
        repository.resequencePublishQueue(ji.getProjectId(), normalizedBaseRef);
        appendEvent(ji, rev, ReleaseEventType.PUBLISH_FAILED, actorId,
                "原子发布阻断 [" + errorCode.code() + "]：" + message,
                Map.of("errorCode", errorCode.name()));
        dispatchNextPublishIfIdleLocked(ji.getProjectId(), normalizedBaseRef, actorId);
    }

    /**
     * 处理单个排队集合的基线前进漂移。
     *
     * @return {@code true} 表示该集合按策略退出队列
     */
    private boolean handleSingleQueueDriftLocked(JointIteration queued, ManifestRevision oldRev,
            String newBaseSha, Long actorId) {
        ProjectReleasePolicy policy = repository.findProjectReleasePolicy(queued.getProjectId());
        int nextRevNum = queued.getCurrentRevision() + 1;
        repository.cancelQueuedRunsByType(queued.getId(), ReleaseRunType.RELEASE_PUBLISH);

        if (policy.getQueueDriftPolicy() == QueueDriftPolicy.STRICT_REAPPROVE) {
            jointIterationService.bumpRevision(
                    queued.getId(),
                    newBaseSha,
                    null,
                    false,
                    ReleaseEventType.QUEUE_DRIFT_REJECTED,
                    "目标基线已前进至 " + abbreviate(newBaseSha)
                            + "，按 STRICT_REAPPROVE 策略生成 r" + nextRevNum
                            + " 并退出队列等待重新审批",
                    Map.of("newBaseSha", newBaseSha, "newRevision", nextRevNum),
                    actorId,
                    false);
            return true;
        }

        Integer originalQueuePos = queued.getQueuePosition();
        OffsetDateTime originalEnqueuedAt = queued.getEnqueuedAt();
        RiskLevel baselineRisk = oldRev.getRiskLevel();
        Long prevApprovedBy = oldRev.getApprovedBy();
        OffsetDateTime prevApprovedAt = oldRev.getApprovedAt();
        String prevApprovalNote = oldRev.getApprovalNote();

        ManifestRevision savedNewRev = jointIterationService.bumpRevision(
                queued.getId(),
                newBaseSha,
                null,
                false,
                ReleaseEventType.QUEUE_DRIFT_REVERIFY,
                "目标基线已前进至 " + abbreviate(newBaseSha)
                        + "，按 AUTO_REVERIFY_INHERIT 生成 r" + nextRevNum + " 并触发自动重验",
                Map.of("newBaseSha", newBaseSha, "newRevision", nextRevNum),
                actorId,
                true);

        // 专列保存原冻结版本风险基线，绝不覆写 suggested_risk_level
        repository.preserveAutoReverifyInheritanceInfo(
                savedNewRev.getId(), prevApprovedBy, prevApprovedAt, prevApprovalNote, baselineRisk);
        repository.updateJointIterationRevisionAndState(
                queued.getId(),
                JointIterationStatus.QUEUED,
                savedNewRev.getRevision(),
                savedNewRev.getRevision(),
                originalQueuePos,
                originalEnqueuedAt,
                actorId);
        return false;
    }

    private record CleanupTargets(List<Long> mrIidsToClose, Set<String> branchesToDelete) {
    }

    private CleanupTargets collectCleanupTargets(JointIteration ji, ManifestRevision publishedRev) {
        List<ManifestRevision> allRevs = repository.listRevisions(ji.getId());
        List<Long> mrIids = new ArrayList<>();
        Set<String> branchesToDelete = new LinkedHashSet<>();
        for (ManifestRevision rev : allRevs) {
            if (rev.getIntegrationBranch() != null && !rev.getIntegrationBranch().isBlank()) {
                branchesToDelete.add(rev.getIntegrationBranch());
            }
            if (rev.getId() != publishedRev.getId() && rev.getMrIid() != null) {
                mrIids.add(rev.getMrIid());
            }
            for (JointIterationMember m : repository.listMembers(rev.getId())) {
                if (m.getResolutionBranch() != null && !m.getResolutionBranch().isBlank()) {
                    branchesToDelete.add(m.getResolutionBranch());
                }
            }
        }
        return new CleanupTargets(mrIids, branchesToDelete);
    }

    private void executeCleanupTargets(long jiId, long projectId, String jiKey,
            int publishedRevision, CleanupTargets targets) {
        for (Long mrIid : targets.mrIidsToClose()) {
            try {
                gitLabGateway.closeMergeRequest(projectId, mrIid,
                        "联合迭代集 " + jiKey + " 已发布 r" + publishedRevision);
            } catch (RuntimeException ex) {
                log.warn("清理旧版本 MR 失败 jiId={} mrIid={} err={}", jiId, mrIid, ex.getMessage());
            }
        }
        for (String branch : targets.branchesToDelete()) {
            try {
                gitLabGateway.deleteBranch(projectId, branch);
            } catch (RuntimeException ex) {
                log.warn("清理临时分支失败 jiId={} branch={} err={}",
                        jiId, branch, ex.getMessage());
            }
        }
    }

    private JointIteration lockJointIterationAndVerifyBranch(long jiId, long expectedProjectId,
            String expectedNormalizedBaseRef) {
        JointIteration ji = repository.lockJointIteration(jiId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        if (ji.getProjectId() != expectedProjectId
                || !expectedNormalizedBaseRef.equals(
                        ManifestRevisionRules.normalizeBaseRef(ji.getBaseRef()))) {
            throw new BusinessException(ErrorCode.CONCURRENT_MODIFICATION,
                    "联合迭代集目标分支或所属项目发生并发变更，请重试");
        }
        return ji;
    }

    private ReleaseRun buildPublishRun(JointIteration ji, ManifestRevision rev,
            ProjectReleasePolicy policy, Long actorId) {
        RepoContext repo = buildRepoContext(ji.getProjectId());
        List<String> cleanupBranches = new ArrayList<>();
        for (ManifestRevision r : repository.listRevisions(ji.getId())) {
            if (r.getIntegrationBranch() != null && !r.getIntegrationBranch().isBlank()) {
                cleanupBranches.add(r.getIntegrationBranch());
            }
        }
        String releaseTag = buildReleaseTag(ji, rev);
        PublishPayload payload = new PublishPayload(
                repo,
                ji.getBaseRef(),
                rev.getBaseSha(),
                Optional.ofNullable(rev.getIntegrationBranch())
                        .orElseGet(rev::canonicalIntegrationBranch),
                rev.getIntegrationHeadSha(),
                rev.getVerifiedTreeSha(),
                rev.getMrIid(),
                policy.getMergeStrategy(),
                releaseTag,
                rev.getArtifactRef(),
                "Release " + ji.getJointIterationKey() + " r" + rev.getRevision(),
                cleanupBranches,
                List.of());

        ReleaseRun run = new ReleaseRun();
        run.setJointIterationId(ji.getId());
        run.setRevisionId(rev.getId());
        run.setRevision(rev.getRevision());
        run.setProjectId(ji.getProjectId());
        run.setRunType(ReleaseRunType.RELEASE_PUBLISH);
        run.setStatus(ReleaseRunStatus.QUEUED);
        run.setAttempt(1);
        run.setPayload(toMap(payload));
        // 含随机后缀且数据库索引仅约束 QUEUED/RUNNING 态，允许失败后重新冻结并再次派发发布作业
        run.setIdempotencyKey("publish-" + ji.getId() + "-r" + rev.getRevision()
                + "-" + UUID.randomUUID());
        run.setCreatedBy(actorId);
        return run;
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

    private PublishQueueEntry toQueueEntry(JointIteration ji, String latestBaseSha) {
        ManifestRevision rev = repository.findRevisionByNumber(ji.getId(), ji.getCurrentRevision())
                .orElse(null);
        boolean drifted = rev != null && latestBaseSha != null
                && !latestBaseSha.equalsIgnoreCase(rev.getBaseSha());
        return new PublishQueueEntry(
                ji.getId(),
                ji.getJointIterationKey(),
                ji.getTitle(),
                ji.getStatus(),
                ji.getCurrentRevision(),
                ji.getFrozenRevision(),
                ji.getQueuePosition(),
                rev == null ? RiskLevel.LOW : rev.getRiskLevel(),
                drifted,
                rev == null ? ManifestRevisionStatus.CREATED : rev.getStatus(),
                ji.getEnqueuedAt());
    }

    private static RollbackMode resolveRollbackMode(ManifestRevision rev) {
        Map<String, Object> report = rev.getValidationReport();
        if (report != null && !report.isEmpty()) {
            Object rawMode = report.get("detectedRollbackMode");
            if (rawMode instanceof String modeStr) {
                RollbackMode parsed = RollbackMode.parse(modeStr);
                if (parsed != null) {
                    return parsed;
                }
            }
            Object containsMigration = report.get("containsDbMigration");
            if (Boolean.TRUE.equals(containsMigration)) {
                Object expandContract = report.get("expandContractVerified");
                if (!Boolean.TRUE.equals(expandContract)) {
                    return RollbackMode.FORWARD_FIX_ONLY;
                }
            }
        }
        return RollbackMode.STANDARD_REVERT;
    }

    private static String buildReleaseTag(JointIteration ji, ManifestRevision rev) {
        return "release/" + ji.getJointIterationKey() + "-r" + rev.getRevision();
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

    private <T> T executeInTx(Supplier<T> action) {
        if (txTemplate != null) {
            return txTemplate.execute(status -> action.get());
        }
        return action.get();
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(Object value) {
        return objectMapper.convertValue(value, LinkedHashMap.class);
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

    private static String abbreviate(String sha) {
        if (sha == null) {
            return "null";
        }
        return sha.length() <= 10 ? sha : sha.substring(0, 10);
    }
}
