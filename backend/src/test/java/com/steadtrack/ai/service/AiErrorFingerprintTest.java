package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.service.AiErrorFingerprint.TaskTableRow;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * AI 异常归一化指纹、敏感信息脱敏与预填文本构建单元测试（STEADTRACK-73）。
 */
class AiErrorFingerprintTest {

    private final AiSanitizer sanitizer = new AiSanitizer();
    private final AiErrorFingerprint fingerprint = new AiErrorFingerprint(sanitizer);

    @Test
    void concurrentWriteAllTextFileLockErrorsProduceIdenticalFingerprint() {
        String err1 = "2026-12-23T13:10:01+08:00 System.IO.IOException: The process cannot access "
                + "the file 'C:\\Users\\alice\\AppData\\Local\\Temp\\"
                + "steadtrack-prompt-57-a1b2c3d4.txt' because it is being used by another process. "
                + "(Job #57, STEADTRACK-73, commit 9f8e7d6c5b4a)";
        String err2 = "2026-12-23T13:15:42+08:00 System.IO.IOException: The process cannot access "
                + "the file 'C:\\Users\\bob\\AppData\\Local\\Temp\\"
                + "steadtrack-prompt-89-12ab34cd.txt' because it is being used by another process. "
                + "(Job #89, STEADTRACK-45, commit 1a2b3c4d5e6f)";

        String fp1 = fingerprint.fingerprint(10L, Stage.CODING, "AI_PIPELINE_FAILED", err1);
        String fp2 = fingerprint.fingerprint(10L, Stage.CODING, "AI_PIPELINE_FAILED", err2);

        assertThat(fp1).hasSize(16).isEqualTo(fp2);
        assertThat(fingerprint.normalizeErrorText(err1))
                .isEqualTo(fingerprint.normalizeErrorText(err2))
                .doesNotContain("alice", "bob", "STEADTRACK-73", "STEADTRACK-45", "57", "89");
    }

    @Test
    void gitTlsErrorsAcrossWorktreesProduceIdenticalFingerprint() {
        String err1 = "fatal: unable to access 'https://git.example.com/team/repo.git/': "
                + "OpenSSL SSL_connect in D:\\workspaces\\steadtrack-wt\\STEADTRACK-73\\ "
                + "at 2026-12-23 11:20:30 (jobId=57, uuid 123e4567-e89b-12d3-a456-426614174000)";
        String err2 = "fatal: unable to access 'https://git.example.com/team/repo.git/': "
                + "OpenSSL SSL_connect in D:\\workspaces\\steadtrack-wt\\STEADTRACK-19\\ "
                + "at 2026-12-23 18:01:05 (jobId=102, uuid 987e6543-e21b-12d3-a456-426614174999)";

        String fp1 = fingerprint.fingerprint(10L, Stage.CODING, "AI_EXECUTOR_ERROR", err1);
        String fp2 = fingerprint.fingerprint(10L, Stage.CODING, "AI_EXECUTOR_ERROR", err2);

        assertThat(fp1).isEqualTo(fp2);
    }

    @Test
    void differentProjectStageErrorCodeOrRootCauseProduceDistinctFingerprints() {
        String baseErr = "agy.exe: unknown option --bad-flag";
        String base = fingerprint.fingerprint(10L, Stage.CODING, "AI_PIPELINE_FAILED", baseErr);

        assertThat(fingerprint.fingerprint(11L, Stage.CODING, "AI_PIPELINE_FAILED", baseErr))
                .isNotEqualTo(base);
        assertThat(fingerprint.fingerprint(10L, Stage.TESTING, "AI_PIPELINE_FAILED", baseErr))
                .isNotEqualTo(base);
        assertThat(fingerprint.fingerprint(10L, Stage.CODING, "AI_TIMEOUT", baseErr))
                .isNotEqualTo(base);
        assertThat(fingerprint.fingerprint(10L, Stage.CODING, "AI_PIPELINE_FAILED",
                "fatal: remote repository not found"))
                .isNotEqualTo(base);
    }

