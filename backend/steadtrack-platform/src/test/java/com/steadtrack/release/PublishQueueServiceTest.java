package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.QueueDriftPolicy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseEventType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.dto.JointIterationDtos.PublishQueueResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PublishResult;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectInfo;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.service.ConflictResolutionService;
import com.steadtrack.release.service.JointIterationService;
import com.steadtrack.release.service.PublishQueueService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link PublishQueueService} 单元测试。
 */
class PublishQueueServiceTest {

    private ReleaseQueueRepository repository;
    private ReleaseGitLabGateway gitLabGateway;
    private ConflictResolutionService conflictResolutionService;
    private JointIterationService jointIterationService;
    private ReleaseLifecycleListener listener;
    private PublishQueueService service;
    private Function<PromotionRequest, PromotionResult> promotionHandler =
            req -> new PromotionResult("promoted:" + req.artifactRef(), "receipt:" + req.releaseTag());
    private ReleaseArtifactPromotionPort artifactPromotionPort =
            req -> promotionHandler.apply(req);
    private final List<PromotionRequest> promotionRequests = new ArrayList<>();

    @BeforeEach
    void setUp() {
        repository = mock(ReleaseQueueRepository.class);
        gitLabGateway = mock(ReleaseGitLabGateway.class);
        conflictResolutionService = mock(ConflictResolutionService.class);
        jointIterationService = mock(JointIterationService.class);
        listener = mock(ReleaseLifecycleListener.class);
        promotionHandler = req -> {
            promotionRequests.add(req);
            return new PromotionResult("promoted:" + req.artifactRef(),
                    "receipt:" + req.releaseTag());
        };
        promotionRequests.clear();
        artifactPromotionPort = req -> promotionHandler.apply(req);
        service = new PublishQueueService(
                repository, gitLabGateway, conflictResolutionService, jointIterationService,
                new ObjectMapper(), List.of(listener), artifactPromotionPort, "production");

        when(repository.findProjectWorkspace(101L)).thenReturn(Optional.of(
                new ProjectWorkspaceInfo(101L, "/ws",
                        "https://gitlab.example.com/team/steadtrack.git", "88", "main", "")));
        when(repository.findProjectReleasePolicy(101L)).thenReturn(defaultPolicy());
        when(repository.appendEvent(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void freezeRejectsNonReadyRevisionAndUnapprovedHighRisk() {
        JointIteration ji = jointIteration(12L, JointIterationStatus.ACTIVE, 3);
        ManifestRevision building = revision(34L, 12L, 3, ManifestRevisionStatus.BUILDING, "base0");
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.findRevisionByNumber(12L, 3)).thenReturn(Optional.of(building));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(building));
        doThrow(new BusinessException(ErrorCode.RELEASE_INVALID_STATE, "非 READY"))
                .when(conflictResolutionService).validateFreezable(34L);

        assertThatThrownBy(() -> service.freezeAndEnqueue(12L, null, true, "go", 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_INVALID_STATE);

        ManifestRevision ready = revision(34L, 12L, 3, ManifestRevisionStatus.READY, "base0");
        when(repository.findRevisionByNumber(12L, 3)).thenReturn(Optional.of(ready));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(ready));
        doThrow(new BusinessException(ErrorCode.RELEASE_HIGH_RISK_APPROVAL_REQUIRED, "未批准高风险"))
                .when(conflictResolutionService).validateFreezable(34L);

        assertThatThrownBy(() -> service.freezeAndEnqueue(12L, null, true, "go", 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_HIGH_RISK_APPROVAL_REQUIRED);
    }

    @Test
    void freezeEnqueuesAndDispatchesHeadPublishWhenQueueIdle() {
        JointIteration ji = jointIteration(12L, JointIterationStatus.ACTIVE, 3);
        ManifestRevision ready = revision(34L, 12L, 3, ManifestRevisionStatus.READY, "base0");
        ready.setVerifiedTreeSha("tree9988");
        ready.setIntegrationHeadSha("head333");
        ready.setMrIid(215L);

        JointIteration queuedJi = jointIteration(12L, JointIterationStatus.QUEUED, 3);
        queuedJi.setFrozenRevision(3);
        queuedJi.setQueuePosition(1);

        ManifestRevision frozenRev = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        frozenRev.setVerifiedTreeSha("tree9988");
        frozenRev.setIntegrationHeadSha("head333");
        frozenRev.setMrIid(215L);

        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji), Optional.of(queuedJi));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji), Optional.of(queuedJi));
        when(repository.findRevisionByNumber(12L, 3))
                .thenReturn(Optional.of(ready), Optional.of(ready), Optional.of(frozenRev));
        when(repository.lockRevision(34L))
                .thenReturn(Optional.of(ready), Optional.of(frozenRev));
        when(gitLabGateway.getBranchHeadSha(101L, "refs/heads/main")).thenReturn("base0");
        when(repository.nextQueuePosition(101L, "refs/heads/main")).thenReturn(1);
        when(repository.findPublishingByBranch(101L, "refs/heads/main")).thenReturn(Optional.empty());
        when(repository.listQueuedByBranch(101L, "refs/heads/main")).thenReturn(List.of(queuedJi));
        when(repository.insertRun(any(ReleaseRun.class))).thenAnswer(inv -> {
            ReleaseRun run = inv.getArgument(0);
            run.setId(501L);
            return run;
        });

        JointIteration result = service.freezeAndEnqueue(12L, null, true, "批准上线", 99L);

        assertThat(result.getStatus()).isEqualTo(JointIterationStatus.QUEUED);
        verify(conflictResolutionService).validateFreezable(34L);
        verify(repository).updateRevisionFrozen(34L, 99L, "批准上线");
        verify(repository).updateJointIterationFrozenState(
                eq(12L), eq(JointIterationStatus.QUEUED), eq(3), eq(1), any(), eq(99L));
        verify(repository).markJointIterationPublishing(12L, 99L);
        ArgumentCaptor<ReleaseRun> runCaptor = ArgumentCaptor.forClass(ReleaseRun.class);
        verify(repository).insertRun(runCaptor.capture());
        assertThat(runCaptor.getValue().getRunType()).isEqualTo(ReleaseRunType.RELEASE_PUBLISH);
    }

    @Test
    void unfreezeRejectsPublishingAndDequeuesAndAdvancesNextQueuedSet() {
        JointIteration publishing = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(publishing));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(publishing));

        assertThatThrownBy(() -> service.unfreeze(12L, "cancel", 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_QUEUE_LOCK_BUSY);

        JointIteration queued = jointIteration(12L, JointIterationStatus.QUEUED, 3);
        queued.setFrozenRevision(3);
        ManifestRevision frozenRev = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        JointIteration activeAfter = jointIteration(12L, JointIterationStatus.ACTIVE, 3);

        JointIteration nextHead = jointIteration(15L, JointIterationStatus.QUEUED, 1);
        nextHead.setFrozenRevision(1);
        ManifestRevision nextHeadRev = revision(50L, 15L, 1, ManifestRevisionStatus.FROZEN, "base0");

        when(repository.findJointIteration(12L))
                .thenReturn(Optional.of(queued), Optional.of(activeAfter));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(queued));
        when(repository.findRevisionByNumber(12L, 3)).thenReturn(Optional.of(frozenRev));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(frozenRev));

        when(repository.findPublishingByBranch(101L, "refs/heads/main")).thenReturn(Optional.empty());
        when(repository.listQueuedByBranch(101L, "refs/heads/main")).thenReturn(List.of(nextHead));
        when(repository.lockJointIteration(15L)).thenReturn(Optional.of(nextHead));
        when(repository.findRevisionByNumber(15L, 1)).thenReturn(Optional.of(nextHeadRev));
        when(repository.lockRevision(50L)).thenReturn(Optional.of(nextHeadRev));
        when(repository.insertRun(any())).thenAnswer(inv -> {
            ReleaseRun r = inv.getArgument(0);
            r.setId(888L);
            return r;
        });

        JointIteration out = service.unfreeze(12L, "临时调整需求", 99L);
        assertThat(out.getStatus()).isEqualTo(JointIterationStatus.ACTIVE);
        verify(repository).cancelQueuedRunsByType(12L, ReleaseRunType.RELEASE_PUBLISH);
        verify(repository).resequencePublishQueue(101L, "refs/heads/main");
        // 验证出队后自动推进了下一个排队集 JI-15
        verify(repository).markJointIterationPublishing(15L, 99L);
    }

    @Test
    void atomicPublishBlocksImmediatelyOnTreeShaMismatchAndAdvancesQueue() {
        JointIteration ji = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        ji.setFrozenRevision(3);
        ManifestRevision rev = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        rev.setVerifiedTreeSha("expected_tree_9988");
        rev.setIntegrationHeadSha("head333");
        rev.setMrIid(215L);

        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.findPublishingByBranch(101L, "refs/heads/main"))
                .thenReturn(Optional.of(ji), Optional.empty());
        when(repository.findRevisionByNumber(12L, 3)).thenReturn(Optional.of(rev));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(rev));
        when(gitLabGateway.getBranchHeadSha(101L, "refs/heads/main")).thenReturn("base0");
        when(gitLabGateway.mergeMergeRequest(any(MergeMrCommand.class))).thenReturn(
                new MergeResult(MergeResultStatus.MERGED, List.of(), false, "merged",
                        "release_sha_1", "tampered_tree_0000", null));
        when(repository.listQueuedByBranch(101L, "refs/heads/main")).thenReturn(List.of());

        assertThatThrownBy(() -> service.executeAtomicPublishViaGateway(12L, 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_TREE_SHA_MISMATCH);

        verify(repository, never()).insertReleaseSnapshot(any());
        verify(repository, never()).deactivateMembersByJointIteration(anyLong());
        verify(repository).updateJointIterationFrozenState(
                12L, JointIterationStatus.ACTIVE, null, null, null, 99L);
    }

    @Test
    void completePublishFinalizesSnapshotReleasesOwnershipAndHandlesAutoReverifyQueueDrift() {
        JointIteration ji1 = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        ji1.setFrozenRevision(3);
        ManifestRevision rev1 = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        rev1.setVerifiedTreeSha("tree9988");
        rev1.setIntegrationBranch("integration/ji-12/r3");
        rev1.setMrIid(215L);
        rev1.setArtifactRef("registry.example.com/steadtrack:rc-ji12-r3-tree9988");

        ReleaseSnapshot prevSnap = new ReleaseSnapshot();
        prevSnap.setId(9L);

        JointIteration ji2 = jointIteration(13L, JointIterationStatus.QUEUED, 1);
        ji2.setFrozenRevision(1);
        ji2.setQueuePosition(1);
        OffsetDateTime ji2EnqueuedAt = OffsetDateTime.now();
        ji2.setEnqueuedAt(ji2EnqueuedAt);
        ManifestRevision rev2 = revision(40L, 13L, 1, ManifestRevisionStatus.FROZEN, "base0");
        rev2.setMrIid(220L);
        rev2.setRiskLevel(RiskLevel.MEDIUM);
        rev2.setRuleRiskLevel(RiskLevel.LOW);
        rev2.setApprovedBy(88L);
        rev2.setApprovalNote("原冻结审批");

        ManifestRevision newRev2 = revision(41L, 13L, 2, ManifestRevisionStatus.PRECHECKING,
                "release_sha_s1");

        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji1));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji1));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(rev1));
        when(repository.findLatestStableSnapshot(101L, "refs/heads/main", null))
                .thenReturn(Optional.of(prevSnap));
        when(gitLabGateway.getCommitTreeSha(101L, "release_sha_s1")).thenReturn("tree9988");
        when(repository.insertReleaseSnapshot(any())).thenAnswer(inv -> {
            ReleaseSnapshot s = inv.getArgument(0);
            s.setId(10L);
            s.setPublishedAt(OffsetDateTime.now());
            return s;
        });
        when(repository.listWorkItemIdsByRevision(34L)).thenReturn(List.of(401L, 402L));
        when(repository.listRevisions(12L)).thenReturn(List.of(rev1));
        when(repository.listMembers(34L)).thenReturn(List.of());

        // 防雪崩：队列中存在 JI-13
        when(repository.listQueuedByBranch(101L, "refs/heads/main")).thenReturn(List.of(ji2));
        when(repository.lockJointIteration(13L)).thenReturn(Optional.of(ji2));
        when(repository.findRevisionByNumber(13L, 1)).thenReturn(Optional.of(rev2));
        when(repository.lockRevision(40L)).thenReturn(Optional.of(rev2));
        when(jointIterationService.bumpRevision(
                eq(13L), eq("release_sha_s1"), isNull(), eq(false),
                eq(ReleaseEventType.QUEUE_DRIFT_REVERIFY), anyString(), any(), eq(99L), eq(true)))
                .thenReturn(newRev2);

        ReleaseSnapshot snapshot = service.completePublishFromExecutor(
                12L, 34L,
                new PublishResult(true, "release_sha_s1", "tree9988",
                        "release/JI-12-r3", "registry.example.com/steadtrack:prod-ji12",
                        List.of("integration/ji-12/r3"), "ok"),
                99L);

        assertThat(snapshot.getId()).isEqualTo(10L);
        assertThat(snapshot.getPreviousReleaseSnapshotId()).isEqualTo(9L);
        verify(repository).deactivateMembersByJointIteration(12L);
        verify(repository).markCandidatesReleasedByRevision(34L);
        verify(gitLabGateway).deleteBranch(101L, "integration/ji-12/r3");

        ArgumentCaptor<PublishedEvent> eventCaptor = ArgumentCaptor.forClass(PublishedEvent.class);
        verify(listener).onJointIterationPublished(eventCaptor.capture());
        assertThat(eventCaptor.getValue().workItemIds()).containsExactly(401L, 402L);

        // 验证队列防雪崩统一委托 JointIterationService.bumpRevision 生成 r2 并保存继承基准与队列位置
        verify(jointIterationService).bumpRevision(
                eq(13L), eq("release_sha_s1"), isNull(), eq(false),
                eq(ReleaseEventType.QUEUE_DRIFT_REVERIFY), anyString(), any(), eq(99L), eq(true));
        verify(repository).preserveAutoReverifyInheritanceInfo(
                eq(41L), eq(88L), any(), eq("原冻结审批"), eq(RiskLevel.MEDIUM));
        verify(repository).updateJointIterationRevisionAndState(
                13L, JointIterationStatus.QUEUED, 2, 2, 1, ji2EnqueuedAt, 99L);
    }

    @Test
    void autoReverifyOutcomeInheritsApprovalOrRejectsWhenEscalatedToHigh() {
        JointIteration ji = jointIteration(13L, JointIterationStatus.QUEUED, 2);
        ji.setQueuePosition(1);
        ManifestRevision rev2 = revision(41L, 13L, 2, ManifestRevisionStatus.READY, "release_sha_s1");
        rev2.setApprovedBy(99L);
        rev2.setRiskLevel(RiskLevel.LOW);
        rev2.setInheritedBaselineRiskLevel(RiskLevel.LOW);

        when(repository.findJointIteration(13L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(13L)).thenReturn(Optional.of(ji));
        when(repository.lockRevision(41L)).thenReturn(Optional.of(rev2));
        when(repository.countUnresolvedOrInvalidatedMembers(41L)).thenReturn(0L);
        when(repository.countUnapprovedHighRiskResolutions(41L)).thenReturn(0L);

        // 1) 无新增 HIGH 风险且全通过 -> 自动继承审批留在队列
        service.applyAutoReverifyOutcome(13L, 41L, true, RiskLevel.LOW, null, 99L);
        verify(repository).updateRevisionFrozen(eq(41L), eq(99L), anyString());
        verify(repository).updateJointIterationRevisionAndState(
                eq(13L), eq(JointIterationStatus.QUEUED), eq(2), eq(2), eq(1), any(), eq(99L));

        // 2) 若重验发现从原基线 LOW 升级为 HIGH（即使 previousFrozenRiskLevel 传 null 也必须从专列读出并阻断）
        service.applyAutoReverifyOutcome(13L, 41L, true, RiskLevel.HIGH, null, 99L);
        verify(repository).updateJointIterationRevisionAndState(
                13L, JointIterationStatus.ACTIVE, 2, null, null, null, 99L);
        verify(repository).resequencePublishQueue(101L, "refs/heads/main");
    }

    @Test
    void onPublishQueueAdvanceAndHandlePublishRunFailedAdvanceQueue() {
        JointIteration ji2 = jointIteration(15L, JointIterationStatus.QUEUED, 1);
        ji2.setFrozenRevision(1);
        ManifestRevision rev2 = revision(50L, 15L, 1, ManifestRevisionStatus.FROZEN, "base0");
        when(repository.findPublishingByBranch(101L, "refs/heads/main")).thenReturn(Optional.empty());
        when(repository.listQueuedByBranch(101L, "refs/heads/main")).thenReturn(List.of(ji2));
        when(repository.lockJointIteration(15L)).thenReturn(Optional.of(ji2));
        when(repository.findRevisionByNumber(15L, 1)).thenReturn(Optional.of(rev2));
        when(repository.lockRevision(50L)).thenReturn(Optional.of(rev2));
        when(repository.insertRun(any())).thenAnswer(inv -> {
            ReleaseRun r = inv.getArgument(0);
            r.setId(901L);
            return r;
        });

        service.onPublishQueueAdvance(new PublishQueueAdvanceEvent(101L, "main", "队头取消"));
        verify(repository).markJointIterationPublishing(15L, null);

        // 失败释放锁后同样推进队列
        JointIteration failedJi = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        ManifestRevision failedRev = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(failedJi));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(failedJi));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(failedRev));
        service.handlePublishRunFailed(12L, 34L, "GITLAB_ERROR", "网络抖动", 99L);
        verify(repository).updateJointIterationFrozenState(
                12L, JointIterationStatus.ACTIVE, null, null, null, 99L);
    }

    @Test
    void getPublishQueueNormalizesShortBranchName() {
        when(repository.findProjectByKey("STEADTRACK"))
                .thenReturn(Optional.of(new ProjectInfo(101L, "STEADTRACK", "SteadTrack")));
        when(gitLabGateway.getBranchHeadSha(101L, "refs/heads/main")).thenReturn("sha_main");
        JointIteration publishing = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        when(repository.findPublishingByBranch(101L, "refs/heads/main"))
                .thenReturn(Optional.of(publishing));
        when(repository.listQueuedByBranch(101L, "refs/heads/main")).thenReturn(List.of());

        PublishQueueResponse queue = service.getPublishQueue("STEADTRACK", "main");
        assertThat(queue.baseRef()).isEqualTo("refs/heads/main");
        assertThat(queue.publishing()).isNotNull();
        assertThat(queue.publishing().jointIterationId()).isEqualTo(12L);
    }

    @Test
    void strictReapprovePolicyEvictsQueuedSetOnDrift() {
        ProjectReleasePolicy strict = defaultPolicy();
        strict.setQueueDriftPolicy(QueueDriftPolicy.STRICT_REAPPROVE);
        when(repository.findProjectReleasePolicy(101L)).thenReturn(strict);

        JointIteration ji2 = jointIteration(13L, JointIterationStatus.QUEUED, 1);
        ji2.setFrozenRevision(1);
        ManifestRevision rev1 = revision(40L, 13L, 1, ManifestRevisionStatus.FROZEN, "base0");

        when(repository.listQueuedByBranch(101L, "refs/heads/main"))
                .thenReturn(List.of(ji2))
                .thenReturn(List.of());
        when(repository.lockJointIteration(13L)).thenReturn(Optional.of(ji2));
        when(repository.findRevisionByNumber(13L, 1)).thenReturn(Optional.of(rev1));
        when(repository.lockRevision(40L)).thenReturn(Optional.of(rev1));
        ManifestRevision nextRev = revision(41L, 13L, 2, ManifestRevisionStatus.CREATED, "base1_new");
        when(jointIterationService.bumpRevision(
                eq(13L), eq("base1_new"), isNull(), eq(false),
                eq(ReleaseEventType.QUEUE_DRIFT_REJECTED), anyString(), any(), eq(99L), eq(false)))
                .thenAnswer(inv -> {
                    ji2.setStatus(JointIterationStatus.ACTIVE);
                    ji2.setFrozenRevision(null);
                    return nextRev;
                });

        service.handleQueueDriftAfterPublish(101L, "refs/heads/main", "base1_new", 99L);

        verify(jointIterationService).bumpRevision(
                eq(13L), eq("base1_new"), isNull(), eq(false),
                eq(ReleaseEventType.QUEUE_DRIFT_REJECTED), anyString(), any(), eq(99L), eq(false));
        verify(repository, org.mockito.Mockito.atLeastOnce())
                .resequencePublishQueue(101L, "refs/heads/main");
        verify(repository, never()).insertRun(any());
    }

    @Test
    void atomicPublishTagFailureKeepsFrozenRetryableStateAndDoesNotPublish() {
        JointIteration ji = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        ji.setFrozenRevision(3);
        ManifestRevision rev = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        rev.setVerifiedTreeSha("tree9988");
        rev.setIntegrationHeadSha("head333");
        rev.setMrIid(215L);
        rev.setArtifactRef("artifact:rc-ji12-r3");

        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.findPublishingByBranch(101L, "refs/heads/main"))
                .thenReturn(Optional.of(ji));
        when(repository.findRevisionByNumber(12L, 3)).thenReturn(Optional.of(rev));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(rev));
        when(repository.findProjectReleasePolicy(101L)).thenReturn(defaultPolicy());
        when(gitLabGateway.getBranchHeadSha(101L, "refs/heads/main")).thenReturn("base0");
        when(gitLabGateway.mergeMergeRequest(any(MergeMrCommand.class))).thenReturn(
                new MergeResult(MergeResultStatus.MERGED, List.of(), false, "merged",
                        "release_sha_1", "tree9988", null));
        doThrow(new BusinessException(ErrorCode.RELEASE_GITLAB_ERROR, "tag 冲突"))
                .when(gitLabGateway).createTag(101L, "release/JI-12-r3", "release_sha_1",
                        "Joint iteration release JI-12 r3");

        assertThatThrownBy(() -> service.executeAtomicPublishViaGateway(12L, 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_GITLAB_ERROR);

        verify(repository, never()).insertReleaseSnapshot(any());
        verify(repository, never()).markJointIterationPublished(anyLong(), anyLong(), anyLong());
        verify(repository).updateRevisionStatus(eq(34L), eq(ManifestRevisionStatus.FROZEN),
                anyString());
        ArgumentCaptor<JointIterationEvent> eventCaptor =
                ArgumentCaptor.forClass(JointIterationEvent.class);
        verify(repository).appendEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getEventType())
                .isEqualTo(ReleaseEventType.PUBLISH_TAG_FAILED);
        assertThat(eventCaptor.getValue().getData()).containsEntry("retryable", true);
        assertThat(promotionRequests).isEmpty();
        assertThat(ji.getStatus()).isEqualTo(JointIterationStatus.PUBLISHING);
    }

    @Test
    void atomicPublishPromotionFailureFailsClosedAndDoesNotPublish() {
        JointIteration ji = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        ji.setFrozenRevision(3);
        ManifestRevision rev = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        rev.setVerifiedTreeSha("tree9988");
        rev.setIntegrationHeadSha("head333");
        rev.setMrIid(215L);
        rev.setArtifactRef("artifact:rc-ji12-r3");

        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.findPublishingByBranch(101L, "refs/heads/main"))
                .thenReturn(Optional.of(ji));
        when(repository.findRevisionByNumber(12L, 3)).thenReturn(Optional.of(rev));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(rev));
        when(repository.findProjectReleasePolicy(101L)).thenReturn(defaultPolicy());
        when(gitLabGateway.getBranchHeadSha(101L, "refs/heads/main")).thenReturn("base0");
        when(gitLabGateway.mergeMergeRequest(any(MergeMrCommand.class))).thenReturn(
                new MergeResult(MergeResultStatus.MERGED, List.of(), false, "merged",
                        "release_sha_1", "tree9988", null));
        promotionHandler = req -> {
            throw new IllegalStateException("制品晋升超时");
        };

        assertThatThrownBy(() -> service.executeAtomicPublishViaGateway(12L, 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_ARTIFACT_PROMOTION_FAILED);

        verify(repository, never()).insertReleaseSnapshot(any());
        verify(repository).updateRevisionStatus(eq(34L), eq(ManifestRevisionStatus.FROZEN),
                anyString());
        ArgumentCaptor<JointIterationEvent> eventCaptor =
                ArgumentCaptor.forClass(JointIterationEvent.class);
        verify(repository).appendEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getEventType())
                .isEqualTo(ReleaseEventType.PUBLISH_PROMOTE_FAILED);
        assertThat(eventCaptor.getValue().getData())
                .containsEntry("targetEnvironment", "production")
                .containsEntry("retryable", true);
    }

    @Test
    void retryPublishAfterTagFailureOnlyTagsPromotesAndFinalizesWithoutMergingAgain() {
        JointIteration ji = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        ji.setFrozenRevision(3);
        ManifestRevision rev = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        rev.setVerifiedTreeSha("tree9988");
        rev.setMrIid(215L);
        rev.setArtifactRef("artifact:rc-ji12-r3");

        JointIterationEvent failureEvent = new JointIterationEvent();
        failureEvent.setJointIterationId(12L);
        failureEvent.setRevisionId(34L);
        failureEvent.setEventType(ReleaseEventType.PUBLISH_TAG_FAILED);
        failureEvent.setData(new java.util.LinkedHashMap<>(java.util.Map.of(
                "releaseCommitSha", "release_sha_1",
                "verifiedTreeSha", "tree9988",
                "releaseTag", "release/JI-12-r3",
                "artifactRef", "artifact:rc-ji12-r3",
                "targetEnvironment", "production",
                "failureReason", "tag 失败",
                "retryable", true)));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.listEvents(12L)).thenReturn(List.of(failureEvent));
        when(repository.findRevision(34L)).thenReturn(Optional.of(rev));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(rev));
        when(repository.findLatestStableSnapshot(101L, "refs/heads/main", null))
                .thenReturn(Optional.empty());
        when(repository.insertReleaseSnapshot(any())).thenAnswer(inv -> {
            ReleaseSnapshot s = inv.getArgument(0);
            s.setId(10L);
            s.setPublishedAt(OffsetDateTime.now());
            return s;
        });
        when(repository.listWorkItemIdsByRevision(34L)).thenReturn(List.of(401L));
        when(repository.listRevisions(12L)).thenReturn(List.of(rev));
        when(repository.listMembers(34L)).thenReturn(List.of());
        when(repository.listQueuedByBranch(101L, "refs/heads/main")).thenReturn(List.of());

        ReleaseSnapshot snapshot = service.retryPublishTagAndFinalize(12L, 99L);

        assertThat(snapshot.getReleaseArtifactRef())
                .isEqualTo("promoted:artifact:rc-ji12-r3");
        verify(gitLabGateway).createTag(101L, "release/JI-12-r3", "release_sha_1",
                "Joint iteration release JI-12 r3");
        verify(gitLabGateway, never()).mergeMergeRequest(any());
        verify(repository).updateRevisionStatus(34L, ManifestRevisionStatus.PUBLISHED, null);
        assertThat(promotionRequests).hasSize(1);
        assertThat(promotionRequests.get(0).targetEnvironment()).isEqualTo("production");
    }

    @Test
    void completePublishFromExecutorFailsClosedWhenPromotionFailsOrTimesOut() {
        JointIteration ji1 = jointIteration(12L, JointIterationStatus.PUBLISHING, 3);
        ji1.setFrozenRevision(3);
        ManifestRevision rev1 = revision(34L, 12L, 3, ManifestRevisionStatus.FROZEN, "base0");
        rev1.setVerifiedTreeSha("tree9988");
        rev1.setArtifactRef("artifact:rc-ji12-r3");
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji1));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji1));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(rev1));
        when(gitLabGateway.getCommitTreeSha(101L, "release_sha_s1")).thenReturn("tree9988");
        promotionHandler = req -> {
            throw new IllegalStateException("timeout");
        };

        assertThatThrownBy(() -> service.completePublishFromExecutor(12L, 34L,
                new PublishResult(true, "release_sha_s1", "tree9988",
                        "release/JI-12-r3", "artifact:rc-ji12-r3", List.of(), "ok"), 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_ARTIFACT_PROMOTION_FAILED);
        verify(repository, never()).insertReleaseSnapshot(any());
        verify(repository, never()).markJointIterationPublished(anyLong(), anyLong(), anyLong());
    }

    @Test
    void completePublishFromExecutorIsIdempotentAfterAlreadyPublished() {
        JointIteration ji = jointIteration(12L, JointIterationStatus.PUBLISHED, 3);
        ManifestRevision rev = revision(34L, 12L, 3, ManifestRevisionStatus.PUBLISHED, "base0");
        ReleaseSnapshot existing = new ReleaseSnapshot();
        existing.setId(77L);
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockRevision(34L)).thenReturn(Optional.of(rev));
        when(repository.findReleaseSnapshotByJointIteration(12L))
                .thenReturn(Optional.of(existing));

        ReleaseSnapshot result = service.completePublishFromExecutor(12L, 34L,
                new PublishResult(true, "release_sha_s1", "tree9988",
                        "release/JI-12-r3", "artifact:rc-ji12-r3", List.of(), "ok"), 99L);

        assertThat(result.getId()).isEqualTo(77L);
        assertThat(promotionRequests).isEmpty();
        verify(repository, never()).insertReleaseSnapshot(any());
    }

    private static ProjectReleasePolicy defaultPolicy() {
        ProjectReleasePolicy policy = new ProjectReleasePolicy();
        policy.setProjectId(101L);
        policy.setDefaultBaseRef("refs/heads/main");
        policy.setQueueDriftPolicy(QueueDriftPolicy.AUTO_REVERIFY_INHERIT);
        policy.setMergeStrategy(MergeStrategy.NO_FF);
        return policy;
    }

    private static JointIteration jointIteration(long id, JointIterationStatus status, int rev) {
        JointIteration ji = new JointIteration();
        ji.setId(id);
        ji.setProjectId(101L);
        ji.setProjectKey("STEADTRACK");
        ji.setTitle("联合发布 #" + id);
        ji.setBaseRef("refs/heads/main");
        ji.setStatus(status);
        ji.setCurrentRevision(rev);
        return ji;
    }

    private static ManifestRevision revision(long id, long jiId, int revNum,
            ManifestRevisionStatus status, String baseSha) {
        ManifestRevision r = new ManifestRevision();
        r.setId(id);
        r.setJointIterationId(jiId);
        r.setRevision(revNum);
        r.setStatus(status);
        r.setBaseRef("refs/heads/main");
        r.setBaseSha(baseSha);
        r.setManifestHash("sha256:test");
        r.setRuleRiskLevel(RiskLevel.LOW);
        r.setRiskLevel(RiskLevel.LOW);
        return r;
    }
}
