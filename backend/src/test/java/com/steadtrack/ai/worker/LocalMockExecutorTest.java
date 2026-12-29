package com.steadtrack.ai.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.worker.AiStageExecutor.StageExecutionResult;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 本地模拟执行器单测（LOCAL_MOCK）：3 阶段标准产出与停用的 RELEASE 阶段校验。
 */
class LocalMockExecutorTest {

    private final AiProperties properties = new AiProperties();
    private final LocalMockExecutor executor = new LocalMockExecutor(properties);

    @Test
    void modeIsLocalMock() {
        assertThat(executor.mode()).isEqualTo("LOCAL_MOCK");
    }

    @Test
    void codingReturnsChanged40CharCommitShaAndPreviewUrl() {
        StageExecutionResult result = executor.execute(job("CODING", Map.of(
                "branch", "agent/PAY-1",
                "previewUrlTemplate", "https://preview.example.com/{projectKey}/{itemKey}")));
        assertThat(result.success()).isTrue();
        assertThat(result.result()).containsEntry("changed", true)
                .containsEntry("branch", "agent/PAY-1")
                .containsEntry("sourceBranch", "agent/PAY-1")
                .containsEntry("previewUrl", "https://preview.example.com/pay/pay-1");
        String commit = String.valueOf(result.result().get("commit"));
        assertThat(commit).matches("^[0-9a-f]{40}$");
        assertThat(result.result()).containsEntry("commitSha", commit);
        assertThat(result.result()).containsEntry("sourceSha", commit);
        assertThat(result.summary()).isNotBlank();
    }

    @Test
    void codingUsesConfiguredMockPreviewFallbackWhenPayloadOmitsTemplate() {
        properties.getExecutor().setMockPreviewUrlTemplate(
                "https://preview.example.com/{projectKey}/{itemKey}");
        StageExecutionResult result = executor.execute(job("CODING", Map.of("branch", "agent/PAY-1")));
        assertThat(result.result())
                .containsEntry("previewUrl", "https://preview.example.com/pay/pay-1");
    }

    @Test
    void testingAndAcceptanceReturnCandidateDeliverables() {
        StageExecutionResult testing = executor.execute(job("TESTING", Map.of()));
        assertThat(testing.success()).isTrue();
        assertThat(testing.result()).containsEntry("passed", true)
                .containsEntry("failedCount", 0);

        String commitSha = "a".repeat(40);
        StageExecutionResult acceptance = executor.execute(job("ACCEPTANCE", Map.of(
                "branch", "agent/PAY-1",
                "commitSha", commitSha,
                "changedFiles", List.of("src/Main.java"),
                "acceptanceTestCommands", List.of("mvn -B test"))));
        assertThat(acceptance.success()).isTrue();
        assertThat(acceptance.result())
                .containsEntry("accepted", true)
                .containsEntry("sourceBranch", "agent/PAY-1")
                .containsEntry("sourceSha", commitSha)
                .containsEntry("changedFiles", List.of("src/Main.java"))
                .containsEntry("acceptanceTestCommands", List.of("mvn -B test"))
                .containsEntry("requirementSpecRef", "PAY-1");
    }

    @Test
    void releaseStageIsDeprecatedAndFailsWithoutRetry() {
        StageExecutionResult result = executor.execute(job("RELEASE", Map.of(
                "releaseRequireApproval", true, "branch", "agent/PAY-1")));
        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("AI_STAGE_DEPRECATED");
        assertThat(result.retryable()).isFalse();
    }

    @Test
    void unknownStageFailsNonRetryable() {
        StageExecutionResult result = executor.execute(job("DEPLOY", Map.of()));
        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("AI_INVALID_STAGE");
        assertThat(result.retryable()).isFalse();
    }

    @Test
    void codingResultExposesMatchingCommitSha() {
        StageExecutionResult result = executor.execute(job("CODING", Map.of(
                "branch", "agent/PAY-1")));
        assertThat(result.success()).isTrue();
        String commit = String.valueOf(result.result().get("commit"));
        assertThat(String.valueOf(result.result().get("commitSha"))).isEqualTo(commit);
        assertThat(commit).matches("^[0-9a-f]{40}$");
    }

    @Test
    void shaMatchesSupportsFullAndShortPrefix() {
        String fullSha = "2bbfe1955f8a7c4d3e2f109876543210abcdef12";
        assertThat(LocalMockExecutor.shaMatches(fullSha, fullSha)).isTrue();
        assertThat(LocalMockExecutor.shaMatches("2bbfe19", fullSha)).isTrue();
        assertThat(LocalMockExecutor.shaMatches("2bbfe1", fullSha)).isFalse();
    }

    private static ExecutorJobResponse job(String stage, Map<String, Object> payload) {
        return new ExecutorJobResponse(9L, 2L, "PAY", 5L, "PAY-1", "REQUIREMENT",
                "标题", "描述", stage, 1, "RUNNING", payload, Map.of(), "node-a",
                OffsetDateTime.now().plusMinutes(1), OffsetDateTime.now(), false, null,
                OffsetDateTime.now());
    }
}
