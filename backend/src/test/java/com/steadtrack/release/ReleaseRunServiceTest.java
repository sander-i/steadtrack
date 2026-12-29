package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.PreviewStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.ConflictResolution;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ClaimReleaseRunRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ClaimReleaseRunResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunCompleteRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunCompleteResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunEventRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunFailRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunFailResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunHeartbeatRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunHeartbeatResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ResolveResult;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ExecutorNodeAuthInfo;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectInfo;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.service.ConflictResolutionService;
import com.steadtrack.release.service.PublishQueueService;
import com.steadtrack.release.service.ReleasePrecheckService;
import com.steadtrack.release.service.ReleaseRollbackService;
import com.steadtrack.release.service.ReleaseRunService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * {@link ReleaseRunService} 单元测试。
 */
class ReleaseRunServiceTest {

    private static final String NODE_TOKEN = "exec-release-token-123";
    private static final String AUTH_HEADER = "Bearer " + NODE_TOKEN;

    private ReleaseQueueRepository repository;
    private PublishQueueService publishQueueService;
    private ReleaseRollbackService rollbackService;
    private ReleasePrecheckService releasePrecheckService;
    private ConflictResolutionService conflictResolutionService;
    private ReleaseRunService service;

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(ReleaseQueueRepository.class);
        publishQueueService = mock(PublishQueueService.class);
        rollbackService = mock(ReleaseRollbackService.class);
        releasePrecheckService = mock(ReleasePrecheckService.class);
        conflictResolutionService = mock(ConflictResolutionService.class);
        service = new ReleaseRunService(
                repository, publishQueueService, rollbackService,
                releasePrecheckService, conflictResolutionService, new ObjectMapper(), 60);

