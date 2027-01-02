// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.repository.AiRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * REGENT 结果适配器（T-21 / §3.6）。
 *
 * <p>把 complete 的 {@code {status,summary,artifacts,checks,remaining,handoff_hint}} 提取为平台
 * 内部键：{@code changed/changedFiles/commitSha/...}、{@code passed/passedCount/failedCount/
 * skippedCount}、{@code accepted/criteria[]}、{@code checks[]}；旧扁平顶层键优先；旧数组
 * {@code checks:[{name,passed,note}]} 宽松兼容；不设置 handoffReady/handoffMissing。</p>
 */
@Service
public class RegentResultNormalizer {

    private static final Pattern SHA40 = Pattern.compile("^[0-9a-fA-F]{40}$");
    private static final int HANDOFF_HINT_MAX = 4000;

    private final AiRepository repository;

    public RegentResultNormalizer(AiRepository repository) {
        this.repository = repository;
    }

    public record Normalized(Map<String, Object> result, String invalidMessage) {
        public boolean valid() {
            return invalidMessage == null;
        }
    }

    @SuppressWarnings("unchecked")
    public Normalized normalize(Job job, Map<String, Object> rawResult) {
        Map<String, Object> raw = rawResult == null ? Map.of() : rawResult;
        Map<String, Object> result = new LinkedHashMap<>(raw);
        Stage stage = job.stage();

        // 原始保留块（regent 原始字段）
        Map<String, Object> regentBlock = new LinkedHashMap<>();
        for (String key : List.of("status", "summary", "artifacts", "checks", "remaining",
                "handoff_hint")) {
            if (raw.containsKey(key)) {
                regentBlock.put(key, raw.get(key));
            }
        }
        result.put("regent", regentBlock);

        Object statusRaw = raw.get("status");
        String regentStatus = statusRaw == null ? "DONE"
                : String.valueOf(statusRaw).trim().toUpperCase(Locale.ROOT);
        result.put("regentStatus", regentStatus);
        if ("NEEDS_REVIEW".equals(regentStatus)) {
            result.put("success", true);
            result.put("needsReview", true);
        } else if ("DONE".equals(regentStatus)) {
            result.put("success", true);
        } else {
            // 其它状态不得走 complete：按显式失败处理
            result.put("success", false);
            if (result.get("errorCode") == null) {
                result.put("errorCode", regentStatus.isBlank() ? "REGENT_STATUS_INVALID"
                        : regentStatus);
            }
        }

        Object summary = raw.get("summary");
        if (summary != null) {
            result.put("summary", String.valueOf(summary));
        }

        // ---- artifacts ----
        Object artifactsObj = raw.get("artifacts");
        if (artifactsObj instanceof Map<?, ?> artifacts) {
            copyIfAbsent(result, "changed", artifacts.get("changed"));
            copyIfAbsent(result, "changedFiles", artifacts.get("changedFiles"));
            copyIfAbsent(result, "commitSha", artifacts.get("commitSha"));
            copyIfAbsent(result, "sourceBranch", artifacts.get("sourceBranch"));
            copyIfAbsent(result, "previewUrl", artifacts.get("previewUrl"));
            copyIfAbsent(result, "acceptanceTestsRef", artifacts.get("acceptanceTestsRef"));
            copyIfAbsent(result, "requirementSpecRef", artifacts.get("requirementSpecRef"));
            copyIfAbsent(result, "acceptanceTestCommands",
                    artifacts.get("acceptanceTestCommands"));
            copyIfAbsent(result, "handoffDocPath", artifacts.get("handoffDocPath"));
        }

        // ---- checks ----
        Object checksObj = raw.get("checks");
        boolean legacyArrayChecks = false;
        if (checksObj instanceof Map<?, ?> checks) {
            copyIfAbsent(result, "passed", checks.get("passed"));
            copyIfAbsent(result, "accepted", checks.get("accepted"));
            Object resultsObj = checks.get("results");
            if (resultsObj instanceof List<?> items) {
                List<Map<String, Object>> normalizedChecks = new ArrayList<>();
                int passedCount = 0;
                int failedCount = 0;
                int skippedCount = 0;
                for (Object item : items) {
                    if (!(item instanceof Map<?, ?> m)) {
                        continue;
                    }
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", m.get("name") == null ? "" : String.valueOf(m.get("name")));
                    if (m.get("command") != null) {
                        entry.put("command", String.valueOf(m.get("command")));
                    }
                    if (m.containsKey("exitCode")) {
                        entry.put("exitCode", m.get("exitCode"));
                    }
                    String status = m.get("status") == null ? "UNKNOWN"
                            : String.valueOf(m.get("status")).trim().toUpperCase(Locale.ROOT);
                    entry.put("status", status);
                    if (m.get("summary") != null) {
                        entry.put("summary", String.valueOf(m.get("summary")));
                    }
                    entry.put("passed", "PASSED".equals(status));
                    if ("PASSED".equals(status)) {
                        passedCount++;
                    } else if ("FAILED".equals(status)) {
                        failedCount++;
                    } else if ("SKIPPED".equals(status)) {
                        skippedCount++;
                    }
                    normalizedChecks.add(entry);
                }
                if (!result.containsKey("checks")) {
                    result.put("checks", normalizedChecks);
                }
                if (!result.containsKey("passedCount")) {
                    result.put("passedCount", passedCount);
                }
                if (!result.containsKey("failedCount")) {
                    result.put("failedCount", failedCount);
                }
                if (!result.containsKey("skippedCount")) {
                    result.put("skippedCount", skippedCount);
                }
                if (stage == Stage.ACCEPTANCE && !result.containsKey("criteria")) {
                    List<Map<String, Object>> criteria = new ArrayList<>();
                    for (Map<String, Object> check : normalizedChecks) {
                        Map<String, Object> criterion = new LinkedHashMap<>();
                        criterion.put("name", check.get("name"));
                        criterion.put("passed", check.get("passed"));
                        if (check.get("summary") != null) {
                            criterion.put("note", check.get("summary"));
                        }
                        criteria.add(criterion);
                    }
                    result.put("criteria", criteria);
                }
                // checks.passed 缺失时可由 results 派生（不得直接当成功，仅用于计数展示）；
                // 若结果中显式 passed 缺失则不从 results 猜测。
            }
        } else if (checksObj instanceof List<?> list) {
            legacyArrayChecks = true;
            List<Map<String, Object>> normalizedChecks = new ArrayList<>();
            int passedCount = 0;
            int failedCount = 0;
            boolean allPassed = true;
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", m.get("name") == null ? "" : String.valueOf(m.get("name")));
                Object passedObj = m.get("passed");
                boolean passed = Boolean.TRUE.equals(passedObj)
                        || "true".equalsIgnoreCase(String.valueOf(passedObj));
                entry.put("passed", passed);
                if (m.get("note") != null) {
                    entry.put("note", String.valueOf(m.get("note")));
                }
                if (passed) {
                    passedCount++;
                } else {
                    failedCount++;
                    allPassed = false;
                }
                normalizedChecks.add(entry);
            }
            if (!result.containsKey("checks")) {
                result.put("checks", normalizedChecks);
            }
            if (!result.containsKey("passedCount")) {
                result.put("passedCount", passedCount);
            }
            if (!result.containsKey("failedCount")) {
                result.put("failedCount", failedCount);
            }
            if (!result.containsKey("passed")) {
                result.put("passed", allPassed);
            }
            if (stage == Stage.ACCEPTANCE && !result.containsKey("accepted")) {
                result.put("accepted", allPassed);
            }
        }

