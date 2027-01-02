// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.ConflictApprovalStatus;
import com.steadtrack.release.domain.ReleaseEnums.DeliveryCandidateStatus;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseEventType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.ConflictResolution;
import com.steadtrack.release.domain.ReleaseModels.DeliveryCandidate;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestMemberSnapshot;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ManifestSnapshot;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.dto.JointIterationDtos.CancelJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.ConflictResolutionResponse;
import com.steadtrack.release.dto.JointIterationDtos.CreateJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.DeliveryCandidateResponse;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationCapabilities;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationDetailResponse;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationEventResponse;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationSummaryResponse;
import com.steadtrack.release.dto.JointIterationDtos.MemberMutationAction;
import com.steadtrack.release.dto.JointIterationDtos.MemberResponse;
import com.steadtrack.release.dto.JointIterationDtos.RebaseBaseRequest;
import com.steadtrack.release.dto.JointIterationDtos.RegisterManualCandidateRequest;
import com.steadtrack.release.dto.JointIterationDtos.ReleaseBranchesResponse;
import com.steadtrack.release.dto.JointIterationDtos.ReleaseSnapshotResponse;
import com.steadtrack.release.dto.JointIterationDtos.RevisionDetailResponse;
import com.steadtrack.release.dto.JointIterationDtos.RevisionSummaryResponse;
import com.steadtrack.release.dto.JointIterationDtos.UpdateMembersRequest;
import com.steadtrack.release.dto.JointIterationDtos.WorkItemReleaseSummaryResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.MemberExecutionSpec;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckPayload;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.repository.JointIterationRepository.RolledBackWorkItemSnapshot;
import com.steadtrack.release.repository.JointIterationRepository.WorkItemSnapshot;
import com.steadtrack.release.repository.JointIterationRepository.WorkspaceConfig;
import com.steadtrack.release.spi.DeliveryCandidateIngress;
import com.steadtrack.release.spi.PublishQueueAdvanceEvent;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseLifecycleListener;
import com.steadtrack.release.spi.ReleaseLifecycleListener.MemberStateEvent;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 联合迭代发布核心领域编排服务。
 *
 * <p>承担双层状态机（容器层 {@link JointIterationStatus} + 不可变版本层 {@link ManifestRevisionStatus}）、
 * 交付候选入池（{@link DeliveryCandidateIngress}）、成员排他所有权保证、
 * {@code bumpRevision()} 版本演进及依赖失效触发、基线漂移拉齐与取消释放职责。</p>
 */
@Service
public class JointIterationService implements DeliveryCandidateIngress {

    private static final Logger log = LoggerFactory.getLogger(JointIterationService.class);
    private static final int MAX_PAGE_SIZE = 100;

    private final JointIterationRepository repository;
    private final ProjectReleasePolicyService policyService;
    private final ProjectMapper projectMapper;
    private final ProjectRolePort projectRolePort;
    private final ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider;
    private final ObjectProvider<ReleaseLifecycleListener> lifecycleListeners;
    private final TransactionTemplate transactionTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final ReleaseResolutionCompatibilityPort resolutionCompatibilityPort;

    /**
     * 兼容构造器（供不注入事务模板与事件发布器的纯单元测试调用）。
     */
    public JointIterationService(
            JointIterationRepository repository,
            ProjectReleasePolicyService policyService,
            ProjectMapper projectMapper,
            ProjectRolePort projectRolePort,
            ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider,
            ObjectProvider<ReleaseLifecycleListener> lifecycleListeners) {
        this(repository, policyService, projectMapper, projectRolePort,
                gitLabGatewayProvider, lifecycleListeners, null, null, null);
    }

    /**
     * 兼容构造器：不含冲突解决兼容性探测端口。
     */
    public JointIterationService(
            JointIterationRepository repository,
            ProjectReleasePolicyService policyService,
            ProjectMapper projectMapper,
            ProjectRolePort projectRolePort,
            ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider,
            ObjectProvider<ReleaseLifecycleListener> lifecycleListeners,
            PlatformTransactionManager transactionManager,
            ApplicationEventPublisher eventPublisher) {
        this(repository, policyService, projectMapper, projectRolePort,
                gitLabGatewayProvider, lifecycleListeners, transactionManager, eventPublisher, null);
    }

    /**
     * 完整构造器：支持编程式短事务分段、队列推进事件发布与基线兼容性探测。
     */
    @Autowired
    public JointIterationService(
            JointIterationRepository repository,
            ProjectReleasePolicyService policyService,
            ProjectMapper projectMapper,
            ProjectRolePort projectRolePort,
            ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider,
            ObjectProvider<ReleaseLifecycleListener> lifecycleListeners,
            @Autowired(required = false) PlatformTransactionManager transactionManager,
            @Autowired(required = false) ApplicationEventPublisher eventPublisher,
            @Autowired(required = false) ReleaseResolutionCompatibilityPort resolutionCompatibilityPort) {
        this.repository = repository;
        this.policyService = policyService;
        this.projectMapper = projectMapper;
        this.projectRolePort = projectRolePort;
        this.gitLabGatewayProvider = gitLabGatewayProvider;
        this.lifecycleListeners = lifecycleListeners;
        this.transactionTemplate = transactionManager == null
                ? null : new TransactionTemplate(transactionManager);
        this.eventPublisher = eventPublisher;
        this.resolutionCompatibilityPort = resolutionCompatibilityPort;
    }

    /**
     * 创建结果封装：{@code created = false} 表示幂等键命中既有联合迭代集（HTTP 200）。
     */
    public record CreateOutcome(JointIterationDetailResponse detail, boolean created) {
    }

    // ------------------------------------------------------------------
    // 1. DeliveryCandidateIngress SPI 实现（候选入池 & 源更新通知）
    // ------------------------------------------------------------------

    @Override
    @Transactional
    public DeliveryCandidate registerFromAiJob(AiCandidateCommand command) {
        if (command == null) {
            throw ManifestRevisionRules.badRequest("AI 交付入池命令不能为空");
        }
        WorkItemSnapshot item = requireWorkItemInProject(command.workItemId(), command.projectId());
        String branch = ManifestRevisionRules.trimToNull(command.sourceBranch());
        if (branch == null) {
            branch = "agent/" + item.itemKey();
        }
        String sha = ManifestRevisionRules.requireValidSha(command.sourceSha(), "sourceSha");
        assertSafeFromRollbackReapply(item.id(), item.itemKey(), branch, sha);
        List<String> changedFiles = ManifestRevisionRules.normalizePaths(command.changedFiles());
        List<String> testCmds = normalizeCommands(command.acceptanceTestCommands());

        Optional<JointIterationMember> activeMemberOpt =
                repository.findActiveMemberByWorkItemId(item.id());
        Optional<DeliveryCandidate> existingOpt = repository.findCandidateByWorkItemId(item.id());

        DeliveryCandidateStatus status = activeMemberOpt.isPresent()
                ? DeliveryCandidateStatus.IN_RELEASE
                : DeliveryCandidateStatus.AVAILABLE;
        String finalSha = sha;
        boolean sourceUpdated = activeMemberOpt
                .map(m -> !finalSha.equalsIgnoreCase(m.getSourceSha()))
                .orElse(false);

        DeliveryCandidate candidate = existingOpt.orElseGet(DeliveryCandidate::new);
        candidate.setProjectId(item.projectId());
        candidate.setWorkItemId(item.id());
        candidate.setProducerType(ProducerType.AI);
        candidate.setProducerRef("job:" + command.aiJobId());
        candidate.setSourceBranch(branch);
        candidate.setSourceSha(sha);
        candidate.setChangedFiles(new ArrayList<>(changedFiles));
        candidate.setAcceptanceTestCommands(new ArrayList<>(testCmds));
        candidate.setAcceptanceTestsRef(ManifestRevisionRules.trimToNull(command.acceptanceTestsRef()));
        candidate.setRequirementSpecRef(ManifestRevisionRules.trimToNull(command.requirementSpecRef()));
        candidate.setSourceUpdated(sourceUpdated);
        candidate.setStatus(status);
        candidate.setRegisteredBy(command.actorId());

        DeliveryCandidate saved = repository.upsertCandidate(candidate);

        if (activeMemberOpt.isPresent()) {
            markSourceUpdatedIfActive(item.id(), branch, sha);
        } else {
            log.info("AI 交付候选已入池 projectId={} itemKey={} sha={}",
                    item.projectId(), item.itemKey(), ManifestRevisionRules.shortSha(sha));
        }
        return saved;
    }

    @Override
    public DeliveryCandidate registerManualCandidate(ManualCandidateCommand command) {
        if (command == null) {
            throw ManifestRevisionRules.badRequest("人工交付入池命令不能为空");
        }
        WorkItemSnapshot item = requireWorkItemInProject(command.workItemId(), command.projectId());
        String branch = ManifestRevisionRules.trimToNull(command.sourceBranch());
        if (branch == null) {
            throw ManifestRevisionRules.badRequest("sourceBranch 不能为空");
        }
        String sha = ManifestRevisionRules.trimToNull(command.sourceSha());
        if (sha == null) {
            // 将远端 GitLab 查询提前至事务与行锁之前执行，避免持锁阻塞外部 HTTP
            sha = resolveBranchHeadFromGateway(item.projectId(), branch);
            if (sha == null) {
                throw ManifestRevisionRules.badRequest(
                        "sourceSha 为空且未能从 GitLab 解析分支 " + branch + " 的最新提交");
            }
        }
        final String resolvedSha = ManifestRevisionRules.requireValidSha(sha, "sourceSha");
        final String resolvedBranch = branch;
        assertSafeFromRollbackReapply(item.id(), item.itemKey(), resolvedBranch, resolvedSha);
        List<String> changedFiles = ManifestRevisionRules.normalizePaths(command.changedFiles());
        List<String> testCmds = normalizeCommands(command.acceptanceTestCommands());

        return runInTransaction(() -> {
            Optional<JointIterationMember> activeMemberOpt =
                    repository.findActiveMemberByWorkItemId(item.id());
            Optional<DeliveryCandidate> existingOpt = repository.findCandidateByWorkItemId(item.id());

            DeliveryCandidateStatus status = activeMemberOpt.isPresent()
                    ? DeliveryCandidateStatus.IN_RELEASE
                    : DeliveryCandidateStatus.AVAILABLE;
            boolean sourceUpdated = activeMemberOpt
                    .map(m -> !resolvedSha.equalsIgnoreCase(m.getSourceSha()))
                    .orElse(false);

            DeliveryCandidate candidate = existingOpt.orElseGet(DeliveryCandidate::new);
            candidate.setProjectId(item.projectId());
            candidate.setWorkItemId(item.id());
            candidate.setProducerType(ProducerType.HUMAN);
            candidate.setProducerRef("user:" + command.submitterUserId());
            candidate.setSourceBranch(resolvedBranch);
            candidate.setSourceSha(resolvedSha);
            candidate.setChangedFiles(new ArrayList<>(changedFiles));
            candidate.setAcceptanceTestCommands(new ArrayList<>(testCmds));
            candidate.setAcceptanceTestsRef(
                    ManifestRevisionRules.trimToNull(command.acceptanceTestsRef()));
            candidate.setRequirementSpecRef(
                    ManifestRevisionRules.trimToNull(command.requirementSpecRef()));
            candidate.setSourceUpdated(sourceUpdated);
            candidate.setStatus(status);
            candidate.setRegisteredBy(command.submitterUserId());

            DeliveryCandidate saved = repository.upsertCandidate(candidate);

            if (activeMemberOpt.isPresent()) {
                markSourceUpdatedIfActive(item.id(), resolvedBranch, resolvedSha);
            }
            return saved;
        });
    }