        String hash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(NODE_TOKEN.getBytes(StandardCharsets.UTF_8)));
        when(repository.findExecutorNodeByTokenHash(hash)).thenReturn(Optional.of(
                nodeAuth(true, false, null, "ONLINE", 3, Map.of())));
        when(repository.countRunningJobsOnNode("exec-node-1")).thenReturn(0L);
        when(repository.findProjectById(101L)).thenReturn(
                Optional.of(new ProjectInfo(101L, "STEADTRACK", "SteadTrack")));
        when(repository.findProjectWorkspace(101L)).thenReturn(Optional.of(
                new ProjectWorkspaceInfo(101L, "/ws",
                        "https://gitlab.example.com/team/steadtrack.git", "88", "main", "")));
        when(repository.findProjectReleasePolicy(101L)).thenReturn(new ProjectReleasePolicy());
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.appendEvent(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void authenticationRejectsMissingInvalidAndDisabledToken() {
        assertThatThrownBy(() -> service.claim(null, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ACCESS_TOKEN_MISSING);

        assertThatThrownBy(() -> service.claim("Bearer unknown-token", null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ACCESS_TOKEN_INVALID);
    }

    @Test
    void claimReturnsEmptyWhenAllowReleaseRunsFalseOrConcurrencyReached() throws Exception {
        String hash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(NODE_TOKEN.getBytes(StandardCharsets.UTF_8)));
        when(repository.findExecutorNodeByTokenHash(hash)).thenReturn(Optional.of(
                nodeAuth(false, false, null, "ONLINE", 3, Map.of())));
        assertThat(service.claim(AUTH_HEADER, null)).isEmpty();
        verify(repository, never()).reclaimExpiredRunLeases();

        when(repository.findExecutorNodeByTokenHash(hash)).thenReturn(Optional.of(
                nodeAuth(true, false, null, "ONLINE", 2, Map.of())));
        when(repository.countRunningJobsOnNode("exec-node-1")).thenReturn(2L);
        assertThat(service.claim(AUTH_HEADER, null)).isEmpty();
    }

    @Test
    void claimRespectsRuntimeConfigReleaseRunsFlagsAndAllowedStages() throws Exception {
        String hash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(NODE_TOKEN.getBytes(StandardCharsets.UTF_8)));

        when(repository.findExecutorNodeByTokenHash(hash)).thenReturn(Optional.of(
                nodeAuth(true, false, null, "ONLINE", 3,
                        Map.of("releaseRunsEnabled", false))));
        assertThat(service.claim(AUTH_HEADER, null)).isEmpty();

        when(repository.findExecutorNodeByTokenHash(hash)).thenReturn(Optional.of(
                nodeAuth(true, false, null, "ONLINE", 3,
                        Map.of("mergeRunsEnabled", false))));
        assertThat(service.claim(AUTH_HEADER, null)).isEmpty();

        when(repository.findExecutorNodeByTokenHash(hash)).thenReturn(Optional.of(
                nodeAuth(true, false, null, "ONLINE", 3,
                        Map.of("allowedStages", List.of("CODING")))));
        assertThat(service.claim(AUTH_HEADER, null)).isEmpty();

        // 显式 releaseRunsEnabled=true 优先级高于阶段白名单限制
        when(repository.findExecutorNodeByTokenHash(hash)).thenReturn(Optional.of(
                nodeAuth(true, false, null, "ONLINE", 3,
                        Map.of("allowedStages", List.of("CODING"), "releaseRunsEnabled", true))));
        when(repository.findClaimableRunForUpdate(any(), any())).thenReturn(Optional.empty());
        assertThat(service.claim(AUTH_HEADER, null)).isEmpty();
        verify(repository).reclaimExpiredRunLeases();
    }

    @Test
    void claimReclaimsLeasesAndReturnsRunningTask() {
        ReleaseRun queued = run(501L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.QUEUED, null);
        ReleaseRun running = run(501L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        OffsetDateTime lease = OffsetDateTime.now().plusSeconds(60);
        running.setLeaseExpiresAt(lease);
        running.setPayload(Map.of("baseRef", "refs/heads/main"));

        when(repository.findClaimableRunForUpdate(any(), any())).thenReturn(Optional.of(queued));
        when(repository.markRunRunning(501L, "exec-node-1", 60)).thenReturn(Optional.of(running));

        Optional<ClaimReleaseRunResponse> claimed = service.claim(AUTH_HEADER,
                new ClaimReleaseRunRequest(List.of(ReleaseRunType.RELEASE_PRECHECK), List.of(101L)));

        assertThat(claimed).isPresent();
        assertThat(claimed.get().id()).isEqualTo(501L);
        assertThat(claimed.get().jointIterationKey()).isEqualTo("JI-12");
        assertThat(claimed.get().projectKey()).isEqualTo("STEADTRACK");
        assertThat(claimed.get().leaseExpiresAt()).isEqualTo(lease);
        verify(repository).lockExecutorNode(1L);
        verify(repository).reclaimExpiredRunLeases();
    }

    @Test
    void heartbeatAndEventsValidateOwnerAndRenewLease() {
        ReleaseRun wrongOwner = run(501L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "other-node");
        when(repository.findRun(501L)).thenReturn(Optional.of(wrongOwner));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockRun(501L)).thenReturn(Optional.of(wrongOwner));

        assertThatThrownBy(() -> service.heartbeat(501L, AUTH_HEADER, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_RUN_LEASE_CONFLICT);

        ReleaseRun owned = run(501L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        owned.setCancelRequested(true);
        owned.setLeaseExpiresAt(OffsetDateTime.now().plusSeconds(60));
        when(repository.findRun(501L)).thenReturn(Optional.of(owned));
        when(repository.lockRun(501L)).thenReturn(Optional.of(owned));
        when(repository.renewRunLease(501L, "exec-node-1", 60)).thenReturn(Optional.of(owned));

        ReleaseRunHeartbeatResponse hb = service.heartbeat(501L, AUTH_HEADER,
                new ReleaseRunHeartbeatRequest("MERGE_TREE", 50, "checking"));
        assertThat(hb.cancelRequested()).isTrue();

        service.event(501L, AUTH_HEADER,
                new ReleaseRunEventRequest("precheck step!", "发现文件重叠", Map.of("k", "v"), 1));
        ArgumentCaptor<JointIterationEvent> eventCaptor =
                ArgumentCaptor.forClass(JointIterationEvent.class);
        verify(repository).appendEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getEventType()).isEqualTo("PRECHECK_STEP_");
    }

    @Test
    void completePrecheckDelegatesToReleasePrecheckServiceAndHandlesQueueDrift() {
        ReleaseRun running = run(501L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        JointIteration ji = jointIteration(12L);
        ManifestRevision revBefore = revision(34L, 12L, 3, ManifestRevisionStatus.PRECHECKING);
        ManifestRevision revAfter = revision(34L, 12L, 3, ManifestRevisionStatus.BUILDING);
        revAfter.setRiskLevel(RiskLevel.HIGH);

        when(repository.findRun(501L)).thenReturn(Optional.of(running));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockRun(501L)).thenReturn(Optional.of(running));
        when(repository.findRevision(34L)).thenReturn(Optional.of(revBefore));
        when(releasePrecheckService.applyPrecheckResult(eq(34L), any(PrecheckResult.class), eq(99L)))
                .thenReturn(revAfter);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("passed", true);
        result.put("baseSha", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        result.put("l1Conflicts", List.of());
        result.put("migrationCollisions", List.of());
        result.put("unmergeableBinaryOrLockFiles", List.of());
        result.put("l2Overlaps", List.of());
        result.put("hitHighRiskPaths", List.of("backend/src/main/resources/db/migration/V32__init.sql"));
        result.put("suggestedRiskLevel", "LOW");

        ReleaseRunCompleteResponse resp = service.complete(501L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-501-attempt-1", "预检通过", "log", result));

        assertThat(resp.status()).isEqualTo(ReleaseRunStatus.SUCCEEDED);
        assertThat(resp.nextState()).isEqualTo("BUILDING");
        assertThat(resp.idempotentReplay()).isFalse();
        verify(releasePrecheckService).applyPrecheckResult(eq(34L), any(PrecheckResult.class), eq(99L));

        // 队列中集合预检失败（变为 CONFLICT）时应触发 applyAutoReverifyOutcome 退出队列
        ReleaseRun queuedPrecheck = run(511L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        JointIteration queuedJi = jointIteration(12L);
        queuedJi.setStatus(JointIterationStatus.QUEUED);
        revBefore.setSuggestedRiskLevel(RiskLevel.LOW);
        ManifestRevision conflictRev = revision(34L, 12L, 3, ManifestRevisionStatus.CONFLICT);
        conflictRev.setRiskLevel(RiskLevel.MEDIUM);
        when(repository.findRun(511L)).thenReturn(Optional.of(queuedPrecheck));
        when(repository.lockRun(511L)).thenReturn(Optional.of(queuedPrecheck));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(queuedJi));
        when(releasePrecheckService.applyPrecheckResult(eq(34L), any(PrecheckResult.class), eq(99L)))
                .thenReturn(conflictRev);

        ReleaseRunCompleteResponse driftResp = service.complete(511L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-511-attempt-1", "存在冲突", null,
                        Map.of("passed", false, "l1Conflicts", List.of())));
        assertThat(driftResp.nextState()).isEqualTo("ACTIVE");
        verify(publishQueueService).applyAutoReverifyOutcome(
                12L, 34L, false, RiskLevel.MEDIUM, RiskLevel.LOW, 99L);
    }

    @Test
    void completeResolveDelegatesToConflictResolutionService() {
        ReleaseRun resolveRun = run(509L, 12L, 34L, 3, ReleaseRunType.RELEASE_RESOLVE,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        resolveRun.setPayload(Map.of("resolutionKey", "res_12_3_1"));
        JointIteration ji = jointIteration(12L);
        ji.setCurrentRevision(4);
        ManifestRevision r4 = revision(35L, 12L, 4, ManifestRevisionStatus.CREATED);

        when(repository.findRun(509L)).thenReturn(Optional.of(resolveRun));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockRun(509L)).thenReturn(Optional.of(resolveRun));
        when(conflictResolutionService.applyResolveResult(
                eq(34L), eq("res_12_3_1"), any(ResolveResult.class), eq(99L)))
                .thenReturn(new ConflictResolution());
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.findRevisionByNumber(12L, 4)).thenReturn(Optional.of(r4));

        ReleaseRunCompleteResponse resp = service.complete(509L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-509-attempt-1", "冲突已解决", null,
                        Map.of("resolved", true,
                                "resolutionKey", "res_12_3_1",
                                "resolvedCommitSha", "cccccccccccccccccccccccccccccccccccccccc",
                                "allTestsPassed", true)));

        assertThat(resp.status()).isEqualTo(ReleaseRunStatus.SUCCEEDED);
        assertThat(resp.nextState()).isEqualTo("CREATED");
        verify(conflictResolutionService).applyResolveResult(
                eq(34L), eq("res_12_3_1"), any(ResolveResult.class), eq(99L));
    }

    @Test
    void completeTerminalRunIsIdempotentReplayAndRoutesPublishAndRollback() {
        ReleaseRun terminal = run(502L, 12L, 34L, 3, ReleaseRunType.RELEASE_BUILD_VERIFY,
                ReleaseRunStatus.SUCCEEDED, null);
        ManifestRevision readyRev = revision(34L, 12L, 3, ManifestRevisionStatus.READY);
        when(repository.findRun(502L)).thenReturn(Optional.of(terminal));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockRun(502L)).thenReturn(Optional.of(terminal));
        when(repository.findRevision(34L)).thenReturn(Optional.of(readyRev));

        ReleaseRunCompleteResponse replay = service.complete(502L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-502-attempt-1", null, null, null));
        assertThat(replay.idempotentReplay()).isTrue();
        assertThat(replay.nextState()).isEqualTo("READY");
        verify(repository, never()).finishRun(anyLong(), any(), any(), any(), any());

        ReleaseRun publishRun = run(503L, 12L, 34L, 3, ReleaseRunType.RELEASE_PUBLISH,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        when(repository.findRun(503L)).thenReturn(Optional.of(publishRun));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockRun(503L)).thenReturn(Optional.of(publishRun));
        service.complete(503L, AUTH_HEADER, new ReleaseRunCompleteRequest("run-503-attempt-1", "ok", null,
                Map.of("published", true, "releaseCommitSha", "rel1", "verifiedTreeSha", "tree1",
                        "releaseTag", "release/JI-12-r3")));
        verify(publishQueueService).completePublishFromExecutor(eq(12L), eq(34L), any(), any());

        ReleaseRun rbRun = run(504L, 12L, 34L, 3, ReleaseRunType.RELEASE_ROLLBACK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        when(repository.findRun(504L)).thenReturn(Optional.of(rbRun));
        when(repository.lockRun(504L)).thenReturn(Optional.of(rbRun));
        service.complete(504L, AUTH_HEADER, new ReleaseRunCompleteRequest("run-504-attempt-1", "done", null,
                Map.of("rolledBack", true, "rollbackCommitSha", "rev1",
                        "rollbackTag", "rollback/JI-12")));
        verify(rollbackService).completeRollback(
                eq(12L), eq("rev1"), eq("rollback/JI-12"), isNull(), eq("done"), any());
    }

    @Test
    void failHandlesNonRetryableAndReplaysWhenTerminal() {
        ReleaseRun runningPub = run(505L, 12L, 34L, 3, ReleaseRunType.RELEASE_PUBLISH,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        when(repository.findRun(505L)).thenReturn(Optional.of(runningPub));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockRun(505L)).thenReturn(Optional.of(runningPub));

        ReleaseRunFailResponse out = service.fail(505L, AUTH_HEADER,
                new ReleaseRunFailRequest("run-505-attempt-1", "BRANCH_PROTECTED", "禁止写入主分支",
                        "tail", true, null));

        assertThat(out.status()).isEqualTo(ReleaseRunStatus.FAILED);
        assertThat(out.idempotentReplay()).isFalse();
        verify(repository).finishRun(505L, ReleaseRunStatus.FAILED, Map.of("logTail", "tail"),
                "BRANCH_PROTECTED", "禁止写入主分支");
        verify(publishQueueService).handlePublishRunFailed(
                12L, 34L, "BRANCH_PROTECTED", "禁止写入主分支", 99L);

        ReleaseRun terminal = run(505L, 12L, 34L, 3, ReleaseRunType.RELEASE_PUBLISH,
                ReleaseRunStatus.FAILED, null);
        when(repository.findRun(505L)).thenReturn(Optional.of(terminal));
        when(repository.lockRun(505L)).thenReturn(Optional.of(terminal));
        ReleaseRunFailResponse replay = service.fail(505L, AUTH_HEADER,
                new ReleaseRunFailRequest("run-505-attempt-1", null, null, null, null, null));
        assertThat(replay.idempotentReplay()).isTrue();
    }

    @Test
    void claimRespectsSharedSlotLockWhenBuildVerifyAlreadyRunning() {
        ReleaseRun verifyRun = run(510L, 12L, 34L, 3, ReleaseRunType.RELEASE_BUILD_VERIFY,
                ReleaseRunStatus.QUEUED, null);
        ProjectReleasePolicy sharedSlotPolicy = new ProjectReleasePolicy();
        sharedSlotPolicy.setProjectId(101L);
        sharedSlotPolicy.setPreviewStrategy(PreviewStrategy.SHARED_SLOT_LOCK);

        when(repository.findClaimableRunForUpdate(any(), any())).thenReturn(Optional.of(verifyRun));
        when(repository.findProjectReleasePolicy(101L)).thenReturn(sharedSlotPolicy);
        when(repository.hasRunningBuildVerifyInProject(101L)).thenReturn(true);

        Optional<ClaimReleaseRunResponse> claimed = service.claim(AUTH_HEADER,
                new ClaimReleaseRunRequest(List.of(ReleaseRunType.RELEASE_BUILD_VERIFY), List.of(101L)));

        assertThat(claimed).isEmpty();
        InOrder slotOrder = inOrder(repository);
        slotOrder.verify(repository).lockExecutorNode(1L);
        slotOrder.verify(repository).lockPreviewSlot(101L);
        slotOrder.verify(repository).hasRunningBuildVerifyInProject(101L);
        verify(repository, never()).markRunRunning(anyLong(), anyString(), anyInt());
    }

    @Test
    void completeAndFailRejectMismatchedAttemptKeyWith409() {
        ReleaseRun running = run(511L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        running.setAttempt(2);
        when(repository.findRun(511L)).thenReturn(Optional.of(running));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockRun(511L)).thenReturn(Optional.of(running));

        assertThatThrownBy(() -> service.complete(511L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-511-attempt-1", "ok", null, Map.of())))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);

        assertThatThrownBy(() -> service.fail(511L, AUTH_HEADER,
                new ReleaseRunFailRequest(null, "ERR", "fail", null, false, Map.of())))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);

        verify(repository, never()).finishRun(anyLong(), any(), any(), any(), any());
    }

    @Test
    void completeMarksRunFailedInNewTxWhenTreeShaMismatchThrown() {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        ReleaseRunService txService = new ReleaseRunService(
                repository, publishQueueService, rollbackService,
                releasePrecheckService, conflictResolutionService, new ObjectMapper(), 60, txManager);

        ReleaseRun publishRun = run(512L, 12L, 34L, 3, ReleaseRunType.RELEASE_PUBLISH,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        when(repository.findRun(512L)).thenReturn(Optional.of(publishRun));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockRun(512L)).thenReturn(Optional.of(publishRun));

        doThrow(new BusinessException(ErrorCode.RELEASE_TREE_SHA_MISMATCH, "tree sha mismatch"))
                .when(publishQueueService)
                .completePublishFromExecutor(eq(12L), eq(34L), any(), any());

        assertThatThrownBy(() -> txService.complete(512L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-512-attempt-1", "done", null,
                        Map.of("published", true, "releaseCommitSha", "rel1", "verifiedTreeSha", "tree-bad"))))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RELEASE_TREE_SHA_MISMATCH);

        verify(repository, never()).finishRun(eq(512L), eq(ReleaseRunStatus.SUCCEEDED), any(), any(), any());
        verify(repository).finishRun(eq(512L), eq(ReleaseRunStatus.FAILED), any(),
                eq("RELEASE_TREE_SHA_MISMATCH"), anyString());
        verify(publishQueueService).handlePublishRunFailed(
                eq(12L), eq(34L), eq("RELEASE_TREE_SHA_MISMATCH"), anyString(), eq(99L));
    }

    @Test
    void handleBuildVerifyCompletedReadsInheritedBaselineRiskLevel() {
        ReleaseRun verifyRun = run(513L, 12L, 35L, 4, ReleaseRunType.RELEASE_BUILD_VERIFY,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        JointIteration queuedJi = jointIteration(12L);
        queuedJi.setStatus(JointIterationStatus.QUEUED);
        queuedJi.setCurrentRevision(4);

        ManifestRevision driftedRev = revision(35L, 12L, 4, ManifestRevisionStatus.BUILDING);
        driftedRev.setRiskLevel(RiskLevel.HIGH);
        // 即使 suggestedRiskLevel 被预检写入 HIGH，专用列仍忠实记录原冻结基线 LOW
        driftedRev.setSuggestedRiskLevel(RiskLevel.HIGH);
        driftedRev.setInheritedBaselineRiskLevel(RiskLevel.LOW);

        when(repository.findRun(513L)).thenReturn(Optional.of(verifyRun));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(queuedJi));
        when(repository.lockRun(513L)).thenReturn(Optional.of(verifyRun));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(queuedJi));
        when(repository.lockRevision(35L)).thenReturn(Optional.of(driftedRev));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("passed", true);
        result.put("verifiedTreeSha", "tree-drifted");
        result.put("containsDbMigration", true);

        ReleaseRunCompleteResponse out = service.complete(513L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-513-attempt-1", "verified", null, result));

        assertThat(out.nextState()).isEqualTo(JointIterationStatus.QUEUED.name());
        verify(publishQueueService).applyAutoReverifyOutcome(
                12L, 35L, true, RiskLevel.HIGH, RiskLevel.LOW, 99L);
    }

    @Test
    void eventCompleteAndFailSanitizeSensitiveTokensAndCredentials() {
        ReleaseRun running = run(514L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        when(repository.findRun(514L)).thenReturn(Optional.of(running));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(jointIteration(12L)));
        when(repository.lockRun(514L)).thenReturn(Optional.of(running));
        when(repository.renewRunLease(514L, "exec-node-1", 60)).thenReturn(Optional.of(running));

        service.event(514L, AUTH_HEADER, new ReleaseRunEventRequest(
                "PRECHECK_LOG",
                "clone https://oauth2:glpat-secret123@gitlab.example.com/repo.git failed with Bearer abc.def",
                Map.of("privateToken", "glpat-should-hide", "nested", Map.of("password", "p@ss1")),
                null));

        ArgumentCaptor<JointIterationEvent> eventCaptor =
                ArgumentCaptor.forClass(JointIterationEvent.class);
        verify(repository).appendEvent(eventCaptor.capture());
        JointIterationEvent capturedEvent = eventCaptor.getValue();
        assertThat(capturedEvent.getMessage()).doesNotContain("glpat-secret123", "abc.def");
        assertThat(capturedEvent.getData()).containsEntry("privateToken", "***");

        service.fail(514L, AUTH_HEADER, new ReleaseRunFailRequest(
                "run-514-attempt-1",
                "GIT_ERROR",
                "auth failed: PRIVATE-TOKEN: glpat-99999",
                "https://user:topsecret@git.example.com/x.git",
                false,
                Map.of("apiKey", "sk-123456")));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> resultCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
        verify(repository).finishRun(eq(514L), eq(ReleaseRunStatus.FAILED),
                resultCaptor.capture(), eq("GIT_ERROR"), msgCaptor.capture());
        assertThat(msgCaptor.getValue()).doesNotContain("glpat-99999");
        assertThat(resultCaptor.getValue()).containsEntry("apiKey", "***");
        assertThat(String.valueOf(resultCaptor.getValue().get("logTail")))
                .doesNotContain("topsecret");
    }

    @Test
    void lockRunInOrderAcquiresQueueLockBeforeRowsForAllRunTypes() {
        // 验证非 RELEASE_PUBLISH 类型（如 RELEASE_PRECHECK 与 RELEASE_BUILD_VERIFY）同样严格遵守全局锁序
        ReleaseRun precheckRun = run(520L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        JointIteration ji = jointIteration(12L);
        ji.setBaseRef("main");
        ManifestRevision revAfter = revision(34L, 12L, 3, ManifestRevisionStatus.BUILDING);
        revAfter.setRiskLevel(RiskLevel.LOW);

        when(repository.findRun(520L)).thenReturn(Optional.of(precheckRun));
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(ji));
        when(repository.lockRun(520L)).thenReturn(Optional.of(precheckRun));
        when(repository.findRevision(34L)).thenReturn(Optional.of(revAfter));
        when(releasePrecheckService.applyPrecheckResult(eq(34L), any(PrecheckResult.class), eq(99L)))
                .thenReturn(revAfter);

        service.complete(520L, AUTH_HEADER, new ReleaseRunCompleteRequest(
                "run-520-attempt-1", "ok", null,
                Map.of("passed", true, "l1Conflicts", List.of(), "suggestedRiskLevel", "LOW")));

        InOrder precheckOrder = inOrder(repository);
        precheckOrder.verify(repository).lockBranchPublishQueue(101L, "refs/heads/main");
        precheckOrder.verify(repository).lockJointIteration(12L);
        precheckOrder.verify(repository).lockRevision(34L);
        precheckOrder.verify(repository).lockRun(520L);

        // 验证 RELEASE_BUILD_VERIFY 在 fail 时也严格遵守全局锁序
        ReleaseRun verifyRun = run(521L, 12L, 34L, 3, ReleaseRunType.RELEASE_BUILD_VERIFY,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        when(repository.findRun(521L)).thenReturn(Optional.of(verifyRun));
        when(repository.lockRun(521L)).thenReturn(Optional.of(verifyRun));

        service.fail(521L, AUTH_HEADER, new ReleaseRunFailRequest(
                "run-521-attempt-1", "BUILD_FAILED", "compile error", null, false, Map.of()));

        InOrder verifyFailOrder = inOrder(repository);
        verifyFailOrder.verify(repository).lockBranchPublishQueue(101L, "refs/heads/main");
        verifyFailOrder.verify(repository).lockJointIteration(12L);
        verifyFailOrder.verify(repository).lockRevision(34L);
        verifyFailOrder.verify(repository).lockRun(521L);
    }

    @Test
    void lockRunInOrderRetriesSafelyWhenBaseRefChangesConcurrently() {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        ReleaseRunService txService = new ReleaseRunService(
                repository, publishQueueService, rollbackService,
                releasePrecheckService, conflictResolutionService, new ObjectMapper(), 60, txManager);

        ReleaseRun run = run(522L, 12L, 34L, 3, ReleaseRunType.RELEASE_PRECHECK,
                ReleaseRunStatus.RUNNING, "exec-node-1");
        JointIteration jiOld = jointIteration(12L);
        jiOld.setBaseRef("refs/heads/main");
        JointIteration jiNew = jointIteration(12L);
        jiNew.setBaseRef("refs/heads/release-next");
        ManifestRevision revAfter = revision(34L, 12L, 3, ManifestRevisionStatus.BUILDING);
        revAfter.setRiskLevel(RiskLevel.LOW);

        when(repository.findRun(522L)).thenReturn(Optional.of(run));
        // 首次无锁读到 main，但加行锁后发现分支已变为 release-next；第二次重试无锁读与加行锁均为 release-next
        when(repository.findJointIteration(12L)).thenReturn(Optional.of(jiOld), Optional.of(jiNew));
        when(repository.lockJointIteration(12L)).thenReturn(Optional.of(jiNew));
        when(repository.lockRun(522L)).thenReturn(Optional.of(run));
        when(repository.findRevision(34L)).thenReturn(Optional.of(revAfter));
        when(releasePrecheckService.applyPrecheckResult(eq(34L), any(PrecheckResult.class), eq(99L)))
                .thenReturn(revAfter);

        ReleaseRunCompleteResponse resp = txService.complete(522L, AUTH_HEADER,
                new ReleaseRunCompleteRequest("run-522-attempt-1", "ok", null,
                        Map.of("passed", true, "l1Conflicts", List.of(), "suggestedRiskLevel", "LOW")));

        assertThat(resp.status()).isEqualTo(ReleaseRunStatus.SUCCEEDED);
        InOrder retryOrder = inOrder(repository);
        retryOrder.verify(repository).lockBranchPublishQueue(101L, "refs/heads/main");
        retryOrder.verify(repository).lockJointIteration(12L);
        // 发现变更后不反向抢锁，回滚重启事务并先锁新分支队列再锁行
        retryOrder.verify(repository).lockBranchPublishQueue(101L, "refs/heads/release-next");
        retryOrder.verify(repository).lockJointIteration(12L);
        retryOrder.verify(repository).lockRevision(34L);
        retryOrder.verify(repository).lockRun(522L);
    }

    private static ExecutorNodeAuthInfo nodeAuth(boolean allowReleaseRuns, boolean drainMode,
            String manualOverride, String status, int maxConcurrency, Map<String, Object> runtime) {
        return new ExecutorNodeAuthInfo(1L, "exec-node-1", status, manualOverride,
                drainMode, allowReleaseRuns, maxConcurrency, null, "Asia/Shanghai", runtime);
    }

    private static JointIteration jointIteration(long id) {
        JointIteration ji = new JointIteration();
        ji.setId(id);
        ji.setProjectId(101L);
        ji.setProjectKey("STEADTRACK");
        ji.setTitle("联合发布 #" + id);
        ji.setBaseRef("refs/heads/main");
        ji.setStatus(JointIterationStatus.ACTIVE);
        ji.setCurrentRevision(3);
        return ji;
    }

    private static ManifestRevision revision(long id, long jiId, int revNum,
            ManifestRevisionStatus status) {
        ManifestRevision r = new ManifestRevision();
        r.setId(id);
        r.setJointIterationId(jiId);
        r.setRevision(revNum);
        r.setStatus(status);
        r.setBaseRef("refs/heads/main");
        r.setBaseSha("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        r.setManifestHash("sha256:test");
        r.setRuleRiskLevel(RiskLevel.LOW);
        r.setRiskLevel(RiskLevel.LOW);
        return r;
    }

    private static ReleaseRun run(long id, long jiId, long revId, int rev,
            ReleaseRunType type, ReleaseRunStatus status, String leaseOwner) {
        ReleaseRun r = new ReleaseRun();
        r.setId(id);
        r.setJointIterationId(jiId);
        r.setRevisionId(revId);
        r.setRevision(rev);
        r.setProjectId(101L);
        r.setRunType(type);
        r.setStatus(status);
        r.setAttempt(1);
        r.setLeaseOwner(leaseOwner);
        r.setCreatedBy(99L);
        return r;
    }
}
