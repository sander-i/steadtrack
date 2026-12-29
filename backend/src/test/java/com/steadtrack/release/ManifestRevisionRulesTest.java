package com.steadtrack.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.ProducerType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestMemberSnapshot;
import com.steadtrack.release.dto.ReleaseExecutorDtos.MigrationCollisionDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ModuleOverlapDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckConflictDetail;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckResult;
import com.steadtrack.release.service.ManifestRevisionRules;
import com.steadtrack.release.service.ManifestRevisionRules.InvalidationOutcome;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link ManifestRevisionRules} 纯规则单元测试：覆盖命名规范、SHA-256 指纹、
 * {@code resolved_against_hash} 规则 A/B 依赖失效引擎以及 L1/L2 确定性风险分级。
 */
class ManifestRevisionRulesTest {

    private static final String BASE_SHA_1 = "1111111111111111111111111111111111111111";
    private static final String BASE_SHA_2 = "2222222222222222222222222222222222222222";
    private static final String SHA_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_A2 = "abababababababababababababababababababab";
    private static final String SHA_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_B_RES = "b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1b1";
    private static final String SHA_C = "cccccccccccccccccccccccccccccccccccccccc";
    private static final String SHA_C_RES = "c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1c1";

    @Test
    void namingAndRefNormalizationFollowsContract() {
        assertThat(ManifestRevisionRules.jointIterationKey(12L)).isEqualTo("JI-12");
        assertThat(ManifestRevisionRules.integrationBranch(12L, 3)).isEqualTo("integration/ji-12/r3");
        assertThat(ManifestRevisionRules.resolutionBranch(12L, "STEADTRACK-44", 2))
                .isEqualTo("resolve/ji-12/STEADTRACK-44/r2");
        assertThat(ManifestRevisionRules.resolutionKey(12L, 2, 402L, 1)).isEqualTo("res_12_2_402");
        assertThat(ManifestRevisionRules.resolutionKey(12L, 2, 402L, 2)).isEqualTo("res_12_2_402_2");

        assertThat(ManifestRevisionRules.isIntegrationBranch("integration/ji-12/r3")).isTrue();
        assertThat(ManifestRevisionRules.isIntegrationBranch("refs/heads/integration/ji-12/r3"))
                .isTrue();
        assertThat(ManifestRevisionRules.isIntegrationBranch("resolve/ji-12/STEADTRACK-44/r2"))
                .isFalse();

        assertThat(ManifestRevisionRules.isResolutionBranch("resolve/ji-12/STEADTRACK-44/r2")).isTrue();
        assertThat(ManifestRevisionRules.isResolutionBranch("agent/STEADTRACK-44")).isFalse();

        assertThat(ManifestRevisionRules.resolveBaseRef("release", "refs/heads/develop", "main"))
                .isEqualTo("refs/heads/release");
        assertThat(ManifestRevisionRules.resolveBaseRef(null, null, "master"))
                .isEqualTo("refs/heads/master");
        assertThat(ManifestRevisionRules.resolveBaseRef(null, null, null))
                .isEqualTo("refs/heads/main");
        assertThat(ManifestRevisionRules.stripRefPrefix("refs/heads/main")).isEqualTo("main");
    }