    @Test
    void sanitizesSecretsEnvValuesAndTruncatesLongDetails() {
        String secretPayload = "Authorization: Bearer super-secret-jwt-token "
                + "OPENAI_API_KEY=sk-proj-1234567890abcdef "
                + "STEADTRACK_SERVICE_TOKEN=steadtrack_svc_xyz987 "
                + "https://deploy:MyPass123@git.example.com/repo.git "
                + "glpat-abcdef123456 "
                + "x".repeat(2500);

        String sanitized = fingerprint.sanitizeDetail(secretPayload);
        assertThat(sanitized.length()).isLessThanOrEqualTo(AiErrorFingerprint.MAX_ERROR_DETAIL_LENGTH);
        assertThat(sanitized).endsWith("…（已截断）");
        assertThat(sanitized).doesNotContain(
                "super-secret-jwt-token",
                "sk-proj-1234567890abcdef",
                "steadtrack_svc_xyz987",
                "MyPass123",
                "glpat-abcdef123456");
    }

    @Test
    void suggestedTitleAndDescriptionFollowFormatAndEscapeMarkdown() {
        OffsetDateTime now = OffsetDateTime.of(2026, 12, 23, 13, 30, 0, 0, ZoneOffset.ofHours(8));
        Job job = new Job(
                57L, 10L, 100L, Stage.CODING, JobStatus.FAILED, 1, "idem-57",
                Map.of(), Map.of(), "AI_PIPELINE_FAILED",
                "WriteAllText failed ```nested``` Bearer secret-token-999",
                "runner-1", null, null, null, false, null, now.minusMinutes(2), now,
                1L, now.minusMinutes(3), now);

        String title = fingerprint.buildSuggestedTitle(
                job.stage(), job.errorCode(), job.errorMessage());
        assertThat(title).startsWith("[AI 异常][CODING/AI_PIPELINE_FAILED] ");
        assertThat(title).doesNotContain("secret-token-999");

        String fp = fingerprint.fingerprint(job);
        String desc = fingerprint.buildSuggestedDescription(
                job,
                "STEADTRACK-73",
                "标题含 | 竖线",
                fp,
                List.of(new TaskTableRow(57L, "STEADTRACK-73", "标题含 | 竖线", "AI 开发",
                        "runner-1", now, JobStatus.FAILED)));
        assertThat(desc)
                .contains("#57", "STEADTRACK-73", "AI_PIPELINE_FAILED", fp, "标题含 \\| 竖线")
                .doesNotContain("secret-token-999", "```nested```");
    }

    @Test
    void preservesProtocolTokensAndFallsBackToResultFieldsWhenErrorMessageBlank() {
        String raw = "HTTP-502 handshake failed under TLS-1.2 with UTF-8 / SHA-256 on STEADTRACK-73";
        String normalized = fingerprint.normalizeErrorText(raw);
        assertThat(normalized)
                .contains("HTTP-502", "TLS-1.2", "UTF-8", "SHA-256", "<ITEM>")
                .doesNotContain("STEADTRACK-73");

        String quotedSecret = "Authorization: Basic dXNlcjpzZWNyZXQ= "
                + "DB_PASSWORD=\"MyQuotedSecret\" {\"access_token\": \"tok-json-789\"}";
        assertThat(fingerprint.sanitizeDetail(quotedSecret))
                .doesNotContain("dXNlcjpzZWNyZXQ=", "MyQuotedSecret", "tok-json-789");

        OffsetDateTime now = OffsetDateTime.of(2026, 12, 23, 13, 30, 0, 0, ZoneOffset.ofHours(8));
        Job fromResultErr = new Job(
                71L, 10L, 101L, Stage.TESTING, JobStatus.WAITING_HUMAN, 1, "k71",
                Map.of(), Map.of("errorMessage", "result-level error"), null, "   ",
                "runner-1", null, null, null, false, null, now, now, 1L, now, now);
        Job fromLogTail = new Job(
                72L, 10L, 102L, Stage.TESTING, JobStatus.WAITING_HUMAN, 1, "k72",
                Map.of(), Map.of("logTail", "tail stack trace"), null, null,
                "runner-1", null, null, null, false, null, now, now, 1L, now, now);

        assertThat(fingerprint.extractRawErrorText(fromResultErr)).isEqualTo("result-level error");
        assertThat(fingerprint.extractRawErrorText(fromLogTail)).isEqualTo("tail stack trace");
        assertThat(AiErrorFingerprint.normalizeErrorCode("  ")).isEqualTo("UNKNOWN");
    }
}
