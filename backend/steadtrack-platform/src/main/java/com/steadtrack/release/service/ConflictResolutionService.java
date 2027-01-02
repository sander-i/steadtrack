// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.project.domain.Project;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.ConflictApprovalStatus;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseEventType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.ConflictResolution;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestMemberSnapshot;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.dto.JointIterationDtos.ApproveConflictResolutionRequest;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationDetailResponse;
import com.steadtrack.release.dto.JointIterationDtos.ResolveConflictsRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.MemberExecutionSpec;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecedingMemberRef;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ResolvePayload;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ResolveResult;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 联合迭代发布独立冲突解决与高风险复核审批服务。
 *
 * <p>核心职责：</p>
 * <ul>
 *   <li>严格隔离源分支与只读集成分支，仅在 {@code resolve/ji-<id>/<itemKey>/r<rev>} 处理冲突；</li>
 *   <li>计算并锁定依赖指纹 {@code resolved_against_hash = SHA256(base_sha || P_k)}；</li>
 *   <li>落库 {@code joint_iteration_conflict_resolution} 审计记录并强制计算不可降级风险等级；</li>
 *   <li>支持高风险冲突人工审批（{@link #approveResolution}）及回填 {@code effective_sha} 生成 {@code r+1}；</li>
 *   <li>在冻结门禁校验阶段强阻断未批准的 {@code HIGH} 风险冲突。</li>
 * </ul>
 */
@Service
public class ConflictResolutionService {

    private final JointIterationRepository repository;
    private final ProjectReleasePolicyService policyService;
    private final JointIterationService jointIterationService;
    private final ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider;

    public ConflictResolutionService(
            JointIterationRepository repository,
            ProjectReleasePolicyService policyService,
            JointIterationService jointIterationService,
            ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider) {
        this.repository = repository;
        this.policyService = policyService;
        this.jointIterationService = jointIterationService;
        this.gitLabGatewayProvider = gitLabGatewayProvider;
    }

    /**
     * 派发 AI 冲突解决作业（{@code RELEASE_RESOLVE}）或登记人工独立解决分支提交。
     *
     * <p>事务外前置解析人工解决分支头 SHA，短事务内完成锁校验与审计落库。</p>
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param request 冲突解决请求
     * @param principal 当前登录用户
     * @return 最新联合迭代集详情视图
     */
    public JointIterationDetailResponse resolveConflicts(String projectKey, long jointIterationId,
            ResolveConflictsRequest request, SteadTrackPrincipal principal) {
        Project project = jointIterationService.requireProject(projectKey);
        jointIterationService.requireActiveProject(project);
        if (request == null) {
            throw ManifestRevisionRules.badRequest("冲突解决请求体不能为空");
        }
        ProducerType mode = request.mode() == null ? ProducerType.AI : request.mode();
        if (mode == ProducerType.AI) {
            jointIterationService.requireManage(projectKey, principal);
        }

        // 若为人工模式且未传 resolvedCommitSha，则在开启事务与加行锁之前完成 GitLab 分支头探测
        String preResolvedSha = null;
        if (mode == ProducerType.HUMAN) {
            String explicitSha = ManifestRevisionRules.trimToNull(request.resolvedCommitSha());
            if (explicitSha == null) {
                JointIteration probeJi = jointIterationService.requireJointIterationInProject(
                        jointIterationId, project.getId());
                ManifestRevision probeRev = repository.findRevision(
                                probeJi.getId(), probeJi.getCurrentRevision())
                        .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                                probeJi.getId(), probeJi.getCurrentRevision()));
                List<JointIterationMember> probeMembers =
                        repository.listMembersByRevision(probeRev.getId());
                JointIterationMember probeTarget =
                        selectTargetMember(probeMembers, request.memberWorkItemId());
                String probeBranch = ManifestRevisionRules.trimToNull(request.resolutionBranch());
                if (probeBranch == null) {
                    probeBranch = ManifestRevisionRules.resolutionBranch(
                            probeJi.getId(), probeTarget.getItemKey(), probeRev.getRevision());
                }
                assertSafeResolutionBranch(
                        probeBranch, probeTarget.getSourceBranch(), probeRev.getBaseRef());
                preResolvedSha = jointIterationService.resolveBranchHeadFromGateway(
                        project.getId(), probeBranch);
                if (preResolvedSha == null) {
                    throw ManifestRevisionRules.badRequest(
                            "resolvedCommitSha 不能为空且未能从 GitLab 解析解决分支 "
                                    + probeBranch + " 的最新提交");
                }
            }
        }
        final String resolvedHumanShaFromGateway = preResolvedSha;

        Integer targetRevNum = jointIterationService.runInTransaction(() -> {
            // 严格锁序：joint_iteration -> joint_iteration_revision -> joint_iteration_member
            JointIteration ji = jointIterationService.lockJointIterationInProject(
                    jointIterationId, project.getId());
            if (!ji.getStatus().allowsManifestMutation()) {
                throw ManifestRevisionRules.invalidState(
                        "当前状态 " + ji.getStatus() + " 不允许处理冲突");
            }
            ManifestRevision rev = repository.lockRevision(ji.getId(), ji.getCurrentRevision())
                    .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                            ji.getId(), ji.getCurrentRevision()));
            if (rev.getStatus() != ManifestRevisionStatus.CONFLICT
                    && rev.getStatus() != ManifestRevisionStatus.RESOLVING) {
                throw ManifestRevisionRules.invalidState(
                        "当前清单版本状态 " + rev.getStatus() + " 不处于待解决冲突阶段");
            }

            List<JointIterationMember> members = repository.lockMembersByRevision(rev.getId());
            JointIterationMember targetMember =
                    selectTargetMember(members, request.memberWorkItemId());
            if (mode == ProducerType.HUMAN) {
                var itemSnap = repository.findWorkItemSnapshot(targetMember.getWorkItemId())
                        .orElseThrow(() -> ManifestRevisionRules.memberNotFound("工作项不存在"));
                jointIterationService.requireContributorPermission(project, itemSnap, principal);
            }

            ProjectReleasePolicy policy = policyService.getEffectivePolicy(project.getId());
            List<JointIterationMember> preceding = members.stream()
                    .filter(m -> m.getMergeOrder() < targetMember.getMergeOrder())
                    .toList();
            List<ManifestMemberSnapshot> precedingSnapshots =
                    ManifestRevisionRules.toMemberSnapshots(preceding);
            String resolvedAgainstHash = ManifestRevisionRules.computeResolvedAgainstHash(
                    rev.getBaseSha(), targetMember.getSourceSha(), precedingSnapshots);
            List<Long> conflictWithIds = extractConflictWithIds(rev, targetMember, preceding);
            List<String> conflictFiles = targetMember.getConflictFiles() == null
                    ? List.of() : List.copyOf(targetMember.getConflictFiles());

            String canonicalBranch = ManifestRevisionRules.resolutionBranch(
                    ji.getId(), targetMember.getItemKey(), rev.getRevision());

            if (mode == ProducerType.AI) {
                return dispatchAiResolve(ji, rev, members, targetMember, preceding,
                        conflictWithIds, conflictFiles, resolvedAgainstHash, canonicalBranch,
                        policy, principal);
            }
            return registerHumanResolve(ji, rev, members, targetMember, conflictWithIds,
                    conflictFiles, resolvedAgainstHash, canonicalBranch, policy, request,
                    resolvedHumanShaFromGateway, principal);
        });

        return jointIterationService.buildDetail(jointIterationId, targetRevNum, principal);
    }

    /**
     * 消费执行器返回的 {@code RELEASE_RESOLVE} 结构化解决结果，
     * 更新冲突审计记录并在测试通过后回填 {@code effective_sha} 生成 {@code r+1}。
     *
     * @param revisionId 触发解决的清单版本 ID
     * @param resolutionKey 冲突解决业务键
     * @param result 执行器返回结果
     * @param actorId 操作人用户 ID（系统回调可空）
     * @return 更新后的冲突解决审计记录
     */
    @Transactional
    public ConflictResolution applyResolveResult(long revisionId, String resolutionKey,
            ResolveResult result, Long actorId) {
        if (result == null) {
            throw ManifestRevisionRules.badRequest("冲突解决结果不能为空");
        }
        ManifestRevision probeRev = repository.findRevisionById(revisionId)
                .orElseThrow(() -> new IllegalStateException("清单版本不存在: " + revisionId));

        // 严格锁序：joint_iteration -> joint_iteration_revision -> joint_iteration_member -> conflict_resolution
        JointIteration ji = repository.lockJointIteration(probeRev.getJointIterationId())
                .orElseThrow(() -> ManifestRevisionRules.notFound(probeRev.getJointIterationId()));
        ManifestRevision rev = repository.lockRevisionById(revisionId)
                .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                        ji.getId(), probeRev.getRevision()));
        List<JointIterationMember> members = repository.lockMembersByRevision(rev.getId());
        ConflictResolution crProbe = repository.findConflictResolutionByKey(resolutionKey)
                .orElseThrow(() -> ManifestRevisionRules.memberNotFound(
                        "冲突解决记录不存在: " + resolutionKey));
        ConflictResolution cr = repository.lockConflictResolutionById(crProbe.getId())
                .orElse(crProbe);

        if (rev.getStatus().isTerminal() || ji.getStatus().isTerminal()
                || cr.getApprovalStatus() == ConflictApprovalStatus.INVALIDATED) {
            return cr;
        }

        JointIterationMember targetMember = members.stream()
                .filter(m -> m.getWorkItemId() == cr.getMemberWorkItemId())
                .findFirst()
                .orElseThrow(() -> ManifestRevisionRules.memberNotFound(
                        "冲突成员不存在: " + cr.getMemberWorkItemId()));

        List<JointIterationMember> preceding = members.stream()
                .filter(m -> m.getMergeOrder() < targetMember.getMergeOrder())
                .toList();
        String currentExpectedHash = ManifestRevisionRules.computeResolvedAgainstHash(
                rev.getBaseSha(), targetMember.getSourceSha(),
                ManifestRevisionRules.toMemberSnapshots(preceding));
        boolean sourceChanged = cr.getSourceSha() == null
                || !cr.getSourceSha().equalsIgnoreCase(targetMember.getSourceSha());
        if (sourceChanged
                || !currentExpectedHash.equals(cr.getResolvedAgainstHash())
                || (result.resolvedAgainstHash() != null
                        && !cr.getResolvedAgainstHash().equals(result.resolvedAgainstHash()))) {
            cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
            repository.updateConflictResolution(cr);
            targetMember.setEffectiveSha(targetMember.getSourceSha());
            targetMember.setResolutionId(null);
            targetMember.setResolutionBranch(null);
            targetMember.setResolvedAgainstHash(null);
            targetMember.setMemberStatus(MemberStatus.INVALIDATED);
            repository.updateMember(targetMember);
            return cr;
        }

        ProjectReleasePolicy policy = policyService.getEffectivePolicy(ji.getProjectId());
        RiskLevel ruleRisk = ManifestRevisionRules.evaluateConflictResolutionRuleRisk(
                cr.getConflictFiles(),
                result.modifiedFiles(),
                cr.getConflictWithItemIds(),
                policy.getHighRiskPathPatterns(),
                policy.getMediumRiskPathPatterns());
        RiskLevel finalRisk = ManifestRevisionRules.computeFinalRiskLevel(
                ruleRisk, result.suggestedRiskLevel());

        cr.setRuleRiskLevel(ruleRisk);
        cr.setAiSuggestedRiskLevel(result.suggestedRiskLevel());
        cr.setFinalRiskLevel(finalRisk);
        cr.setDecisionSummary(ManifestRevisionRules.trimToNull(result.decisionSummary()));
        if (result.impactAnalysis() != null) {
            cr.setImpactAnalysis(new LinkedHashMap<>(result.impactAnalysis()));
        }
        cr.setTestResults(buildTestResultsMap(result));

        if (!result.resolved() || !result.allTestsPassed()) {
            cr.setApprovalStatus(ConflictApprovalStatus.REJECTED);
            ConflictResolution savedFailed = repository.updateConflictResolution(cr);
            targetMember.setMemberStatus(MemberStatus.CONFLICT);
            repository.updateMember(targetMember);
            rev.setStatus(ManifestRevisionStatus.CONFLICT);
            rev.setFailureReason("AI 冲突解决或双方验收测试未通过");
            repository.updateRevision(rev);

            jointIterationService.appendEvent(ji.getId(), rev.getId(), rev.getRevision(),
                    ji.getProjectId(), ReleaseEventType.CONFLICT_DETECTED, actorId,
                    "成员 " + targetMember.getItemKey() + " 冲突解决未通过测试，需重试或人工介入",
                    JointIterationService.mapOf("resolutionKey", cr.getResolutionKey()));
            return savedFailed;
        }

        String resolvedSha = ManifestRevisionRules.requireValidSha(
                result.resolvedCommitSha(), "resolvedCommitSha");
        cr.setResolvedCommitSha(resolvedSha);
        cr.setApprovalStatus(finalRisk == RiskLevel.HIGH
                ? ConflictApprovalStatus.PENDING
                : ConflictApprovalStatus.NOT_REQUIRED);
        ConflictResolution savedCr = repository.updateConflictResolution(cr);

        applyResolutionToMemberAndBumpRevision(ji, rev, members, targetMember, savedCr, actorId);
        return repository.findConflictResolutionById(savedCr.getId()).orElse(savedCr);
    }

    /**
     * 审批（批准或驳回）高风险冲突解决记录。
     *
     * <p>若批准时 {@code resolvedCommitSha} 尚未回填到新清单版本，则立即回填 {@code effective_sha}
     * 并生成 {@code r+1}；若已回填到当前版本，则解锁冻结门禁。</p>
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param resolutionId 冲突解决记录 ID
     * @param request 审批请求
     * @param principal 当前登录用户
     * @return 最新联合迭代集详情视图
     */
    @Transactional
    public JointIterationDetailResponse approveResolution(String projectKey, long jointIterationId,
            long resolutionId, ApproveConflictResolutionRequest request, SteadTrackPrincipal principal) {
        Project project = jointIterationService.requireManage(projectKey, principal);
        jointIterationService.requireActiveProject(project);
        if (request == null || request.approved() == null) {
            throw ManifestRevisionRules.badRequest("approved 参数不能为空");
        }

        // 严格锁序：joint_iteration -> joint_iteration_revision -> joint_iteration_member -> conflict_resolution
        JointIteration ji = jointIterationService.lockJointIterationInProject(
                jointIterationId, project.getId());
        if (ji.getStatus() == JointIterationStatus.FROZEN
                || ji.getStatus() == JointIterationStatus.QUEUED
                || ji.getStatus() == JointIterationStatus.PUBLISHING) {
            throw ManifestRevisionRules.invalidState(
                    "当前联合迭代集处于 " + ji.getStatus()
                            + " 状态，请先解冻退出发布队列后再审批或驳回冲突解决记录");
        }
        if (ji.getStatus().isTerminal()) {
            throw ManifestRevisionRules.invalidState(
                    "当前状态 " + ji.getStatus() + " 已终结，不允许审批冲突解决记录");
        }
        ManifestRevision currentRev = repository.lockRevision(ji.getId(), ji.getCurrentRevision())
                .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                        ji.getId(), ji.getCurrentRevision()));
        if (currentRev.getStatus() == ManifestRevisionStatus.FROZEN
                || currentRev.getStatus().isTerminal()) {
            throw ManifestRevisionRules.invalidState(
                    "当前清单版本状态为 " + currentRev.getStatus()
                            + "，请先解冻退出发布队列后再审批冲突解决记录");
        }
        List<JointIterationMember> currentMembers =
                repository.lockMembersByRevision(currentRev.getId());

        ConflictResolution cr = repository.lockConflictResolutionById(resolutionId)
                .orElseThrow(() -> ManifestRevisionRules.memberNotFound(
                        "冲突解决记录不存在: " + resolutionId));
        if (cr.getJointIterationId() != ji.getId()) {
            throw ManifestRevisionRules.memberNotFound("冲突解决记录不属于该联合迭代集");
        }
        if (cr.getApprovalStatus() == ConflictApprovalStatus.INVALIDATED) {
            throw ManifestRevisionRules.conflictUnresolved(
                    "该冲突解决记录已失效，请重新解决冲突",
                    JointIterationService.mapOf("resolutionId", resolutionId));
        }

        String note = ManifestRevisionRules.trimToNull(request.note());
        JointIterationMember currentMember = currentMembers.stream()
                .filter(m -> m.getWorkItemId() == cr.getMemberWorkItemId())
                .findFirst()
                .orElse(null);

        if (Boolean.TRUE.equals(request.approved())) {
            String resolvedSha = ManifestRevisionRules.trimToNull(cr.getResolvedCommitSha());
            if (resolvedSha == null) {
                throw ManifestRevisionRules.conflictUnresolved(
                        "冲突解决尚未提交有效解决 SHA，无法批准",
                        JointIterationService.mapOf("resolutionId", resolutionId));
            }
            if (currentMember == null) {
                cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
                repository.updateConflictResolution(cr);
                throw ManifestRevisionRules.conflictUnresolved(
                        "对应成员已不在当前清单版本中，旧冲突解决记录已作废",
                        JointIterationService.mapOf("resolutionId", resolutionId));
            }
            boolean belongsToCurrentOrRetained = cr.getRevisionId() == currentRev.getId()
                    || Long.valueOf(cr.getId()).equals(currentMember.getResolutionId());
            if (!belongsToCurrentOrRetained) {
                cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
                repository.updateConflictResolution(cr);
                throw ManifestRevisionRules.conflictUnresolved(
                        "该冲突解决记录属于已取代的旧清单版本且未被当前版本继承，禁止跨版本审批",
                        JointIterationService.mapOf("resolutionId", resolutionId,
                                "resolutionRevisionId", cr.getRevisionId(),
                                "currentRevisionId", currentRev.getId()));
            }
            if (cr.getSourceSha() == null
                    || !cr.getSourceSha().equalsIgnoreCase(currentMember.getSourceSha())) {
                cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
                repository.updateConflictResolution(cr);
                throw ManifestRevisionRules.conflictUnresolved(
                        "成员 " + currentMember.getItemKey()
                                + " 已通过 SYNC_SOURCE 更新源提交，旧冲突解决记录已失效",
                        JointIterationService.mapOf("resolutionId", resolutionId,
                                "resolutionSourceSha", cr.getSourceSha(),
                                "currentSourceSha", currentMember.getSourceSha()));
            }
            List<JointIterationMember> preceding = currentMembers.stream()
                    .filter(m -> m.getMergeOrder() < currentMember.getMergeOrder())
                    .toList();
            String expectedHash = ManifestRevisionRules.computeResolvedAgainstHash(
                    currentRev.getBaseSha(),
                    currentMember.getSourceSha(),
                    ManifestRevisionRules.toMemberSnapshots(preceding));
            if (!expectedHash.equals(cr.getResolvedAgainstHash())) {
                cr.setApprovalStatus(ConflictApprovalStatus.INVALIDATED);
                repository.updateConflictResolution(cr);
                throw ManifestRevisionRules.conflictUnresolved(
                        "前序成员、源提交或基线已变更，当前解决记录依赖指纹已失效",
                        JointIterationService.mapOf("resolutionId", resolutionId));
            }

            cr.setApprovalStatus(ConflictApprovalStatus.APPROVED);
            cr.setApprovedBy(principal.userId());
            cr.setApprovedAt(OffsetDateTime.now());
            cr.setApprovalNote(note);
            ConflictResolution savedCr = repository.updateConflictResolution(cr);

            jointIterationService.appendEvent(ji.getId(), currentRev.getId(),
                    currentRev.getRevision(), ji.getProjectId(),
                    ReleaseEventType.RESOLUTION_APPROVED, principal.userId(),
                    "已批准高风险冲突解决记录 " + savedCr.getResolutionKey(),
                    JointIterationService.mapOf("resolutionId", savedCr.getId(),
                            "resolutionKey", savedCr.getResolutionKey(), "note", note));

            // 若当前版本尚未回填该解决提交（仍停留在冲突解决阶段），则立即回填并生成 r+1
            if (currentMember != null
                    && (!resolvedSha.equalsIgnoreCase(currentMember.getEffectiveSha())
                            || currentMember.getResolutionId() == null)) {
                ManifestRevision nextRev = applyResolutionToMemberAndBumpRevision(
                        ji, currentRev, currentMembers, currentMember, savedCr,
                        principal.userId());
                return jointIterationService.buildDetail(ji.getId(), nextRev.getRevision(),
                        principal);
            }
            return jointIterationService.buildDetail(ji.getId(), currentRev.getRevision(),
                    principal);
        }

        // 驳回高风险冲突解决：若当前版本已引用该记录，强制重置回 source_sha 并退回冲突处理
        cr.setApprovalStatus(ConflictApprovalStatus.REJECTED);
        cr.setApprovedBy(principal.userId());
        cr.setApprovedAt(OffsetDateTime.now());
        cr.setApprovalNote(note);
        repository.updateConflictResolution(cr);

        if (currentMember != null && Long.valueOf(cr.getId()).equals(currentMember.getResolutionId())) {
            List<JointIterationMember> updatedMembers = new ArrayList<>(currentMembers.size());
            for (JointIterationMember m : currentMembers) {
                if (m.getId() == currentMember.getId()) {
                    m.setEffectiveSha(m.getSourceSha());
                    m.setResolutionId(null);
                    m.setResolutionKey(null);
                    m.setResolutionBranch(null);
                    m.setResolvedAgainstHash(null);
                    m.setMemberStatus(MemberStatus.CONFLICT);
                }
                updatedMembers.add(m);
            }
            if (currentRev.getStatus() == ManifestRevisionStatus.CONFLICT
                    || currentRev.getStatus() == ManifestRevisionStatus.RESOLVING) {
                repository.updateMember(currentMember);
                currentRev.setStatus(ManifestRevisionStatus.CONFLICT);
                currentRev.setFailureReason("高风险冲突解决被驳回：" + (note == null ? "" : note));
                repository.updateRevision(currentRev);
                jointIterationService.appendEvent(ji.getId(), currentRev.getId(),
                        currentRev.getRevision(), ji.getProjectId(),
                        ReleaseEventType.CONFLICT_DETECTED, principal.userId(),
                        "已驳回高风险冲突解决记录 " + cr.getResolutionKey(),
                        JointIterationService.mapOf("resolutionId", cr.getId(), "note", note));
                return jointIterationService.buildDetail(ji.getId(), currentRev.getRevision(),
                        principal);
            }
            ManifestRevision nextRev = jointIterationService.bumpRevision(
                    ji.getId(), currentRev.getBaseSha(), updatedMembers, false,
                    ReleaseEventType.CONFLICT_DETECTED,
                    "驳回高风险冲突解决 " + cr.getResolutionKey() + "，重置成员并生成新清单版本",
                    JointIterationService.mapOf("resolutionId", cr.getId(), "note", note),
                    principal.userId(), true);
            return jointIterationService.buildDetail(ji.getId(), nextRev.getRevision(), principal);
        }

        jointIterationService.appendEvent(ji.getId(), currentRev.getId(), currentRev.getRevision(),
                ji.getProjectId(), ReleaseEventType.CONFLICT_DETECTED, principal.userId(),
                "已驳回冲突解决记录 " + cr.getResolutionKey(),
                JointIterationService.mapOf("resolutionId", cr.getId(), "note", note));
        return jointIterationService.buildDetail(ji.getId(), currentRev.getRevision(), principal);
    }

    /**
     * 冻结门禁校验：验证无未解决/失效冲突且所有 {@code HIGH} 风险冲突解决记录均已人工批准。
     *
     * @param revisionId 待冻结清单版本 ID
     */
    public void validateFreezable(long revisionId) {
        ManifestRevision rev = repository.findRevisionById(revisionId)
                .orElseThrow(() -> new IllegalStateException("清单版本不存在: " + revisionId));
        if (rev.getStatus() != ManifestRevisionStatus.READY) {
            throw ManifestRevisionRules.invalidState(
                    "仅 READY 状态的清单版本允许冻结，当前状态为 " + rev.getStatus());
        }
        List<JointIterationMember> members = repository.listMembersByRevision(rev.getId());
        for (JointIterationMember m : members) {
            if (m.getMemberStatus() == MemberStatus.CONFLICT
                    || m.getMemberStatus() == MemberStatus.RESOLVING
                    || m.getMemberStatus() == MemberStatus.INVALIDATED
                    || m.getMemberStatus() == MemberStatus.SOURCE_UPDATED) {
                throw ManifestRevisionRules.conflictUnresolved(
                        "成员 " + m.getItemKey() + " 状态为 " + m.getMemberStatus() + "，不可冻结",
                        JointIterationService.mapOf("workItemId", m.getWorkItemId(),
                                "itemKey", m.getItemKey(), "memberStatus", m.getMemberStatus().name()));
            }
        }
        List<ConflictResolution> resolutions =
                repository.listConflictResolutionsForRevision(rev.getId());
        for (ConflictResolution cr : resolutions) {
            if (cr.getApprovalStatus() == ConflictApprovalStatus.INVALIDATED) {
                continue;
            }
            if (cr.getFinalRiskLevel() == RiskLevel.HIGH
                    && cr.getApprovalStatus() != ConflictApprovalStatus.APPROVED) {
                throw ManifestRevisionRules.highRiskApprovalRequired(
                        "存在未批准的高风险冲突解决记录 " + cr.getResolutionKey() + "，禁止冻结",
                        JointIterationService.mapOf("resolutionId", cr.getId(),
                                "resolutionKey", cr.getResolutionKey(),
                                "memberItemKey", cr.getMemberItemKey(),
                                "approvalStatus", cr.getApprovalStatus().name()));
            }
        }
    }

    private Integer dispatchAiResolve(
            JointIteration ji,
            ManifestRevision rev,
            List<JointIterationMember> members,
            JointIterationMember targetMember,
            List<JointIterationMember> preceding,
            List<Long> conflictWithIds,
            List<String> conflictFiles,
            String resolvedAgainstHash,
            String canonicalBranch,
            ProjectReleasePolicy policy,
            SteadTrackPrincipal principal) {
        Long actorId = principal == null ? null : principal.userId();

        if (!policy.isAiAutoResolveEnabled()) {
            throw ManifestRevisionRules.invalidState(
                    "项目发布策略已禁用 AI 自动解决冲突，请登记人工解决分支");
        }
        int existingAttempts = repository.countActiveResolutionAttempts(
                ji.getId(), targetMember.getWorkItemId());
        if (existingAttempts >= policy.getMaxResolveAttempts()) {
            throw ManifestRevisionRules.invalidState(
                    "成员 " + targetMember.getItemKey() + " 冲突解决尝试已达上限 "
                            + policy.getMaxResolveAttempts() + "，请人工解决或剔除该成员");
        }

        int seqSuffix = repository.countResolutionsForMemberInRevision(
                ji.getId(), rev.getRevision(), targetMember.getWorkItemId()) + 1;
        String resolutionKey = ManifestRevisionRules.resolutionKey(
                ji.getId(), rev.getRevision(), targetMember.getWorkItemId(), seqSuffix);

        RiskLevel ruleRisk = ManifestRevisionRules.evaluateConflictResolutionRuleRisk(
                conflictFiles, List.of(), conflictWithIds,
                policy.getHighRiskPathPatterns(), policy.getMediumRiskPathPatterns());

        ConflictResolution cr = new ConflictResolution();
        cr.setResolutionKey(resolutionKey);
        cr.setJointIterationId(ji.getId());
        cr.setRevisionId(rev.getId());
        cr.setRevision(rev.getRevision());
        cr.setMemberId(targetMember.getId());
        cr.setMemberWorkItemId(targetMember.getWorkItemId());
        cr.setConflictWithItemIds(new ArrayList<>(conflictWithIds));
        cr.setResolutionBranch(canonicalBranch);
        cr.setBaseSha(rev.getBaseSha());
        cr.setSourceSha(targetMember.getSourceSha());
        cr.setResolvedAgainstHash(resolvedAgainstHash);
        cr.setConflictFiles(new ArrayList<>(conflictFiles));
        cr.setResolverType(ProducerType.AI);
        cr.setRuleRiskLevel(ruleRisk);
        cr.setFinalRiskLevel(ruleRisk);
        cr.setApprovalStatus(ConflictApprovalStatus.PENDING);
        ConflictResolution savedCr = repository.insertConflictResolution(cr);

        targetMember.setMemberStatus(MemberStatus.RESOLVING);
        targetMember.setResolutionId(savedCr.getId());
        targetMember.setResolutionBranch(canonicalBranch);
        repository.updateMember(targetMember);

        rev.setStatus(ManifestRevisionStatus.RESOLVING);
        repository.updateRevision(rev);

        List<PrecedingMemberRef> precedingRefs = buildPrecedingRefs(preceding);
        MemberExecutionSpec targetSpec = jointIterationService.toExecutionSpecs(List.of(targetMember))
                .get(0);
        RepoContext repoContext = repository.resolveRepoContext(ji.getProjectId());
        List<String> payloadConflictFiles = conflictFiles.isEmpty()
                ? List.of("*") : conflictFiles;
        ResolvePayload payload = new ResolvePayload(
                repoContext,
                resolutionKey,
                canonicalBranch,
                rev.getBaseRef(),
                rev.getBaseSha(),
                resolvedAgainstHash,
                targetSpec,
                precedingRefs,
                payloadConflictFiles,
                policy.getHighRiskPathPatterns());

        ReleaseRun run = new ReleaseRun();
        run.setJointIterationId(ji.getId());
        run.setRevisionId(rev.getId());
        run.setRevision(rev.getRevision());
        run.setProjectId(ji.getProjectId());
        run.setRunType(ReleaseRunType.RELEASE_RESOLVE);
        run.setStatus(ReleaseRunStatus.QUEUED);
        run.setAttempt(1);
        run.setPayload(toResolvePayloadMap(payload));
        run.setIdempotencyKey("resolve:" + resolutionKey);
        run.setCreatedBy(actorId);
        ReleaseRun savedRun = repository.insertRun(run);

        savedCr.setResolverRunRef("run:" + savedRun.getId());
        repository.updateConflictResolution(savedCr);

        jointIterationService.appendEvent(ji.getId(), rev.getId(), rev.getRevision(),
                ji.getProjectId(), ReleaseEventType.RESOLVE_DISPATCHED, actorId,
                "已派发 AI 在独立分支 " + canonicalBranch + " 解决 " + targetMember.getItemKey() + " 冲突",
                JointIterationService.mapOf("runId", savedRun.getId(),
                        "resolutionKey", resolutionKey,
                        "resolutionBranch", canonicalBranch,
                        "ruleRiskLevel", ruleRisk.name()));

        return rev.getRevision();
    }

    private Integer registerHumanResolve(
            JointIteration ji,
            ManifestRevision rev,
            List<JointIterationMember> members,
            JointIterationMember targetMember,
            List<Long> conflictWithIds,
            List<String> conflictFiles,
            String resolvedAgainstHash,
            String canonicalBranch,
            ProjectReleasePolicy policy,
            ResolveConflictsRequest request,
            String preResolvedShaFromGateway,
            SteadTrackPrincipal principal) {
        Long actorId = principal == null ? null : principal.userId();

        String branch = ManifestRevisionRules.trimToNull(request.resolutionBranch());
        if (branch == null) {
            branch = canonicalBranch;
        }
        assertSafeResolutionBranch(branch, targetMember.getSourceBranch(), rev.getBaseRef());

        String resolvedSha = ManifestRevisionRules.trimToNull(request.resolvedCommitSha());
        if (resolvedSha == null) {
            resolvedSha = preResolvedShaFromGateway;
        }
        if (resolvedSha == null) {
            throw ManifestRevisionRules.badRequest(
                    "resolvedCommitSha 不能为空且未能从 GitLab 解析解决分支 " + branch + " 的最新提交");
        }
        resolvedSha = ManifestRevisionRules.requireValidSha(resolvedSha, "resolvedCommitSha");

        RiskLevel ruleRisk = ManifestRevisionRules.evaluateConflictResolutionRuleRisk(
                conflictFiles, List.of(), conflictWithIds,
                policy.getHighRiskPathPatterns(), policy.getMediumRiskPathPatterns());
        RiskLevel finalRisk = ManifestRevisionRules.computeFinalRiskLevel(
                ruleRisk, request.suggestedRiskLevel());

        int seqSuffix = repository.countResolutionsForMemberInRevision(
                ji.getId(), rev.getRevision(), targetMember.getWorkItemId()) + 1;
        String resolutionKey = ManifestRevisionRules.resolutionKey(
                ji.getId(), rev.getRevision(), targetMember.getWorkItemId(), seqSuffix);

        ConflictResolution cr = new ConflictResolution();
        cr.setResolutionKey(resolutionKey);
        cr.setJointIterationId(ji.getId());
        cr.setRevisionId(rev.getId());
        cr.setRevision(rev.getRevision());
        cr.setMemberId(targetMember.getId());
        cr.setMemberWorkItemId(targetMember.getWorkItemId());
        cr.setConflictWithItemIds(new ArrayList<>(conflictWithIds));
        cr.setResolutionBranch(branch);
        cr.setBaseSha(rev.getBaseSha());
        cr.setSourceSha(targetMember.getSourceSha());
        cr.setResolvedCommitSha(resolvedSha);
        cr.setResolvedAgainstHash(resolvedAgainstHash);
        cr.setConflictFiles(new ArrayList<>(conflictFiles));
        cr.setResolverType(ProducerType.HUMAN);
        cr.setResolverRunRef("user:" + actorId);
        cr.setDecisionSummary(ManifestRevisionRules.trimToNull(request.decisionSummary()));
        cr.setImpactAnalysis(request.impactAnalysis() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(request.impactAnalysis()));
        cr.setTestResults(request.testResults() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(request.testResults()));
        cr.setRuleRiskLevel(ruleRisk);
        cr.setAiSuggestedRiskLevel(request.suggestedRiskLevel());
        cr.setFinalRiskLevel(finalRisk);
        cr.setApprovalStatus(finalRisk == RiskLevel.HIGH
                ? ConflictApprovalStatus.PENDING
                : ConflictApprovalStatus.NOT_REQUIRED);
        ConflictResolution savedCr = repository.insertConflictResolution(cr);

        ManifestRevision nextRev = applyResolutionToMemberAndBumpRevision(
                ji, rev, members, targetMember, savedCr, actorId);
        return nextRev.getRevision();
    }

    private ManifestRevision applyResolutionToMemberAndBumpRevision(
            JointIteration ji,
            ManifestRevision currentRev,
            List<JointIterationMember> currentMembers,
            JointIterationMember targetMember,
            ConflictResolution savedCr,
            Long actorId) {

        List<JointIterationMember> updatedMembers = new ArrayList<>(currentMembers.size());
        for (JointIterationMember m : currentMembers) {
            if (m.getWorkItemId() == targetMember.getWorkItemId()) {
                m.setEffectiveSha(savedCr.getResolvedCommitSha());
                m.setResolutionId(savedCr.getId());
                m.setResolutionKey(savedCr.getResolutionKey());
                m.setResolutionBranch(savedCr.getResolutionBranch());
                m.setResolvedAgainstHash(savedCr.getResolvedAgainstHash());
                m.setMemberStatus(MemberStatus.RESOLVED);
                m.setConflictFiles(List.of());
            }
            updatedMembers.add(m);
        }

        return jointIterationService.bumpRevision(
                ji.getId(),
                currentRev.getBaseSha(),
                updatedMembers,
                false,
                ReleaseEventType.CONFLICT_RESOLVED,
                "成员 " + targetMember.getItemKey() + " 冲突解决已回填提交 "
                        + ManifestRevisionRules.shortSha(savedCr.getResolvedCommitSha())
                        + " 并生成新清单版本",
                JointIterationService.mapOf(
                        "resolutionId", savedCr.getId(),
                        "resolutionKey", savedCr.getResolutionKey(),
                        "resolvedCommitSha", savedCr.getResolvedCommitSha(),
                        "finalRiskLevel", savedCr.getFinalRiskLevel().name(),
                        "approvalStatus", savedCr.getApprovalStatus().name()),
                actorId,
                true);
    }

    private JointIterationMember selectTargetMember(List<JointIterationMember> members,
            Long requestedWorkItemId) {
        if (requestedWorkItemId != null) {
            JointIterationMember matched = members.stream()
                    .filter(m -> m.getWorkItemId() == requestedWorkItemId)
                    .findFirst()
                    .orElseThrow(() -> ManifestRevisionRules.memberNotFound(
                            "工作项 " + requestedWorkItemId + " 不在当前清单版本中"));
            if (matched.getMemberStatus() != MemberStatus.CONFLICT
                    && matched.getMemberStatus() != MemberStatus.RESOLVING
                    && matched.getMemberStatus() != MemberStatus.INVALIDATED) {
                throw ManifestRevisionRules.invalidState(
                        "成员 " + matched.getItemKey() + " 当前状态为 "
                                + matched.getMemberStatus() + "，无需解决冲突");
            }
            return matched;
        }
        return members.stream()
                .filter(m -> m.getMemberStatus() == MemberStatus.CONFLICT)
                .findFirst()
                .orElseThrow(() -> ManifestRevisionRules.invalidState(
                        "当前清单版本不存在待解决冲突的成员"));
    }

    private List<Long> extractConflictWithIds(ManifestRevision rev,
            JointIterationMember targetMember, List<JointIterationMember> preceding) {
        Set<Long> ids = new LinkedHashSet<>();
        Map<String, Object> report = rev.getPrecheckReport();
        if (report != null) {
            Object rawConflicts = report.get("l1Conflicts");
            if (rawConflicts instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> map) {
                        Long wiId = toLong(map.get("workItemId"));
                        if (wiId != null && wiId == targetMember.getWorkItemId()) {
                            Object withObj = map.get("conflictWithWorkItemIds");
                            if (withObj instanceof List<?> withList) {
                                for (Object idObj : withList) {
                                    Long parsed = toLong(idObj);
                                    if (parsed != null) {
                                        ids.add(parsed);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (ids.isEmpty()) {
            for (JointIterationMember p : preceding) {
                ids.add(p.getWorkItemId());
            }
        }
        return List.copyOf(ids);
    }

    private List<PrecedingMemberRef> buildPrecedingRefs(List<JointIterationMember> preceding) {
        List<PrecedingMemberRef> refs = new ArrayList<>(preceding.size());
        for (JointIterationMember p : preceding) {
            var candidateOpt = repository.findCandidateByWorkItemId(p.getWorkItemId());
            refs.add(new PrecedingMemberRef(
                    p.getWorkItemId(),
                    p.getItemKey(),
                    p.getMergeOrder(),
                    p.getEffectiveSha(),
                    p.getChangedFiles() == null ? List.of() : List.copyOf(p.getChangedFiles()),
                    p.getAcceptanceTestCommands() == null
                            ? List.of() : List.copyOf(p.getAcceptanceTestCommands()),
                    candidateOpt.map(c -> c.getRequirementSpecRef()).orElse(null)));
        }
        return List.copyOf(refs);
    }

    private static void assertSafeResolutionBranch(String resolutionBranch, String sourceBranch,
            String baseRef) {
        String shortRes = ManifestRevisionRules.stripRefPrefix(resolutionBranch);
        String shortSource = ManifestRevisionRules.stripRefPrefix(sourceBranch);
        String shortBase = ManifestRevisionRules.stripRefPrefix(baseRef);
        if (shortRes == null
                || shortRes.equalsIgnoreCase(shortSource)
                || shortRes.equalsIgnoreCase(shortBase)
                || ManifestRevisionRules.isIntegrationBranch(shortRes)) {
            throw ManifestRevisionRules.branchProtected(
                    "冲突解决分支禁止指向源分支、目标基线或受保护集成分支：" + resolutionBranch);
        }
        if (!ManifestRevisionRules.isResolutionBranch(shortRes)) {
            throw ManifestRevisionRules.branchProtected(
                    "解决分支名称必须符合 resolve/ji-<id>/<itemKey>/r<rev> 规范：" + resolutionBranch);
        }
    }

    private static Map<String, Object> buildTestResultsMap(ResolveResult result) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("allTestsPassed", result.allTestsPassed());
        map.put("items", result.testResults() == null ? List.of() : result.testResults());
        return map;
    }

    private static Map<String, Object> toResolvePayloadMap(ResolvePayload payload) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("repo", payload.repo());
        map.put("resolutionKey", payload.resolutionKey());
        map.put("resolutionBranch", payload.resolutionBranch());
        map.put("baseRef", payload.baseRef());
        map.put("baseSha", payload.baseSha());
        map.put("resolvedAgainstHash", payload.resolvedAgainstHash());
        map.put("targetMember", payload.targetMember());
        map.put("precedingMembers", payload.precedingMembers());
        map.put("conflictFiles", payload.conflictFiles());
        map.put("highRiskPathPatterns", payload.highRiskPathPatterns());
        return map;
    }

    private static Long toLong(Object val) {
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
