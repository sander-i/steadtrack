package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ReleaseEnums.MergeStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.dto.JointIterationDtos.RollbackJointIterationRequest;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.service.ReleaseRollbackService;
import com.steadtrack.release.service.ReleaseRollbackService.RollbackDispatchResult;
import com.steadtrack.release.service.ReleaseRollbackService.SafeReapplyPlan;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseLifecycleListener;
import com.steadtrack.release.spi.ReleaseLifecycleListener.RolledBackEvent;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link ReleaseRollbackService} 单元测试。
 */
class ReleaseRollbackServiceTest {

    private ReleaseQueueRepository repository;
    private ReleaseGitLabGateway gitLabGateway;
    private ReleaseLifecycleListener listener;
    private ReleaseRollbackService service;

    @BeforeEach
    void setUp() {
        repository = mock(ReleaseQueueRepository.class);
        gitLabGateway = mock(ReleaseGitLabGateway.class);
        listener = mock(ReleaseLifecycleListener.class);
        service = new ReleaseRollbackService(
                repository, gitLabGateway, new ObjectMapper(), List.of(listener));

        when(repository.findProjectWorkspace(101L)).thenReturn(Optional.of(
                new ProjectWorkspaceInfo(101L, "/ws",
                        "https://gitlab.example.com/team/steadtrack.git", "88", "main", "")));
        ProjectReleasePolicy policy = new ProjectReleasePolicy();
        policy.setProjectId(101L);
        policy.setMergeStrategy(MergeStrategy.NO_FF);
        when(repository.findProjectReleasePolicy(101L)).thenReturn(policy);
        when(repository.appendEvent(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void triggerRollbackRejectsNonPublishedAndForwardFixOnlyMigration() {
        JointIteration active = jointIteration(12L, JointIterationStatus.ACTIVE);
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(active));

        assertThatThrownBy(() -> service.triggerRollback(12L, null, 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_INVALID_STATE);

        // 标记为 FORWARD_FIX_ONLY 强制拒绝回滚 (9014)
        JointIteration published = jointIteration(12L, JointIterationStatus.PUBLISHED);
        ReleaseSnapshot forwardOnlySnap = snapshot(10L, 12L, 34L, RollbackMode.FORWARD_FIX_ONLY);
        ManifestRevision rev = new ManifestRevision();
        rev.setId(34L);
        rev.setRevision(3);
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(published));
        when(repository.lockReleaseSnapshotByJointIteration(12L))
                .thenReturn(Optional.of(forwardOnlySnap));
        when(repository.findRevision(34L)).thenReturn(Optional.of(rev));
        when(repository.listMembers(34L)).thenReturn(List.of());

        assertThatThrownBy(() -> service.triggerRollback(12L,
                new RollbackJointIterationRequest("紧急故障", false, false), 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_ROLLBACK_FORWARD_FIX_ONLY);

        // 含 DB 迁移文件且未通过 Expand-Contract 校验也强制拒绝 (9014)
        ReleaseSnapshot standardSnap = snapshot(10L, 12L, 34L, RollbackMode.STANDARD_REVERT);
        JointIterationMember dbMember = new JointIterationMember();
        dbMember.setWorkItemId(401L);
        dbMember.setChangedFiles(List.of("backend/src/main/resources/db/migration/V32__drop_col.sql"));
        when(repository.lockReleaseSnapshotByJointIteration(12L))
                .thenReturn(Optional.of(standardSnap));
        when(repository.listMembers(34L)).thenReturn(List.of(dbMember));

        assertThatThrownBy(() -> service.triggerRollback(12L, null, 99L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_ROLLBACK_FORWARD_FIX_ONLY);

        verify(repository, never()).insertRun(any());
    }

    @Test
    void triggerRollbackDispatchesRunWhenExpandContractVerified() {
        JointIteration published = jointIteration(12L, JointIterationStatus.PUBLISHED);
        ReleaseSnapshot snap = snapshot(10L, 12L, 34L, RollbackMode.STANDARD_REVERT);
        snap.setPreviousReleaseSnapshotId(9L);

        ReleaseSnapshot prev = new ReleaseSnapshot();
        prev.setId(9L);
        prev.setReleaseArtifactRef("registry.example.com/steadtrack:rc-ji11-r2");

        ManifestRevision rev = new ManifestRevision();
        rev.setId(34L);
        rev.setRevision(3);
        rev.setValidationReport(Map.of("containsDbMigration", true, "expandContractVerified", true));

        JointIterationMember dbMember = new JointIterationMember();
        dbMember.setWorkItemId(401L);
        dbMember.setChangedFiles(List.of("backend/src/main/resources/db/migration/V32__expand.sql"));

        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(published));
        when(repository.lockReleaseSnapshotByJointIteration(12L)).thenReturn(Optional.of(snap));
        when(repository.findRevision(34L)).thenReturn(Optional.of(rev));
        when(repository.listMembers(34L)).thenReturn(List.of(dbMember));
        when(repository.findReleaseSnapshotById(9L)).thenReturn(Optional.of(prev));
        when(repository.insertRun(any())).thenAnswer(inv -> {
            ReleaseRun r = inv.getArgument(0);
            r.setId(701L);
            return r;
        });

        RollbackDispatchResult result = service.triggerRollback(12L,
                new RollbackJointIterationRequest("线上超时告警", false, false), 99L);

        assertThat(result.run().getId()).isEqualTo(701L);
        assertThat(result.run().getRunType()).isEqualTo(ReleaseRunType.RELEASE_ROLLBACK);
        assertThat(result.run().getIdempotencyKey()).startsWith("rollback-12-snap-10-");
        assertThat(result.run().getPayload()).containsEntry("targetArtifactRef",
                "registry.example.com/steadtrack:rc-ji11-r2");
        assertThat(result.run().getPayload()).containsEntry("rollbackTag", "rollback/JI-12");

        // 模拟前一次回滚 run 失败结束后再次发起回滚，idempotencyKey 必须更新不冲突
        RollbackDispatchResult retryResult = service.triggerRollback(12L,
                new RollbackJointIterationRequest("再次回滚重试", false, false), 99L);
        assertThat(retryResult.run().getIdempotencyKey())
                .isNotEqualTo(result.run().getIdempotencyKey());
    }

    @Test
    void completeRollbackMarksSnapshotUpdatesStatusAndNotifiesListeners() {
        JointIteration published = jointIteration(12L, JointIterationStatus.PUBLISHED);
        ReleaseSnapshot snap = snapshot(10L, 12L, 34L, RollbackMode.STANDARD_REVERT);
        ReleaseSnapshot updatedSnap = snapshot(10L, 12L, 34L, RollbackMode.STANDARD_REVERT);
        updatedSnap.setRolledBack(true);
        updatedSnap.setRollbackCommitSha("revert_sha_1");
        updatedSnap.setRollbackTag("rollback/JI-12");
        updatedSnap.setRollbackArtifactRef("registry.example.com/steadtrack:rc-ji11-r2");

        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(published));
        when(repository.lockReleaseSnapshotByJointIteration(12L)).thenReturn(Optional.of(snap));
        when(repository.listWorkItemIdsByRevision(34L)).thenReturn(List.of(401L, 402L));
        when(repository.findReleaseSnapshotById(10L)).thenReturn(Optional.of(updatedSnap));

        ReleaseSnapshot out = service.completeRollback(
                12L, "revert_sha_1", "rollback/JI-12",
                "registry.example.com/steadtrack:rc-ji11-r2", "内存泄漏回滚", 99L);

        assertThat(out.isRolledBack()).isTrue();
        verify(gitLabGateway).createTag(eq(101L), eq("rollback/JI-12"), eq("revert_sha_1"), any());
        verify(repository).markReleaseSnapshotRolledBack(
                10L, "revert_sha_1", "rollback/JI-12",
                "registry.example.com/steadtrack:rc-ji11-r2", "内存泄漏回滚", 99L);
        verify(repository).markJointIterationRolledBack(12L, 99L);
        verify(repository).deactivateMembersByJointIteration(12L);

        ArgumentCaptor<RolledBackEvent> eventCaptor = ArgumentCaptor.forClass(RolledBackEvent.class);
        verify(listener).onJointIterationRolledBack(eventCaptor.capture());
        assertThat(eventCaptor.getValue().workItemIds()).containsExactly(401L, 402L);
        assertThat(eventCaptor.getValue().rollbackCommitSha()).isEqualTo("revert_sha_1");
    }

    @Test
    void checkSafeReapplyRequirementPreventsSilentCodeLossOnRevertedCommit() {
        ReleaseSnapshot rolledBack = snapshot(10L, 12L, 34L, RollbackMode.STANDARD_REVERT);
        rolledBack.setRolledBack(true);
        rolledBack.setBaseShaBeforeRelease("base_before_000");
        rolledBack.setRollbackCommitSha("revert_commit_999");
        rolledBack.setRollbackTag("rollback/JI-12");

        JointIterationMember oldMember = new JointIterationMember();
        oldMember.setWorkItemId(401L);
        oldMember.setItemKey("STEADTRACK-401");
        oldMember.setSourceBranch("agent/STEADTRACK-401");
        oldMember.setSourceSha("old_source_sha_111");
        oldMember.setEffectiveSha("old_source_sha_111");

        when(repository.findLatestRolledBackSnapshotForWorkItem(401L))
                .thenReturn(Optional.of(rolledBack));
        when(repository.listMembers(34L)).thenReturn(List.of(oldMember));
        when(gitLabGateway.getBranchHeadSha(101L, "refs/heads/main"))
                .thenReturn("latest_main_sha_888");

        // 直接复用曾被 revert 的旧 sourceSha -> 必须拦截并给出 cherry-pick 安全重放命令
        Optional<SafeReapplyPlan> blockedPlan = service.checkSafeReapplyRequirement(
                401L, "STEADTRACK-401", "old_source_sha_111");
        assertThat(blockedPlan).isPresent();
        assertThat(blockedPlan.get().requiresReplay()).isTrue();
        assertThat(blockedPlan.get().warning()).contains("严禁直接重新合并曾被回滚");
        assertThat(blockedPlan.get().gitCommands())
                .anyMatch(cmd -> cmd.contains("git cherry-pick old_source_sha_111"));

        // 基于最新基线重放产生了新的 commit SHA -> 放行
        Optional<SafeReapplyPlan> safePlan = service.checkSafeReapplyRequirement(
                401L, "STEADTRACK-401", "replayed_new_sha_222");
        assertThat(safePlan).isEmpty();
    }

    private static JointIteration jointIteration(long id, JointIterationStatus status) {
        JointIteration ji = new JointIteration();
        ji.setId(id);
        ji.setProjectId(101L);
        ji.setProjectKey("STEADTRACK");
        ji.setTitle("联合发布 #" + id);
        ji.setBaseRef("refs/heads/main");
        ji.setStatus(status);
        ji.setCurrentRevision(3);
        return ji;
    }

    private static ReleaseSnapshot snapshot(long id, long jiId, long revId, RollbackMode mode) {
        ReleaseSnapshot s = new ReleaseSnapshot();
        s.setId(id);
        s.setJointIterationId(jiId);
        s.setJointIterationKey("JI-" + jiId);
        s.setRevisionId(revId);
        s.setFrozenRevision(3);
        s.setProjectId(101L);
        s.setProjectKey("STEADTRACK");
        s.setBaseRef("refs/heads/main");
        s.setBaseShaBeforeRelease("base0");
        s.setReleaseCommitSha("rel_sha_1");
        s.setVerifiedTreeSha("tree9988");
        s.setReleaseTag("release/JI-" + jiId + "-r3");
        s.setRollbackMode(mode);
        return s;
    }
}
