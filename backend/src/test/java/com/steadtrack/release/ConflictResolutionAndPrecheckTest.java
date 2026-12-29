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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.common.api.ErrorCode;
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
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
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
import com.steadtrack.release.dto.JointIterationDtos.ApproveConflictResolutionRequest;
import com.steadtrack.release.dto.JointIterationDtos.CreateJointIterationRequest;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationDetailResponse;
import com.steadtrack.release.dto.JointIterationDtos.MemberMutationAction;
import com.steadtrack.release.dto.JointIterationDtos.PrecheckRequest;
import com.steadtrack.release.dto.JointIterationDtos.ResolveConflictsRequest;
import com.steadtrack.release.dto.JointIterationDtos.UpdateMembersRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckConflictDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ResolveResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.TestExecutionResult;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.repository.JointIterationRepository.WorkItemSnapshot;
import com.steadtrack.release.service.ConflictResolutionService;
import com.steadtrack.release.service.JointIterationService;
import com.steadtrack.release.service.JointIterationService.CreateOutcome;
import com.steadtrack.release.service.ProjectReleasePolicyService;
import com.steadtrack.release.service.ReleasePrecheckService;
import com.steadtrack.release.spi.DeliveryCandidateIngress.AiCandidateCommand;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseLifecycleListener;
import com.steadtrack.release.spi.ReleaseLifecycleListener.MemberStateEvent;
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

/**
 * {@link ReleasePrecheckService} 与 {@link ConflictResolutionService} 联合测试：
 * 覆盖 L1/L2 预检、确定性高风险锁死、AI/人工独立冲突解决、保护分支拦截、
 * 高风险审批以及未审批不可冻结门禁。
 */
class ConflictResolutionAndPrecheckTest {

    private static final String BASE_SHA = "1111111111111111111111111111111111111111";
    private static final String SHA_1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_2_RES = "b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1";

    private JointIterationRepository repository;
    private ProjectMapper projectMapper;
    private ProjectRolePort projectRolePort;
    private ReleaseGitLabGateway gitLabGateway;
    private ReleaseLifecycleListener lifecycleListener;
    private ProjectReleasePolicyService policyService;
    private JointIterationService jiService;
    private ReleasePrecheckService precheckService;
    private ConflictResolutionService conflictService;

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
    private final AtomicLong seq = new AtomicLong(1000);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        repository = mock(JointIterationRepository.class);
        projectMapper = mock(ProjectMapper.class);
        projectRolePort = mock(ProjectRolePort.class);
        gitLabGateway = mock(ReleaseGitLabGateway.class);
        lifecycleListener = mock(ReleaseLifecycleListener.class);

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
        when(gitLabGateway.getBranchHeadSha(10L, "refs/heads/main")).thenReturn(BASE_SHA);

        items.put(501L, new WorkItemSnapshot(501L, 10L, "STEADTRACK", "STEADTRACK-51",
                "迁移脚本1", "TASK", 1L, 2L, 1L, false));
        items.put(502L, new WorkItemSnapshot(502L, 10L, "STEADTRACK", "STEADTRACK-52",
                "迁移脚本2", "TASK", 1L, 2L, 1L, false));

        wireStatefulRepository();