    @Override
    @Transactional
    public void markSourceUpdatedIfActive(long workItemId, String newSourceBranch,
            String newSourceSha) {
        String normalizedSha = ManifestRevisionRules.trimToNull(newSourceSha);
        if (normalizedSha == null) {
            return;
        }
        if (ManifestRevisionRules.isValidSha(normalizedSha)) {
            normalizedSha = normalizedSha.toLowerCase(Locale.ROOT);
        }
        Optional<JointIterationMember> activeOpt =
                repository.findActiveMemberByWorkItemId(workItemId);
        if (activeOpt.isEmpty()) {
            return;
        }
        JointIterationMember member = activeOpt.get();
        JointIteration ji = repository.lockJointIteration(member.getJointIterationId()).orElse(null);
        if (ji == null || ji.getStatus().isTerminal()) {
            return;
        }
        ManifestRevision rev = repository.lockRevisionById(member.getRevisionId()).orElse(null);
        if (rev == null || rev.getStatus().isTerminal()) {
            return;
        }
        List<JointIterationMember> lockedMembers = repository.lockMembersByRevision(rev.getId());
        JointIterationMember lockedMember = lockedMembers.stream()
                .filter(m -> m.getId() == member.getId())
                .findFirst()
                .orElse(member);

        if (normalizedSha.equalsIgnoreCase(lockedMember.getSourceSha())) {
            return;
        }
        lockedMember.setLatestSourceSha(normalizedSha);
        lockedMember.setSourceUpdated(true);
        if (lockedMember.getMemberStatus() != MemberStatus.CONFLICT
                && lockedMember.getMemberStatus() != MemberStatus.RESOLVING) {
            lockedMember.setMemberStatus(MemberStatus.SOURCE_UPDATED);
        }
        repository.updateMember(lockedMember);
        repository.updateCandidateSourceUpdated(workItemId, true);

        appendEvent(ji.getId(), rev.getId(), rev.getRevision(), ji.getProjectId(),
                ReleaseEventType.CANDIDATE_SOURCE_UPDATED, null,
                "成员 " + lockedMember.getItemKey() + " 源分支出现新提交 "
                        + ManifestRevisionRules.shortSha(normalizedSha) + "，请显式确认同步",
                mapOf("workItemId", workItemId, "itemKey", lockedMember.getItemKey(),
                        "sourceBranch", newSourceBranch, "latestSourceSha", normalizedSha,
                        "lockedSourceSha", lockedMember.getSourceSha()));

        final String latestSha = normalizedSha;
        notifyListeners(l -> l.onMemberConflictOrUpdated(new MemberStateEvent(
                ji.getId(), ji.getJointIterationKey(), ji.getProjectId(), rev.getRevision(),
                workItemId, lockedMember.getItemKey(), lockedMember.getMemberStatus(),
                lockedMember.getConflictFiles(), latestSha,
                "源分支存在未同步的新提交，需显式同步生成新清单版本")));
    }

    // ------------------------------------------------------------------
    // 2. 候选池 REST 服务接口 & 工作项交付摘要
    // ------------------------------------------------------------------

