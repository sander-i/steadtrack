// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.Stage;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 平台 Prompt 渲染器（T-15 / §3.7）：新写精简拟人版，不迁移旧 prompts.py。
 *
 * <p>约定：第二人称、自然口语化短任务交代（目标 → 背景/参考文档 → 约束 → 交付）；
 * 结果键名原样列出（status/summary/artifacts/checks/remaining/handoff_hint 及内层必需键）；
 * 第一轮只给仓库相对路径 {@code docs\xxx.md}，命中上一轮「未找到文档」标记时下一轮才追加
 * 完整绝对路径；硬上限 64KB（{@code prompt-max-bytes}）。</p>
 */
@Service
public class AiJobPromptRenderer {

    public static final String NOT_FOUND_MARKER = "未找到文档";
    private static final Pattern DOC_REF_PATTERN =
            Pattern.compile("docs[\\\\/][A-Za-z0-9_\\-./\\\\]+\\.(?:md|markdown|txt)",
                    Pattern.CASE_INSENSITIVE);
    private static final List<String> NOT_FOUND_PHRASES =
            List.of("未找到文档", "找不到文档", "找不到该文档", "not found");

    private final AiProperties properties;

    public AiJobPromptRenderer(AiProperties properties) {
        this.properties = properties;
    }

    /** 渲染输入。 */
    public record PromptInput(
            Stage stage,
            String projectKey,
            String itemKey,
            String title,
            String description,
            String branch,
            String baseBranch,
            List<String> acceptanceCriteria,
            String workspacePath,
            String previousSummary,
            Map<String, Object> previousArtifacts,
            String transferContext,
            List<String> missingDocRefs,
            boolean includeAbsoluteDocPaths) {
    }

    /**
     * 从上一轮结果（summary/remaining/handoff_hint/errorMessage）检测「未找到文档」标记，
     * 返回命中的文档相对路径列表。
     */
    public static List<String> detectMissingDocs(Map<String, Object> previousResult) {
        if (previousResult == null || previousResult.isEmpty()) {
            return List.of();
        }
        StringBuilder text = new StringBuilder();
        appendText(text, previousResult.get("summary"));
        appendText(text, previousResult.get("handoff_hint"));
        appendText(text, previousResult.get("handoffHint"));
        appendText(text, previousResult.get("errorMessage"));
        Object remaining = previousResult.get("remaining");
        if (remaining instanceof List<?> list) {
            for (Object item : list) {
                appendText(text, item);
            }
        }
        String combined = text.toString();
        if (combined.isBlank()) {
            return List.of();
        }
        boolean marked = NOT_FOUND_PHRASES.stream()
                .anyMatch(p -> combined.toLowerCase().contains(p.toLowerCase()));
        if (!marked) {
            return List.of();
        }
        Set<String> refs = new LinkedHashSet<>();
        Matcher matcher = DOC_REF_PATTERN.matcher(combined);
        while (matcher.find()) {
            refs.add(normalizeRelative(matcher.group()));
        }
        return new ArrayList<>(refs);
    }

    /** 从输入文本（描述/上一轮摘要）提取 docs 相对路径。 */
    public static List<String> extractDocRefs(String... texts) {
        Set<String> refs = new LinkedHashSet<>();
        if (texts != null) {
            for (String text : texts) {
                if (text == null || text.isBlank()) {
                    continue;
                }
                Matcher matcher = DOC_REF_PATTERN.matcher(text);
                while (matcher.find()) {
                    refs.add(normalizeRelative(matcher.group()));
                }
            }
        }
        return new ArrayList<>(refs);
    }