        policyService = new ProjectReleasePolicyService(repository, projectMapper, projectRolePort);
        jiService = new JointIterationService(repository, policyService, projectMapper,
                projectRolePort, gwProvider, listenerProvider);
        precheckService = new ReleasePrecheckService(repository, policyService, jiService);
        conflictService = new ConflictResolutionService(repository, policyService, jiService,
                gwProvider);
    }

    @Test
    void precheckCleanResultAdvancesToBuildingAndEnqueuesBuildVerify() {
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 501L, 901L, "agent/STEADTRACK-51", SHA_1,
                List.of("backend/src/main/java/com/steadtrack/workitem/A.java"),
                List.of("mvn test"), "ok", "spec", 1L));
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 502L, 902L, "agent/STEADTRACK-52", SHA_2,
                List.of("backend/src/main/java/com/steadtrack/project/B.java"),
                List.of("mvn test"), "ok", "spec", 1L));

        CreateOutcome created = jiService.create("STEADTRACK", new CreateJointIterationRequest(
                "干净联合发布", null, null, "main", List.of(501L, 502L), false, "clean-1"),
                null, ownerPrincipal);
        long jiId = created.detail().id();

        JointIterationDetailResponse prechecking = precheckService.triggerPrecheck(
                "STEADTRACK", jiId, new PrecheckRequest(null, false), ownerPrincipal);
        assertThat(prechecking.selectedRevision().status())
                .isEqualTo(ManifestRevisionStatus.PRECHECKING);

        long r1Id = prechecking.selectedRevision().id();
        ManifestRevision afterPrecheck = precheckService.applyPrecheckResult(
                r1Id,
                new PrecheckResult(true, BASE_SHA, "tree1234", List.of(), List.of(), List.of(),
                        List.of(), List.of(), List.of(), RiskLevel.LOW, List.of("A", "B"), "全部通过"),
                1L);

        assertThat(afterPrecheck.getStatus()).isEqualTo(ManifestRevisionStatus.BUILDING);
        assertThat(afterPrecheck.getIntegrationBranch()).isEqualTo("integration/ji-" + jiId + "/r1");
        assertThat(afterPrecheck.getRiskLevel()).isEqualTo(RiskLevel.LOW);
        assertThat(runsById.values())
                .anyMatch(r -> r.getRunType() == ReleaseRunType.RELEASE_BUILD_VERIFY
                        && r.getRevisionId() == r1Id
                        && r.getStatus() == ReleaseRunStatus.QUEUED);
    }

    @Test
    void highRiskConflictCannotDowngradeAndRequiresApprovalBeforeFreeze() {
        String migrationFile = "backend/src/main/resources/db/migration/V32__feature.sql";
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 501L, 901L, "agent/STEADTRACK-51", SHA_1,
                List.of(migrationFile), List.of("mvn test -Dtest=ATest"), "ok", "spec1", 1L));
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 502L, 902L, "agent/STEADTRACK-52", SHA_2,
                List.of(migrationFile), List.of("mvn test -Dtest=BTest"), "ok", "spec2", 1L));

        CreateOutcome created = jiService.create("STEADTRACK", new CreateJointIterationRequest(
                "高风险迁移发布", null, null, "main", List.of(501L, 502L), true, "high-1"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        long r1Id = created.detail().selectedRevision().id();

        // L1 冲突命中 db/migration/**，AI 报 LOW -> 必须锁定 HIGH 且置 CONFLICT
        ManifestRevision conflictedR1 = precheckService.applyPrecheckResult(
                r1Id,
                new PrecheckResult(
                        false, BASE_SHA, null,
                        List.of(new PrecheckConflictDetail(
                                502L, "STEADTRACK-52", 2, SHA_2, SHA_2, List.of(501L),
                                List.of(migrationFile), "SQL 冲突")),
                        List.of(), List.of(), List.of(), List.of(), List.of(),
                        RiskLevel.LOW, List.of(), "存在 L1 冲突"),
                1L);
        assertThat(conflictedR1.getStatus()).isEqualTo(ManifestRevisionStatus.CONFLICT);
        assertThat(conflictedR1.getRuleRiskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(conflictedR1.getRiskLevel()).isEqualTo(RiskLevel.HIGH);
        verify(lifecycleListener).onMemberConflictOrUpdated(any(MemberStateEvent.class));

        // 派发 AI 解决分支
        JointIterationDetailResponse resolving = conflictService.resolveConflicts(
                "STEADTRACK", jiId,
                new ResolveConflictsRequest(ProducerType.AI, 502L, null, null, null, null, null, null),
                ownerPrincipal);
        assertThat(resolving.selectedRevision().status())
                .isEqualTo(ManifestRevisionStatus.RESOLVING);
        assertThat(resolving.selectedRevision().conflictResolutions()).hasSize(1);
        String resKey = resolving.selectedRevision().conflictResolutions().get(0).resolutionKey();
        String expectedResBranch = "resolve/ji-" + jiId + "/STEADTRACK-52/r1";
        assertThat(resolving.selectedRevision().conflictResolutions().get(0).resolutionBranch())
                .isEqualTo(expectedResBranch);
        assertThat(runsById.values())
                .anyMatch(r -> r.getRunType() == ReleaseRunType.RELEASE_RESOLVE
                        && r.getRevisionId() == r1Id);

        // AI 完成解决（自报 LOW 试图降级）-> 最终风险锁死 HIGH、审批状态 PENDING、自动回填生成 r2
        ConflictResolution resolvedCr = conflictService.applyResolveResult(
                r1Id, resKey,
                new ResolveResult(
                        true, resKey, expectedResBranch, SHA_2_RES,
                        resolving.selectedRevision().conflictResolutions().get(0)
                                .resolvedAgainstHash(),
                        "合并迁移逻辑并保留兼容性",
                        Map.of("summary", "safe"),
                        List.of(
                                new TestExecutionResult(501L, "STEADTRACK-51", true,
                                        List.of("mvn test"), 1200, "ok"),
                                new TestExecutionResult(502L, "STEADTRACK-52", true,
                                        List.of("mvn test"), 1300, "ok")),
                        true,
                        RiskLevel.LOW,
                        List.of(migrationFile)),
                1L);
        assertThat(resolvedCr.getRuleRiskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(resolvedCr.getFinalRiskLevel()).isEqualTo(RiskLevel.HIGH);
        assertThat(resolvedCr.getApprovalStatus()).isEqualTo(ConflictApprovalStatus.PENDING);

        JointIterationDetailResponse r2View = jiService.getDetail("STEADTRACK", jiId, null, ownerPrincipal);
        assertThat(r2View.currentRevision()).isEqualTo(2);
        assertThat(r2View.selectedRevision().members().get(1).effectiveSha()).isEqualTo(SHA_2_RES);

        // 模拟 r2 预检和构建验证完成进入 READY
        long r2Id = r2View.selectedRevision().id();
        ManifestRevision r2 = revById.get(r2Id);
        r2.setStatus(ManifestRevisionStatus.READY);

        // 高风险冲突未审批前：canFreeze = false，调用 validateFreezable 强阻断并抛 9010
        JointIterationDetailResponse readyBeforeApproval =
                jiService.getDetail("STEADTRACK", jiId, 2, ownerPrincipal);
        assertThat(readyBeforeApproval.capabilities().canFreeze()).isFalse();
        assertThat(readyBeforeApproval.capabilities().canApproveConflict()).isTrue();
        assertThatThrownBy(() -> conflictService.validateFreezable(r2Id))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RELEASE_HIGH_RISK_APPROVAL_REQUIRED));

        // 负责人审批通过高风险解决记录后，即可正常通过冻结门禁校验
        JointIterationDetailResponse afterApproval = conflictService.approveResolution(
                "STEADTRACK", jiId, resolvedCr.getId(),
                new ApproveConflictResolutionRequest(true, "已逐行复核 Expand-Contract 迁移"),
                ownerPrincipal);
        assertThat(afterApproval.capabilities().canFreeze()).isTrue();
        conflictService.validateFreezable(r2Id);
    }

    @Test
    void humanConflictResolutionRejectsProtectedBranchAndAcceptsValidResolveBranch() {
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 501L, 901L, "agent/STEADTRACK-51", SHA_1,
                List.of("src/App.java"), List.of(), "ok", "spec1", 1L));
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 502L, 902L, "agent/STEADTRACK-52", SHA_2,
                List.of("src/App.java"), List.of(), "ok", "spec2", 1L));

        CreateOutcome created = jiService.create("STEADTRACK", new CreateJointIterationRequest(
                "人工解冲突", null, null, "main", List.of(501L, 502L), true, "human-1"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        long r1Id = created.detail().selectedRevision().id();

        precheckService.applyPrecheckResult(
                r1Id,
                new PrecheckResult(
                        false, BASE_SHA, null,
                        List.of(new PrecheckConflictDetail(
                                502L, "STEADTRACK-52", 2, SHA_2, SHA_2, List.of(501L),
                                List.of("src/App.java"), "代码冲突")),
                        List.of(), List.of(), List.of(), List.of(), List.of(),
                        RiskLevel.MEDIUM, List.of(), "conflict"),
                1L);

        // 严禁往源分支或集成分支登记解决提交
        assertThatThrownBy(() -> conflictService.resolveConflicts(
                "STEADTRACK", jiId,
                new ResolveConflictsRequest(ProducerType.HUMAN, 502L, "agent/STEADTRACK-52",
                        SHA_2_RES, "直接写源分支", RiskLevel.MEDIUM, null, null),
                memberPrincipal))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RELEASE_BRANCH_PROTECTED));

        // 合规独立解决分支 resolve/ji-<id>/STEADTRACK-52/r1 登记成功并自动生成 r2
        String validBranch = "resolve/ji-" + jiId + "/STEADTRACK-52/r1";
        JointIterationDetailResponse r2 = conflictService.resolveConflicts(
                "STEADTRACK", jiId,
                new ResolveConflictsRequest(ProducerType.HUMAN, 502L, validBranch,
                        SHA_2_RES, "保留两边业务字段", RiskLevel.MEDIUM,
                        Map.of("files", List.of("src/App.java")),
                        Map.of("allTestsPassed", true)),
                memberPrincipal);
        assertThat(r2.currentRevision()).isEqualTo(2);
        assertThat(r2.selectedRevision().members().get(1).effectiveSha()).isEqualTo(SHA_2_RES);
        assertThat(r2.selectedRevision().members().get(1).resolutionBranch()).isEqualTo(validBranch);
    }

    @Test
    void syncSourceInvalidatesOldResolutionAndRejectsStaleApproval() {
        String migrationFile = "backend/src/main/resources/db/migration/V32__feature.sql";
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 501L, 901L, "agent/STEADTRACK-51", SHA_1,
                List.of(migrationFile), List.of(), "ok", "spec1", 1L));
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 502L, 902L, "agent/STEADTRACK-52", SHA_2,
                List.of(migrationFile), List.of(), "ok", "spec2", 1L));

        CreateOutcome created = jiService.create("STEADTRACK", new CreateJointIterationRequest(
                "SYNC_SOURCE 失效校验", null, null, "main", List.of(501L, 502L), true, "sync-res"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        long r1Id = created.detail().selectedRevision().id();

        precheckService.applyPrecheckResult(
                r1Id,
                new PrecheckResult(false, BASE_SHA, null,
                        List.of(new PrecheckConflictDetail(502L, "STEADTRACK-52", 2, SHA_2, SHA_2,
                                List.of(501L), List.of(migrationFile), "冲突")),
                        List.of(), List.of(), List.of(), List.of(), List.of(),
                        RiskLevel.HIGH, List.of(), "conflict"),
                1L);

        JointIterationDetailResponse resolving = conflictService.resolveConflicts(
                "STEADTRACK", jiId,
                new ResolveConflictsRequest(ProducerType.AI, 502L, null, null, null, null, null, null),
                ownerPrincipal);
        long crId = resolving.selectedRevision().conflictResolutions().get(0).id();
        String resKey = resolving.selectedRevision().conflictResolutions().get(0).resolutionKey();
        String resBranch = resolving.selectedRevision().conflictResolutions().get(0).resolutionBranch();

        ConflictResolution resolvedCr = conflictService.applyResolveResult(
                r1Id, resKey,
                new ResolveResult(true, resKey, resBranch, SHA_2_RES,
                        resolving.selectedRevision().conflictResolutions().get(0)
                                .resolvedAgainstHash(),
                        "解决迁移冲突", Map.of(),
                        List.of(new TestExecutionResult(502L, "STEADTRACK-52", true,
                                List.of("mvn test"), 500, "ok")),
                        true, RiskLevel.HIGH, List.of(migrationFile)),
                1L);
        assertThat(resolvedCr.getApprovalStatus()).isEqualTo(ConflictApprovalStatus.PENDING);

        // 502 源分支产生新提交并触发 SYNC_SOURCE -> 生成 r3，旧解决记录 crId 必须自动作废
        String newSha2 = "b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2";
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 502L, 903L, "agent/STEADTRACK-52", newSha2,
                List.of(migrationFile), List.of(), "ok", "spec2", 1L));
        JointIterationDetailResponse r3 = jiService.updateMembers("STEADTRACK", jiId,
                new UpdateMembersRequest(MemberMutationAction.SYNC_SOURCE, null, 502L, "同步新提交"),
                ownerPrincipal);
        assertThat(r3.currentRevision()).isEqualTo(3);
        assertThat(r3.selectedRevision().members().get(1).sourceSha()).isEqualTo(newSha2);
        assertThat(r3.selectedRevision().members().get(1).effectiveSha()).isEqualTo(newSha2);
        assertThat(resolutionsById.get(crId).getApprovalStatus())
                .isEqualTo(ConflictApprovalStatus.INVALIDATED);

        // 尝试再次批准已过期/已作废的旧解决记录 crId -> 必须被 9009 拒绝，绝不覆盖 newSha2
        assertThatThrownBy(() -> conflictService.approveResolution(
                "STEADTRACK", jiId, crId,
                new ApproveConflictResolutionRequest(true, "尝试审批旧解决记录"),
                ownerPrincipal))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RELEASE_CONFLICT_UNRESOLVED));
        assertThat(jiService.getDetail("STEADTRACK", jiId, 3, ownerPrincipal)
                .selectedRevision().members().get(1).effectiveSha()).isEqualTo(newSha2);
    }

    @Test
    void precheckPreservesInheritedBaselineRiskLevelWithoutOverwriting() {
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 501L, 901L, "agent/STEADTRACK-51", SHA_1,
                List.of("backend/src/main/java/com/steadtrack/workitem/A.java"),
                List.of("mvn test"), "ok", "spec", 1L));

        CreateOutcome created = jiService.create("STEADTRACK", new CreateJointIterationRequest(
                "保留基线风险测试", null, null, "main", List.of(501L), true, "inherit-1"),
                null, ownerPrincipal);
        long r1Id = created.detail().selectedRevision().id();
        ManifestRevision r1 = revById.get(r1Id);
        r1.setInheritedBaselineRiskLevel(RiskLevel.MEDIUM);

        ManifestRevision afterPrecheck = precheckService.applyPrecheckResult(
                r1Id,
                new PrecheckResult(true, BASE_SHA, "tree999", List.of(), List.of(), List.of(),
                        List.of(), List.of(), List.of(), RiskLevel.LOW, List.of(), "ok"),
                1L);
        assertThat(afterPrecheck.getSuggestedRiskLevel()).isEqualTo(RiskLevel.LOW);
        assertThat(afterPrecheck.getInheritedBaselineRiskLevel()).isEqualTo(RiskLevel.MEDIUM);
    }

    @Test
    void approveResolutionRejectsFrozenQueuedAndPublishingStates() {
        String migrationFile = "backend/src/main/resources/db/migration/V32__feature.sql";
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 501L, 901L, "agent/STEADTRACK-51", SHA_1,
                List.of(migrationFile), List.of(), "ok", "spec1", 1L));
        jiService.registerFromAiJob(new AiCandidateCommand(
                10L, 502L, 902L, "agent/STEADTRACK-52", SHA_2,
                List.of(migrationFile), List.of(), "ok", "spec2", 1L));

        CreateOutcome created = jiService.create("STEADTRACK", new CreateJointIterationRequest(
                "冻结态禁批冲突解决", null, null, "main", List.of(501L, 502L), true, "frozen-res"),
                null, ownerPrincipal);
        long jiId = created.detail().id();
        long r1Id = created.detail().selectedRevision().id();

        precheckService.applyPrecheckResult(
                r1Id,
                new PrecheckResult(false, BASE_SHA, null,
                        List.of(new PrecheckConflictDetail(502L, "STEADTRACK-52", 2, SHA_2, SHA_2,
                                List.of(501L), List.of(migrationFile), "冲突")),
                        List.of(), List.of(), List.of(), List.of(), List.of(),
                        RiskLevel.HIGH, List.of(), "conflict"),
                1L);
        JointIterationDetailResponse resolving = conflictService.resolveConflicts(
                "STEADTRACK", jiId,
                new ResolveConflictsRequest(ProducerType.AI, 502L, null, null, null, null, null, null),
                ownerPrincipal);
        long crId = resolving.selectedRevision().conflictResolutions().get(0).id();

        JointIteration ji = jiMap.get(jiId);
        for (JointIterationStatus forbiddenStatus : List.of(
                JointIterationStatus.FROZEN,
                JointIterationStatus.QUEUED,
                JointIterationStatus.PUBLISHING)) {
            ji.setStatus(forbiddenStatus);
            assertThatThrownBy(() -> conflictService.approveResolution(
                    "STEADTRACK", jiId, crId,
                    new ApproveConflictResolutionRequest(true, "尝试在非活跃态审批"),
                    ownerPrincipal))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ErrorCode.RELEASE_INVALID_STATE));
            assertThatThrownBy(() -> conflictService.approveResolution(
                    "STEADTRACK", jiId, crId,
                    new ApproveConflictResolutionRequest(false, "尝试在非活跃态驳回"),
                    ownerPrincipal))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ErrorCode.RELEASE_INVALID_STATE));
        }
    }

    private void wireStatefulRepository() {
        when(repository.resolveRepoContext(anyLong()))
                .thenReturn(new RepoContext("https://git.example.com/steadtrack.git", "100", null, null));
        when(repository.findProjectWorkspaceConfig(anyLong())).thenReturn(Optional.empty());
        when(repository.findWorkItemSnapshot(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(items.get(inv.getArgument(0))));
        when(repository.findProjectPolicy(anyLong()))
                .thenAnswer(inv -> Optional.of(new ProjectReleasePolicy()));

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

        when(repository.findByIdempotencyKey(anyLong(), anyString()))
                .thenAnswer(inv -> {
                    long pid = inv.getArgument(0);
                    String key = inv.getArgument(1);
                    return jiMap.values().stream()
                            .filter(j -> j.getProjectId() == pid && key.equals(j.getIdempotencyKey()))
                            .findFirst();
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
        when(repository.findRevision(anyLong(), anyInt()))
                .thenAnswer(inv -> {
                    long jiId = inv.getArgument(0);
                    int revNum = inv.getArgument(1);
                    return revById.values().stream()
                            .filter(r -> r.getJointIterationId() == jiId && r.getRevision() == revNum)
                            .findFirst();
                });
        when(repository.lockRevision(anyLong(), anyInt()))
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
                .thenAnswer(inv -> membersById.values().stream()
                        .filter(m -> m.getWorkItemId() == (Long) inv.getArgument(0) && m.isActive())
                        .findFirst());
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
        doAnswer(inv -> {
            JointIterationMember m = inv.getArgument(0);
            membersById.put(m.getId(), m);
            return null;
        }).when(repository).updateMember(any());

        when(repository.insertConflictResolution(any())).thenAnswer(inv -> {
            ConflictResolution cr = inv.getArgument(0);
            cr.setId(seq.incrementAndGet());
            cr.setCreatedAt(OffsetDateTime.now());
            cr.setUpdatedAt(OffsetDateTime.now());
            resolutionsById.put(cr.getId(), cr);
            return cr;
        });
        when(repository.findConflictResolutionById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(resolutionsById.get(inv.getArgument(0))));
        when(repository.lockConflictResolutionById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(resolutionsById.get(inv.getArgument(0))));
        when(repository.findConflictResolutionByKey(anyString()))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(0);
                    return resolutionsById.values().stream()
                            .filter(r -> key.equals(r.getResolutionKey()))
                            .findFirst();
                });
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
                    List<Long> memberResIds = listRevMembers(revId).stream()
                            .map(JointIterationMember::getResolutionId)
                            .filter(id -> id != null)
                            .toList();
                    return resolutionsById.values().stream()
                            .filter(r -> r.getRevisionId() == revId || memberResIds.contains(r.getId()))
                            .toList();
                });
        when(repository.countResolutionsForMemberInRevision(anyLong(), anyInt(), anyLong()))
                .thenAnswer(inv -> {
                    long jiId = inv.getArgument(0);
                    int revNum = inv.getArgument(1);
                    long wiId = inv.getArgument(2);
                    return (int) resolutionsById.values().stream()
                            .filter(r -> r.getJointIterationId() == jiId
                                    && r.getRevision() == revNum
                                    && r.getMemberWorkItemId() == wiId)
                            .count();
                });
        when(repository.countActiveResolutionAttempts(anyLong(), anyLong()))
                .thenAnswer(inv -> {
                    long jiId = inv.getArgument(0);
                    long wiId = inv.getArgument(1);
                    return (int) resolutionsById.values().stream()
                            .filter(r -> r.getJointIterationId() == jiId
                                    && r.getMemberWorkItemId() == wiId
                                    && r.getApprovalStatus() != ConflictApprovalStatus.INVALIDATED)
                            .count();
                });
        when(repository.updateConflictResolution(any())).thenAnswer(inv -> {
            ConflictResolution cr = inv.getArgument(0);
            cr.setUpdatedAt(OffsetDateTime.now());
            resolutionsById.put(cr.getId(), cr);
            return cr;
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
        when(repository.findLatestRolledBackSnapshotForWorkItem(anyLong()))
                .thenReturn(Optional.empty());
        when(repository.findLatestRolledBackSnapshotsForWorkItems(any()))
                .thenReturn(Map.of());

        when(repository.insertRun(any())).thenAnswer(inv -> {
            ReleaseRun run = inv.getArgument(0);
            run.setId(seq.incrementAndGet());
            runsById.put(run.getId(), run);
            return run;
        });
        when(repository.findActiveRun(anyLong(), any()))
                .thenAnswer(inv -> {
                    long revId = inv.getArgument(0);
                    ReleaseRunType rt = inv.getArgument(1);
                    return runsById.values().stream()
                            .filter(r -> r.getRevisionId() == revId
                                    && r.getRunType() == rt
                                    && (r.getStatus() == ReleaseRunStatus.QUEUED
                                            || r.getStatus() == ReleaseRunStatus.RUNNING))
                            .findFirst();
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
