// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.repository.AiRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** T-21 RegentResultNormalizer 单测：§3.6 冻结结果结构与旧扁平键兼容。 */
class RegentResultNormalizerTest {

    private AiRepository repository;
    private RegentResultNormalizer normalizer;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        when(repository.findNodeByName(any())).thenReturn(Optional.empty());
        when(repository.findProjectWorkspace(anyLong())).thenReturn(Optional.empty());
        when(repository.findLatestSucceededCodingSha(anyLong())).thenReturn(Optional.empty());
        when(repository.listJobsByItem(anyLong(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());
        normalizer = new RegentResultNormalizer(repository);
    }

    private Job job(Stage stage) {
        return new Job(1L, 2L, 3L, stage, JobStatus.RUNNING, 1, "k", Map.of("branch", "agent/X"),
                Map.of(), null, null, "node-a", null, null, null, false, null, null, null, 1L,
                null, null);
    }

    @Test
    void codingResultIsNormalizedAndKeepsRawRegentBlock() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("status", "DONE");
        raw.put("summary", "改好了");
        raw.put("artifacts", Map.of("changed", true,
                "changedFiles", List.of("src/Login.vue"),
                "commitSha", "a".repeat(40),
                "handoffDocPath", "docs/handoff.md"));
        raw.put("checks", Map.of("passed", true, "results", List.of(
                Map.of("name", "unit", "command", "npm test", "exitCode", 0, "status", "PASSED"),
                Map.of("name", "e2e", "status", "FAILED", "summary", "timeout"))));
        raw.put("remaining", List.of("补充文档"));
        raw.put("handoff_hint", "docs/handoff.md 还有 2 项剩余");

        RegentResultNormalizer.Normalized normalized = normalizer.normalize(job(Stage.CODING), raw);

        assertThat(normalized.valid()).isTrue();
        Map<String, Object> result = normalized.result();
        assertThat(result).containsEntry("changed", true)
                .containsEntry("commitSha", "a".repeat(40))
                .containsEntry("regentStatus", "DONE")
                .containsEntry("success", true)
                .containsEntry("passed", true)
                .containsEntry("passedCount", 1)
                .containsEntry("failedCount", 1)
                .containsEntry("handoffHint", "docs/handoff.md 还有 2 项剩余");
        assertThat(result.get("changedFiles")).isEqualTo(List.of("src/Login.vue"));
        assertThat(result.get("remaining")).isEqualTo(List.of("补充文档"));
        assertThat(result).doesNotContainKeys("handoffReady", "handoffMissing");
        assertThat(result.get("regent").toString()).contains("handoffDocPath");
    }

    @Test
    void needsReviewKeepsSuccessAndSetsFlag() {
        Map<String, Object> raw = Map.of("status", "NEEDS_REVIEW", "summary", "需复核",
                "artifacts", Map.of("changed", false),
                "checks", Map.of("passed", true));
        RegentResultNormalizer.Normalized normalized = normalizer.normalize(job(Stage.CODING), raw);
        assertThat(normalized.valid()).isTrue();
        assertThat(normalized.result()).containsEntry("needsReview", true)
                .containsEntry("success", true).containsEntry("regentStatus", "NEEDS_REVIEW");
    }

    @Test
    void legacyFlatKeysTakePriorityOverArtifactsAndChecks() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("status", "DONE");
        raw.put("changed", true);
        raw.put("commitSha", "b".repeat(40));
        raw.put("passed", false);
        raw.put("accepted", false);
        raw.put("artifacts", Map.of("changed", false, "commitSha", "c".repeat(40)));
        raw.put("checks", Map.of("passed", true, "accepted", true));

        RegentResultNormalizer.Normalized normalized = normalizer.normalize(job(Stage.CODING), raw);
        assertThat(normalized.result()).containsEntry("changed", true)
                .containsEntry("commitSha", "b".repeat(40))
                .containsEntry("passed", false)
                .containsEntry("accepted", false);
    }

    @Test
    void oldArrayChecksAreReadLeniently() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("status", "DONE");
        raw.put("changed", true);
        raw.put("checks", List.of(Map.of("name", "unit", "passed", true, "note", "ok"),
                Map.of("name", "lint", "passed", false, "note", "warn")));
        RegentResultNormalizer.Normalized normalized = normalizer.normalize(job(Stage.CODING), raw);
        assertThat(normalized.valid()).isTrue();
        assertThat(normalized.result().get("checks")).isInstanceOf(List.class);
        assertThat(normalized.result()).containsEntry("passed", false);
    }

    @Test
    void missingRequiredKeysReportAiInvalidOutput() {
        // CODING 缺 artifacts.changed
        RegentResultNormalizer.Normalized coding = normalizer.normalize(job(Stage.CODING),
                Map.of("status", "DONE", "summary", "x"));
        assertThat(coding.valid()).isFalse();
        assertThat(coding.invalidMessage()).contains("artifacts.changed");

        // TESTING 缺 checks.passed
        RegentResultNormalizer.Normalized testing = normalizer.normalize(job(Stage.TESTING),
                Map.of("status", "DONE", "checks", Map.of("results", List.of())));
        assertThat(testing.valid()).isFalse();
        assertThat(testing.invalidMessage()).contains("checks.passed");

        // ACCEPTANCE 缺 checks.accepted
        RegentResultNormalizer.Normalized acc1 = normalizer.normalize(job(Stage.ACCEPTANCE),
                Map.of("status", "DONE", "artifacts", Map.of("commitSha", "a".repeat(40))));
        assertThat(acc1.valid()).isFalse();
        assertThat(acc1.invalidMessage()).contains("checks.accepted");

        // ACCEPTANCE 缺 commitSha（无法由分支解析）
        RegentResultNormalizer.Normalized acc2 = normalizer.normalize(job(Stage.ACCEPTANCE),
                Map.of("status", "DONE", "checks", Map.of("accepted", true)));
        assertThat(acc2.valid()).isFalse();
        assertThat(acc2.invalidMessage()).contains("artifacts.commitSha");

        // ACCEPTANCE 完整通过
        RegentResultNormalizer.Normalized acc3 = normalizer.normalize(job(Stage.ACCEPTANCE),
                Map.of("status", "DONE", "checks", Map.of("accepted", true,
                                "results", List.of(Map.of("name", "c1", "status", "PASSED"))),
                        "artifacts", Map.of("commitSha", "d".repeat(40))));
        assertThat(acc3.valid()).isTrue();
        assertThat(acc3.result()).containsEntry("accepted", true)
                .containsEntry("commitSha", "d".repeat(40));
        assertThat(acc3.result().get("criteria")).isInstanceOf(List.class);
    }

    @Test
    void nonDoneTerminalStatusIsTreatedAsExplicitFailure() {
        RegentResultNormalizer.Normalized normalized = normalizer.normalize(job(Stage.CODING),
                Map.of("status", "FAILED", "summary", "x"));
        assertThat(normalized.result()).containsEntry("success", false);
    }
}
