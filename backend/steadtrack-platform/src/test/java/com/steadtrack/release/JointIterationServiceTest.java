package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectStatus;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.ConflictApprovalStatus;
import com.steadtrack.release.domain.ReleaseEnums.DeliveryCandidateStatus;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.QueueDriftPolicy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.ConflictResolution;
import com.steadtrack.release.domain.ReleaseModels.DeliveryCandidate;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.dto.JointIterationDtos.CancelJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.CreateJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationDetailResponse;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationSummaryResponse;
import com.steadtrack.release.dto.JointIterationDtos.MemberMutationAction;
import com.steadtrack.release.dto.JointIterationDtos.ProjectReleasePolicyResponse;
import com.steadtrack.release.dto.JointIterationDtos.RebaseBaseRequest;
import com.steadtrack.release.dto.JointIterationDtos.UpdateMembersRequest;
import com.steadtrack.release.dto.JointIterationDtos.UpdateProjectReleasePolicyRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.repository.JointIterationRepository.RolledBackWorkItemSnapshot;
import com.steadtrack.release.repository.JointIterationRepository.WorkItemSnapshot;
import com.steadtrack.release.service.JointIterationService;
import com.steadtrack.release.service.JointIterationService.CreateOutcome;
import com.steadtrack.release.service.ManifestRevisionRules;
import com.steadtrack.release.service.ProjectReleasePolicyService;
import com.steadtrack.release.spi.DeliveryCandidateIngress.AiCandidateCommand;
import com.steadtrack.release.spi.DeliveryCandidateIngress.ManualCandidateCommand;
import com.steadtrack.release.spi.PublishQueueAdvanceEvent;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseLifecycleListener;
import com.steadtrack.release.spi.ReleaseLifecycleListener.MemberStateEvent;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityRequest;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityResult;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityStatus;
import java.util.function.Function;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

/**
 * {@link JointIterationService} 与 {@link ProjectReleasePolicyService} 核心状态机、
 * 候选入池、版本演进 {@code bumpRevision()}、排他所有权及依赖失效联动测试。
 */
class JointIterationServiceTest {

    private static final String BASE_1 = "1111111111111111111111111111111111111111";
    private static final String BASE_2 = "2222222222222222222222222222222222222222";
    private static final String SHA_43 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_43_NEW = "a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2a2";
    private static final String SHA_44 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_44_RES = "b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1";
    private static final String SHA_45 = "cccccccccccccccccccccccccccccccccccccccc";

    private JointIterationRepository repository;
    private ProjectMapper projectMapper;
    private ProjectRolePort projectRolePort;
    private ReleaseGitLabGateway gitLabGateway;
    private ReleaseLifecycleListener lifecycleListener;
    private ApplicationEventPublisher eventPublisher;
    private ProjectReleasePolicyService policyService;
    private JointIterationService service;

    private Project project;
    private SteadTrackPrincipal ownerPrincipal;
    private SteadTrackPrincipal memberPrincipal;

    private final Map<Long, WorkItemSnapshot> items = new HashMap<>();
    private final Map<Long, DeliveryCandidate> candidatesByItem = new HashMap<>();
    private final Map<Long, JointIteration> jiMap = new HashMap<>();
    private final Map<Long, ManifestRevision> revById = new HashMap<>();
    private final Map<Long, JointIterationMember> membersById = new HashMap<>();
    private final Map<Long, ConflictResolution> resolutionsById = new HashMap<>();
    private final Map<Long, ReleaseRun> runsById = new HashMap<>();
    private final Map<Long, List<JointIterationEvent>> eventsByJi = new HashMap<>();
    private final Map<Long, ProjectReleasePolicy> policiesByProject = new HashMap<>();
    private final Map<Long, RolledBackWorkItemSnapshot> rolledBackByItem = new HashMap<>();

    private final AtomicLong seq = new AtomicLong(100);
    private String remoteBaseSha = BASE_1;
    private Function<CompatibilityRequest, CompatibilityResult> compatibilityHandler =
            req -> new CompatibilityResult(CompatibilityStatus.UNKNOWN, "未配置探测");
    private ReleaseResolutionCompatibilityPort compatibilityPort =
            req -> compatibilityHandler.apply(req);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        repository = mock(JointIterationRepository.class);
        projectMapper = mock(ProjectMapper.class);
        projectRolePort = mock(ProjectRolePort.class);
        gitLabGateway = mock(ReleaseGitLabGateway.class);
        lifecycleListener = mock(ReleaseLifecycleListener.class);
        eventPublisher = mock(ApplicationEventPublisher.class);

        ObjectProvider<ReleaseGitLabGateway> gwProvider = mock(ObjectProvider.class);
        when(gwProvider.getIfAvailable()).thenReturn(gitLabGateway);

        ObjectProvider<ReleaseLifecycleListener> listenerProvider = mock(ObjectProvider.class);
        when(listenerProvider.iterator()).thenAnswer(
                inv -> List.of(lifecycleListener).iterator());

        project = new Project();
        project.setId(10L);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");
        project.setOwnerId(1L);
        project.setStatus(ProjectStatus.ACTIVE.name());

        ownerPrincipal = new SteadTrackPrincipal(1L, "owner", false);
        memberPrincipal = new SteadTrackPrincipal(2L, "dev", false);

        when(projectMapper.findByKey("STEADTRACK")).thenReturn(project);
        when(projectRolePort.roleOf("STEADTRACK", 1L)).thenReturn(ProjectRole.OWNER);
        when(projectRolePort.roleOf("STEADTRACK", 2L)).thenReturn(ProjectRole.MEMBER);
        when(gitLabGateway.getBranchHeadSha(eq(10L), anyString()))
                .thenAnswer(inv -> remoteBaseSha);

        items.put(401L, new WorkItemSnapshot(401L, 10L, "STEADTRACK", "STEADTRACK-43",
                "订单接口", "TASK", 5L, 2L, 1L, false));
        items.put(402L, new WorkItemSnapshot(402L, 10L, "STEADTRACK", "STEADTRACK-44",
                "权限改造", "TASK", 5L, 2L, 1L, false));
        items.put(403L, new WorkItemSnapshot(403L, 10L, "STEADTRACK", "STEADTRACK-45",
                "报表导出", "TASK", 5L, 2L, 1L, false));

        wireStatefulRepository();

