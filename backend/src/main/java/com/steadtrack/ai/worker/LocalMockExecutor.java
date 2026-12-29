// SPDX-License-Identifier: MIT
package com.steadtrack.ai.worker;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 本地模拟执行器（LOCAL_MOCK）：不执行任何真实命令，仅产出可验证的结构化结果。
 *
 * <p>用于本地联调与集成测试走通 CODING → TESTING → ACCEPTANCE → RELEASE（含发布审批）
 * 全状态机。生产默认模式为 REMOTE_AGENT，不会启用此类。</p>
 */
@Component
public class LocalMockExecutor implements AiStageExecutor {

    private static final Logger log = LoggerFactory.getLogger(LocalMockExecutor.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private final AiProperties properties;

    public LocalMockExecutor(AiProperties properties) {
        this.properties = properties;
    }

    @Override
    public String mode() {
        return "LOCAL_MOCK";
    }

    @Override
    public StageExecutionResult execute(ExecutorJobResponse job) {
        long delay = Math.max(0, properties.getExecutor().getMockDelayMs());
        if (delay > 0) {
            try {
                Thread.sleep(Math.min(delay, 60_000));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return StageExecutionResult.fail("AI_INTERRUPTED", "本地模拟执行被中断", null,
                        true);
            }
        }
        Map<String, Object> payload = job.payload() == null ? Map.of() : job.payload();
        String stage = job.stage() == null ? "" : job.stage();
        String branch = string(payload.get("branch"));
        if (branch == null || branch.isBlank()) {
            branch = "agent/" + job.itemKey();
        }
        String previewUrl = resolvePreviewUrl(string(payload.get("previewUrlTemplate")),
                job.itemKey(), branch, job.projectKey());
        String mrUrl = "https://gitlab.example.com/" + safeProjectPath(job.projectKey()) + "/"
                + safeProjectPath(job.itemKey()) + "/-/merge_requests/" + Math.max(1, job.id());
        String commitSha = sha40(job.id() + "-" + stage + "-" + job.attempt() + "-" + job.itemKey());
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mock", true);
        result.put("stage", stage);
        result.put("branch", branch);
        result.put("sourceBranch", branch);
        result.put("finishedAt", now.toString());

        switch (stage) {
            case "CODING" -> {
                result.put("success", true);
                result.put("changed", true);
                result.put("commit", commitSha);
                result.put("commitSha", commitSha);
                result.put("sourceSha", commitSha);
                result.put("changedFiles", List.of("src/" + safeProjectPath(job.itemKey()) + "/Feature.java"));
                result.put("summary", "本地模拟：已完成编码并推送分支 " + branch + "。");
                result.put("previewUrl", previewUrl);
                result.put("logTail", "[mock] coding completed, commit=" + commitSha);
                return StageExecutionResult.ok(result, string(result.get("summary")),
                        string(result.get("logTail")));
            }
            case "TESTING" -> {
                result.put("success", true);
                result.put("passed", true);
                result.put("passedCount", 12);
                result.put("failedCount", 0);
                result.put("skippedCount", 0);
                result.put("commands", List.of("npm run test", "mvn -B test"));
                result.put("acceptanceTestCommands", List.of("npm run test", "mvn -B test"));
                result.put("summary", "本地模拟：测试全部通过（12 passed / 0 failed）。");
                result.put("logTail", "[mock] testing passed");
                return StageExecutionResult.ok(result, string(result.get("summary")),
                        string(result.get("logTail")));
            }
            case "ACCEPTANCE" -> {
                String sourceSha = firstNonBlank(
                        string(payload.get("sourceSha")),
                        string(payload.get("commitSha")),
                        string(payload.get("headSha")),
                        string(payload.get("commit")));
                if (sourceSha == null || !sourceSha.matches("^[0-9a-fA-F]{40}$")) {
                    sourceSha = sha40(job.itemKey() + "-acceptance-" + job.id());
                }
                result.put("success", true);
                result.put("accepted", true);
                result.put("sourceBranch", branch);
                result.put("sourceSha", sourceSha);
                result.put("commitSha", sourceSha);
                result.put("changedFiles", payload.get("changedFiles") instanceof List<?> files
                        ? files
                        : List.of("src/" + safeProjectPath(job.itemKey()) + "/Feature.java"));
                result.put("acceptanceTestCommands",
                        payload.get("acceptanceTestCommands") instanceof List<?> cmds
                                ? cmds : List.of("mvn -B test"));
                result.put("acceptanceTestsRef", previewUrl);
                result.put("requirementSpecRef", job.itemKey());
                result.put("criteria", List.of(
                        Map.of("name", "功能符合需求", "passed", true),
                        Map.of("name", "回归测试通过", "passed", true)));
                result.put("summary", "本地模拟：验收通过，已生成待集成候选产出。");
                result.put("logTail", "[mock] acceptance accepted");
                return StageExecutionResult.ok(result, string(result.get("summary")),
                        string(result.get("logTail")));
            }
            case "RELEASE" -> {
                return StageExecutionResult.fail("AI_STAGE_DEPRECATED",
                        "单任务 AI 发布（RELEASE）阶段已停用，请前往项目「发布」台通过联合迭代完成发布",
                        null, false);
            }
            default -> {
                log.warn("local mock received unknown stage jobId={} stage={}",
                        job.id(), stage);
                return StageExecutionResult.fail("AI_INVALID_STAGE",
                        "未知阶段：" + stage, null, false);
            }
        }
    }

    private static String resolvePreviewUrl(String template, String itemKey, String branch,
            String projectKey) {
        String result = template == null || template.isBlank()
                ? "https://preview.example.com/{projectKey}/{itemKey}"
                : template;
        String key = itemKey == null ? "item" : itemKey.toLowerCase();
        String project = projectKey == null ? "project" : projectKey.toLowerCase();
        return result.replace("{itemKey}", key)
                .replace("{branch}", branch == null ? "" : branch)
                .replace("{projectKey}", project);
    }

    private static String safeProjectPath(String value) {
        return value == null || value.isBlank() ? "unknown" : value.toLowerCase();
    }

    private static String sha40(String seed) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(seed.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 40);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** 完整 40 位 SHA 精确匹配；7–39 位合法十六进制短 SHA 支持与 40 位完整 SHA 前缀匹配。 */
    public static boolean shaMatches(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        String e = expected.trim().toLowerCase();
        String a = actual.trim().toLowerCase();
        if (e.isEmpty() || a.isEmpty()) {
            return false;
        }
        if (e.equals(a)) {
            return true;
        }
        if (!e.matches("[0-9a-f]+") || !a.matches("[0-9a-f]+")) {
            return false;
        }
        if (e.length() >= 7 && e.length() < 40 && a.length() == 40) {
            return a.startsWith(e);
        }
        if (a.length() >= 7 && a.length() < 40 && e.length() == 40) {
            return e.startsWith(a);
        }
        return false;
    }

    private static boolean bool(Object value, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }
}
