// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.project.domain.Project;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseEventType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.ConflictResolution;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.dto.JointIterationDtos.JointIterationDetailResponse;
import com.steadtrack.release.dto.JointIterationDtos.PrecheckRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.BuildVerifyPayload;
import com.steadtrack.release.dto.ReleaseExecutorDtos.MigrationCollisionDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckConflictDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RepoContext;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.spi.ReleaseLifecycleListener.MemberStateEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 联合迭代发布 L1/L2 分层预检与确定性风险规则引擎服务。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>派发只读 {@code RELEASE_PRECHECK} 作业（链式内存 {@code git merge-tree}、迁移号冲突与路径分析）；</li>
 *   <li>消费预检结果，由确定性规则引擎计算不可降级的 {@code rule_risk_level} 与 {@code final_risk_level}；</li>
 *   <li>命中 L1 阻断时置 {@code CONFLICT}，无阻断时推进至 {@code BUILDING} 并派发 {@code RELEASE_BUILD_VERIFY}。</li>
 * </ul>
 */
@Service
public class ReleasePrecheckService {

    private final JointIterationRepository repository;
    private final ProjectReleasePolicyService policyService;
    private final JointIterationService jointIterationService;

    public ReleasePrecheckService(
            JointIterationRepository repository,
            ProjectReleasePolicyService policyService,
            JointIterationService jointIterationService) {
        this.repository = repository;
        this.policyService = policyService;
        this.jointIterationService = jointIterationService;
    }