    private static String normalizeRelative(String raw) {
        String normalized = raw.trim().replace('/', '\\');
        while (normalized.startsWith("\\")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    /** 相对路径转绝对路径：基于项目 workspacePath（Windows 风格路径）。 */
    public static String toAbsoluteDocPath(String workspacePath, String relativeDocPath) {
        if (workspacePath == null || workspacePath.isBlank()) {
            return relativeDocPath;
        }
        String base = workspacePath.trim();
        while (base.endsWith("\\") || base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "\\" + relativeDocPath;
    }

    /** 渲染 prompt 文本。 */
    public String render(PromptInput input) {
        Map<String, Object> full = new LinkedHashMap<>();
        String text = buildText(input);
        int maxBytes = Math.max(1024, properties.getExecutor().getPromptMaxBytes());
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            text = truncateUtf8(text, maxBytes - 40) + "\n…（prompt 超长已截断）";
        }
        return text;
    }

    private String buildText(PromptInput in) {
        Stage stage = in.stage() == null ? Stage.CODING : in.stage();
        String itemKey = safe(in.itemKey());
        StringBuilder sb = new StringBuilder();
        String description = truncate(safe(in.description()), 16000);
        switch (stage) {
            case CODING -> appendCoding(sb, in, itemKey, description);
            case TESTING -> appendTesting(sb, in, itemKey, description);
            case ACCEPTANCE -> appendAcceptance(sb, in, itemKey, description);
            default -> appendCoding(sb, in, itemKey, description);
        }
        return sb.toString().trim() + "\n";
    }

    private void appendHeader(StringBuilder sb, PromptInput in, String itemKey, String description) {
        sb.append("你好，麻烦你在指定的代码仓库里完成 ").append(itemKey);
        if (!safe(in.title()).isBlank()) {
            sb.append("「").append(safe(in.title())).append("」");
        }
        sb.append(" 这项工作的 ").append(stageLabel(in.stage())).append(" 阶段。\n");
        if (!description.isBlank()) {
            sb.append("\n需求背景：\n").append(description).append("\n");
        }
    }

    private void appendDocSection(StringBuilder sb, PromptInput in) {
        List<String> docRefs = extractDocRefs(safe(in.description()),
                safe(in.previousSummary()));
        sb.append("\n参考文档：\n");
        if (docRefs.isEmpty()) {
            sb.append("- 项目里的规范、约定和说明文档一般放在 docs 目录下（例如 `docs\\xxx.md`），"
                    + "请先自己在工作区里找一找相关文档再动手。\n");
        } else {
            Set<String> missing = new LinkedHashSet<>(in.missingDocRefs() == null
                    ? List.of() : in.missingDocRefs());
            for (String ref : docRefs) {
                boolean supplement = in.includeAbsoluteDocPaths() || missing.contains(ref);
                if (supplement && !safe(in.workspacePath()).isBlank()) {
                    sb.append("- `").append(ref).append("`（完整路径：`")
                            .append(toAbsoluteDocPath(in.workspacePath(), ref)).append("`）\n");
                } else {
                    sb.append("- `").append(ref).append("`\n");
                }
            }
            if (in.includeAbsoluteDocPaths() || !missing.isEmpty()) {
                sb.append("- 上面标注完整路径的文档上一轮没找到，这次请直接用该完整路径读取；其余文档请继续在工作区里查找。\n");
            }
        }
        sb.append("- 如果确实找不到某份文档，不要猜测内容，请在结果的 `summary` 或 `remaining` 里"
                + "写一行 `未找到文档：<相对路径>`，并说明你已经查过哪些位置。\n");
    }

    private void appendCoding(StringBuilder sb, PromptInput in, String itemKey,
            String description) {
        appendHeader(sb, in, itemKey, description);
        appendDocSection(sb, in);
        String branch = safe(in.branch()).isBlank() ? "agent/" + itemKey : in.branch();
        String baseBranch = safe(in.baseBranch()).isBlank() ? "main" : in.baseBranch();
        sb.append("\n改动要求：\n");
        sb.append("- 分支：从 `").append(baseBranch).append("` 切出并提交到 `").append(branch)
                .append("`（即 ").append(branch).append(" -> ").append(baseBranch).append("）。\n");
        sb.append("- 只修改完成本次需求真正相关的文件，不要顺手重构无关代码。\n");
        sb.append("- 不要改动密钥、CI 配置、部署脚本和凭据相关文件。\n");
        sb.append("- 没有代码改动也可以如实说明（`artifacts.changed=false`）。\n");
        sb.append("- 完成后请在本地提交并推送到 `").append(branch)
                .append("`，不要创建 MR（合并请求由平台后续流程处理）。\n");
        if (!safe(in.previousSummary()).isBlank()) {
            sb.append("- 上一轮的摘要：").append(truncate(safe(in.previousSummary()), 1500))
                    .append("\n");
        }
        if (in.previousArtifacts() != null && !in.previousArtifacts().isEmpty()) {
            sb.append("- 上一轮产物：").append(truncate(in.previousArtifacts().toString(), 1500))
                    .append("\n");
        }
        if (!safe(in.transferContext()).isBlank()) {
            sb.append("- 进度快照：").append(truncate(safe(in.transferContext()), 1500))
                    .append("\n");
        }
        appendResultSection(sb, "CODING", List.of(
                "`status`（正常完成填 `DONE`；产出可用但需要人工复核填 `NEEDS_REVIEW`）",
                "`summary`（用一两句自然话说清改了什么、怎么做的）",
                "`artifacts`：写清 `artifacts.changed`（是否有代码改动，必填）、"
                        + "`artifacts.changedFiles`（改动文件列表）、`artifacts.commitSha`"
                        + "（40 位提交号，已提交时填写）",
                "`checks`（有测试结果就写 `checks.passed` 和 `checks.results`，没有可留空）",
                "`remaining`（还没做完的事项，没有就给空数组）",
                "`handoff_hint`（有交接文档时写文档绝对路径加一行剩余目标摘要，没有就留空）"));
    }

    private void appendTesting(StringBuilder sb, PromptInput in, String itemKey,
            String description) {
        appendHeader(sb, in, itemKey, description);
        appendDocSection(sb, in);
        sb.append("\n测试要求：\n");
        sb.append("- 这是只读验证阶段：不要修改任何仓库文件，不要提交或推送。\n");
        sb.append("- 请先查看项目里的测试脚本、构建配置或 README，自己确定正确的测试命令后再运行"
                + "（例如按项目约定跑单元测试/集成测试，不要臆造命令）。\n");
        sb.append("- 记录实际执行的命令、退出码与结果，测试失败时把关键信息写进 `summary`。\n");
        if (!safe(in.previousSummary()).isBlank()) {
            sb.append("- 上一轮开发摘要：").append(truncate(safe(in.previousSummary()), 1500))
                    .append("\n");
        }
        if (!safe(in.transferContext()).isBlank()) {
            sb.append("- 进度快照：").append(truncate(safe(in.transferContext()), 1500))
                    .append("\n");
        }
        appendResultSection(sb, "TESTING", List.of(
                "`status`（`DONE` 或需要复核时的 `NEEDS_REVIEW`）",
                "`summary`（测试是否通过、执行了哪些命令）",
                "`checks`：必须写 `checks.passed`（布尔值，全部测试是否通过）和 `checks.results`"
                        + "（每项含 `name`、`command`、`exitCode`、`status`，状态取 PASSED/FAILED/SKIPPED/UNKNOWN）",
                "`artifacts`（有产物可填写，可不填）",
                "`remaining`（未完成事项，没有给空数组）",
                "`handoff_hint`（可选）"));
    }

    private void appendAcceptance(StringBuilder sb, PromptInput in, String itemKey,
            String description) {
        appendHeader(sb, in, itemKey, description);
        appendDocSection(sb, in);
        sb.append("\n验收要求：\n");
        sb.append("- 这是只读验收阶段：不要修改任何仓库文件，不要提交或推送。\n");
        if (in.acceptanceCriteria() != null && !in.acceptanceCriteria().isEmpty()) {
            sb.append("- 请逐条核对下面的验收标准，并说明每条是否满足：\n");
            for (String criterion : in.acceptanceCriteria()) {
                if (criterion != null && !criterion.isBlank()) {
                    sb.append("  - ").append(truncate(criterion.trim(), 1000)).append("\n");
                }
            }
        } else {
            sb.append("- 请根据需求描述自行梳理验收点并逐条核对是否满足。\n");
        }
        sb.append("- 请确认代码已经提交并推送，并在结果里给出完整的 40 位提交号。\n");
        if (!safe(in.previousSummary()).isBlank()) {
            sb.append("- 上一轮摘要：").append(truncate(safe(in.previousSummary()), 1500))
                    .append("\n");
        }
        if (!safe(in.transferContext()).isBlank()) {
            sb.append("- 进度快照：").append(truncate(safe(in.transferContext()), 1500))
                    .append("\n");
        }
        appendResultSection(sb, "ACCEPTANCE", List.of(
                "`status`（`DONE` 或需要复核时的 `NEEDS_REVIEW`）",
                "`summary`（验收结论与逐条核对结果）",
                "`checks`：必须写 `checks.accepted`（布尔值，验收标准是否全部满足）和 `checks.results`"
                        + "（每项含 `name`、`status`，状态取 PASSED/FAILED/SKIPPED/UNKNOWN）",
                "`artifacts`：必须写 `artifacts.commitSha`（40 位提交哈希）；有预览地址可写 `artifacts.previewUrl`，"
                        + "验收命令可写 `artifacts.acceptanceTestCommands`",
                "`remaining`（未完成事项，没有给空数组）",
                "`handoff_hint`（可选）"));
    }

    private void appendResultSection(StringBuilder sb, String stage, List<String> resultLines) {
        sb.append("\n交付方式：\n");
        sb.append("完成后请按下面的结构写结果（顶层键固定为 `status`、`summary`、`artifacts`、"
                + "`checks`、`remaining`、`handoff_hint`）：\n");
        for (String line : resultLines) {
            sb.append("- ").append(line).append("\n");
        }
        sb.append("- 如果执行失败或需要取消，不要提交完成结果，直接走失败回报（失败时请给出错误码和原因）。\n");
    }

    private static String stageLabel(Stage stage) {
        if (stage == null) {
            return "开发";
        }
        return switch (stage) {
            case CODING -> "开发";
            case TESTING -> "测试";
            case ACCEPTANCE -> "验收";
            default -> "开发";
        };
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static void appendText(StringBuilder sb, Object value) {
        if (value == null) {
            return;
        }
        sb.append(value).append('\n');
    }

    private static String truncateUtf8(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int end = Math.min(text.length(), maxBytes);
        while (end > 0 && text.substring(0, end).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            end -= Math.max(1, end / 10);
        }
        return text.substring(0, end);
    }
}