        policyService = new ProjectReleasePolicyService(repository, projectMapper, projectRolePort);
        service = new JointIterationService(repository, policyService, projectMapper,
                projectRolePort, gwProvider, listenerProvider, null, eventPublisher,
                compatibilityPort);
    }

    @Test
    void listBranchesRequiresViewBeforeAccessingGitLabAndNormalizesWorkspaceDefault() {
        var outsider = new SteadTrackPrincipal(3L, "guest", false);
        assertThatThrownBy(() -> service.listBranches("STEADTRACK", "dev", outsider))
                .isInstanceOf(BusinessException.class).hasMessageContaining("VIEW");
        verify(gitLabGateway, never()).listBranches(anyLong(), any());

        when(gitLabGateway.listBranches(10L, "dev")).thenReturn(new ReleaseGitLabGateway.BranchList(null, List.of()));
        when(repository.findProjectWorkspaceConfig(10L)).thenReturn(Optional.of(
                new JointIterationRepository.WorkspaceConfig(null, "88", null, "refs/heads/develop", null)));
        var result = service.listBranches("STEADTRACK", "dev", memberPrincipal);
        assertThat(result.defaultBranch()).isEqualTo("develop");
        assertThat(result.branches()).isEmpty();
    }

    @Test
    void candidateIngressRegistersAiAndManualAndMarksSourceUpdatedWithoutDrift() {
        DeliveryCandidate aiCandidate = service.registerFromAiJob(new AiCandidateCommand(
                10L, 401L, 881L, "agent/STEADTRACK-43", SHA_43,
                List.of("backend/src/Order.java"), List.of("mvn test"), "ok", "spec", 1L));
        assertThat(aiCandidate.getProducerType()).isEqualTo(ProducerType.AI);
        assertThat(aiCandidate.getProducerRef()).isEqualTo("job:881");
        assertThat(aiCandidate.getStatus()).isEqualTo(DeliveryCandidateStatus.AVAILABLE);

        when(gitLabGateway.getBranchHeadSha(10L, "feat/STEADTRACK-44")).thenReturn(SHA_44);
        DeliveryCandidate manualCandidate = service.registerManualCandidate(new ManualCandidateCommand(
                10L, 402L, 2L, "feat/STEADTRACK-44", null,
                List.of("backend/src/Auth.java"), List.of(), null, null));
        assertThat(manualCandidate.getProducerType()).isEqualTo(ProducerType.HUMAN);
        assertThat(manualCandidate.getSourceSha()).isEqualTo(SHA_44);

        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "联合发布 #1", "desc", null, "main", List.of(401L, 402L), false, "idem-1"),
                null, ownerPrincipal);
        assertThat(created.created()).isTrue();
        assertThat(created.detail().status()).isEqualTo(JointIterationStatus.DRAFT);
        assertThat(created.detail().selectedRevision().status())
                .isEqualTo(ManifestRevisionStatus.CREATED);

        // AI 再次产出新提交时：已入集成员绝不静默漂移 sourceSha，仅置 SOURCE_UPDATED
        service.registerFromAiJob(new AiCandidateCommand(
                10L, 401L, 882L, "agent/STEADTRACK-43", SHA_43_NEW,
                List.of("backend/src/Order.java"), List.of("mvn test"), "ok", "spec", 1L));

        JointIterationDetailResponse afterUpdate = service.getDetail("STEADTRACK",
                created.detail().id(), null, ownerPrincipal);
        assertThat(afterUpdate.selectedRevision().members().get(0).sourceSha()).isEqualTo(SHA_43);
        assertThat(afterUpdate.selectedRevision().members().get(0).latestSourceSha())
                .isEqualTo(SHA_43_NEW);
        assertThat(afterUpdate.selectedRevision().members().get(0).sourceUpdated()).isTrue();
        assertThat(afterUpdate.selectedRevision().members().get(0).memberStatus())
                .isEqualTo(MemberStatus.SOURCE_UPDATED);
        verify(lifecycleListener).onMemberConflictOrUpdated(any(MemberStateEvent.class));

        // 显式 SYNC_SOURCE 后才生成 r2 并将 sourceSha 同步到 SHA_43_NEW
        JointIterationDetailResponse synced = service.updateMembers("STEADTRACK",
                created.detail().id(),
                new UpdateMembersRequest(MemberMutationAction.SYNC_SOURCE, null, 401L, "同步新提交"),
                ownerPrincipal);
        assertThat(synced.currentRevision()).isEqualTo(2);
        assertThat(synced.selectedRevision().members().get(0).sourceSha())
                .isEqualTo(SHA_43_NEW);
        assertThat(synced.selectedRevision().members().get(0).sourceUpdated()).isFalse();
    }

    @Test
    void createSupportsIdempotencyAndEnforcesExclusiveOwnership() {
        registerDefaultCandidates();

        CreateOutcome first = service.create("STEADTRACK", new CreateJointIterationRequest(
                "联合发布 #1", null, null, null, List.of(401L, 402L), true, null),
                "req-key-1", ownerPrincipal);
        assertThat(first.created()).isTrue();
        assertThat(first.detail().status()).isEqualTo(JointIterationStatus.ACTIVE);
        assertThat(first.detail().selectedRevision().status())
                .isEqualTo(ManifestRevisionStatus.PRECHECKING);
        assertThat(runsById.values())
                .anyMatch(r -> r.getRunType() == ReleaseRunType.RELEASE_PRECHECK
                        && r.getStatus() == ReleaseRunStatus.QUEUED);

        // 同幂等键重放不重复创建
        CreateOutcome replay = service.create("STEADTRACK", new CreateJointIterationRequest(
                "联合发布 #1", null, null, null, List.of(401L, 402L), true, null),
                "req-key-1", ownerPrincipal);
        assertThat(replay.created()).isFalse();
        assertThat(replay.detail().id()).isEqualTo(first.detail().id());

        // 工作项 401 已被活跃集合占用，再创建另一个集合必须报错 9003
        assertThatThrownBy(() -> service.create("STEADTRACK", new CreateJointIterationRequest(
                "冲突集合", null, null, null, List.of(401L, 403L), false, "req-key-2"),
                null, ownerPrincipal))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RELEASE_MEMBER_OWNERSHIP_CONFLICT));
    }

    @Test
    void removePrecedingMemberSupersedesRevisionClosesMrAndInvalidatesDownstreamResolution() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "联合发布 #2", null, null, "main", List.of(401L, 402L), true, "idem-2"),
                null, ownerPrincipal);
        long jiId = created.detail().id();

        // 模拟 r1 已存在 GitLab MR，且成员 402 携带了依赖 401 的冲突解决提交 SHA_44_RES
        ManifestRevision r1 = revById.values().stream()
                .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == 1)
                .findFirst().orElseThrow();
        r1.setMrIid(215L);
        r1.setMrUrl("https://gitlab.example.com/mr/215");

        List<JointIterationMember> r1Members = membersById.values().stream()
                .filter(m -> m.getRevisionId() == r1.getId())
                .sorted(Comparator.comparingInt(JointIterationMember::getMergeOrder))
                .toList();
        JointIterationMember m1 = r1Members.get(0);
        JointIterationMember m2 = r1Members.get(1);

        String hashForM2 = ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_1, SHA_44, ManifestRevisionRules.toMemberSnapshots(List.of(m1)));
        ConflictResolution cr = new ConflictResolution();
        cr.setId(seq.incrementAndGet());
        cr.setResolutionKey("res_" + jiId + "_1_402");
        cr.setJointIterationId(jiId);
        cr.setRevisionId(r1.getId());
        cr.setRevision(1);
        cr.setMemberId(m2.getId());
        cr.setMemberWorkItemId(402L);
        cr.setResolutionBranch("resolve/ji-" + jiId + "/STEADTRACK-44/r1");
        cr.setBaseSha(BASE_1);
        cr.setSourceSha(SHA_44);
        cr.setResolvedCommitSha(SHA_44_RES);
        cr.setResolvedAgainstHash(hashForM2);
        cr.setResolverType(ProducerType.AI);
        cr.setRuleRiskLevel(RiskLevel.MEDIUM);
        cr.setFinalRiskLevel(RiskLevel.MEDIUM);
        cr.setApprovalStatus(ConflictApprovalStatus.NOT_REQUIRED);
        resolutionsById.put(cr.getId(), cr);

        m2.setEffectiveSha(SHA_44_RES);
        m2.setResolutionId(cr.getId());
        m2.setResolutionKey(cr.getResolutionKey());
        m2.setResolutionBranch(cr.getResolutionBranch());
        m2.setResolvedAgainstHash(hashForM2);
        m2.setMemberStatus(MemberStatus.RESOLVED);

        // 移除前序成员 401 -> r1 置 SUPERSEDED、关闭 MR 215、401 候选取回 AVAILABLE、
        // 402 的 effectiveSha 强制回退 SHA_44 且解决记录置 INVALIDATED
        JointIterationDetailResponse r2Detail = service.updateMembers("STEADTRACK", jiId,
                new UpdateMembersRequest(MemberMutationAction.REMOVE, null, 401L, "阻塞移除"),
                ownerPrincipal);

        assertThat(r2Detail.currentRevision()).isEqualTo(2);
        assertThat(r1.getStatus()).isEqualTo(ManifestRevisionStatus.SUPERSEDED);
        assertThat(r1.getSupersededByRevision()).isEqualTo(2);
        verify(gitLabGateway).closeMergeRequest(eq(10L), eq(215L), anyString());

        assertThat(candidatesByItem.get(401L).getStatus())
                .isEqualTo(DeliveryCandidateStatus.AVAILABLE);
        assertThat(r2Detail.selectedRevision().members()).hasSize(1);
        assertThat(r2Detail.selectedRevision().members().get(0).effectiveSha()).isEqualTo(SHA_44);
        assertThat(r2Detail.selectedRevision().members().get(0).resolutionId()).isNull();
        assertThat(r2Detail.selectedRevision().members().get(0).memberStatus())
                .isEqualTo(MemberStatus.INVALIDATED);
        assertThat(cr.getApprovalStatus()).isEqualTo(ConflictApprovalStatus.INVALIDATED);

        // 支持历史版本 ?revision=1 只读查看
        JointIterationDetailResponse historyView =
                service.getDetail("STEADTRACK", jiId, 1, ownerPrincipal);
        assertThat(historyView.selectedRevision().revision()).isEqualTo(1);
        assertThat(historyView.selectedRevision().status())
                .isEqualTo(ManifestRevisionStatus.SUPERSEDED);
        assertThat(historyView.capabilities().canEditMembers()).isFalse();
    }

    @Test
    void bumpRevisionCleansOldIntegrationAndResolutionBranchesAfterCommit() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "分支清理 bump", null, null, "main", List.of(401L, 402L), false, "idem-bump-clean"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        ManifestRevision r1 = revById.values().stream()
                .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == 1)
                .findFirst().orElseThrow();
        r1.setIntegrationBranch("integration/ji-" + jiId + "/r1");
        attachResolvedConflict(jiId, 402L, SHA_44_RES, List.of());

        service.updateMembers("STEADTRACK", jiId,
                new UpdateMembersRequest(MemberMutationAction.REMOVE, null, 401L, "移除"),
                ownerPrincipal);

        verify(gitLabGateway).deleteBranch(10L, "integration/ji-" + jiId + "/r1");
        verify(gitLabGateway).deleteBranch(10L, "resolve/ji-" + jiId + "/STEADTRACK-44/r1");
        JointIterationEvent event = eventsByJi.get(jiId).stream()
                .filter(e -> "BRANCH_CLEANUP_SUCCEEDED".equals(e.getEventType()))
                .findFirst().orElseThrow();
        assertThat((List<?>) event.getData().get("deletedBranches")).hasSize(2);
    }

    @Test
    void cancelCleansCurrentRevisionWhitelistedBranches() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "分支清理 cancel", null, null, "main", List.of(401L, 402L), false, "idem-cancel-clean"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        ManifestRevision r1 = revById.values().stream()
                .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == 1)
                .findFirst().orElseThrow();
        r1.setIntegrationBranch("integration/ji-" + jiId + "/r1");
        attachResolvedConflict(jiId, 402L, SHA_44_RES, List.of());

        service.cancel("STEADTRACK", jiId, new CancelJointIterationRequest("不发了"), ownerPrincipal);

        verify(gitLabGateway).deleteBranch(10L, "integration/ji-" + jiId + "/r1");
        verify(gitLabGateway).deleteBranch(10L, "resolve/ji-" + jiId + "/STEADTRACK-44/r1");
    }

    @Test
    void branchCleanupNeverDeletesBaseProtectedOrOtherIterationBranches() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "分支越界保护", null, null, "main", List.of(401L, 402L), false, "idem-protect"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        ManifestRevision r1 = revById.values().stream()
                .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == 1)
                .findFirst().orElseThrow();
        r1.setIntegrationBranch("main");
        List<JointIterationMember> members = listRevMembers(r1.getId());
        members.get(0).setResolutionBranch("integration/ji-" + (jiId + 1) + "/r1");
        members.get(1).setResolutionBranch("refs/heads/protected");

        service.updateMembers("STEADTRACK", jiId,
                new UpdateMembersRequest(MemberMutationAction.REMOVE, null, 401L, "移除"),
                ownerPrincipal);
        service.cancel("STEADTRACK", jiId, new CancelJointIterationRequest("取消"), ownerPrincipal);

        verify(gitLabGateway, never()).deleteBranch(anyLong(), anyString());
        assertThat(eventsByJi.get(jiId))
                .noneMatch(e -> "BRANCH_CLEANUP_SUCCEEDED".equals(e.getEventType()));
    }

    @Test
    void branchCleanupFailureRecordsRetryableEventAndRetrySucceeds() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "清理失败重试", null, null, "main", List.of(401L, 402L), false, "idem-retry-clean"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        ManifestRevision r1 = revById.values().stream()
                .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == 1)
                .findFirst().orElseThrow();
        String branch = "resolve/ji-" + jiId + "/STEADTRACK-44/r1";
        r1.setIntegrationBranch("integration/ji-" + jiId + "/r1");
        attachResolvedConflict(jiId, 402L, SHA_44_RES, List.of());
        doThrow(new IllegalStateException("GitLab 503"))
                .doAnswer(inv -> null)
                .when(gitLabGateway).deleteBranch(10L, branch);

        service.updateMembers("STEADTRACK", jiId,
                new UpdateMembersRequest(MemberMutationAction.REMOVE, null, 401L, "移除"),
                ownerPrincipal);

        JointIterationEvent failed = eventsByJi.get(jiId).stream()
                .filter(e -> "BRANCH_CLEANUP_FAILED".equals(e.getEventType()))
                .findFirst().orElseThrow();
        assertThat(failed.getRevisionId()).isEqualTo(r1.getId());
        assertThat(failed.getData()).containsEntry("retryable", true);
        assertThat(String.valueOf(failed.getData().get("failedBranches"))).contains(branch);

        service.retryBranchCleanup("STEADTRACK", jiId, ownerPrincipal);

        verify(gitLabGateway, org.mockito.Mockito.times(2)).deleteBranch(10L, branch);
        assertThat(eventsByJi.get(jiId))
                .anyMatch(e -> "BRANCH_CLEANUP_SUCCEEDED".equals(e.getEventType())
                        && "重试清理旧版本临时分支成功（共 1 个）".equals(e.getMessage()));
    }

    @Test
    void rebaseBaseKeepsCompatiblyResolvedMemberWhenProbeReturnsCompatible() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "兼容保留", null, null, "main", List.of(401L, 402L), false, "idem-compat"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        ConflictResolution cr = attachResolvedConflict(jiId, 402L, SHA_44_RES,
                List.of("backend/src/Order.java"));
        compatibilityHandler = req -> new CompatibilityResult(
                CompatibilityStatus.COMPATIBLE, "merge-tree 干净");
        remoteBaseSha = BASE_2;

        JointIterationDetailResponse rebased = service.rebaseBase("STEADTRACK", jiId,
                new RebaseBaseRequest(null, "拉齐"), ownerPrincipal);

        assertThat(rebased.currentRevision()).isEqualTo(2);
        assertThat(rebased.selectedRevision().baseSha()).isEqualTo(BASE_2);
        var kept = rebased.selectedRevision().members().stream()
                .filter(m -> m.workItemId() == 402L).findFirst().orElseThrow();
        assertThat(kept.effectiveSha()).isEqualTo(SHA_44_RES);
        assertThat(kept.resolutionId()).isEqualTo(cr.getId());
        assertThat(kept.memberStatus()).isEqualTo(MemberStatus.RESOLVED);
        assertThat(cr.getApprovalStatus()).isNotEqualTo(ConflictApprovalStatus.INVALIDATED);
        assertThat(eventsByJi.get(jiId))
                .noneMatch(e -> "RESOLUTION_INVALIDATED".equals(e.getEventType()));
    }

    @Test
    void rebaseBaseConservativelyResetsIncompatibleOrFailingProbeAndRecordsReasons() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "不兼容重置", null, null, "main", List.of(401L, 402L), false, "idem-incompat"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        ConflictResolution cr = attachResolvedConflict(jiId, 402L, SHA_44_RES,
                List.of("backend/src/Order.java"));
        compatibilityHandler = req -> new CompatibilityResult(
                CompatibilityStatus.INCOMPATIBLE, "重叠文件冲突");
        remoteBaseSha = BASE_2;

        JointIterationDetailResponse rebased = service.rebaseBase("STEADTRACK", jiId,
                new RebaseBaseRequest(null, "拉齐"), ownerPrincipal);

        var reset = rebased.selectedRevision().members().stream()
                .filter(m -> m.workItemId() == 402L).findFirst().orElseThrow();
        assertThat(reset.effectiveSha()).isEqualTo(SHA_44);
        assertThat(reset.resolutionId()).isNull();
        assertThat(reset.memberStatus()).isEqualTo(MemberStatus.INVALIDATED);
        assertThat(cr.getApprovalStatus()).isEqualTo(ConflictApprovalStatus.INVALIDATED);
        JointIterationEvent event = eventsByJi.get(jiId).stream()
                .filter(e -> "RESOLUTION_INVALIDATED".equals(e.getEventType()))
                .findFirst().orElseThrow();
        assertThat(event.getMessage()).contains("基线兼容性探测");
        assertThat((List<?>) event.getData().get("decisions")).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> decision = (Map<String, Object>)
                ((List<?>) event.getData().get("decisions")).get(0);
        assertThat(decision.get("compatible")).isEqualTo(false);
        assertThat((String) decision.get("reason")).contains("无法干净合入新基线");
    }

    @Test
    void rebaseBaseFallsBackToConservativeResetWhenProbeThrows() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "探测异常", null, null, "main", List.of(401L, 402L), false, "idem-ex"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        ConflictResolution cr = attachResolvedConflict(jiId, 402L, SHA_44_RES, List.of());
        compatibilityHandler = req -> {
            throw new IllegalStateException("merge-tree 超时");
        };
        remoteBaseSha = BASE_2;

        JointIterationDetailResponse rebased = service.rebaseBase("STEADTRACK", jiId,
                new RebaseBaseRequest(null, "拉齐"), ownerPrincipal);

        var reset = rebased.selectedRevision().members().stream()
                .filter(m -> m.workItemId() == 402L).findFirst().orElseThrow();
        assertThat(reset.effectiveSha()).isEqualTo(SHA_44);
        assertThat(reset.memberStatus()).isEqualTo(MemberStatus.INVALIDATED);
        assertThat(cr.getApprovalStatus()).isEqualTo(ConflictApprovalStatus.INVALIDATED);
        JointIterationEvent event = eventsByJi.get(jiId).stream()
                .filter(e -> "RESOLUTION_INVALIDATED".equals(e.getEventType()))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> decision = (Map<String, Object>)
                ((List<?>) event.getData().get("decisions")).get(0);
        assertThat((String) decision.get("reason")).contains("调用异常").contains("merge-tree 超时");
    }

    @Test
    void rebaseBaseAndCancelManageLifecycleAndReleaseOwnership() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "联合发布 #3", null, null, "main", List.of(401L, 403L), false, "idem-3"),
                null, ownerPrincipal);
        long jiId = created.detail().id();

        remoteBaseSha = BASE_2;
        JointIterationDetailResponse driftedView =
                service.getDetail("STEADTRACK", jiId, null, ownerPrincipal);
        assertThat(driftedView.baseDrifted()).isTrue();
        assertThat(driftedView.latestRemoteBaseSha()).isEqualTo(BASE_2);

        JointIterationDetailResponse rebased = service.rebaseBase("STEADTRACK", jiId,
                new RebaseBaseRequest(null, "同步 main 最新提交"), ownerPrincipal);
        assertThat(rebased.currentRevision()).isEqualTo(2);
        assertThat(rebased.selectedRevision().baseSha()).isEqualTo(BASE_2);
        assertThat(rebased.baseDrifted()).isFalse();

        // 取消后释放全部工作项所有权，可重新加入新集合
        JointIterationDetailResponse canceled = service.cancel("STEADTRACK", jiId,
                new CancelJointIterationRequest("需求延后"), ownerPrincipal);
        assertThat(canceled.status()).isEqualTo(JointIterationStatus.CANCELED);
        assertThat(candidatesByItem.get(401L).getStatus())
                .isEqualTo(DeliveryCandidateStatus.AVAILABLE);
        assertThat(candidatesByItem.get(403L).getStatus())
                .isEqualTo(DeliveryCandidateStatus.AVAILABLE);

        CreateOutcome recreated = service.create("STEADTRACK", new CreateJointIterationRequest(
                "重开联合发布", null, null, "main", List.of(401L), false, "idem-4"),
                null, ownerPrincipal);
        assertThat(recreated.created()).isTrue();
    }

    @Test
    void projectReleasePolicySupportsDefaultAndOptimisticLockUpdate() {
        ProjectReleasePolicyResponse initial = policyService.getPolicy("STEADTRACK", ownerPrincipal);
        assertThat(initial.defaultBaseRef()).isEqualTo("refs/heads/main");
        assertThat(initial.queueDriftPolicy()).isEqualTo(QueueDriftPolicy.AUTO_REVERIFY_INHERIT);
        assertThat(initial.mergeStrategy()).isEqualTo(MergeStrategy.NO_FF);

        ProjectReleasePolicyResponse updated = policyService.updatePolicy(
                "STEADTRACK",
                "\"0\"",
                new UpdateProjectReleasePolicyRequest(
                        "develop",
                        QueueDriftPolicy.STRICT_REAPPROVE,
                        MergeStrategy.SQUASH,
                        true,
                        false,
                        5,
                        true,
                        List.of("**/payment/**", "db/migration/**"),
                        List.of("docs/**"),
                        null),
                ownerPrincipal);
        assertThat(updated.version()).isEqualTo(1L);
        assertThat(updated.defaultBaseRef()).isEqualTo("refs/heads/develop");
        assertThat(updated.queueDriftPolicy()).isEqualTo(QueueDriftPolicy.STRICT_REAPPROVE);
        assertThat(updated.aiAutoResolveEnabled()).isFalse();
        assertThat(updated.maxResolveAttempts()).isEqualTo(5);

        // 旧版本号并发更新抛 9016
        assertThatThrownBy(() -> policyService.updatePolicy("STEADTRACK", "\"0\"",
                new UpdateProjectReleasePolicyRequest(null, null, null, null, null,
                        null, null, null, null, null),
                ownerPrincipal))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RELEASE_POLICY_VERSION_CONFLICT));
    }

    @Test
    void rollbackReapplyBlocksReusingRevertedCommitWith9015AndAllowsReplayedCommit() {
        rolledBackByItem.put(401L, new RolledBackWorkItemSnapshot(
                88L, 12L, "release/JI-12-r1", "rel0000000000000000000000000000000000001",
                "rev0000000000000000000000000000000000001", "rollback/JI-12",
                "refs/heads/main", BASE_1, 401L, "STEADTRACK-43",
                "agent/STEADTRACK-43", SHA_43, SHA_43));

        // 1. 直接以曾被回滚的旧 sourceSha 入池 -> 9015 阻断
        assertThatThrownBy(() -> service.registerFromAiJob(new AiCandidateCommand(
                10L, 401L, 991L, "agent/STEADTRACK-43", SHA_43,
                List.of("backend/src/Order.java"), List.of(), "ok", "spec", 1L)))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode().code()).isEqualTo(9015);
                    assertThat(be.getHttpStatusOverride()).isEqualTo(409);
                    assertThat(be.getMessage()).contains("cherry-pick");
                });

        // 2. 人工分支沿用旧提交入池 -> 同样 9015 阻断
        assertThatThrownBy(() -> service.registerManualCandidate(new ManualCandidateCommand(
                10L, 401L, 2L, "agent/STEADTRACK-43", SHA_43,
                List.of(), List.of(), null, null)))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().code())
                        .isEqualTo(9015));

        // 3. 若候选池里此前残留了旧 SHA 记录，直接 create 组包时也会被 9015 强阻断
        DeliveryCandidate staleCandidate = new DeliveryCandidate();
        staleCandidate.setId(999L);
        staleCandidate.setProjectId(10L);
        staleCandidate.setWorkItemId(401L);
        staleCandidate.setItemKey("STEADTRACK-43");
        staleCandidate.setProducerType(ProducerType.AI);
        staleCandidate.setProducerRef("job:881");
        staleCandidate.setSourceBranch("agent/STEADTRACK-43");
        staleCandidate.setSourceSha(SHA_43);
        staleCandidate.setStatus(DeliveryCandidateStatus.AVAILABLE);
        candidatesByItem.put(401L, staleCandidate);

        assertThatThrownBy(() -> service.create("STEADTRACK", new CreateJointIterationRequest(
                "误重用回滚提交", null, null, "main", List.of(401L), false, "reapply-bad"),
                null, ownerPrincipal))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().code())
                        .isEqualTo(9015));

        // 4. 基于最新 base_sha 执行 cherry-pick 生成新提交 SHA_43_NEW 后，允许正常入池与建包
        DeliveryCandidate replayed = service.registerFromAiJob(new AiCandidateCommand(
                10L, 401L, 992L, "reapply/steadtrack-43-from-main", SHA_43_NEW,
                List.of("backend/src/Order.java"), List.of(), "ok", "spec", 1L));
        assertThat(replayed.getSourceSha()).isEqualTo(SHA_43_NEW);

        CreateOutcome ok = service.create("STEADTRACK", new CreateJointIterationRequest(
                "安全重放联合发布", null, null, "main", List.of(401L), false, "reapply-ok"),
                null, ownerPrincipal);
        assertThat(ok.created()).isTrue();
    }

    @Test
    void queuedExitResequencesPublishQueueAndPublishesAdvanceEvent() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "排队取消联动测试", null, null, "main", List.of(401L, 402L), false, "queue-1"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        JointIteration ji = jiMap.get(jiId);
        ji.setStatus(JointIterationStatus.QUEUED);
        ji.setFrozenRevision(1);
        ji.setQueuePosition(1);

        service.cancel("STEADTRACK", jiId, new CancelJointIterationRequest("撤出队列"), ownerPrincipal);
        org.mockito.InOrder lockOrder = org.mockito.Mockito.inOrder(repository);
        lockOrder.verify(repository).lockBranchPublishQueue(10L, "refs/heads/main");
        lockOrder.verify(repository).lockJointIteration(jiId);
        lockOrder.verify(repository).resequencePublishQueue(10L, "refs/heads/main");
        verify(eventPublisher).publishEvent(any(PublishQueueAdvanceEvent.class));
    }

    @Test
    void listUsesBatchQueriesWithoutCallingGitLabGatewayInLoop() {
        registerDefaultCandidates();
        CreateOutcome created = service.create("STEADTRACK", new CreateJointIterationRequest(
                "批量列表测试", null, null, "main", List.of(401L), false, "list-1"),
                null, ownerPrincipal);
        JointIteration ji = jiMap.get(created.detail().id());
        ji.setIterationStage("INTEGRATION_TEST");
        ManifestRevision rev = revById.values().stream()
                .filter(r -> r.getJointIterationId() == ji.getId())
                .findFirst().orElseThrow();
        rev.setMrUrl("https://gitlab.example.com/team/steadtrack/-/merge_requests/215");
        rev.setIntegrationBranch("integration/ji-1/r1");
        // 重置 mock 调用计数以验证 list 本身不调 GitLab 且使用批量查询
        org.mockito.Mockito.clearInvocations(gitLabGateway, repository);

        PageResult<JointIterationSummaryResponse> page = service.list(
                "STEADTRACK", null, null, null, null, 1, 20, ownerPrincipal);
        assertThat(page.total()).isEqualTo(1L);
        assertThat(page.list()).hasSize(1);
        assertThat(page.list().get(0).iterationStage()).isEqualTo("INTEGRATION_TEST");
        assertThat(page.list().get(0).currentRevisionMrUrl())
                .isEqualTo("https://gitlab.example.com/team/steadtrack/-/merge_requests/215");
        assertThat(page.list().get(0).currentRevisionIntegrationBranch())
                .isEqualTo("integration/ji-1/r1");
        verify(gitLabGateway, never()).getBranchHeadSha(anyLong(), anyString());
        verify(repository).findCurrentRevisionsByJointIterationIds(any());
        verify(repository).listMembersByRevisionIds(any());
    }

    private ConflictResolution attachResolvedConflict(long jiId, long workItemId,
            String resolvedSha, List<String> conflictFiles) {
        JointIteration ji = jiMap.get(jiId);
        ManifestRevision rev = revById.values().stream()
                .filter(r -> r.getJointIterationId() == jiId
                        && r.getRevision() == ji.getCurrentRevision())
                .findFirst().orElseThrow();
        List<JointIterationMember> members = listRevMembers(rev.getId());
        JointIterationMember target = members.stream()
                .filter(m -> m.getWorkItemId() == workItemId).findFirst().orElseThrow();
        List<JointIterationMember> preceding = members.stream()
                .filter(m -> m.getMergeOrder() < target.getMergeOrder()).toList();
        String hash = ManifestRevisionRules.computeResolvedAgainstHash(
                rev.getBaseSha(), target.getSourceSha(),
                ManifestRevisionRules.toMemberSnapshots(preceding));
        ConflictResolution cr = new ConflictResolution();
        cr.setId(seq.incrementAndGet());
        cr.setResolutionKey("res_" + jiId + "_" + rev.getRevision() + "_" + workItemId);
        cr.setJointIterationId(jiId);
        cr.setRevisionId(rev.getId());
        cr.setRevision(rev.getRevision());
        cr.setMemberId(target.getId());
        cr.setMemberWorkItemId(workItemId);
        cr.setResolutionBranch("resolve/ji-" + jiId + "/" + target.getItemKey()
                + "/r" + rev.getRevision());
        cr.setBaseSha(rev.getBaseSha());
        cr.setSourceSha(target.getSourceSha());
        cr.setResolvedCommitSha(resolvedSha);
        cr.setResolvedAgainstHash(hash);
        cr.setConflictFiles(conflictFiles);
        cr.setResolverType(ProducerType.AI);
        cr.setRuleRiskLevel(RiskLevel.MEDIUM);
        cr.setFinalRiskLevel(RiskLevel.MEDIUM);
        cr.setApprovalStatus(ConflictApprovalStatus.NOT_REQUIRED);
        resolutionsById.put(cr.getId(), cr);

        target.setEffectiveSha(resolvedSha);
        target.setResolutionId(cr.getId());
        target.setResolutionKey(cr.getResolutionKey());
        target.setResolutionBranch(cr.getResolutionBranch());
        target.setResolvedAgainstHash(hash);
        target.setConflictFiles(conflictFiles);
        target.setMemberStatus(MemberStatus.RESOLVED);
        return cr;
    }

    private void registerDefaultCandidates() {
        service.registerFromAiJob(new AiCandidateCommand(
                10L, 401L, 881L, "agent/STEADTRACK-43", SHA_43,
                List.of("backend/src/Order.java"), List.of("mvn test"), "ok", "spec1", 1L));
        service.registerFromAiJob(new AiCandidateCommand(
                10L, 402L, 882L, "agent/STEADTRACK-44", SHA_44,
                List.of("backend/src/Auth.java"), List.of("mvn test"), "ok", "spec2", 1L));
        service.registerFromAiJob(new AiCandidateCommand(
                10L, 403L, 883L, "agent/STEADTRACK-45", SHA_45,
                List.of("backend/src/Report.java"), List.of("mvn test"), "ok", "spec3", 1L));
    }

    private void wireStatefulRepository() {
        when(repository.resolveRepoContext(anyLong()))
                .thenReturn(new RepoContext("https://git.example.com/steadtrack.git", "100", null, null));
        when(repository.findProjectWorkspaceConfig(anyLong())).thenReturn(Optional.empty());
        when(repository.findWorkItemSnapshot(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(items.get(inv.getArgument(0))));
        when(repository.findProjectPolicy(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(policiesByProject.get(inv.getArgument(0))));
        when(repository.lockOrInitProjectPolicy(anyLong(), any()))
                .thenAnswer(inv -> {
                    long pid = inv.getArgument(0);
                    ProjectReleasePolicy def = inv.getArgument(1);
                    return policiesByProject.computeIfAbsent(pid, k -> def);
                });
        when(repository.updateProjectPolicyWithVersion(any(), anyLong()))
                .thenAnswer(inv -> {
                    ProjectReleasePolicy p = inv.getArgument(0);
                    long expected = inv.getArgument(1);
                    ProjectReleasePolicy cur = policiesByProject.get(p.getProjectId());
                    if (cur == null || cur.getVersion() != expected) {
                        return 0;
                    }
                    p.setVersion(expected + 1);
                    policiesByProject.put(p.getProjectId(), p);
                    return 1;
                });

        when(repository.upsertCandidate(any())).thenAnswer(inv -> {
            DeliveryCandidate c = inv.getArgument(0);
            if (c.getId() <= 0) {
                c.setId(seq.incrementAndGet());
                c.setCreatedAt(OffsetDateTime.now());
            }
            WorkItemSnapshot item = items.get(c.getWorkItemId());
            if (item != null) {
                c.setProjectKey(item.projectKey());
                c.setItemKey(item.itemKey());
                c.setItemTitle(item.title());
                c.setItemType(item.type());
            }
            c.setUpdatedAt(OffsetDateTime.now());
            candidatesByItem.put(c.getWorkItemId(), c);
            return c;
        });
        when(repository.findCandidateByWorkItemId(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(candidatesByItem.get(inv.getArgument(0))));
        when(repository.findCandidatesByWorkItemIds(anyLong(), any()))
                .thenAnswer(inv -> {
                    List<Long> ids = inv.getArgument(1);
                    List<DeliveryCandidate> out = new ArrayList<>();
                    for (Long id : ids) {
                        DeliveryCandidate c = candidatesByItem.get(id);
                        if (c != null) {
                            out.add(c);
                        }
                    }
                    return out;
                });
        doAnswer(inv -> {
            long itemId = inv.getArgument(0);
            DeliveryCandidateStatus st = inv.getArgument(1);
            boolean updated = inv.getArgument(2);
            DeliveryCandidate c = candidatesByItem.get(itemId);
            if (c != null) {
                c.setStatus(st);
                c.setSourceUpdated(updated);
            }
            return null;
        }).when(repository).updateCandidateStatus(anyLong(), any(), anyBoolean());
        doAnswer(inv -> {
            long itemId = inv.getArgument(0);
            boolean updated = inv.getArgument(1);
            DeliveryCandidate c = candidatesByItem.get(itemId);
            if (c != null) {
                c.setSourceUpdated(updated);
            }
            return null;
        }).when(repository).updateCandidateSourceUpdated(anyLong(), anyBoolean());

        when(repository.findByIdempotencyKey(anyLong(), anyString()))
                .thenAnswer(inv -> {
                    long pid = inv.getArgument(0);
                    String key = inv.getArgument(1);
                    return jiMap.values().stream()
                            .filter(j -> j.getProjectId() == pid && key.equals(j.getIdempotencyKey()))
                            .findFirst();
                });
        when(repository.countJointIterations(anyLong(), any(), any(), any(), any()))
                .thenAnswer(inv -> (long) jiMap.size());
        when(repository.listJointIterations(anyLong(), any(), any(), any(), any(),
                anyInt(), anyInt()))
                .thenAnswer(inv -> new ArrayList<>(jiMap.values()));
        when(repository.findCurrentRevisionsByJointIterationIds(any()))
                .thenAnswer(inv -> {
                    List<Long> ids = inv.getArgument(0);
                    Map<Long, ManifestRevision> map = new LinkedHashMap<>();
                    for (Long jiId : ids) {
                        JointIteration ji = jiMap.get(jiId);
                        if (ji != null) {
                            revById.values().stream()
                                    .filter(r -> r.getJointIterationId() == jiId
                                            && r.getRevision() == ji.getCurrentRevision())
                                    .findFirst()
                                    .ifPresent(r -> map.put(jiId, r));
                        }
                    }
                    return map;
                });
        when(repository.listMembersByRevisionIds(any()))
                .thenAnswer(inv -> {
                    List<Long> revIds = inv.getArgument(0);
                    Map<Long, List<JointIterationMember>> map = new LinkedHashMap<>();
                    for (Long revId : revIds) {
                        map.put(revId, listRevMembers(revId));
                    }
                    return map;
                });
        when(repository.findReleaseSnapshotsByJointIterationIds(any()))
                .thenReturn(Map.<Long, ReleaseSnapshot>of());
        when(repository.findLatestRolledBackSnapshotForWorkItem(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(rolledBackByItem.get(inv.getArgument(0))));
        when(repository.findLatestRolledBackSnapshotsForWorkItems(any()))
                .thenAnswer(inv -> {
                    List<Long> ids = inv.getArgument(0);
                    Map<Long, RolledBackWorkItemSnapshot> map = new LinkedHashMap<>();
                    for (Long id : ids) {
                        RolledBackWorkItemSnapshot snap = rolledBackByItem.get(id);
                        if (snap != null) {
                            map.put(id, snap);
                        }
                    }
                    return map;
                });
        when(repository.insertJointIteration(any())).thenAnswer(inv -> {
            JointIteration ji = inv.getArgument(0);
            ji.setId(seq.incrementAndGet());
            ji.setProjectKey(project.getKey());
            ji.setCreatedAt(OffsetDateTime.now());
            ji.setUpdatedAt(OffsetDateTime.now());
            jiMap.put(ji.getId(), ji);
            return ji;
        });
        when(repository.findJointIteration(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(jiMap.get(inv.getArgument(0))));
        when(repository.lockJointIteration(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(jiMap.get(inv.getArgument(0))));
        when(repository.updateJointIteration(any())).thenAnswer(inv -> {
            JointIteration ji = inv.getArgument(0);
            ji.setVersion(ji.getVersion() + 1);
            ji.setUpdatedAt(OffsetDateTime.now());
            jiMap.put(ji.getId(), ji);
            return ji;
        });

        when(repository.insertRevision(any())).thenAnswer(inv -> {
            ManifestRevision r = inv.getArgument(0);
            r.setId(seq.incrementAndGet());
            r.setCreatedAt(OffsetDateTime.now());
            r.setUpdatedAt(OffsetDateTime.now());
            revById.put(r.getId(), r);
            return r;
        });
        when(repository.findRevisionById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(revById.get(inv.getArgument(0))));
        when(repository.lockRevisionById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(revById.get(inv.getArgument(0))));
        when(repository.findRevision(anyLong(), any(Integer.class)))
                .thenAnswer(inv -> {
                    long jiId = inv.getArgument(0);
                    int revNum = inv.getArgument(1);
                    return revById.values().stream()
                            .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == revNum)
                            .findFirst();
                });
        when(repository.lockRevision(anyLong(), any(Integer.class)))
                .thenAnswer(inv -> {
                    long jiId = inv.getArgument(0);
                    int revNum = inv.getArgument(1);
                    return revById.values().stream()
                            .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == revNum)
                            .findFirst();
                });
        when(repository.listRevisions(anyLong()))
                .thenAnswer(inv -> {
                    long jiId = inv.getArgument(0);
                    return revById.values().stream()
                            .filter(r -> r.getJointIterationId() == jiId)
                            .sorted(Comparator.comparingInt(ManifestRevision::getRevision).reversed())
                            .toList();
                });
        when(repository.updateRevision(any())).thenAnswer(inv -> {
            ManifestRevision r = inv.getArgument(0);
            r.setUpdatedAt(OffsetDateTime.now());
            revById.put(r.getId(), r);
            return r;
        });

        when(repository.insertMember(any())).thenAnswer(inv -> {
            JointIterationMember m = inv.getArgument(0);
            m.setId(seq.incrementAndGet());
            m.setCreatedAt(OffsetDateTime.now());
            m.setUpdatedAt(OffsetDateTime.now());
            membersById.put(m.getId(), m);
            return m;
        });
        when(repository.listMembersByRevision(anyLong()))
                .thenAnswer(inv -> listRevMembers(inv.getArgument(0)));
        when(repository.lockMembersByRevision(anyLong()))
                .thenAnswer(inv -> listRevMembers(inv.getArgument(0)));
        when(repository.findActiveMemberByWorkItemId(anyLong()))
                .thenAnswer(inv -> {
                    long itemId = inv.getArgument(0);
                    return membersById.values().stream()
                            .filter(m -> m.getWorkItemId() == itemId && m.isActive())
                            .findFirst();
                });
        when(repository.findActiveOwnershipByWorkItemIds(any()))
                .thenAnswer(inv -> {
                    List<Long> ids = inv.getArgument(0);
                    Map<Long, Long> map = new LinkedHashMap<>();
                    for (JointIterationMember m : membersById.values()) {
                        if (m.isActive() && ids.contains(m.getWorkItemId())) {
                            map.put(m.getWorkItemId(), m.getJointIterationId());
                        }
                    }
                    return map;
                });
        when(repository.deactivateMembersByRevision(anyLong()))
                .thenAnswer(inv -> {
                    long revId = inv.getArgument(0);
                    int count = 0;
                    for (JointIterationMember m : membersById.values()) {
                        if (m.getRevisionId() == revId && m.isActive()) {
                            m.setActive(false);
                            count++;
                        }
                    }
                    return count;
                });
        when(repository.deactivateAllMembersByJointIteration(anyLong()))
                .thenAnswer(inv -> {
                    long jiId = inv.getArgument(0);
                    int count = 0;
                    for (JointIterationMember m : membersById.values()) {
                        if (m.getJointIterationId() == jiId && m.isActive()) {
                            m.setActive(false);
                            count++;
                        }
                    }
                    return count;
                });
        doAnswer(inv -> {
            JointIterationMember m = inv.getArgument(0);
            membersById.put(m.getId(), m);
            return null;
        }).when(repository).updateMember(any());

        when(repository.findConflictResolutionsByIds(any()))
                .thenAnswer(inv -> {
                    List<Long> ids = inv.getArgument(0);
                    return resolutionsById.values().stream()
                            .filter(r -> ids.contains(r.getId()))
                            .toList();
                });
        when(repository.listConflictResolutionsForRevision(anyLong()))
                .thenAnswer(inv -> {
                    long revId = inv.getArgument(0);
                    return resolutionsById.values().stream()
                            .filter(r -> r.getRevisionId() == revId)
                            .toList();
                });
        doAnswer(inv -> {
            List<Long> ids = inv.getArgument(0);
            for (Long id : ids) {
                ConflictResolution cr = resolutionsById.get(id);
                if (cr != null) {
                    cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
                }
            }
            return null;
        }).when(repository).invalidateConflictResolutions(any());
        doAnswer(inv -> {
            long jiId = inv.getArgument(0);
            List<Long> itemIds = inv.getArgument(1);
            for (ConflictResolution cr : resolutionsById.values()) {
                if (cr.getJointIterationId() == jiId && itemIds.contains(cr.getMemberWorkItemId())) {
                    cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
                }
            }
            return null;
        }).when(repository).invalidateActiveResolutionsForWorkItems(anyLong(), any());
        doAnswer(inv -> {
            long revId = inv.getArgument(0);
            List<Long> retained = inv.getArgument(1);
            for (ConflictResolution cr : resolutionsById.values()) {
                if (cr.getRevisionId() == revId
                        && (retained == null || !retained.contains(cr.getId()))) {
                    cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
                }
            }
            return null;
        }).when(repository).invalidateUnretainedResolutionsInRevision(anyLong(), any());

        when(repository.insertRun(any())).thenAnswer(inv -> {
            ReleaseRun run = inv.getArgument(0);
            run.setId(seq.incrementAndGet());
            runsById.put(run.getId(), run);
            return run;
        });
        doAnswer(inv -> {
            long jiId = inv.getArgument(0);
            for (ReleaseRun r : runsById.values()) {
                if (r.getJointIterationId() == jiId && r.getStatus() == ReleaseRunStatus.QUEUED) {
                    r.setStatus(ReleaseRunStatus.CANCELED);
                }
            }
            return null;
        }).when(repository).cancelActiveRunsForJointIteration(anyLong());

        when(repository.appendEvent(any())).thenAnswer(inv -> {
            JointIterationEvent e = inv.getArgument(0);
            e.setId(seq.incrementAndGet());
            List<JointIterationEvent> list = eventsByJi.computeIfAbsent(
                    e.getJointIterationId(), k -> new ArrayList<>());
            e.setSeq(list.size() + 1);
            list.add(e);
            return e;
        });
        when(repository.listEvents(anyLong()))
                .thenAnswer(inv -> eventsByJi.getOrDefault(inv.getArgument(0), List.of()));
    }

    private List<JointIterationMember> listRevMembers(long revId) {
        return membersById.values().stream()
                .filter(m -> m.getRevisionId() == revId)
                .sorted(Comparator.comparingInt(JointIterationMember::getMergeOrder))
                .toList();
    }
}