        // ---- remaining / handoff_hint ----
        Object remainingRaw = raw.get("remaining");
        if (remainingRaw instanceof List<?> list) {
            List<String> remaining = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    remaining.add(String.valueOf(item).trim());
                }
            }
            result.put("remaining", remaining);
        }
        Object hintRaw = raw.containsKey("handoff_hint") ? raw.get("handoff_hint")
                : raw.get("handoffHint");
        if (hintRaw != null && !String.valueOf(hintRaw).isBlank()) {
            String hint = String.valueOf(hintRaw).trim();
            if (hint.length() > HANDOFF_HINT_MAX) {
                hint = hint.substring(0, HANDOFF_HINT_MAX);
            }
            result.put("handoffHint", hint);
        }

        // ---- 阶段必填校验 ----
        String invalid = validate(job, result, raw, legacyArrayChecks);
        return new Normalized(result, invalid);
    }

    private String validate(Job job, Map<String, Object> result, Map<String, Object> raw,
            boolean legacyArrayChecks) {
        Stage stage = job.stage();
        if (stage == Stage.CODING) {
            boolean hasChanged = result.get("changed") instanceof Boolean;
            boolean hasNoChanges = result.get("noChanges") instanceof Boolean;
            if (!hasChanged && !hasNoChanges) {
                return "CODING 结果缺少 artifacts.changed（布尔值，表示是否有代码改动）";
            }
        } else if (stage == Stage.TESTING) {
            if (!(result.get("passed") instanceof Boolean)) {
                return "TESTING 结果缺少 checks.passed（布尔值，表示全部测试是否通过）";
            }
        } else if (stage == Stage.ACCEPTANCE) {
            if (!(result.get("accepted") instanceof Boolean)) {
                return "ACCEPTANCE 结果缺少 checks.accepted（布尔值，表示验收标准是否全部满足）";
            }
            String commitSha = result.get("commitSha") == null ? null
                    : String.valueOf(result.get("commitSha")).trim();
            if (commitSha == null || !SHA40.matcher(commitSha).matches()) {
                Optional<AiJobCommitResolver.CommitResolution> resolved =
                        AiJobCommitResolver.resolveCommitSha(job, repository, null, null);
                if (resolved.isPresent() && resolved.get().commitSha() != null
                        && SHA40.matcher(resolved.get().commitSha().trim()).matches()) {
                    result.put("commitSha", resolved.get().commitSha().trim());
                } else {
                    return "ACCEPTANCE 结果缺少 artifacts.commitSha（40 位提交哈希）";
                }
            } else {
                result.put("commitSha", commitSha.toLowerCase(Locale.ROOT));
            }
        }
        return null;
    }

    private static void copyIfAbsent(Map<String, Object> target, String key, Object value) {
        if (value == null) {
            return;
        }
        Object existing = target.get(key);
        if (existing != null && !(existing instanceof String s && s.isBlank())) {
            return;
        }
        target.put(key, value);
    }
}
