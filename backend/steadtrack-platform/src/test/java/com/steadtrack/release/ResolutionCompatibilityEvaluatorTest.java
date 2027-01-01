package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.service.ManifestRevisionRules;
import com.steadtrack.release.service.ManifestRevisionRules.InvalidationOutcome;
import com.steadtrack.release.service.ResolutionCompatibilityEvaluator;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityRequest;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityResult;
import com.steadtrack.release.spi.ReleaseResolutionCompatibilityPort.CompatibilityStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ResolutionCompatibilityEvaluatorTest {

    private static final String BASE_1 = "1111111111111111111111111111111111111111";
    private static final String BASE_2 = "2222222222222222222222222222222222222222";
    private static final String S1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String E1 = "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1";
    private static final String S2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String E2 = "b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1";
    private static final String S3 = "cccccccccccccccccccccccccccccccccccccccc";
    private static final String E3 = "c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1";

    @Test
    void evaluateQueriesResolvedMembersInMergeOrderWithConflictFiles() {
        List<CompatibilityRequest> requests = new ArrayList<>();
        ReleaseResolutionCompatibilityPort port = req -> {
            requests.add(req);
            return new CompatibilityResult(CompatibilityStatus.COMPATIBLE, "ok");
        };
        JointIterationMember m2 = resolvedMember(502L, 2, S2, E2, List.of("src/B.java"));
        JointIterationMember m1 = resolvedMember(501L, 1, S1, E1, List.of("src/A.java"));
        JointIterationMember unresolved = new JointIterationMember();
        unresolved.setWorkItemId(503L);
        unresolved.setItemKey("P-3");
        unresolved.setMergeOrder(3);
        unresolved.setSourceSha(S3);
        unresolved.setEffectiveSha(S3);
        unresolved.setMemberStatus(MemberStatus.PENDING);

        ResolutionCompatibilityEvaluator.Evaluation eval =
                ResolutionCompatibilityEvaluator.evaluate(port, 10L, BASE_2,
                        List.of(m2, m1, unresolved));

        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).mergeOrder()).isEqualTo(1);
        assertThat(requests.get(0).effectiveSha()).isEqualTo(E1);
        assertThat(requests.get(0).sourceFiles()).containsExactly("src/A.java");
        assertThat(requests.get(1).mergeOrder()).isEqualTo(2);
        assertThat(eval.compatibleWorkItemIds()).containsExactly(501L, 502L);
        assertThat(eval.resetDecisions()).isEmpty();
    }

    @Test
    void unknownOrIncompleteOrThrowingOrMissingPortConservativelyResetsWithReason() {
        List<JointIterationMember> members = List.of(
                resolvedMember(501L, 1, S1, E1, List.of()),
                resolvedMember(502L, 2, S2, E2, List.of()),
                resolvedMember(503L, 3, S3, E3, List.of()));

        ReleaseResolutionCompatibilityPort port = req -> switch (req.mergeOrder()) {
            case 1 -> new CompatibilityResult(CompatibilityStatus.UNKNOWN, "merge-tree 结果缺失");
            case 2 -> null;
            default -> throw new IllegalStateException("git merge-tree timeout");
        };
        ResolutionCompatibilityEvaluator.Evaluation eval =
                ResolutionCompatibilityEvaluator.evaluate(port, 10L, BASE_2, members);
        assertThat(eval.compatibleWorkItemIds()).isEmpty();
        assertThat(eval.resetDecisions()).hasSize(3);
        assertThat(eval.decisions().get(0).reason()).contains("无法判定");
        assertThat(eval.decisions().get(1).reason()).contains("无有效结果");
        assertThat(eval.decisions().get(2).reason()).contains("调用异常")
                .contains("timeout");

        ResolutionCompatibilityEvaluator.Evaluation noPort = ResolutionCompatibilityEvaluator.evaluate(
                null, 10L, BASE_2, members.subList(0, 1));
        assertThat(noPort.compatibleWorkItemIds()).isEmpty();
        assertThat(noPort.resetDecisions().get(0).reason()).contains("未配置");
    }

    @Test
    void compatibilityAwareInvalidationKeepsChainedResolutionsAgainstPreviousBase() {
        JointIterationMember m1 = resolvedMemberWithHash(501L, 1, S1, E1, BASE_1);
        JointIterationMember m2 = resolvedMemberWithHash(502L, 2, S2, E2, BASE_1);
        // m2 的 hash 依赖 m1 的 effective_sha
        m2.setResolvedAgainstHash(ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_1, S2, ManifestRevisionRules.toMemberSnapshots(List.of(m1))));

        InvalidationOutcome kept = ManifestRevisionRules.evaluateDependencyInvalidation(
                BASE_1, BASE_2, true, false, Set.of(501L, 502L), List.of(m1, m2));

        assertThat(kept.invalidatedWorkItemIds()).isEmpty();
        assertThat(kept.evaluatedMembers().get(0).getEffectiveSha()).isEqualTo(E1);
        assertThat(kept.evaluatedMembers().get(1).getEffectiveSha()).isEqualTo(E2);
        assertThat(kept.evaluatedMembers().get(1).getMemberStatus())
                .isEqualTo(MemberStatus.RESOLVED);
    }

    @Test
    void compatibilityAwareInvalidationCascadesResetWhenPrecedingMemberFallsBack() {
        JointIterationMember m1 = resolvedMemberWithHash(501L, 1, S1, E1, BASE_1);
        JointIterationMember m2 = resolvedMemberWithHash(502L, 2, S2, E2, BASE_1);
        m2.setResolvedAgainstHash(ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_1, S2, ManifestRevisionRules.toMemberSnapshots(List.of(m1))));

        // 探测说 m2 自身兼容，但前序 m1 不兼容被重置，链式 hash 不再成立 -> m2 也必须重置
        InvalidationOutcome outcome = ManifestRevisionRules.evaluateDependencyInvalidation(
                BASE_1, BASE_2, true, false, Set.of(502L), List.of(m1, m2));

        assertThat(outcome.invalidatedWorkItemIds()).containsExactly(501L, 502L);
        assertThat(outcome.evaluatedMembers().get(0).getEffectiveSha()).isEqualTo(S1);
        assertThat(outcome.evaluatedMembers().get(0).getMemberStatus())
                .isEqualTo(MemberStatus.INVALIDATED);
        assertThat(outcome.evaluatedMembers().get(1).getEffectiveSha()).isEqualTo(S2);
        assertThat(outcome.evaluatedMembers().get(1).getMemberStatus())
                .isEqualTo(MemberStatus.INVALIDATED);
    }

    private static JointIterationMember resolvedMember(long workItemId, int order,
            String sourceSha, String effectiveSha, List<String> conflictFiles) {
        JointIterationMember m = resolvedMemberWithHash(workItemId, order, sourceSha,
                effectiveSha, BASE_1);
        m.setConflictFiles(conflictFiles);
        return m;
    }

    private static JointIterationMember resolvedMemberWithHash(long workItemId, int order,
            String sourceSha, String effectiveSha, String baseSha) {
        JointIterationMember m = new JointIterationMember();
        m.setId(workItemId + 1000L);
        m.setJointIterationId(100L);
        m.setRevisionId(200L);
        m.setWorkItemId(workItemId);
        m.setItemKey("P-" + workItemId);
        m.setMergeOrder(order);
        m.setSourceBranch("agent/" + workItemId);
        m.setSourceSha(sourceSha);
        m.setEffectiveSha(effectiveSha);
        m.setResolutionId(workItemId + 5000L);
        m.setResolutionKey("res_" + workItemId);
        m.setResolutionBranch("resolve/ji-100/P-" + workItemId + "/r1");
        m.setResolvedAgainstHash(ManifestRevisionRules.computeResolvedAgainstHash(
                baseSha, sourceSha, List.of()));
        m.setMemberStatus(MemberStatus.RESOLVED);
        m.setActive(true);
        return m;
    }
}