    /** 在事务外读取远程分支，GitLab 未标出默认项时沿用工作区默认分支。 */
    public ReleaseBranchesResponse listBranches(String projectKey, String keyword,
            SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requirePermission(project, principal, ProjectPermission.VIEW);
        ReleaseGitLabGateway gateway = gitLabGatewayProvider == null ? null : gitLabGatewayProvider.getIfAvailable();
        if (gateway == null) {
            throw new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, "GitLab 发布网关不可用");
        }
        var result = gateway.listBranches(project.getId(), keyword);
        String defaultBranch = result.defaultBranch();
        if (defaultBranch == null) {
            defaultBranch = repository.findProjectWorkspaceConfig(project.getId())
                    .map(WorkspaceConfig::defaultBranch).orElse(null);
        }
        return new ReleaseBranchesResponse(ManifestRevisionRules.stripRefPrefix(defaultBranch),
                result.branches().stream().map(branch -> branch.name()).distinct().toList());
    }

    /**
     * 查询项目待集成交付候选池。
     *
     * @param projectKey 项目 Key
     * @param statusRaw 状态过滤（可空或 {@code ALL}）
     * @param producerType 生产者过滤（可空）
     * @param iterationId 迭代过滤（可空）
     * @param keyword 关键词过滤（可空）
     * @param principal 当前登录用户
     * @return 候选列表
     */
    public List<DeliveryCandidateResponse> listCandidates(String projectKey, String statusRaw,
            ProducerType producerType, Long iterationId, String keyword,
            SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requirePermission(project, principal, ProjectPermission.VIEW);

        DeliveryCandidateStatus statusFilter = null;
        String trimmedStatus = ManifestRevisionRules.trimToNull(statusRaw);
        if (trimmedStatus != null && !"ALL".equalsIgnoreCase(trimmedStatus)) {
            statusFilter = DeliveryCandidateStatus.parse(trimmedStatus);
            if (statusFilter == null) {
                throw ManifestRevisionRules.badRequest("非法的候选状态过滤值: " + statusRaw);
            }
        }
        return repository.listCandidates(project.getId(), statusFilter, producerType, iterationId,
                        keyword)
                .stream()
                .map(DeliveryCandidateResponse::from)
                .toList();
    }

    /**
     * 项目成员或管理员登记人工分支交付单元到候选池。
     *
     * @param projectKey 项目 Key
     * @param request 人工候选登记请求
     * @param principal 当前登录用户
     * @return 候选响应 DTO
     */
    public DeliveryCandidateResponse registerManualCandidate(String projectKey,
            RegisterManualCandidateRequest request, SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requireActiveProject(project);
        if (request == null) {
            throw ManifestRevisionRules.badRequest("请求体不能为空");
        }
        WorkItemSnapshot item = resolveWorkItemForProject(project.getId(), request.workItemId(),
                request.itemKey());
        requireContributorPermission(project, item, principal);

        DeliveryCandidate saved = registerManualCandidate(new ManualCandidateCommand(
                project.getId(),
                item.id(),
                principal.userId(),
                request.sourceBranch(),
                request.sourceSha(),
                request.changedFiles(),
                request.acceptanceTestCommands(),
                request.acceptanceTestsRef(),
                request.requirementSpecRef()));
        return DeliveryCandidateResponse.from(saved);
    }

    /**
     * 查询工作项详情页「交付与发布」摘要信息。
     *
     * @param itemKey 工作项编号（如 {@code STEADTRACK-43}）
     * @param principal 当前登录用户
     * @return 工作项交付与发布摘要
     */
    public WorkItemReleaseSummaryResponse getWorkItemReleaseSummary(String itemKey,
            SteadTrackPrincipal principal) {
        WorkItemSnapshot item = repository.findWorkItemSnapshotByKey(itemKey)
                .orElseThrow(() -> new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                        ErrorCode.WORK_ITEM_NOT_FOUND.message()));
        if (item.deleted()) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        Project project = requireProject(item.projectKey());
        requirePermission(project, principal, ProjectPermission.VIEW);

        DeliveryCandidateResponse candidate = repository.findCandidateByWorkItemId(item.id())
                .map(DeliveryCandidateResponse::from)
                .orElse(null);

        JointIterationMember activeMember = repository.findActiveMemberByWorkItemId(item.id())
                .orElse(null);
        JointIteration activeJi = activeMember == null ? null
                : repository.findJointIteration(activeMember.getJointIterationId()).orElse(null);
        ManifestRevision activeRev = activeJi == null ? null
                : repository.findRevision(activeJi.getId(), activeJi.getCurrentRevision()).orElse(null);

        ReleaseSnapshot latestSnapshot = repository.findLatestPublishedSnapshotForWorkItem(item.id())
                .orElse(null);

        return new WorkItemReleaseSummaryResponse(
                item.id(),
                item.itemKey(),
                candidate,
                activeJi == null ? null : activeJi.getId(),
                activeJi == null ? null : activeJi.getJointIterationKey(),
                activeJi == null ? null : activeJi.getTitle(),
                activeJi == null ? null : activeJi.getStatus(),
                activeJi == null ? null : activeJi.getCurrentRevision(),
                activeRev == null ? null : activeRev.getStatus(),
                activeMember == null ? null : activeMember.getMemberStatus(),
                latestSnapshot == null ? null : latestSnapshot.getReleaseTag(),
                latestSnapshot == null ? null : latestSnapshot.getReleaseCommitSha(),
                latestSnapshot == null ? null : latestSnapshot.getPublishedAt());
    }

    // ------------------------------------------------------------------
    // 3. 联合迭代集创建、查询、成员编排、拉齐基线与取消
    // ------------------------------------------------------------------

    /**
     * 创建联合迭代集并生成初始不可变清单版本 {@code r1}。
     *
     * <p>事务外前置探测 GitLab 基线 SHA，短事务内完成幂等判重、回滚重放校验、成员排他锁与入库。</p>
     *
     * @param projectKey 项目 Key
     * @param request 创建请求
     * @param headerIdempotencyKey 请求头 {@code Idempotency-Key}（优先）
     * @param principal 当前登录用户
     * @return 创建结果（支持幂等重放）
     */
    public CreateOutcome create(String projectKey, CreateJointIterationRequest request,
            String headerIdempotencyKey, SteadTrackPrincipal principal) {
        Project project = requireManage(projectKey, principal);
        requireActiveProject(project);
        if (request == null) {
            throw ManifestRevisionRules.badRequest("创建请求体不能为空");
        }
        String title = ManifestRevisionRules.trimToNull(request.title());
        if (title == null || title.length() > 256) {
            throw ManifestRevisionRules.badRequest("联合迭代集标题长度必须在 1~256 之间");
        }
        String idemKey = ManifestRevisionRules.trimToNull(headerIdempotencyKey);
        if (idemKey == null) {
            idemKey = ManifestRevisionRules.trimToNull(request.idempotencyKey());
        }
        List<Long> workItemIds = normalizeWorkItemIdList(request.workItemIds());

        // 事务开始前先完成策略读取与远端基线 HEAD SHA 探测，避免持锁期间发 HTTP 请求
        ProjectReleasePolicy policy = policyService.getEffectivePolicy(project.getId());
        WorkspaceConfig ws = repository.findProjectWorkspaceConfig(project.getId()).orElse(null);
        String baseRef = ManifestRevisionRules.resolveBaseRef(
                request.baseRef(), policy.getDefaultBaseRef(), ws == null ? null : ws.defaultBranch());
        String probedBaseSha = resolveBaseSha(project.getId(), baseRef, null);
        boolean autoPrecheck = Boolean.TRUE.equals(request.autoPrecheck());
        final String finalIdemKey = idemKey;

        record CreateTxResult(long jointIterationId, boolean created) {
        }

        CreateTxResult txResult = runInTransaction(() -> {
            repository.lockProjectCreate(project.getId());
            if (finalIdemKey != null) {
                Optional<JointIteration> existing =
                        repository.findByIdempotencyKey(project.getId(), finalIdemKey);
                if (existing.isPresent()) {
                    return new CreateTxResult(existing.get().getId(), false);
                }
            }

            if (request.iterationId() != null) {
                repository.findIterationNameInProject(request.iterationId(), project.getId())
                        .orElseThrow(() -> new NotFoundException(
                                ErrorCode.ITERATION_PROJECT_MISMATCH,
                                ErrorCode.ITERATION_PROJECT_MISMATCH.message()));
            }

            List<DeliveryCandidate> orderedCandidates =
                    validateAndLoadCandidates(project.getId(), workItemIds, Set.of());

            JointIteration ji = new JointIteration();
            ji.setProjectId(project.getId());
            ji.setIterationId(request.iterationId());
            ji.setTitle(title);
            ji.setDescription(ManifestRevisionRules.trimToNull(request.description()));
            ji.setBaseRef(baseRef);
            ji.setStatus(autoPrecheck ? JointIterationStatus.ACTIVE : JointIterationStatus.DRAFT);
            ji.setCurrentRevision(1);
            ji.setIdempotencyKey(finalIdemKey);
            ji.setCreatedBy(principal.userId());
            ji.setUpdatedBy(principal.userId());
            JointIteration savedJi = repository.insertJointIteration(ji);

            List<JointIterationMember> draftMembers = new ArrayList<>(orderedCandidates.size());
            for (int i = 0; i < orderedCandidates.size(); i++) {
                DeliveryCandidate c = orderedCandidates.get(i);
                draftMembers.add(buildMemberFromCandidate(savedJi.getId(), c, i + 1));
            }

            RiskLevel initialRuleRisk = ManifestRevisionRules.evaluateRuleRiskLevel(
                    draftMembers, null, policy.getHighRiskPathPatterns(),
                    policy.getMediumRiskPathPatterns(), false, 0);
            ManifestSnapshot snapshot = ManifestRevisionRules.buildManifestSnapshot(
                    savedJi.getId(), 1, baseRef, probedBaseSha, draftMembers);
            String manifestHash = ManifestRevisionRules.computeManifestHash(
                    baseRef, probedBaseSha, snapshot.members());

            ManifestRevision r1 = new ManifestRevision();
            r1.setJointIterationId(savedJi.getId());
            r1.setRevision(1);
            r1.setStatus(ManifestRevisionStatus.CREATED);
            r1.setBaseRef(baseRef);
            r1.setBaseSha(probedBaseSha);
            r1.setManifestJson(ManifestRevisionRules.toManifestJsonMap(snapshot, manifestHash));
            r1.setManifestHash(manifestHash);
            r1.setRuleRiskLevel(initialRuleRisk);
            r1.setRiskLevel(initialRuleRisk);
            r1.setRequiresHumanApproval(ManifestRevisionRules.requiresHumanApproval(
                    initialRuleRisk, policy.isRequireApprovalForLowRisk()));
            r1.setCreatedBy(principal.userId());
            ManifestRevision savedRev = repository.insertRevision(r1);

            insertMembersAndLockOwnership(savedRev.getId(), draftMembers);

            appendEvent(savedJi.getId(), savedRev.getId(), 1, project.getId(),
                    ReleaseEventType.JI_CREATED, principal.userId(),
                    "创建联合迭代集 " + savedJi.getJointIterationKey() + "（"
                            + draftMembers.size() + " 个成员）",
                    mapOf("baseRef", baseRef, "baseSha", probedBaseSha,
                            "memberCount", draftMembers.size()));
            appendEvent(savedJi.getId(), savedRev.getId(), 1, project.getId(),
                    ReleaseEventType.REVISION_CREATED, principal.userId(),
                    "生成初始清单版本 r1",
                    mapOf("manifestHash", manifestHash,
                            "ruleRiskLevel", initialRuleRisk.name()));

            if (autoPrecheck) {
                dispatchPrecheckRun(savedJi, savedRev, draftMembers, principal.userId());
            }
            return new CreateTxResult(savedJi.getId(), true);
        });

        return new CreateOutcome(
                buildDetail(txResult.jointIterationId(), txResult.created() ? 1 : null, principal),
                txResult.created());
    }

    /**
     * 分页查询项目联合迭代集列表。
     *
     * @param projectKey 项目 Key
     * @param statusCsv 逗号分隔状态过滤（可空）
     * @param baseRef 目标基线过滤（可空）
     * @param iterationId 关联迭代过滤（可空）
     * @param keyword 关键词过滤（可空）
     * @param page 页码（从 1 起）
     * @param size 每页大小
     * @param principal 当前登录用户
     * @return 分页概要列表
     */
    public PageResult<JointIterationSummaryResponse> list(String projectKey, String statusCsv,
            String baseRef, Long iterationId, String keyword, int page, int size,
            SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requirePermission(project, principal, ProjectPermission.VIEW);

        int safePage = Math.max(1, page);
        int safeSize = size <= 0 ? 20 : Math.min(size, MAX_PAGE_SIZE);
        int offset = (safePage - 1) * safeSize;
        List<JointIterationStatus> statuses = parseJointIterationStatuses(statusCsv);
        String normalizedBaseRef = baseRef == null || baseRef.isBlank()
                ? null : ManifestRevisionRules.normalizeBaseRef(baseRef);

        long total = repository.countJointIterations(project.getId(), statuses, normalizedBaseRef,
                iterationId, keyword);
        if (total == 0L) {
            return PageResult.empty(safePage, safeSize);
        }

        List<JointIteration> items = repository.listJointIterations(project.getId(), statuses,
                normalizedBaseRef, iterationId, keyword, safeSize, offset);
        List<Long> jiIds = items.stream().map(JointIteration::getId).toList();
        Map<Long, ManifestRevision> revByJiId =
                repository.findCurrentRevisionsByJointIterationIds(jiIds);
        List<Long> revisionIds = revByJiId.values().stream()
                .map(ManifestRevision::getId)
                .toList();
        Map<Long, List<JointIterationMember>> membersByRevId =
                repository.listMembersByRevisionIds(revisionIds);
        List<Long> snapshotJiIds = items.stream()
                .filter(ji -> ji.getReleaseSnapshotId() != null)
                .map(JointIteration::getId)
                .toList();
        Map<Long, ReleaseSnapshot> snapshotByJiId =
                repository.findReleaseSnapshotsByJointIterationIds(snapshotJiIds);

        List<JointIterationSummaryResponse> summaries = new ArrayList<>(items.size());
        for (JointIteration ji : items) {
            ManifestRevision currentRev = revByJiId.get(ji.getId());
            List<JointIterationMember> members = currentRev == null
                    ? List.of()
                    : membersByRevId.getOrDefault(currentRev.getId(), List.of());
            int unresolvedCount = countUnresolvedConflicts(members);
            ReleaseSnapshot snapshot = ji.getReleaseSnapshotId() == null ? null
                    : snapshotByJiId.get(ji.getId());
            summaries.add(new JointIterationSummaryResponse(
                    ji.getId(),
                    ji.getJointIterationKey(),
                    ji.getProjectId(),
                    ji.getProjectKey(),
                    ji.getIterationId(),
                    ji.getIterationName(),
                    ji.getIterationStage(),
                    ji.getTitle(),
                    ji.getBaseRef(),
                    ji.getStatus(),
                    ji.getCurrentRevision(),
                    ji.getFrozenRevision(),
                    ji.getQueuePosition(),
                    ji.getEnqueuedAt(),
                    currentRev == null ? null : currentRev.getStatus(),
                    currentRev == null ? null : currentRev.getMrUrl(),
                    currentRev == null ? null : currentRev.getIntegrationBranch(),
                    currentRev == null ? RiskLevel.LOW : currentRev.getRiskLevel(),
                    members.size(),
                    unresolvedCount,
                    false,
                    null,
                    ji.getReleaseSnapshotId(),
                    snapshot == null ? null : snapshot.getReleaseTag(),
                    snapshot == null ? null : snapshot.getReleaseArtifactRef(),
                    ji.getCreatedBy(),
                    ji.getCreatedAt(),
                    ji.getUpdatedAt(),
                    ji.getPublishedAt(),
                    ji.getRolledBackAt()));
        }
        return new PageResult<>(summaries, total, safePage, safeSize);
    }

    /**
     * 查询联合迭代集详情（支持 {@code ?revision=} 查看只读历史版本）。
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param revision 指定查看的版本号（为空时默认当前最新 {@code current_revision}）
     * @param principal 当前登录用户
     * @return 联合迭代集完整详情
     */
    public JointIterationDetailResponse getDetail(String projectKey, long jointIterationId,
            Integer revision, SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requirePermission(project, principal, ProjectPermission.VIEW);
        JointIteration ji = requireJointIterationInProject(jointIterationId, project.getId());
        return buildDetail(ji.getId(), revision, principal);
    }

    /**
     * 供同模块内服务复用组装最新联合迭代集完整详情视图。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param revision 指定版本号（空为当前版本）
     * @param principal 当前操作用户（可空）
     * @return 完整详情视图
     */
    public JointIterationDetailResponse buildDetail(long jointIterationId, Integer revision,
            SteadTrackPrincipal principal) {
        JointIteration ji = repository.findJointIteration(jointIterationId)
                .orElseThrow(() -> ManifestRevisionRules.notFound(jointIterationId));
        List<ManifestRevision> allRevisions = repository.listRevisions(ji.getId());
        int targetRevNum = revision == null ? ji.getCurrentRevision() : revision;
        ManifestRevision selectedRev = allRevisions.stream()
                .filter(r -> r.getRevision() == targetRevNum)
                .findFirst()
                .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(ji.getId(), targetRevNum));

        List<JointIterationMember> selectedMembers =
                repository.listMembersByRevision(selectedRev.getId());
        List<ConflictResolution> selectedResolutions =
                repository.listConflictResolutionsForRevision(selectedRev.getId());
        ReleaseSnapshot snapshot = ji.getReleaseSnapshotId() == null ? null
                : repository.findReleaseSnapshotByJointIterationId(ji.getId()).orElse(null);
        List<JointIterationEvent> events = repository.listEvents(ji.getId());

        String remoteBaseHead = ji.getStatus().isTerminal()
                ? null : safeGetBranchHeadSha(ji.getProjectId(), ji.getBaseRef());
        boolean baseDrifted = isBaseDrifted(ji, selectedRev, remoteBaseHead);
        boolean canManage = hasProjectPermission(ji.getProjectKey(), principal,
                ProjectPermission.MANAGE_PROJECT);
        boolean canContribute = canManage || hasProjectPermission(ji.getProjectKey(), principal,
                ProjectPermission.EDIT_OWN);
        JointIterationCapabilities capabilities = computeCapabilities(
                ji, selectedRev, selectedMembers, selectedResolutions, snapshot,
                canManage, canContribute);

        List<RevisionSummaryResponse> revSummaries = new ArrayList<>(allRevisions.size());
        for (ManifestRevision r : allRevisions) {
            revSummaries.add(new RevisionSummaryResponse(
                    r.getId(),
                    r.getRevision(),
                    r.getStatus(),
                    r.getBaseSha(),
                    r.getManifestHash(),
                    r.getRiskLevel(),
                    r.isRequiresHumanApproval(),
                    r.getIntegrationBranch(),
                    r.getMrIid(),
                    r.getMrUrl(),
                    r.getSupersededByRevision(),
                    r.getCreatedAt()));
        }

        RevisionDetailResponse selectedDetail = new RevisionDetailResponse(
                selectedRev.getId(),
                selectedRev.getJointIterationId(),
                selectedRev.getRevision(),
                selectedRev.getStatus(),
                selectedRev.getBaseRef(),
                selectedRev.getBaseSha(),
                selectedRev.getManifestJson() == null ? Map.of() : selectedRev.getManifestJson(),
                selectedRev.getManifestHash(),
                selectedRev.getIntegrationBranch(),
                selectedRev.getIntegrationHeadSha(),
                selectedRev.getVerifiedTreeSha(),
                selectedRev.getMrIid(),
                selectedRev.getMrUrl(),
                selectedRev.getRuleRiskLevel(),
                selectedRev.getSuggestedRiskLevel(),
                selectedRev.getRiskLevel(),
                selectedRev.isRequiresHumanApproval(),
                selectedRev.getPrecheckReport() == null
                        ? Map.of() : selectedRev.getPrecheckReport(),
                selectedRev.getValidationReport() == null
                        ? Map.of() : selectedRev.getValidationReport(),
                selectedRev.getArtifactRef(),
                selectedRev.getPreviewUrl(),
                selectedRev.getApprovedBy(),
                selectedRev.getApprovedAt(),
                selectedRev.getApprovalNote(),
                selectedRev.getFailureReason(),
                selectedRev.getSupersededByRevision(),
                selectedMembers.stream().map(MemberResponse::from).toList(),
                selectedResolutions.stream().map(ConflictResolutionResponse::from).toList(),
                selectedRev.getCreatedAt(),
                selectedRev.getUpdatedAt());

        return new JointIterationDetailResponse(
                ji.getId(),
                ji.getJointIterationKey(),
                ji.getProjectId(),
                ji.getProjectKey(),
                ji.getIterationId(),
                ji.getIterationName(),
                ji.getIterationStage(),
                ji.getTitle(),
                ji.getDescription(),
                ji.getBaseRef(),
                ji.getStatus(),
                ji.getCurrentRevision(),
                ji.getFrozenRevision(),
                ji.getQueuePosition(),
                ji.getEnqueuedAt(),
                baseDrifted,
                remoteBaseHead,
                selectedDetail,
                revSummaries,
                ReleaseSnapshotResponse.from(snapshot),
                events.stream().map(JointIterationEventResponse::from).toList(),
                capabilities,
                ji.getVersion(),
                ji.getCreatedBy(),
                ji.getCreatedAt(),
                ji.getUpdatedAt(),
                ji.getPublishedAt(),
                ji.getRolledBackAt(),
                ji.getCanceledAt());
    }

    /**
     * 更新联合迭代集成员（增删、重排、全量替换或显式同步源分支新提交），统一生成 {@code r+1}。
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param request 成员变更请求
     * @param principal 当前登录用户
     * @return 更新后的详情视图
     */
    public JointIterationDetailResponse updateMembers(String projectKey, long jointIterationId,
            UpdateMembersRequest request, SteadTrackPrincipal principal) {
        Project project = requireManage(projectKey, principal);
        requireActiveProject(project);
        if (request == null || request.action() == null) {
            throw ManifestRevisionRules.badRequest("成员变更 action 不能为空");
        }

        String probeBaseRef = requireJointIterationInProject(jointIterationId, project.getId())
                .getBaseRef();

        Integer targetRevNum = executeWithQueueLockRetry(
                project.getId(), jointIterationId, probeBaseRef, ji -> {
            if (!ji.getStatus().allowsManifestMutation()) {
                throw ManifestRevisionRules.invalidState(
                        "当前状态 " + ji.getStatus() + " 不允许修改成员");
            }
            boolean wasInQueue = ji.getStatus() == JointIterationStatus.FROZEN
                    || ji.getStatus() == JointIterationStatus.QUEUED;
            ManifestRevision currentRev = repository.lockRevision(ji.getId(), ji.getCurrentRevision())
                    .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                            ji.getId(), ji.getCurrentRevision()));
            List<JointIterationMember> currentMembers =
                    repository.lockMembersByRevision(currentRev.getId());

            Map<Long, JointIterationMember> currentByItemId = new LinkedHashMap<>();
            for (JointIterationMember m : currentMembers) {
                currentByItemId.put(m.getWorkItemId(), m);
            }

            List<JointIterationMember> targetMembers;
            List<Long> resolutionInvalidationWorkItemIds = new ArrayList<>();
            String eventType = ReleaseEventType.MEMBERS_UPDATED;
            String eventMessage;

            switch (request.action()) {
                case ADD -> {
                    List<Long> addIds = normalizeWorkItemIdList(request.workItemIds());
                    for (Long id : addIds) {
                        if (currentByItemId.containsKey(id)) {
                            throw ManifestRevisionRules.badRequest(
                                    "工作项 " + id + " 已在当前联合迭代集中");
                        }
                    }
                    List<DeliveryCandidate> addCandidates = validateAndLoadCandidates(
                            project.getId(), addIds, Set.of(ji.getId()));
                    targetMembers = new ArrayList<>(currentMembers);
                    int order = targetMembers.size();
                    for (DeliveryCandidate c : addCandidates) {
                        order++;
                        targetMembers.add(buildMemberFromCandidate(ji.getId(), c, order));
                    }
                    eventMessage = "新增 " + addCandidates.size() + " 个集成成员并生成新清单版本";
                }
                case REMOVE -> {
                    Set<Long> removeIds = new LinkedHashSet<>();
                    if (request.targetWorkItemId() != null) {
                        removeIds.add(request.targetWorkItemId());
                    }
                    if (request.workItemIds() != null) {
                        removeIds.addAll(request.workItemIds());
                    }
                    if (removeIds.isEmpty()) {
                        throw ManifestRevisionRules.badRequest("REMOVE 操作必须指定要移除的工作项 ID");
                    }
                    targetMembers = new ArrayList<>();
                    int removedCount = 0;
                    for (JointIterationMember m : currentMembers) {
                        if (removeIds.contains(m.getWorkItemId())) {
                            removedCount++;
                            resolutionInvalidationWorkItemIds.add(m.getWorkItemId());
                        } else {
                            targetMembers.add(m);
                        }
                    }
                    if (removedCount == 0) {
                        throw ManifestRevisionRules.memberNotFound("指定的成员工作项不在当前集合中");
                    }
                    if (targetMembers.isEmpty()) {
                        throw ManifestRevisionRules.badRequest(
                                "联合迭代集至少保留一个成员，如需废弃请调用取消接口");
                    }
                    eventType = ReleaseEventType.MEMBER_REMOVED;
                    eventMessage = "剔除 " + removedCount + " 个成员（原因："
                            + safeReason(request.reason(), "主动移出") + "）并生成新清单版本";
                }
                case REORDER -> {
                    List<Long> newOrderIds = normalizeWorkItemIdList(request.workItemIds());
                    if (newOrderIds.size() != currentByItemId.size()
                            || !currentByItemId.keySet().containsAll(newOrderIds)) {
                        throw ManifestRevisionRules.badRequest(
                                "REORDER 必须提供当前全部成员工作项的完整重排列表");
                    }
                    targetMembers = new ArrayList<>(newOrderIds.size());
                    for (Long id : newOrderIds) {
                        targetMembers.add(currentByItemId.get(id));
                    }
                    eventMessage = "调整成员合并顺序并生成新清单版本";
                }
                case SYNC_SOURCE -> {
                    Set<Long> syncIds = new LinkedHashSet<>();
                    if (request.targetWorkItemId() != null) {
                        syncIds.add(request.targetWorkItemId());
                    } else if (request.workItemIds() != null && !request.workItemIds().isEmpty()) {
                        syncIds.addAll(request.workItemIds());
                    } else {
                        for (JointIterationMember m : currentMembers) {
                            if (m.isSourceUpdated()) {
                                syncIds.add(m.getWorkItemId());
                            }
                        }
                    }
                    if (syncIds.isEmpty()) {
                        throw ManifestRevisionRules.badRequest("没有可同步源分支更新的成员");
                    }
                    targetMembers = new ArrayList<>(currentMembers.size());
                    int syncedCount = 0;
                    for (JointIterationMember m : currentMembers) {
                        if (syncIds.contains(m.getWorkItemId())) {
                            DeliveryCandidate latestCandidate = repository
                                    .findCandidateByWorkItemId(m.getWorkItemId())
                                    .orElseThrow(() -> ManifestRevisionRules.candidateNotFound(
                                            "未找到工作项 " + m.getItemKey() + " 的候选快照"));
                            assertSafeFromRollbackReapply(
                                    latestCandidate.getWorkItemId(),
                                    latestCandidate.getItemKey(),
                                    latestCandidate.getSourceBranch(),
                                    latestCandidate.getSourceSha());
                            JointIterationMember synced = buildMemberFromCandidate(
                                    ji.getId(), latestCandidate, m.getMergeOrder());
                            if (!synced.getSourceSha().equalsIgnoreCase(m.getSourceSha())
                                    || m.isSourceUpdated()) {
                                syncedCount++;
                                resolutionInvalidationWorkItemIds.add(m.getWorkItemId());
                            }
                            targetMembers.add(synced);
                        } else {
                            targetMembers.add(m);
                        }
                    }
                    if (syncedCount == 0) {
                        return ji.getCurrentRevision();
                    }
                    eventType = ReleaseEventType.MEMBER_SYNCED;
                    eventMessage = "同步 " + syncedCount + " 个成员的源分支最新提交并生成新清单版本";
                }
                case REPLACE -> {
                    List<Long> desiredIds = normalizeWorkItemIdList(request.workItemIds());
                    Set<Long> desiredSet = new LinkedHashSet<>(desiredIds);
                    for (JointIterationMember m : currentMembers) {
                        if (!desiredSet.contains(m.getWorkItemId())) {
                            resolutionInvalidationWorkItemIds.add(m.getWorkItemId());
                        }
                    }
                    List<Long> newlyAddedIds = desiredIds.stream()
                            .filter(id -> !currentByItemId.containsKey(id))
                            .toList();
                    Map<Long, DeliveryCandidate> addedMap = new HashMap<>();
                    if (!newlyAddedIds.isEmpty()) {
                        for (DeliveryCandidate c : validateAndLoadCandidates(
                                project.getId(), newlyAddedIds, Set.of(ji.getId()))) {
                            addedMap.put(c.getWorkItemId(), c);
                        }
                    }
                    targetMembers = new ArrayList<>(desiredIds.size());
                    for (int i = 0; i < desiredIds.size(); i++) {
                        Long id = desiredIds.get(i);
                        JointIterationMember existing = currentByItemId.get(id);
                        if (existing != null) {
                            targetMembers.add(existing);
                        } else {
                            targetMembers.add(buildMemberFromCandidate(
                                    ji.getId(), addedMap.get(id), i + 1));
                        }
                    }
                    eventMessage = "更新集成成员清单（共 " + targetMembers.size() + " 个成员）";
                }
                default -> throw ManifestRevisionRules.badRequest(
                        "不支持的成员变更类型: " + request.action());
            }

            if (!resolutionInvalidationWorkItemIds.isEmpty()) {
                repository.invalidateActiveResolutionsForWorkItems(
                        ji.getId(), resolutionInvalidationWorkItemIds);
            }

            ManifestRevision nextRev = executeBumpRevisionLocked(
                    ji, currentRev, currentMembers, targetMembers, currentRev.getBaseSha(),
                    false, eventType, eventMessage,
                    mapOf("action", request.action().name(), "reason", request.reason()),
                    principal.userId(), true);

            if (wasInQueue) {
                resequenceAndScheduleQueueAdvance(
                        ji.getProjectId(), ji.getBaseRef(),
                        "联合迭代集 " + ji.getJointIterationKey() + " 因成员变更退出发布队列");
            }
            return nextRev.getRevision();
        });

        return buildDetail(jointIterationId, targetRevNum, principal);
    }

    /**
     * 显式拉齐目标基线分支最新提交，生成 {@code r+1} 并触发重新预检。
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param request 拉齐请求
     * @param principal 当前登录用户
     * @return 更新后的详情视图
     */
    public JointIterationDetailResponse rebaseBase(String projectKey, long jointIterationId,
            RebaseBaseRequest request, SteadTrackPrincipal principal) {
        Project project = requireManage(projectKey, principal);
        requireActiveProject(project);

        // 在加锁事务之前完成目标基线 HEAD 探测，避免持行锁阻塞 GitLab HTTP 请求
        JointIteration probeJi = requireJointIterationInProject(jointIterationId, project.getId());
        if (!probeJi.getStatus().allowsManifestMutation()) {
            throw ManifestRevisionRules.invalidState(
                    "当前状态 " + probeJi.getStatus() + " 不允许拉齐目标基线");
        }
        ManifestRevision probeRev = repository.findRevision(
                        probeJi.getId(), probeJi.getCurrentRevision())
                .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                        probeJi.getId(), probeJi.getCurrentRevision()));

        String requestedSha = request == null
                ? null : ManifestRevisionRules.trimToNull(request.targetBaseSha());
        final String targetBaseSha = requestedSha != null
                ? ManifestRevisionRules.requireValidSha(requestedSha, "targetBaseSha")
                : resolveBaseSha(project.getId(), probeJi.getBaseRef(), probeRev.getBaseSha());
        final String reason = request == null ? null : request.reason();

        Integer targetRevNum = executeWithQueueLockRetry(
                project.getId(), jointIterationId, probeJi.getBaseRef(), ji -> {
            if (!ji.getStatus().allowsManifestMutation()) {
                throw ManifestRevisionRules.invalidState(
                        "当前状态 " + ji.getStatus() + " 不允许拉齐目标基线");
            }
            boolean wasInQueue = ji.getStatus() == JointIterationStatus.FROZEN
                    || ji.getStatus() == JointIterationStatus.QUEUED;
            ManifestRevision currentRev = repository.lockRevision(ji.getId(), ji.getCurrentRevision())
                    .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                            ji.getId(), ji.getCurrentRevision()));
            List<JointIterationMember> currentMembers =
                    repository.lockMembersByRevision(currentRev.getId());

            if (targetBaseSha.equalsIgnoreCase(currentRev.getBaseSha())) {
                return ji.getCurrentRevision();
            }

            ManifestRevision nextRev = executeBumpRevisionLocked(
                    ji, currentRev, currentMembers, currentMembers, targetBaseSha,
                    false, ReleaseEventType.BASE_REBASED,
                    "拉齐目标基线至 " + ManifestRevisionRules.shortSha(targetBaseSha)
                            + "（原基线 "
                            + ManifestRevisionRules.shortSha(currentRev.getBaseSha()) + "）",
                    mapOf("oldBaseSha", currentRev.getBaseSha(), "newBaseSha", targetBaseSha,
                            "reason", reason),
                    principal.userId(), true);

            if (wasInQueue) {
                resequenceAndScheduleQueueAdvance(
                        ji.getProjectId(), ji.getBaseRef(),
                        "联合迭代集 " + ji.getJointIterationKey() + " 因拉齐基线退出发布队列");
            }
            return nextRev.getRevision();
        });

        return buildDetail(jointIterationId, targetRevNum, principal);
    }

    /**
     * 取消联合迭代集，关闭未合并 MR 并释放全部成员工作项的排他所有权。
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param request 取消请求
     * @param principal 当前登录用户
     * @return 更新后的详情视图
     */
    public JointIterationDetailResponse cancel(String projectKey, long jointIterationId,
            CancelJointIterationRequest request, SteadTrackPrincipal principal) {
        Project project = requireManage(projectKey, principal);
        requireActiveProject(project);

        String probeBaseRef = requireJointIterationInProject(jointIterationId, project.getId())
                .getBaseRef();

        Integer revNum = executeWithQueueLockRetry(
                project.getId(), jointIterationId, probeBaseRef, ji -> {
            if (ji.getStatus() == JointIterationStatus.PUBLISHING || ji.getStatus().isTerminal()) {
                throw ManifestRevisionRules.invalidState(
                        "当前状态 " + ji.getStatus() + " 不允许取消");
            }
            boolean wasInQueue = ji.getStatus() == JointIterationStatus.FROZEN
                    || ji.getStatus() == JointIterationStatus.QUEUED;
            ManifestRevision currentRev = repository.lockRevision(ji.getId(), ji.getCurrentRevision())
                    .orElse(null);
            List<JointIterationMember> currentMembers = currentRev == null
                    ? List.of() : repository.lockMembersByRevision(currentRev.getId());

            repository.cancelActiveRunsForJointIteration(ji.getId());
            if (currentRev != null && !currentRev.getStatus().isTerminal()) {
                closeRevisionMrSafely(ji.getProjectId(), currentRev,
                        "联合迭代集 " + ji.getJointIterationKey() + " 已取消");
                currentRev.setStatus(ManifestRevisionStatus.SUPERSEDED);
                repository.updateRevision(currentRev);
            }
            if (currentRev != null) {
                scheduleRevisionBranchCleanup(ji, currentRev, currentMembers, principal.userId(),
                        "联合迭代集已取消");
            }

            repository.deactivateAllMembersByJointIteration(ji.getId());
            for (JointIterationMember m : currentMembers) {
                repository.updateCandidateStatus(m.getWorkItemId(),
                        DeliveryCandidateStatus.AVAILABLE, false);
            }

            ji.setStatus(JointIterationStatus.CANCELED);
            ji.setFrozenRevision(null);
            ji.setQueuePosition(null);
            ji.setEnqueuedAt(null);
            ji.setCanceledAt(OffsetDateTime.now());
            ji.setUpdatedBy(principal.userId());
            repository.updateJointIteration(ji);

            String reason = request == null
                    ? null : ManifestRevisionRules.trimToNull(request.reason());
            appendEvent(ji.getId(), currentRev == null ? null : currentRev.getId(),
                    currentRev == null ? null : currentRev.getRevision(), ji.getProjectId(),
                    ReleaseEventType.CANCELED, principal.userId(),
                    "已取消联合迭代集" + (reason == null ? "" : "（原因：" + reason + "）"),
                    mapOf("reason", reason));

            if (wasInQueue) {
                resequenceAndScheduleQueueAdvance(
                        ji.getProjectId(), ji.getBaseRef(),
                        "联合迭代集 " + ji.getJointIterationKey() + " 已取消并退出发布队列");
            }
            return ji.getCurrentRevision();
        });

        return buildDetail(jointIterationId, revNum, principal);
    }

    // ------------------------------------------------------------------
    // 4. 核心版本演进原语 bumpRevision（供冲突回填与发布队列漂移重验复用）
    // ------------------------------------------------------------------

    /**
     * 在已持有或即将获取严格锁序的事务内生成下一个不可变 {@link ManifestRevision}，
     * 将旧版本置为 {@code SUPERSEDED}、关闭旧 MR 并执行 {@code resolved_against_hash} 依赖失效引擎。
     *
     * @param jointIterationId 联合迭代集 ID
     * @param newBaseSha 目标基线 SHA（为空则沿用当前版本基线）
     * @param updatedMembers 新版本有序成员列表（为空则沿用当前版本成员）
     * @param keepResolutionsOnBaseChange 当基线变更时是否保留与新基线仍兼容的解决提交
     * @param eventType 触发此次版本升级的审计事件类型
     * @param eventMessage 审计说明
     * @param eventData 审计结构化附带字段
     * @param actorId 操作人用户 ID（系统触发可空）
     * @param autoPrecheck 是否立即自动派发 {@code RELEASE_PRECHECK}
     * @return 新生成的 {@link ManifestRevision}
     */
    @Transactional
    public ManifestRevision bumpRevision(long jointIterationId, String newBaseSha,
            List<JointIterationMember> updatedMembers, boolean keepResolutionsOnBaseChange,
            String eventType, String eventMessage, Map<String, Object> eventData,
            Long actorId, boolean autoPrecheck) {
        JointIteration ji = repository.lockJointIteration(jointIterationId)
                .orElseThrow(() -> ManifestRevisionRules.notFound(jointIterationId));
        if (!ji.getStatus().allowsManifestMutation()) {
            throw ManifestRevisionRules.invalidState(
                    "当前状态 " + ji.getStatus() + " 不允许生成新清单版本");
        }
        ManifestRevision currentRev = repository.lockRevision(ji.getId(), ji.getCurrentRevision())
                .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                        ji.getId(), ji.getCurrentRevision()));
        List<JointIterationMember> currentMembers =
                repository.lockMembersByRevision(currentRev.getId());

        String targetBase = ManifestRevisionRules.trimToNull(newBaseSha) == null
                ? currentRev.getBaseSha()
                : ManifestRevisionRules.requireValidSha(newBaseSha, "newBaseSha");
        List<JointIterationMember> targetMembers =
                updatedMembers == null || updatedMembers.isEmpty() ? currentMembers : updatedMembers;

        return executeBumpRevisionLocked(ji, currentRev, currentMembers, targetMembers, targetBase,
                keepResolutionsOnBaseChange, eventType, eventMessage, eventData, actorId,
                autoPrecheck);
    }

    /**
     * 为指定已存在且处于可预检状态的清单版本派发 {@code RELEASE_PRECHECK} 作业。
     *
     * @param ji 联合迭代集（已加锁）
     * @param rev 清单版本（已加锁）
     * @param members 当前版本成员列表
     * @param actorId 操作人 ID
     * @return 创建的 {@link ReleaseRun}
     */
    public ReleaseRun dispatchPrecheckRun(JointIteration ji, ManifestRevision rev,
            List<JointIterationMember> members, Long actorId) {
        ProjectReleasePolicy policy = policyService.getEffectivePolicy(ji.getProjectId());
        RepoContext repoContext = repository.resolveRepoContext(ji.getProjectId());
        List<MemberExecutionSpec> specs = toExecutionSpecs(members);
        PrecheckPayload payload = new PrecheckPayload(
                repoContext,
                rev.getBaseRef(),
                rev.getBaseSha(),
                rev.getManifestHash(),
                specs,
                policy.getHighRiskPathPatterns(),
                policy.getMediumRiskPathPatterns());

        @SuppressWarnings("unchecked")
        Map<String, Object> payloadMap = toPayloadMap(payload);
        ReleaseRun run = new ReleaseRun();
        run.setJointIterationId(ji.getId());
        run.setRevisionId(rev.getId());
        run.setRevision(rev.getRevision());
        run.setProjectId(ji.getProjectId());
        run.setRunType(ReleaseRunType.RELEASE_PRECHECK);
        run.setStatus(ReleaseRunStatus.QUEUED);
        run.setAttempt(1);
        run.setPayload(payloadMap);
        run.setCreatedBy(actorId);
        ReleaseRun insertedRun = repository.insertRun(run);

        rev.setStatus(ManifestRevisionStatus.PRECHECKING);
        rev.setFailureReason(null);
        repository.updateRevision(rev);

        if (ji.getStatus() == JointIterationStatus.DRAFT) {
            ji.setStatus(JointIterationStatus.ACTIVE);
            ji.setUpdatedBy(actorId);
            repository.updateJointIteration(ji);
        }

        appendEvent(ji.getId(), rev.getId(), rev.getRevision(), ji.getProjectId(),
                ReleaseEventType.PRECHECK_STARTED, actorId,
                "已派发清单版本 r" + rev.getRevision() + " 的 L1/L2 只读预检作业",
                mapOf("runId", insertedRun.getId(), "baseSha", rev.getBaseSha()));

        return insertedRun;
    }

    private ManifestRevision executeBumpRevisionLocked(
            JointIteration ji,
            ManifestRevision currentRev,
            List<JointIterationMember> previousMembers,
            List<JointIterationMember> candidateTargetMembers,
            String targetBaseSha,
            boolean keepResolutionsOnBaseChange,
            String eventType,
            String eventMessage,
            Map<String, Object> eventData,
            Long actorId,
            boolean autoPrecheck) {

        int nextRevisionNum = ji.getCurrentRevision() + 1;
        boolean baseShaChanged = !targetBaseSha.equalsIgnoreCase(currentRev.getBaseSha());

        // 1. 取消旧版本未完成的执行器作业并关闭旧 MR
        repository.cancelActiveRunsForJointIteration(ji.getId());
        if (!currentRev.getStatus().isTerminal()) {
            closeRevisionMrSafely(ji.getProjectId(), currentRev,
                    "已被清单版本 r" + nextRevisionNum + " 取代");
            currentRev.setStatus(ManifestRevisionStatus.SUPERSEDED);
            currentRev.setSupersededByRevision(nextRevisionNum);
            repository.updateRevision(currentRev);
        }
        scheduleRevisionBranchCleanup(ji, currentRev, previousMembers, actorId,
                "已被清单版本 r" + nextRevisionNum + " 取代");

        // 2. 停用旧版本成员行释放局部唯一索引，再执行依赖失效引擎计算新版本成员
        repository.deactivateMembersByRevision(currentRev.getId());

        ResolutionCompatibilityEvaluator.Evaluation compatibilityEvaluation = null;
        if (baseShaChanged && !keepResolutionsOnBaseChange) {
            compatibilityEvaluation = ResolutionCompatibilityEvaluator.evaluate(
                    resolutionCompatibilityPort, ji.getProjectId(), targetBaseSha,
                    candidateTargetMembers);
        }
        Set<Long> compatibleWorkItemIds = compatibilityEvaluation == null
                ? Set.of() : compatibilityEvaluation.compatibleWorkItemIds();
        ManifestRevisionRules.InvalidationOutcome invalidation =
                ManifestRevisionRules.evaluateDependencyInvalidation(
                        currentRev.getBaseSha(), targetBaseSha, baseShaChanged,
                        keepResolutionsOnBaseChange, compatibleWorkItemIds,
                        candidateTargetMembers);
        if (!invalidation.invalidatedResolutionIds().isEmpty()) {
            repository.invalidateConflictResolutions(invalidation.invalidatedResolutionIds());
        }

        List<JointIterationMember> evaluatedMembers = invalidation.evaluatedMembers();
        List<Long> resolutionIds = evaluatedMembers.stream()
                .map(JointIterationMember::getResolutionId)
                .filter(id -> id != null)
                .distinct()
                .toList();
        repository.invalidateUnretainedResolutionsInRevision(currentRev.getId(), resolutionIds);
        List<ConflictResolution> retainedResolutions =
                repository.findConflictResolutionsByIds(resolutionIds);
        boolean hasResolvedConflicts = !retainedResolutions.isEmpty();
        int maxConflictTasks = retainedResolutions.stream()
                .mapToInt(r -> 1 + (r.getConflictWithItemIds() == null
                        ? 0 : r.getConflictWithItemIds().size()))
                .max()
                .orElse(0);

        ProjectReleasePolicy policy = policyService.getEffectivePolicy(ji.getProjectId());
        RiskLevel ruleRisk = ManifestRevisionRules.evaluateRuleRiskLevel(
                evaluatedMembers, null, policy.getHighRiskPathPatterns(),
                policy.getMediumRiskPathPatterns(), hasResolvedConflicts, maxConflictTasks);
        RiskLevel suggestedFromResolutions = retainedResolutions.stream()
                .map(ConflictResolution::getFinalRiskLevel)
                .reduce(RiskLevel.LOW, RiskLevel::max);
        RiskLevel finalRisk = ManifestRevisionRules.computeFinalRiskLevel(
                ruleRisk, suggestedFromResolutions);

        ManifestSnapshot snapshot = ManifestRevisionRules.buildManifestSnapshot(
                ji.getId(), nextRevisionNum, ji.getBaseRef(), targetBaseSha, evaluatedMembers);
        String manifestHash = ManifestRevisionRules.computeManifestHash(
                ji.getBaseRef(), targetBaseSha, snapshot.members());

        ManifestRevision nextRev = new ManifestRevision();
        nextRev.setJointIterationId(ji.getId());
        nextRev.setRevision(nextRevisionNum);
        nextRev.setStatus(ManifestRevisionStatus.CREATED);
        nextRev.setBaseRef(ji.getBaseRef());
        nextRev.setBaseSha(targetBaseSha);
        nextRev.setManifestJson(ManifestRevisionRules.toManifestJsonMap(snapshot, manifestHash));
        nextRev.setManifestHash(manifestHash);
        nextRev.setRuleRiskLevel(ruleRisk);
        nextRev.setSuggestedRiskLevel(suggestedFromResolutions);
        nextRev.setRiskLevel(finalRisk);
        nextRev.setRequiresHumanApproval(ManifestRevisionRules.requiresHumanApproval(
                finalRisk, policy.isRequireApprovalForLowRisk()));
        nextRev.setCreatedBy(actorId);
        ManifestRevision savedNextRev = repository.insertRevision(nextRev);

        // 3. 插入新版本成员并同步候选池状态（移出恢复 AVAILABLE，留存/新入置 IN_RELEASE）
        Set<Long> newItemIds = new LinkedHashSet<>();
        for (JointIterationMember m : evaluatedMembers) {
            newItemIds.add(m.getWorkItemId());
        }
        for (JointIterationMember old : previousMembers) {
            if (!newItemIds.contains(old.getWorkItemId())) {
                repository.updateCandidateStatus(old.getWorkItemId(),
                        DeliveryCandidateStatus.AVAILABLE, false);
            }
        }
        List<JointIterationMember> savedNextMembers =
                insertMembersAndLockOwnership(savedNextRev.getId(), evaluatedMembers);
        for (JointIterationMember m : savedNextMembers) {
            repository.updateCandidateStatus(m.getWorkItemId(),
                    DeliveryCandidateStatus.IN_RELEASE, m.isSourceUpdated());
        }

        // 4. 更新容器层状态：退出冻结/队列并回置 ACTIVE
        ji.setCurrentRevision(nextRevisionNum);
        ji.setFrozenRevision(null);
        ji.setQueuePosition(null);
        ji.setEnqueuedAt(null);
        ji.setStatus(JointIterationStatus.ACTIVE);
        ji.setUpdatedBy(actorId);
        repository.updateJointIteration(ji);

        // 5. 不可变审计流水与监听器回调
        appendEvent(ji.getId(), currentRev.getId(), currentRev.getRevision(), ji.getProjectId(),
                ReleaseEventType.REVISION_SUPERSEDED, actorId,
                "清单版本 r" + currentRev.getRevision() + " 已被 r" + nextRevisionNum + " 取代",
                mapOf("supersededByRevision", nextRevisionNum));

        if (eventType != null) {
            appendEvent(ji.getId(), savedNextRev.getId(), nextRevisionNum, ji.getProjectId(),
                    eventType, actorId, eventMessage, eventData);
        }

        if (!invalidation.invalidatedWorkItemIds().isEmpty()) {
            Map<String, Object> invalidationData = new LinkedHashMap<>(mapOf(
                    "invalidatedWorkItemIds", invalidation.invalidatedWorkItemIds(),
                    "invalidatedResolutionIds", invalidation.invalidatedResolutionIds()));
            if (compatibilityEvaluation != null) {
                invalidationData.putAll(compatibilityEvaluation.toEventData(
                        compatibilityEvaluation.decisions()));
            }
            String compatibilitySuffix = compatibilityEvaluation != null
                    && !compatibilityEvaluation.resetDecisions().isEmpty()
                    ? "（基线兼容性探测判定 " + compatibilityEvaluation.resetDecisions().size()
                            + " 个不兼容或无法判定，按保守策略重置）"
                    : "";
            appendEvent(ji.getId(), savedNextRev.getId(), nextRevisionNum, ji.getProjectId(),
                    ReleaseEventType.RESOLUTION_INVALIDATED, actorId,
                    "基线或前序成员变更导致 " + invalidation.invalidatedWorkItemIds().size()
                            + " 个成员的旧冲突解决依赖失效，已强制重置回 source_sha"
                            + compatibilitySuffix,
                    invalidationData);
            for (JointIterationMember m : savedNextMembers) {
                if (m.getMemberStatus() == MemberStatus.INVALIDATED) {
                    notifyListeners(l -> l.onMemberConflictOrUpdated(new MemberStateEvent(
                            ji.getId(), ji.getJointIterationKey(), ji.getProjectId(),
                            nextRevisionNum, m.getWorkItemId(), m.getItemKey(),
                            MemberStatus.INVALIDATED, List.of(), null,
                            "前序成员或基线变化导致冲突解决失效，已重置回 source_sha")));
                }
            }
        }

        appendEvent(ji.getId(), savedNextRev.getId(), nextRevisionNum, ji.getProjectId(),
                ReleaseEventType.REVISION_CREATED, actorId,
                "创建新清单版本 r" + nextRevisionNum,
                mapOf("manifestHash", manifestHash, "baseSha", targetBaseSha));

        if (autoPrecheck) {
            dispatchPrecheckRun(ji, savedNextRev, savedNextMembers, actorId);
        }
        return repository.findRevisionById(savedNextRev.getId()).orElse(savedNextRev);
    }

    // ------------------------------------------------------------------
    // 5. 共享辅助方法（供本包下其他核心服务调用）
    // ------------------------------------------------------------------

    public Project requireProject(String projectKey) {
        Project project = projectKey == null ? null : projectMapper.findByKey(projectKey.trim());
        if (project == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        return project;
    }

    public void requireActiveProject(Project project) {
        if (project.isArchived()) {
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    public Project requireManage(String projectKey, SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requirePermission(project, principal, ProjectPermission.MANAGE_PROJECT);
        return project;
    }

    public void requirePermission(Project project, SteadTrackPrincipal principal,
            ProjectPermission permission) {
        if (!hasProjectPermission(project.getKey(), principal, permission)) {
            throw ManifestRevisionRules.forbidden("缺少联合迭代发布权限：" + permission.name());
        }
    }

    public boolean hasProjectPermission(String projectKey, SteadTrackPrincipal principal,
            ProjectPermission permission) {
        if (principal == null) {
            return false;
        }
        if (principal.systemAdmin()) {
            return true;
        }
        ProjectRole role = projectRolePort.roleOf(projectKey, principal.userId());
        return role != null && role.allows(permission);
    }

    public void requireContributorPermission(Project project, WorkItemSnapshot item,
            SteadTrackPrincipal principal) {
        if (hasProjectPermission(project.getKey(), principal, ProjectPermission.MANAGE_PROJECT)) {
            return;
        }
        if (hasProjectPermission(project.getKey(), principal, ProjectPermission.EDIT_OWN)) {
            boolean ownsItem = (item.assigneeId() != null && item.assigneeId() == principal.userId())
                    || (item.reporterId() != null && item.reporterId() == principal.userId())
                    || (item.assigneeId() == null && item.reporterId() == null);
            if (ownsItem) {
                return;
            }
        }
        throw ManifestRevisionRules.forbidden("仅项目负责人或工作项责任人可登记交付分支");
    }

    public JointIteration requireJointIterationInProject(long jointIterationId, long projectId) {
        JointIteration ji = repository.findJointIteration(jointIterationId)
                .orElseThrow(() -> ManifestRevisionRules.notFound(jointIterationId));
        if (ji.getProjectId() != projectId) {
            throw ManifestRevisionRules.notFound(jointIterationId);
        }
        return ji;
    }

    public JointIteration lockJointIterationInProject(long jointIterationId, long projectId) {
        JointIteration ji = repository.lockJointIteration(jointIterationId)
                .orElseThrow(() -> ManifestRevisionRules.notFound(jointIterationId));
        if (ji.getProjectId() != projectId) {
            throw ManifestRevisionRules.notFound(jointIterationId);
        }
        return ji;
    }

    public String resolveBaseSha(long projectId, String baseRef, String fallbackSha) {
        String remoteSha = safeGetBranchHeadSha(projectId, baseRef);
        if (ManifestRevisionRules.isValidSha(remoteSha)) {
            return remoteSha.toLowerCase(Locale.ROOT);
        }
        if (ManifestRevisionRules.isValidSha(fallbackSha)) {
            return fallbackSha.toLowerCase(Locale.ROOT);
        }
        return ManifestRevisionRules.ZERO_SHA;
    }

    public String resolveBranchHeadFromGateway(long projectId, String branchName) {
        return safeGetBranchHeadSha(projectId, branchName);
    }

    public void appendEvent(long jointIterationId, Long revisionId, Integer revision,
            long projectId, String eventType, Long actorId, String message,
            Map<String, Object> data) {
        JointIterationEvent e = new JointIterationEvent();
        e.setJointIterationId(jointIterationId);
        e.setRevisionId(revisionId);
        e.setRevision(revision);
        e.setProjectId(projectId);
        e.setEventType(eventType);
        e.setActorId(actorId);
        e.setMessage(message == null ? "" : message);
        e.setData(data == null ? new LinkedHashMap<>() : new LinkedHashMap<>(data));
        repository.appendEvent(e);
    }

    public List<MemberExecutionSpec> toExecutionSpecs(List<JointIterationMember> members) {
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        List<Long> itemIds = members.stream().map(JointIterationMember::getWorkItemId).toList();
        Map<Long, DeliveryCandidate> candidateMap = new HashMap<>();
        if (!itemIds.isEmpty()) {
            long projectId = members.get(0).getJointIterationId();
            // 直接按工作项读取候选元数据（含 requirementSpecRef）
            for (Long itemId : itemIds) {
                repository.findCandidateByWorkItemId(itemId)
                        .ifPresent(c -> candidateMap.put(itemId, c));
            }
            if (projectId <= 0) {
                // ignore
            }
        }
        List<MemberExecutionSpec> specs = new ArrayList<>(members.size());
        for (JointIterationMember m : members) {
            DeliveryCandidate c = candidateMap.get(m.getWorkItemId());
            specs.add(new MemberExecutionSpec(
                    m.getId(),
                    m.getWorkItemId(),
                    m.getItemKey(),
                    m.getProducerType(),
                    m.getProducerRef(),
                    m.getMergeOrder(),
                    m.getSourceBranch(),
                    m.getSourceSha(),
                    m.getEffectiveSha(),
                    m.getResolvedAgainstHash(),
                    m.getChangedFiles() == null ? List.of() : List.copyOf(m.getChangedFiles()),
                    m.getAcceptanceTestCommands() == null
                            ? List.of() : List.copyOf(m.getAcceptanceTestCommands()),
                    c == null ? null : c.getRequirementSpecRef()));
        }
        return List.copyOf(specs);
    }

    /**
     * 安全关闭旧清单版本 MR；若当前处于活跃 Spring 事务内，延迟到 {@code afterCommit} 执行，
     * 严禁在持有数据库行锁期间阻塞外部 GitLab HTTP 调用。
     *
     * @param projectId 项目 ID
     * @param rev 目标清单版本
     * @param note 关闭附言
     */
    public void closeRevisionMrSafely(long projectId, ManifestRevision rev, String note) {
        if (rev == null || rev.getMrIid() == null) {
            return;
        }
        ReleaseGitLabGateway gateway = gitLabGatewayProvider == null
                ? null : gitLabGatewayProvider.getIfAvailable();
        if (gateway == null) {
            return;
        }
        final long mrIid = rev.getMrIid();
        final long jiId = rev.getJointIterationId();
        final int revNum = rev.getRevision();
        runAfterCommit(() -> {
            try {
                gateway.closeMergeRequest(projectId, mrIid, note);
            } catch (RuntimeException ex) {
                log.warn("关闭旧清单版本 MR 失败 jiId={} rev={} mrIid={} err={}",
                        jiId, revNum, mrIid, ex.getMessage());
            }
        });
    }

    /**
     * 重试清理此前失败的旧版本临时分支，保留失败事件对应的重试入口。
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param principal 当前登录用户
     * @return 更新后的详情视图
     */
    public JointIterationDetailResponse retryBranchCleanup(String projectKey, long jointIterationId,
            SteadTrackPrincipal principal) {
        Project project = requireManage(projectKey, principal);
        requireActiveProject(project);
        JointIteration ji = requireJointIterationInProject(jointIterationId, project.getId());
        retryFailedRevisionBranchCleanup(ji.getId(), project.getId(),
                principal == null ? null : principal.userId());
        return buildDetail(jointIterationId, null, principal);
    }

    /**
     * 扫描 {@code BRANCH_CLEANUP_FAILED} 事件并重新删除其中仍属契约白名单的临时分支。
     *
     * @param jiId 联合迭代集 ID
     * @param projectId 项目 ID
     * @param actorId 操作人 ID（系统触发可空）
     * @return 本次尝试清理的分支数量
     */
    public int retryFailedRevisionBranchCleanup(long jiId, long projectId, Long actorId) {
        List<JointIterationEvent> events = repository.listEvents(jiId);
        Map<Integer, LinkedHashSet<String>> branchesByRevision = new LinkedHashMap<>();
        Map<Integer, Long> revisionIds = new LinkedHashMap<>();
        for (JointIterationEvent e : events) {
            if (!ReleaseEventType.BRANCH_CLEANUP_FAILED.equals(e.getEventType())
                    || e.getRevision() == null) {
                continue;
            }
            int revNum = e.getRevision();
            if (e.getRevisionId() != null) {
                revisionIds.putIfAbsent(revNum, e.getRevisionId());
            }
            Object raw = e.getData() == null ? null : e.getData().get("failedBranches");
            List<String> candidates = new ArrayList<>();
            if (raw instanceof Collection<?> c) {
                for (Object o : c) {
                    if (o != null) {
                        candidates.add(String.valueOf(o));
                    }
                }
            } else if (raw != null) {
                candidates.add(String.valueOf(raw));
            }
            for (String candidate : candidates) {
                String allowed = normalizeWhitelistedCleanupBranch(candidate, jiId, revNum);
                if (allowed != null) {
                    branchesByRevision.computeIfAbsent(revNum, k -> new LinkedHashSet<>())
                            .add(allowed);
                }
            }
        }
        if (branchesByRevision.isEmpty()) {
            return 0;
        }

        ReleaseGitLabGateway gateway = gitLabGatewayProvider == null
                ? null : gitLabGatewayProvider.getIfAvailable();
        int attempted = 0;
        List<String> succeededBranches = new ArrayList<>();
        List<String> failedBranches = new ArrayList<>();
        Map<String, String> errors = new LinkedHashMap<>();
        for (Map.Entry<Integer, LinkedHashSet<String>> entry : branchesByRevision.entrySet()) {
            int revNum = entry.getKey();
            for (String branch : entry.getValue()) {
                attempted++;
                if (gateway == null) {
                    failedBranches.add(branch);
                    errors.put(branch, "GitLab 网关未配置");
                    continue;
                }
                try {
                    gateway.deleteBranch(projectId, branch);
                    succeededBranches.add(branch);
                } catch (RuntimeException ex) {
                    failedBranches.add(branch);
                    errors.put(branch, safeCleanupError(ex));
                    log.warn("重试清理旧版本临时分支失败 jiId={} rev={} branch={} err={}",
                            jiId, revNum, branch, ex.getMessage());
                }
            }
        }
        Long revisionIdForEvent = revisionIds.values().stream().findFirst().orElse(null);
        Integer revisionForEvent = branchesByRevision.keySet().stream().findFirst().orElse(null);
        if (!failedBranches.isEmpty()) {
            appendEvent(jiId, revisionIdForEvent, revisionForEvent, projectId,
                    ReleaseEventType.BRANCH_CLEANUP_FAILED, actorId,
                    "重试清理旧版本临时分支仍有 " + failedBranches.size() + " 个失败",
                    mapOf("revision", revisionForEvent,
                            "failedBranches", failedBranches,
                            "deletedBranches", succeededBranches,
                            "errors", errors,
                            "retryable", true,
                            "retry", true));
        } else {
            appendEvent(jiId, revisionIdForEvent, revisionForEvent, projectId,
                    ReleaseEventType.BRANCH_CLEANUP_SUCCEEDED, actorId,
                    "重试清理旧版本临时分支成功（共 " + succeededBranches.size() + " 个）",
                    mapOf("revision", revisionForEvent,
                            "deletedBranches", succeededBranches,
                            "retry", true));
        }
        return attempted;
    }

    private void scheduleRevisionBranchCleanup(JointIteration ji, ManifestRevision rev,
            List<JointIterationMember> members, Long actorId, String reason) {
        if (ji == null || rev == null) {
            return;
        }
        List<String> branches = collectWhitelistedRevisionBranches(ji.getId(), rev, members);
        if (branches.isEmpty()) {
            return;
        }
        final long projectId = ji.getProjectId();
        final long jiId = ji.getId();
        final String jiKey = ji.getJointIterationKey();
        final long revId = rev.getId();
        final int revNum = rev.getRevision();
        final String cleanupReason = reason;
        runAfterCommit(() -> executeRevisionBranchCleanup(
                projectId, jiId, jiKey, revId, revNum, branches, actorId, cleanupReason));
    }

    private void executeRevisionBranchCleanup(long projectId, long jiId, String jiKey,
            long revId, int revNum, List<String> branches, Long actorId, String reason) {
        ReleaseGitLabGateway gateway = gitLabGatewayProvider == null
                ? null : gitLabGatewayProvider.getIfAvailable();
        List<String> deleted = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        Map<String, String> errors = new LinkedHashMap<>();
        for (String candidate : branches) {
            String branch = normalizeWhitelistedCleanupBranch(candidate, jiId, revNum);
            if (branch == null) {
                continue;
            }
            if (gateway == null) {
                failed.add(branch);
                errors.put(branch, "GitLab 网关未配置");
                continue;
            }
            try {
                gateway.deleteBranch(projectId, branch);
                deleted.add(branch);
            } catch (RuntimeException ex) {
                failed.add(branch);
                errors.put(branch, safeCleanupError(ex));
                log.warn("清理旧版本临时分支失败 jiId={} jiKey={} rev={} branch={} err={}",
                        jiId, jiKey, revNum, branch, ex.getMessage());
            }
        }
        if (!failed.isEmpty()) {
            appendEvent(jiId, revId, revNum, projectId,
                    ReleaseEventType.BRANCH_CLEANUP_FAILED, actorId,
                    "清理旧版本 r" + revNum + " 临时分支失败 " + failed.size()
                            + " 个，可调用重试清理接口",
                    mapOf("revision", revNum,
                            "failedBranches", failed,
                            "deletedBranches", deleted,
                            "errors", errors,
                            "reason", reason,
                            "retryable", true));
        } else {
            appendEvent(jiId, revId, revNum, projectId,
                    ReleaseEventType.BRANCH_CLEANUP_SUCCEEDED, actorId,
                    "已清理旧版本 r" + revNum + " 的 " + deleted.size() + " 个临时分支",
                    mapOf("revision", revNum,
                            "deletedBranches", deleted,
                            "reason", reason));
        }
    }

    private List<String> collectWhitelistedRevisionBranches(long jiId, ManifestRevision rev,
            List<JointIterationMember> members) {
        int revNum = rev.getRevision();
        LinkedHashSet<String> branches = new LinkedHashSet<>();
        String integration = normalizeWhitelistedCleanupBranch(
                rev.getIntegrationBranch(), jiId, revNum);
        if (integration != null) {
            branches.add(integration);
        }
        if (members != null) {
            for (JointIterationMember member : members) {
                if (member == null) {
                    continue;
                }
                String resolution = normalizeWhitelistedCleanupBranch(
                        member.getResolutionBranch(), jiId, revNum);
                if (resolution != null) {
                    branches.add(resolution);
                }
            }
        }
        return List.copyOf(branches);
    }

    /**
     * 仅接受当前联合迭代集当前版本契约白名单内的分支名，
     * 绝不允许基础分支、保护分支、当前版本或其它迭代分支通过。
     *
     * @param rawBranch 原始分支名
     * @param jiId 联合迭代集 ID
     * @param revNum 清单版本号
     * @return 规范化后的可删除分支名；不在白名单内返回 {@code null}
     */
    static String normalizeWhitelistedCleanupBranch(String rawBranch, long jiId, int revNum) {
        String trimmed = ManifestRevisionRules.trimToNull(rawBranch);
        if (trimmed == null) {
            return null;
        }
        String branch = trimmed.startsWith("refs/heads/")
                ? trimmed.substring("refs/heads/".length()) : trimmed;
        String integration = "integration/ji-" + jiId + "/r" + revNum;
        if (branch.equals(integration) && ManifestRevisionRules.isIntegrationBranch(branch)) {
            return branch;
        }
        String prefix = "resolve/ji-" + jiId + "/";
        String suffix = "/r" + revNum;
        if (branch.startsWith(prefix) && branch.endsWith(suffix)
                && branch.length() > prefix.length() + suffix.length()
                && ManifestRevisionRules.isResolutionBranch(branch)) {
            String itemKey = branch.substring(prefix.length(), branch.length() - suffix.length());
            if (!itemKey.isBlank() && !itemKey.contains("/")) {
                return branch;
            }
        }
        return null;
    }

    private static String safeCleanupError(RuntimeException ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    /**
     * 重排目标分支串行发布队列（前提：当前事务已按全球唯一锁序先行获取 {@code lockBranchPublishQueue}），
     * 并在事务提交后发布 {@link PublishQueueAdvanceEvent} 通知队列推进。
     *
     * @param projectId 项目 ID
     * @param baseRef 目标基线引用
     * @param reason 队列变更原因
     */
    private void resequenceAndScheduleQueueAdvance(long projectId, String baseRef, String reason) {
        repository.resequencePublishQueue(projectId, baseRef);
        if (eventPublisher != null) {
            runAfterCommit(() -> eventPublisher.publishEvent(
                    new PublishQueueAdvanceEvent(projectId, baseRef, reason)));
        }
    }

    /**
     * 严格按照全球唯一锁序（{@code lockBranchPublishQueue -> joint_iteration}）加锁并在短事务内执行变更；
     * 若极端并发下加锁后发现 {@code ji.getBaseRef()} 与预先探测的引用不一致，回滚当前事务并以真实 {@code baseRef} 重试。
     */
    private <T> T executeWithQueueLockRetry(long projectId, long jointIterationId,
            String initialBaseRef, java.util.function.Function<JointIteration, T> action) {
        String candidateRef = ManifestRevisionRules.normalizeBaseRef(initialBaseRef);
        for (int attempt = 0; attempt < 2; attempt++) {
            final String lockRef = candidateRef;
            final String[] mismatchedRef = new String[1];
            T result = runInTransactionWithRollbackCheck(status -> {
                repository.lockBranchPublishQueue(projectId, lockRef);
                JointIteration ji = lockJointIterationInProject(jointIterationId, projectId);
                String actualRef = ManifestRevisionRules.normalizeBaseRef(ji.getBaseRef());
                if (!actualRef.equals(lockRef)) {
                    mismatchedRef[0] = actualRef;
                    status.setRollbackOnly();
                    return null;
                }
                return action.apply(ji);
            });
            if (mismatchedRef[0] == null) {
                return result;
            }
            candidateRef = mismatchedRef[0];
        }
        throw new ConflictException(ErrorCode.CONCURRENT_MODIFICATION,
                "联合迭代集目标基线引用并发变化，请重试");
    }

    private <T> T runInTransactionWithRollbackCheck(
            java.util.function.Function<org.springframework.transaction.TransactionStatus, T> callback) {
        if (transactionTemplate == null) {
            return callback.apply(new org.springframework.transaction.support.SimpleTransactionStatus());
        }
        return transactionTemplate.execute(callback::apply);
    }

    private void runAfterCommit(Runnable action) {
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

    public <T> T runInTransaction(Supplier<T> action) {
        if (transactionTemplate == null) {
            return action.get();
        }
        return transactionTemplate.execute(status -> action.get());
    }

    /**
     * 校验待入池/入集工作项是否存在曾随已回滚发布快照一起被 {@code git revert} 的旧提交；
     * 若仍沿用旧提交 SHA，强制抛出 9015 阻断，防止 Git revert-merge 静默丢代码。
     *
     * @param workItemId 工作项 ID
     * @param itemKey 工作项编号
     * @param candidateSourceBranch 候选源分支
     * @param candidateSourceSha 候选源提交 SHA
     */
    public void assertSafeFromRollbackReapply(long workItemId, String itemKey,
            String candidateSourceBranch, String candidateSourceSha) {
        Optional<RolledBackWorkItemSnapshot> rolledBackOpt =
                repository.findLatestRolledBackSnapshotForWorkItem(workItemId);
        if (rolledBackOpt.isEmpty()) {
            return;
        }
        verifyRollbackReapplySafety(rolledBackOpt.get(), itemKey,
                candidateSourceBranch, candidateSourceSha);
    }

    private void verifyRollbackReapplySafety(RolledBackWorkItemSnapshot snap, String itemKey,
            String candidateSourceBranch, String candidateSourceSha) {
        String normalizedCandidate = ManifestRevisionRules.trimToNull(candidateSourceSha);
        boolean reusingRevertedCommit = normalizedCandidate == null
                || normalizedCandidate.equalsIgnoreCase(snap.sourceSha())
                || normalizedCandidate.equalsIgnoreCase(snap.effectiveSha());
        if (!reusingRevertedCommit) {
            return;
        }
        String safeKey = ManifestRevisionRules.trimToNull(itemKey) != null
                ? itemKey : snap.itemKey();
        String msg = String.format(
                "工作项 %s 的提交 %s 曾随联合迭代集 JI-%d（%s，回滚标签 %s）被整体 revert 回滚，"
                        + "严禁直接重用旧分支（%s）旧提交，否则将触发 Git 静默丢代码。"
                        + "请基于最新 base_sha 执行 git cherry-pick / 重放生成新分支与新提交后再入池/入集。",
                safeKey,
                ManifestRevisionRules.shortSha(normalizedCandidate != null
                        ? normalizedCandidate : snap.sourceSha()),
                snap.jointIterationId(),
                snap.releaseTag(),
                snap.rollbackTag(),
                snap.sourceBranch());
        throw ManifestRevisionRules.rollbackReapplyUnsafe(msg, mapOf(
                "workItemId", snap.workItemId(),
                "itemKey", safeKey,
                "rolledBackSnapshotId", snap.snapshotId(),
                "rolledBackJointIterationId", snap.jointIterationId(),
                "releaseTag", snap.releaseTag(),
                "rollbackTag", snap.rollbackTag(),
                "rollbackCommitSha", snap.rollbackCommitSha(),
                "revertedSourceBranch", snap.sourceBranch(),
                "revertedSourceSha", snap.sourceSha(),
                "revertedEffectiveSha", snap.effectiveSha(),
                "candidateSourceBranch", candidateSourceBranch,
                "candidateSourceSha", candidateSourceSha));
    }

    public void notifyListeners(java.util.function.Consumer<ReleaseLifecycleListener> callback) {
        if (lifecycleListeners == null) {
            return;
        }
        for (ReleaseLifecycleListener listener : lifecycleListeners) {
            try {
                callback.accept(listener);
            } catch (RuntimeException ex) {
                log.warn("发布生命周期监听器回调异常 listener={} err={}",
                        listener.getClass().getSimpleName(), ex.getMessage());
            }
        }
    }

    private List<JointIterationMember> insertMembersAndLockOwnership(long revisionId,
            List<JointIterationMember> members) {
        List<JointIterationMember> saved = new ArrayList<>(members.size());
        for (int i = 0; i < members.size(); i++) {
            JointIterationMember m = members.get(i);
            m.setRevisionId(revisionId);
            m.setMergeOrder(i + 1);
            m.setActive(true);
            try {
                JointIterationMember persisted = repository.insertMember(m);
                saved.add(persisted);
                repository.updateCandidateStatus(m.getWorkItemId(),
                        DeliveryCandidateStatus.IN_RELEASE, m.isSourceUpdated());
            } catch (DuplicateKeyException ex) {
                throw ManifestRevisionRules.ownershipConflict(
                        "工作项 " + m.getItemKey() + " 已被其他活跃联合迭代集并发占用",
                        mapOf("workItemId", m.getWorkItemId(), "itemKey", m.getItemKey()));
            }
        }
        return saved;
    }

    private JointIterationMember buildMemberFromCandidate(long jointIterationId,
            DeliveryCandidate c, int mergeOrder) {
        JointIterationMember m = new JointIterationMember();
        m.setJointIterationId(jointIterationId);
        m.setWorkItemId(c.getWorkItemId());
        m.setItemKey(c.getItemKey());
        m.setItemTitle(c.getItemTitle());
        m.setItemType(c.getItemType());
        m.setProducerType(c.getProducerType());
        m.setProducerRef(c.getProducerRef());
        m.setMergeOrder(mergeOrder);
        m.setSourceBranch(c.getSourceBranch());
        m.setSourceSha(c.getSourceSha());
        m.setEffectiveSha(c.getSourceSha());
        m.setSourceUpdated(false);
        m.setMemberStatus(MemberStatus.PENDING);
        m.setChangedFiles(c.getChangedFiles() == null
                ? List.of() : new ArrayList<>(c.getChangedFiles()));
        m.setAcceptanceTestCommands(c.getAcceptanceTestCommands() == null
                ? List.of() : new ArrayList<>(c.getAcceptanceTestCommands()));
        m.setActive(true);
        return m;
    }

    private List<DeliveryCandidate> validateAndLoadCandidates(long projectId,
            List<Long> workItemIds, Set<Long> allowedActiveJiIds) {
        Map<Long, DeliveryCandidate> candidateByItemId = new HashMap<>();
        for (DeliveryCandidate c : repository.findCandidatesByWorkItemIds(projectId, workItemIds)) {
            candidateByItemId.put(c.getWorkItemId(), c);
        }
        Map<Long, Long> activeOwnership = repository.findActiveOwnershipByWorkItemIds(workItemIds);
        Map<Long, RolledBackWorkItemSnapshot> rolledBackMap =
                repository.findLatestRolledBackSnapshotsForWorkItems(workItemIds);

        List<DeliveryCandidate> ordered = new ArrayList<>(workItemIds.size());
        for (Long workItemId : workItemIds) {
            WorkItemSnapshot item = requireWorkItemInProject(workItemId, projectId);
            DeliveryCandidate candidate = candidateByItemId.get(workItemId);
            if (candidate == null) {
                throw ManifestRevisionRules.candidateNotFound(
                        "工作项 " + item.itemKey() + " 尚未登记待集成交付候选");
            }
            RolledBackWorkItemSnapshot rolledBack = rolledBackMap.get(workItemId);
            if (rolledBack != null) {
                verifyRollbackReapplySafety(rolledBack, item.itemKey(),
                        candidate.getSourceBranch(), candidate.getSourceSha());
            }
            Long ownerJiId = activeOwnership.get(workItemId);
            if (ownerJiId != null && !allowedActiveJiIds.contains(ownerJiId)) {
                throw ManifestRevisionRules.ownershipConflict(
                        "工作项 " + item.itemKey() + " 已属于活跃联合迭代集 "
                                + ManifestRevisionRules.jointIterationKey(ownerJiId),
                        mapOf("workItemId", workItemId, "itemKey", item.itemKey(),
                                "activeJointIterationId", ownerJiId));
            }
            ordered.add(candidate);
        }
        return ordered;
    }

    private WorkItemSnapshot requireWorkItemInProject(long workItemId, long projectId) {
        WorkItemSnapshot item = repository.findWorkItemSnapshot(workItemId)
                .orElseThrow(() -> new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                        ErrorCode.WORK_ITEM_NOT_FOUND.message()));
        if (item.deleted()) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        if (item.projectId() != projectId) {
            throw ManifestRevisionRules.badRequest(
                    "工作项 " + item.itemKey() + " 不属于当前项目");
        }
        return item;
    }

    private WorkItemSnapshot resolveWorkItemForProject(long projectId, Long workItemId,
            String itemKey) {
        Optional<WorkItemSnapshot> opt;
        if (workItemId != null) {
            opt = repository.findWorkItemSnapshot(workItemId);
        } else if (itemKey != null && !itemKey.isBlank()) {
            opt = repository.findWorkItemSnapshotByKey(itemKey);
        } else {
            throw ManifestRevisionRules.badRequest("workItemId 与 itemKey 至少提供一项");
        }
        WorkItemSnapshot item = opt.orElseThrow(() -> new NotFoundException(
                ErrorCode.WORK_ITEM_NOT_FOUND, ErrorCode.WORK_ITEM_NOT_FOUND.message()));
        if (item.deleted()) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        if (item.projectId() != projectId) {
            throw ManifestRevisionRules.badRequest(
                    "工作项 " + item.itemKey() + " 不属于当前项目");
        }
        return item;
    }

    private List<Long> normalizeWorkItemIdList(List<Long> raw) {
        if (raw == null || raw.isEmpty()) {
            throw ManifestRevisionRules.badRequest("成员工作项列表不能为空");
        }
        Set<Long> dedup = new LinkedHashSet<>();
        for (Long id : raw) {
            if (id == null || id <= 0) {
                throw ManifestRevisionRules.badRequest("工作项 ID 非法");
            }
            if (!dedup.add(id)) {
                throw ManifestRevisionRules.badRequest("成员列表中存在重复工作项 ID: " + id);
            }
        }
        return List.copyOf(dedup);
    }

    private List<String> normalizeCommands(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String cmd : raw) {
            String trimmed = ManifestRevisionRules.trimToNull(cmd);
            if (trimmed != null) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }

    private List<JointIterationStatus> parseJointIterationStatuses(String statusCsv) {
        String trimmed = ManifestRevisionRules.trimToNull(statusCsv);
        if (trimmed == null) {
            return List.of();
        }
        List<JointIterationStatus> out = new ArrayList<>();
        for (String part : trimmed.split(",")) {
            JointIterationStatus st = JointIterationStatus.parse(part);
            if (st != null && !out.contains(st)) {
                out.add(st);
            }
        }
        return out;
    }

    private String safeGetBranchHeadSha(long projectId, String branchRef) {
        ReleaseGitLabGateway gateway = gitLabGatewayProvider == null
                ? null : gitLabGatewayProvider.getIfAvailable();
        if (gateway == null || branchRef == null || branchRef.isBlank()) {
            return null;
        }
        try {
            return ManifestRevisionRules.trimToNull(gateway.getBranchHeadSha(projectId, branchRef));
        } catch (RuntimeException ex) {
            log.debug("查询远端基线 HEAD 失败 projectId={} branch={} err={}",
                    projectId, branchRef, ex.getMessage());
            return null;
        }
    }

    private static boolean isBaseDrifted(JointIteration ji, ManifestRevision rev,
            String remoteHead) {
        if (ji.getStatus().isTerminal() || rev == null || remoteHead == null) {
            return false;
        }
        return !remoteHead.equalsIgnoreCase(rev.getBaseSha());
    }

    private static int countUnresolvedConflicts(List<JointIterationMember> members) {
        int count = 0;
        for (JointIterationMember m : members) {
            if (m.getMemberStatus() == MemberStatus.CONFLICT
                    || m.getMemberStatus() == MemberStatus.RESOLVING
                    || m.getMemberStatus() == MemberStatus.INVALIDATED) {
                count++;
            }
        }
        return count;
    }

    private JointIterationCapabilities computeCapabilities(
            JointIteration ji,
            ManifestRevision selectedRev,
            List<JointIterationMember> members,
            List<ConflictResolution> resolutions,
            ReleaseSnapshot snapshot,
            boolean canManage,
            boolean canContribute) {
        boolean isCurrent = selectedRev.getRevision() == ji.getCurrentRevision();
        JointIterationStatus jiStatus = ji.getStatus();
        ManifestRevisionStatus revStatus = selectedRev.getStatus();

        boolean hasUnresolvedMember = members.stream().anyMatch(m ->
                m.getMemberStatus() == MemberStatus.CONFLICT
                        || m.getMemberStatus() == MemberStatus.RESOLVING
                        || m.getMemberStatus() == MemberStatus.INVALIDATED);

        boolean hasPendingHighRiskResolution = resolutions.stream().anyMatch(r ->
                r.getFinalRiskLevel() == RiskLevel.HIGH
                        && r.getApprovalStatus() == ConflictApprovalStatus.PENDING);

        boolean hasUnapprovedHighRisk = resolutions.stream().anyMatch(r ->
                r.getFinalRiskLevel() == RiskLevel.HIGH
                        && r.getApprovalStatus() != ConflictApprovalStatus.APPROVED
                        && r.getApprovalStatus() != ConflictApprovalStatus.INVALIDATED);

        boolean canEditMembers = canManage && isCurrent && jiStatus.allowsManifestMutation();
        boolean canPrecheck = canManage && isCurrent && jiStatus.allowsManifestMutation()
                && (revStatus == ManifestRevisionStatus.CREATED
                        || revStatus == ManifestRevisionStatus.CONFLICT
                        || revStatus == ManifestRevisionStatus.VALIDATION_FAILED
                        || revStatus == ManifestRevisionStatus.READY);
        boolean canResolveConflicts = canContribute && isCurrent
                && (revStatus == ManifestRevisionStatus.CONFLICT
                        || revStatus == ManifestRevisionStatus.RESOLVING);
        boolean canApproveConflict = canManage && isCurrent && hasPendingHighRiskResolution;
        boolean canBuildVerify = canManage && isCurrent
                && revStatus == ManifestRevisionStatus.BUILDING;
        boolean canFreeze = canManage && isCurrent
                && revStatus == ManifestRevisionStatus.READY
                && !hasUnresolvedMember
                && !hasUnapprovedHighRisk;
        boolean canUnfreeze = canManage
                && (jiStatus == JointIterationStatus.FROZEN || jiStatus == JointIterationStatus.QUEUED);
        boolean canRebaseBase = canManage && isCurrent && jiStatus.allowsManifestMutation();
        boolean canRollback = canManage && jiStatus == JointIterationStatus.PUBLISHED
                && snapshot != null && !snapshot.isRolledBack();
        boolean canCancel = canManage && jiStatus.isActive()
                && jiStatus != JointIterationStatus.PUBLISHING;

        List<String> allowed = new ArrayList<>();
        if (canEditMembers) {
            allowed.add("EDIT_MEMBERS");
        }
        if (canPrecheck) {
            allowed.add("PRECHECK");
        }
        if (canResolveConflicts) {
            allowed.add("RESOLVE_CONFLICTS");
        }
        if (canApproveConflict) {
            allowed.add("APPROVE_CONFLICT");
        }
        if (canBuildVerify) {
            allowed.add("BUILD_VERIFY");
        }
        if (canFreeze) {
            allowed.add("FREEZE");
        }
        if (canUnfreeze) {
            allowed.add("UNFREEZE");
        }
        if (canRebaseBase) {
            allowed.add("REBASE_BASE");
        }
        if (canRollback) {
            allowed.add("ROLLBACK");
        }
        if (canCancel) {
            allowed.add("CANCEL");
        }

        return new JointIterationCapabilities(
                canManage, canEditMembers, canPrecheck, canResolveConflicts,
                canApproveConflict, canBuildVerify, canFreeze, canUnfreeze,
                canRebaseBase, canRollback, canCancel, List.copyOf(allowed));
    }

    private static Map<String, Object> toPayloadMap(PrecheckPayload payload) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("repo", payload.repo());
        map.put("baseRef", payload.baseRef());
        map.put("baseSha", payload.baseSha());
        map.put("manifestHash", payload.manifestHash());
        map.put("members", payload.members());
        map.put("highRiskPathPatterns", payload.highRiskPathPatterns());
        map.put("mediumRiskPathPatterns", payload.mediumRiskPathPatterns());
        return map;
    }

    private static String safeReason(String reason, String fallback) {
        String trimmed = ManifestRevisionRules.trimToNull(reason);
        return trimmed == null ? fallback : trimmed;
    }

    public static Map<String, Object> mapOf(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (pairs[i] != null && pairs[i + 1] != null) {
                map.put(String.valueOf(pairs[i]), pairs[i + 1]);
            }
        }
        return map;
    }
}