    /**
     * 触发当前清单版本的 L1/L2 冲突与影响预检。
     *
     * @param projectKey 项目 Key
     * @param jointIterationId 联合迭代集 ID
     * @param request 预检请求（可空）
     * @param principal 当前登录用户
     * @return 最新联合迭代集详情视图
     */
    @Transactional
    public JointIterationDetailResponse triggerPrecheck(String projectKey, long jointIterationId,
            PrecheckRequest request, SteadTrackPrincipal principal) {
        Project project = jointIterationService.requireManage(projectKey, principal);
        jointIterationService.requireActiveProject(project);

        // 严格锁序：joint_iteration -> joint_iteration_revision -> joint_iteration_member
        JointIteration ji = jointIterationService.lockJointIterationInProject(
                jointIterationId, project.getId());
        if (!ji.getStatus().allowsManifestMutation()
                || ji.getStatus() == JointIterationStatus.FROZEN
                || ji.getStatus() == JointIterationStatus.QUEUED) {
            throw ManifestRevisionRules.invalidState(
                    "当前状态 " + ji.getStatus() + " 不允许发起预检");
        }
        if (request != null && request.revision() != null
                && request.revision() != ji.getCurrentRevision()) {
            throw ManifestRevisionRules.invalidState(
                    "仅允许对当前最新版本 r" + ji.getCurrentRevision() + " 发起预检");
        }

        ManifestRevision rev = repository.lockRevision(ji.getId(), ji.getCurrentRevision())
                .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                        ji.getId(), ji.getCurrentRevision()));
        List<JointIterationMember> members = repository.lockMembersByRevision(rev.getId());

        if (rev.getStatus().isTerminal()
                || rev.getStatus() == ManifestRevisionStatus.BUILDING
                || rev.getStatus() == ManifestRevisionStatus.VALIDATING
                || rev.getStatus() == ManifestRevisionStatus.FROZEN) {
            throw ManifestRevisionRules.invalidState(
                    "清单版本 r" + rev.getRevision() + " 状态 " + rev.getStatus() + " 不允许重新预检");
        }

        boolean force = request != null && Boolean.TRUE.equals(request.force());
        Optional<ReleaseRun> activeRun = repository.findActiveRun(
                rev.getId(), ReleaseRunType.RELEASE_PRECHECK);
        if (activeRun.isPresent() && !force) {
            return jointIterationService.buildDetail(ji.getId(), rev.getRevision(), principal);
        }

        if (force && activeRun.isPresent()) {
            repository.cancelActiveRunsForJointIteration(ji.getId());
        }

        jointIterationService.dispatchPrecheckRun(ji, rev, members, principal.userId());
        return jointIterationService.buildDetail(ji.getId(), rev.getRevision(), principal);
    }

    /**
     * 处理执行器返回的 {@code RELEASE_PRECHECK} 结构化结果，推进版本状态与风险评估。
     *
     * @param revisionId 目标清单版本 ID
     * @param result 执行器预检结果
     * @param actorId 触发/执行关联用户 ID（系统回调可空）
     * @return 更新后的清单版本实体
     */
    @Transactional
    public ManifestRevision applyPrecheckResult(long revisionId, PrecheckResult result,
            Long actorId) {
        if (result == null) {
            throw ManifestRevisionRules.badRequest("预检结果不能为空");
        }
        ManifestRevision probe = repository.findRevisionById(revisionId)
                .orElseThrow(() -> new IllegalStateException("清单版本不存在: " + revisionId));

        // 严格锁序：joint_iteration -> joint_iteration_revision -> joint_iteration_member
        JointIteration ji = repository.lockJointIteration(probe.getJointIterationId())
                .orElseThrow(() -> ManifestRevisionRules.notFound(probe.getJointIterationId()));
        ManifestRevision rev = repository.lockRevisionById(revisionId)
                .orElseThrow(() -> ManifestRevisionRules.revisionNotFound(
                        ji.getId(), probe.getRevision()));
        List<JointIterationMember> members = repository.lockMembersByRevision(rev.getId());

        if (rev.getStatus().isTerminal() || ji.getStatus().isTerminal()) {
            return rev;
        }

        ProjectReleasePolicy policy = policyService.getEffectivePolicy(ji.getProjectId());
        List<Long> resolutionIds = members.stream()
                .map(JointIterationMember::getResolutionId)
                .filter(id -> id != null)
                .distinct()
                .toList();
        List<ConflictResolution> attachedResolutions =
                repository.findConflictResolutionsByIds(resolutionIds);
        boolean hasResolvedConflicts = !attachedResolutions.isEmpty();
        int maxHistoricalConflictTasks = attachedResolutions.stream()
                .mapToInt(r -> 1 + (r.getConflictWithItemIds() == null
                        ? 0 : r.getConflictWithItemIds().size()))
                .max()
                .orElse(0);

        RiskLevel ruleRisk = ManifestRevisionRules.evaluateRuleRiskLevel(
                members,
                result,
                policy.getHighRiskPathPatterns(),
                policy.getMediumRiskPathPatterns(),
                hasResolvedConflicts,
                maxHistoricalConflictTasks);

        RiskLevel resolutionMaxRisk = attachedResolutions.stream()
                .map(ConflictResolution::getFinalRiskLevel)
                .reduce(RiskLevel.LOW, RiskLevel::max);
        RiskLevel combinedSuggested = RiskLevel.max(result.suggestedRiskLevel(), resolutionMaxRisk);
        RiskLevel finalRisk = ManifestRevisionRules.computeFinalRiskLevel(ruleRisk, combinedSuggested);
        boolean requiresApproval = ManifestRevisionRules.requiresHumanApproval(
                finalRisk, policy.isRequireApprovalForLowRisk());

        rev.setRuleRiskLevel(ruleRisk);
        rev.setSuggestedRiskLevel(result.suggestedRiskLevel());
        rev.setRiskLevel(finalRisk);
        rev.setRequiresHumanApproval(requiresApproval);
        rev.setPrecheckReport(buildPrecheckReportMap(result, ruleRisk, finalRisk));

        boolean l1Blocked = ManifestRevisionRules.hasL1BlockingFailure(result);
        if (l1Blocked) {
            handleL1Conflict(ji, rev, members, result, actorId);
        } else {
            handlePrecheckPassed(ji, rev, members, result, actorId);
        }
        return repository.findRevisionById(rev.getId()).orElse(rev);
    }

    private void handleL1Conflict(JointIteration ji, ManifestRevision rev,
            List<JointIterationMember> members, PrecheckResult result, Long actorId) {
        Map<Long, Set<String>> conflictFilesByItemId = new LinkedHashMap<>();
        if (result.l1Conflicts() != null) {
            for (PrecheckConflictDetail detail : result.l1Conflicts()) {
                Set<String> files = conflictFilesByItemId.computeIfAbsent(
                        detail.workItemId(), k -> new LinkedHashSet<>());
                if (detail.conflictFiles() != null) {
                    files.addAll(ManifestRevisionRules.normalizePaths(detail.conflictFiles()));
                }
            }
        }
        if (result.migrationCollisions() != null) {
            for (MigrationCollisionDetail collision : result.migrationCollisions()) {
                if (collision.workItemIds() == null) {
                    continue;
                }
                List<String> files = ManifestRevisionRules.normalizePaths(collision.files());
                for (Long itemId : collision.workItemIds()) {
                    conflictFilesByItemId.computeIfAbsent(itemId, k -> new LinkedHashSet<>())
                            .addAll(files);
                }
            }
        }
        List<String> unmergeableFiles = ManifestRevisionRules.normalizePaths(
                result.unmergeableBinaryOrLockFiles());
        if (!unmergeableFiles.isEmpty() && conflictFilesByItemId.isEmpty() && !members.isEmpty()) {
            // 若执行器仅上报了二进制/锁文件清单未绑定具体成员，则按变更文件匹配或定位至受影响末尾成员
            boolean matchedAny = false;
            for (JointIterationMember m : members) {
                List<String> mFiles = ManifestRevisionRules.normalizePaths(m.getChangedFiles());
                List<String> overlap = unmergeableFiles.stream().filter(mFiles::contains).toList();
                if (!overlap.isEmpty()) {
                    conflictFilesByItemId.computeIfAbsent(m.getWorkItemId(), k -> new LinkedHashSet<>())
                            .addAll(overlap);
                    matchedAny = true;
                }
            }
            if (!matchedAny) {
                JointIterationMember tail = members.get(members.size() - 1);
                conflictFilesByItemId.computeIfAbsent(tail.getWorkItemId(), k -> new LinkedHashSet<>())
                        .addAll(unmergeableFiles);
            }
        }

        List<JointIterationMember> conflictedMembers = new ArrayList<>();
        for (JointIterationMember m : members) {
            Set<String> cFiles = conflictFilesByItemId.get(m.getWorkItemId());
            if (cFiles != null) {
                m.setMemberStatus(MemberStatus.CONFLICT);
                m.setConflictFiles(new ArrayList<>(cFiles));
                conflictedMembers.add(m);
            } else {
                if (m.getMemberStatus() != MemberStatus.RESOLVED) {
                    m.setMemberStatus(MemberStatus.PRECHECK_OK);
                }
                m.setConflictFiles(List.of());
            }
            repository.updateMember(m);
        }

        rev.setStatus(ManifestRevisionStatus.CONFLICT);
        rev.setFailureReason(ManifestRevisionRules.trimToNull(result.summary()));
        repository.updateRevision(rev);

        jointIterationService.appendEvent(ji.getId(), rev.getId(), rev.getRevision(),
                ji.getProjectId(), ReleaseEventType.CONFLICT_DETECTED, actorId,
                "清单版本 r" + rev.getRevision() + " L1 预检命中阻断性冲突（"
                        + conflictedMembers.size() + " 个成员受影响）",
                JointIterationService.mapOf(
                        "conflictedCount", conflictedMembers.size(),
                        "ruleRiskLevel", rev.getRuleRiskLevel().name(),
                        "finalRiskLevel", rev.getRiskLevel().name(),
                        "summary", result.summary()));

        for (JointIterationMember cm : conflictedMembers) {
            jointIterationService.notifyListeners(l -> l.onMemberConflictOrUpdated(
                    new MemberStateEvent(
                            ji.getId(), ji.getJointIterationKey(), ji.getProjectId(),
                            rev.getRevision(), cm.getWorkItemId(), cm.getItemKey(),
                            MemberStatus.CONFLICT, cm.getConflictFiles(), null,
                            "L1 预检命中阻断冲突，需在独立解决分支处理")));
        }
    }

    private void handlePrecheckPassed(JointIteration ji, ManifestRevision rev,
            List<JointIterationMember> members, PrecheckResult result, Long actorId) {
        for (JointIterationMember m : members) {
            if (m.getMemberStatus() != MemberStatus.RESOLVED) {
                m.setMemberStatus(MemberStatus.PRECHECK_OK);
            }
            m.setConflictFiles(List.of());
            repository.updateMember(m);
        }

        String integrationBranch = rev.canonicalIntegrationBranch();
        rev.setStatus(ManifestRevisionStatus.BUILDING);
        rev.setIntegrationBranch(integrationBranch);
        rev.setFailureReason(null);
        repository.updateRevision(rev);

        RepoContext repoContext = repository.resolveRepoContext(ji.getProjectId());
        String shortBase = ManifestRevisionRules.stripRefPrefix(rev.getBaseRef());
        String mrTitle = String.format("[%s r%d] %s (%s)",
                ji.getJointIterationKey(), rev.getRevision(), ji.getTitle(), shortBase);
        String mrDescription = buildMrDescription(ji, rev, members);
        List<String> impactedTests = result.impactedTestTargets() == null
                ? List.of() : List.copyOf(result.impactedTestTargets());

        BuildVerifyPayload buildPayload = new BuildVerifyPayload(
                repoContext,
                rev.getBaseRef(),
                rev.getBaseSha(),
                rev.getManifestHash(),
                integrationBranch,
                true,
                mrTitle,
                mrDescription,
                jointIterationService.toExecutionSpecs(members),
                impactedTests,
                "rc-ji" + ji.getId() + "-r" + rev.getRevision());

        ReleaseRun buildRun = new ReleaseRun();
        buildRun.setJointIterationId(ji.getId());
        buildRun.setRevisionId(rev.getId());
        buildRun.setRevision(rev.getRevision());
        buildRun.setProjectId(ji.getProjectId());
        buildRun.setRunType(ReleaseRunType.RELEASE_BUILD_VERIFY);
        buildRun.setStatus(ReleaseRunStatus.QUEUED);
        buildRun.setAttempt(1);
        buildRun.setPayload(toBuildPayloadMap(buildPayload));
        buildRun.setCreatedBy(actorId);
        ReleaseRun insertedRun = repository.insertRun(buildRun);

        jointIterationService.appendEvent(ji.getId(), rev.getId(), rev.getRevision(),
                ji.getProjectId(), ReleaseEventType.PRECHECK_PASSED, actorId,
                "清单版本 r" + rev.getRevision() + " L1/L2 预检通过（风险等级："
                        + rev.getRiskLevel().label() + "）",
                JointIterationService.mapOf(
                        "simulatedTreeSha", result.simulatedTreeSha(),
                        "ruleRiskLevel", rev.getRuleRiskLevel().name(),
                        "finalRiskLevel", rev.getRiskLevel().name()));

        jointIterationService.appendEvent(ji.getId(), rev.getId(), rev.getRevision(),
                ji.getProjectId(), ReleaseEventType.BUILD_VERIFY_STARTED, actorId,
                "已派发只读集成分支构建与验证作业（" + integrationBranch + "）",
                JointIterationService.mapOf(
                        "runId", insertedRun.getId(),
                        "integrationBranch", integrationBranch));
    }

    private Map<String, Object> buildPrecheckReportMap(PrecheckResult result,
            RiskLevel ruleRisk, RiskLevel finalRisk) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("passed", result.passed());
        report.put("baseSha", result.baseSha());
        report.put("simulatedTreeSha", result.simulatedTreeSha());
        report.put("l1Conflicts", result.l1Conflicts() == null ? List.of() : result.l1Conflicts());
        report.put("migrationCollisions", result.migrationCollisions() == null
                ? List.of() : result.migrationCollisions());
        report.put("unmergeableBinaryOrLockFiles", result.unmergeableBinaryOrLockFiles() == null
                ? List.of() : result.unmergeableBinaryOrLockFiles());
        report.put("l2Overlaps", result.l2Overlaps() == null ? List.of() : result.l2Overlaps());
        report.put("hitHighRiskPaths", result.hitHighRiskPaths() == null
                ? List.of() : result.hitHighRiskPaths());
        report.put("hitMediumRiskPaths", result.hitMediumRiskPaths() == null
                ? List.of() : result.hitMediumRiskPaths());
        report.put("ruleRiskLevel", ruleRisk.name());
        report.put("suggestedRiskLevel", result.suggestedRiskLevel() == null
                ? null : result.suggestedRiskLevel().name());
        report.put("finalRiskLevel", finalRisk.name());
        report.put("impactedTestTargets", result.impactedTestTargets() == null
                ? List.of() : result.impactedTestTargets());
        report.put("summary", result.summary());
        return report;
    }

    private static Map<String, Object> toBuildPayloadMap(BuildVerifyPayload payload) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("repo", payload.repo());
        map.put("baseRef", payload.baseRef());
        map.put("baseSha", payload.baseSha());
        map.put("manifestHash", payload.manifestHash());
        map.put("integrationBranch", payload.integrationBranch());
        map.put("createMergeRequest", payload.createMergeRequest());
        map.put("mrTitle", payload.mrTitle());
        map.put("mrDescription", payload.mrDescription());
        map.put("members", payload.members());
        map.put("impactedTestTargets", payload.impactedTestTargets());
        map.put("artifactTagPrefix", payload.artifactTagPrefix());
        return map;
    }

    private static String buildMrDescription(JointIteration ji, ManifestRevision rev,
            List<JointIterationMember> members) {
        StringBuilder sb = new StringBuilder();
        sb.append("联合迭代集: ").append(ji.getJointIterationKey())
                .append(" (r").append(rev.getRevision()).append(")\n");
        sb.append("Manifest Hash: ").append(rev.getManifestHash()).append("\n");
        sb.append("风险等级: ").append(rev.getRiskLevel().name()).append("\n\n");
        sb.append("包含工作项:\n");
        for (JointIterationMember m : members) {
            sb.append("- ").append(m.getItemKey())
                    .append(" (order=").append(m.getMergeOrder())
                    .append(", source=").append(ManifestRevisionRules.shortSha(m.getSourceSha()))
                    .append(", effective=").append(ManifestRevisionRules.shortSha(m.getEffectiveSha()))
                    .append(")\n");
        }
        return sb.toString();
    }
}