    @Test
    void manifestHashAndResolvedAgainstHashAreDeterministicAndOrderSensitive() {
        ManifestMemberSnapshot s1 = snapshot(101L, "STEADTRACK-1", 1, SHA_A, SHA_A);
        ManifestMemberSnapshot s2 = snapshot(102L, "STEADTRACK-2", 2, SHA_B, SHA_B_RES);

        String h1 = ManifestRevisionRules.computeManifestHash("refs/heads/main", BASE_SHA_1,
                List.of(s1, s2));
        String h2 = ManifestRevisionRules.computeManifestHash("main", BASE_SHA_1,
                List.of(s1, s2));
        String hReordered = ManifestRevisionRules.computeManifestHash("refs/heads/main", BASE_SHA_1,
                List.of(s2, s1));
        String hBaseChanged = ManifestRevisionRules.computeManifestHash("refs/heads/main", BASE_SHA_2,
                List.of(s1, s2));

        assertThat(h1).hasSize(64).isEqualTo(h2);
        assertThat(h1).isNotEqualTo(hReordered);
        assertThat(h1).isNotEqualTo(hBaseChanged);

        String rHash1 = ManifestRevisionRules.computeResolvedAgainstHash(BASE_SHA_1, SHA_B, List.of(s1));
        String rHashChanged = ManifestRevisionRules.computeResolvedAgainstHash(BASE_SHA_1, SHA_B,
                List.of(snapshot(101L, "STEADTRACK-1", 1, SHA_A2, SHA_A2)));
        String rHashOwnSourceChanged = ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_SHA_1, SHA_A2, List.of(s1));
        assertThat(rHash1).hasSize(64).isNotEqualTo(rHashChanged);
        assertThat(rHash1).isNotEqualTo(rHashOwnSourceChanged);
    }

    @Test
    void ruleBInvalidatesDownstreamResolutionWhenPrecedingMemberRemovedOrUpdated() {
        ManifestMemberSnapshot s1 = snapshot(101L, "STEADTRACK-1", 1, SHA_A, SHA_A);
        String hashForM2 = ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_SHA_1, SHA_B, List.of(s1));
        ManifestMemberSnapshot s2Resolved = snapshot(102L, "STEADTRACK-2", 2, SHA_B, SHA_B_RES);
        String hashForM3 = ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_SHA_1, SHA_C, List.of(s1, s2Resolved));

        JointIterationMember m1 = member(101L, "STEADTRACK-1", 1, SHA_A, SHA_A, null, null);
        JointIterationMember m2 = member(102L, "STEADTRACK-2", 2, SHA_B, SHA_B_RES, 901L, hashForM2);
        JointIterationMember m3 = member(103L, "STEADTRACK-3", 3, SHA_C, SHA_C_RES, 902L, hashForM3);

        // 1. 基线和前序均未变化：m2、m3 应全部保持 RESOLVED
        InvalidationOutcome unchanged = ManifestRevisionRules.evaluateDependencyInvalidation(
                BASE_SHA_1, false, false, List.of(m1, m2, m3));
        assertThat(unchanged.invalidatedWorkItemIds()).isEmpty();
        assertThat(unchanged.evaluatedMembers().get(1).getEffectiveSha()).isEqualTo(SHA_B_RES);
        assertThat(unchanged.evaluatedMembers().get(2).getEffectiveSha()).isEqualTo(SHA_C_RES);

        // 2. 移除前序 m1：m2 指纹失效被迫回退至 SHA_B，进而级联使 m3 也回退至 SHA_C
        InvalidationOutcome removedM1 = ManifestRevisionRules.evaluateDependencyInvalidation(
                BASE_SHA_1, false, false, List.of(m2, m3));
        assertThat(removedM1.invalidatedWorkItemIds()).containsExactly(102L, 103L);
        assertThat(removedM1.invalidatedResolutionIds()).containsExactly(901L, 902L);
        JointIterationMember newM2 = removedM1.evaluatedMembers().get(0);
        JointIterationMember newM3 = removedM1.evaluatedMembers().get(1);
        assertThat(newM2.getMergeOrder()).isEqualTo(1);
        assertThat(newM2.getEffectiveSha()).isEqualTo(SHA_B);
        assertThat(newM2.getResolutionId()).isNull();
        assertThat(newM2.getResolutionBranch()).isNull();
        assertThat(newM2.getResolvedAgainstHash()).isNull();
        assertThat(newM2.getMemberStatus()).isEqualTo(MemberStatus.INVALIDATED);
        assertThat(newM3.getEffectiveSha()).isEqualTo(SHA_C);
        assertThat(newM3.getMemberStatus()).isEqualTo(MemberStatus.INVALIDATED);

        // 3. 更新 m1 源码提交：同样触发级联失效
        JointIterationMember m1Updated = member(101L, "STEADTRACK-1", 1, SHA_A2, SHA_A2, null, null);
        InvalidationOutcome updatedM1 = ManifestRevisionRules.evaluateDependencyInvalidation(
                BASE_SHA_1, false, false, List.of(m1Updated, m2, m3));
        assertThat(updatedM1.invalidatedWorkItemIds()).containsExactly(102L, 103L);
    }

    @Test
    void ruleAInvalidatesResolvedMembersWhenBaseShaChanges() {
        ManifestMemberSnapshot s1 = snapshot(101L, "STEADTRACK-1", 1, SHA_A, SHA_A);
        String hashForM2 = ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_SHA_1, SHA_B, List.of(s1));
        JointIterationMember m1 = member(101L, "STEADTRACK-1", 1, SHA_A, SHA_A, null, null);
        JointIterationMember m2 = member(102L, "STEADTRACK-2", 2, SHA_B, SHA_B_RES, 901L, hashForM2);

        InvalidationOutcome rebased = ManifestRevisionRules.evaluateDependencyInvalidation(
                BASE_SHA_2, true, false, List.of(m1, m2));
        assertThat(rebased.invalidatedWorkItemIds()).containsExactly(102L);
        assertThat(rebased.evaluatedMembers().get(1).getEffectiveSha()).isEqualTo(SHA_B);
        assertThat(rebased.evaluatedMembers().get(1).getMemberStatus())
                .isEqualTo(MemberStatus.INVALIDATED);
    }

    @Test
    void syncOwnSourceShaInvalidatesOwnAndDownstreamResolutions() {
        ManifestMemberSnapshot s1 = snapshot(101L, "STEADTRACK-1", 1, SHA_A, SHA_A);
        String hashForM2 = ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_SHA_1, SHA_B, List.of(s1));
        ManifestMemberSnapshot s2Resolved = snapshot(102L, "STEADTRACK-2", 2, SHA_B, SHA_B_RES);
        String hashForM3 = ManifestRevisionRules.computeResolvedAgainstHash(
                BASE_SHA_1, SHA_C, List.of(s1, s2Resolved));

        JointIterationMember m1 = member(101L, "STEADTRACK-1", 1, SHA_A, SHA_A, null, null);
        // 模拟 m2 通过 SYNC_SOURCE 更新自身 sourceSha，但仍带着旧 resolvedAgainstHash
        JointIterationMember m2Synced = member(102L, "STEADTRACK-2", 2, SHA_A2, SHA_B_RES, 901L,
                hashForM2);
        JointIterationMember m3 = member(103L, "STEADTRACK-3", 3, SHA_C, SHA_C_RES, 902L, hashForM3);

        InvalidationOutcome syncedOutcome = ManifestRevisionRules.evaluateDependencyInvalidation(
                BASE_SHA_1, false, false, List.of(m1, m2Synced, m3));
        assertThat(syncedOutcome.invalidatedWorkItemIds()).containsExactly(102L, 103L);
        assertThat(syncedOutcome.invalidatedResolutionIds()).containsExactly(901L, 902L);
        assertThat(syncedOutcome.evaluatedMembers().get(1).getEffectiveSha()).isEqualTo(SHA_A2);
        assertThat(syncedOutcome.evaluatedMembers().get(2).getEffectiveSha()).isEqualTo(SHA_C);
    }

    @Test
    void deterministicRiskEngineLocksHighRiskAndForbidsDowngrade() {
        List<String> highPatterns = List.of(
                "backend/src/main/resources/db/migration/**",
                "**/security/**",
                "**/auth/**",
                ".gitlab-ci.yml");
        List<String> medPatterns = List.of("backend/src/main/java/com/steadtrack/workitem/**");

        // 命中高风险路径且 AI 建议 LOW -> 规则引擎强制锁定 HIGH
        JointIterationMember dbMember = member(101L, "STEADTRACK-1", 1, SHA_A, SHA_A, null, null);
        dbMember.setChangedFiles(List.of("backend/src/main/resources/db/migration/V32__idx.sql"));
        PrecheckResult aiLowResult = new PrecheckResult(
                true, BASE_SHA_1, "tree1", List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), RiskLevel.LOW, List.of(), "ok");

        RiskLevel ruleRisk = ManifestRevisionRules.evaluateRuleRiskLevel(
                List.of(dbMember), aiLowResult, highPatterns, medPatterns, false, 0);
        assertThat(ruleRisk).isEqualTo(RiskLevel.HIGH);
        assertThat(ManifestRevisionRules.computeFinalRiskLevel(ruleRisk, RiskLevel.LOW))
                .isEqualTo(RiskLevel.HIGH);

        assertThatThrownBy(() -> ManifestRevisionRules.enforceNoRiskDowngrade(
                RiskLevel.HIGH, RiskLevel.MEDIUM))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RELEASE_RISK_DOWNGRADE_FORBIDDEN));

        // 顶层 security 目录与嵌套 security 目录均可匹配 **/security/**
        assertThat(ManifestRevisionRules.matchesAnyPattern("security/TokenFilter.java", highPatterns))
                .isTrue();
        assertThat(ManifestRevisionRules.matchesAnyPattern(
                "backend/src/main/java/com/steadtrack/security/JwtFilter.java", highPatterns))
                .isTrue();

        // 冲突涉及 >= 3 个任务 -> HIGH
        PrecheckResult threeTaskConflict = new PrecheckResult(
                false, BASE_SHA_1, null,
                List.of(new PrecheckConflictDetail(
                        103L, "STEADTRACK-3", 3, SHA_C, SHA_C, List.of(101L, 102L),
                        List.of("src/App.java"), "三方重叠")),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                RiskLevel.MEDIUM, List.of(), "conflict");
        assertThat(ManifestRevisionRules.evaluateRuleRiskLevel(
                List.of(), threeTaskConflict, highPatterns, medPatterns, false, 0))
                .isEqualTo(RiskLevel.HIGH);

        // 迁移号碰撞 -> HIGH
        PrecheckResult migrationCollision = new PrecheckResult(
                false, BASE_SHA_1, null, List.of(),
                List.of(new MigrationCollisionDetail("V32", List.of("V32__a.sql", "V32__b.sql"),
                        List.of(101L, 102L))),
                List.of(), List.of(), List.of(), List.of(),
                RiskLevel.LOW, List.of(), "collision");
        assertThat(ManifestRevisionRules.evaluateRuleRiskLevel(
                List.of(), migrationCollision, highPatterns, medPatterns, false, 0))
                .isEqualTo(RiskLevel.HIGH);

        // L2 模块重叠 -> MEDIUM；无任何重叠及解决记录 -> LOW
        PrecheckResult l2Only = new PrecheckResult(
                true, BASE_SHA_1, "tree2", List.of(), List.of(), List.of(),
                List.of(new ModuleOverlapDetail("com.steadtrack.project", List.of(101L, 102L), "同模块")),
                List.of(), List.of(), RiskLevel.LOW, List.of(), "ok");
        assertThat(ManifestRevisionRules.evaluateRuleRiskLevel(
                List.of(), l2Only, highPatterns, medPatterns, false, 0))
                .isEqualTo(RiskLevel.MEDIUM);
        assertThat(ManifestRevisionRules.evaluateRuleRiskLevel(
                List.of(), aiLowResult, highPatterns, medPatterns, false, 0))
                .isEqualTo(RiskLevel.LOW);
    }

    private static ManifestMemberSnapshot snapshot(long workItemId, String key, int order,
            String sourceSha, String effectiveSha) {
        return new ManifestMemberSnapshot(workItemId, key, ProducerType.AI, "job:1", order,
                "agent/" + key, sourceSha, effectiveSha, null, null, null);
    }

    private static JointIterationMember member(long workItemId, String key, int order,
            String sourceSha, String effectiveSha, Long resolutionId, String resolvedAgainstHash) {
        JointIterationMember m = new JointIterationMember();
        m.setJointIterationId(1L);
        m.setWorkItemId(workItemId);
        m.setItemKey(key);
        m.setProducerType(ProducerType.AI);
        m.setProducerRef("job:" + workItemId);
        m.setMergeOrder(order);
        m.setSourceBranch("agent/" + key);
        m.setSourceSha(sourceSha);
        m.setEffectiveSha(effectiveSha);
        m.setResolutionId(resolutionId);
        m.setResolutionBranch(resolutionId == null ? null : "resolve/ji-1/" + key + "/r1");
        m.setResolvedAgainstHash(resolvedAgainstHash);
        m.setMemberStatus(resolutionId == null ? MemberStatus.PENDING : MemberStatus.RESOLVED);
        return m;
    }
}
