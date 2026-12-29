// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * AI 任务异常归一化指纹与脱敏预填构建器（STEADTRACK-73）。
 *
 * <p>采用确定性规则在「同项目 + 同阶段 + 同错误码」维度内，剔除动态任务 ID、时间戳、
 * 工作项 Key、临时文件名、用户/工作目录路径片段及十六进制短哈希后计算 SHA-256 前 16 位指纹，
 * 保证相似异常单稳定聚类、可解释、不依赖外部模型。</p>
 */
@Component
public class AiErrorFingerprint {

    /** 单条错误详情最大长度，防止超长堆栈撑爆 BUG 描述页。 */
    public static final int MAX_ERROR_DETAIL_LENGTH = 2000;
    /** 列表与弹窗展示的错误摘要最大长度。 */
    public static final int MAX_ERROR_SUMMARY_LENGTH = 240;
    /** 自动生成标题中错误摘要的最大长度。 */
    public static final int MAX_TITLE_SUMMARY_LENGTH = 90;
    /** 自动生成标题总长度上限（work_item.title 最大 200）。 */
    public static final int MAX_SUGGESTED_TITLE_LENGTH = 160;
    /** 归一化指纹截取长度（SHA-256 十六进制前 16 位）。 */
    public static final int FINGERPRINT_HEX_LENGTH = 16;

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Pattern ISO_OR_COMMON_TIMESTAMP = Pattern.compile(
            "\\b\\d{4}[-/]\\d{2}[-/]\\d{2}(?:[T\\s]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?"
                    + "(?:Z|[+-]\\d{2}:?\\d{2})?)?\\b");
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    private static final Pattern ITEM_KEY_PATTERN = Pattern.compile(
            "\\b(?!(?:UTF|SHA|TLS|SSL|HTTP|HTTPS|ISO|RFC|AES|RSA|MD|BASE|ERR|EXIT|WIN|JDK|JRE|NODE|ECMA)-)"
                    + "[A-Z][A-Z0-9]{1,15}-\\d+\\b");
    private static final Pattern LABELED_JOB_ID = Pattern.compile(
            "(?i)\\b(?:job[\\s_-]*id|job|task[\\s_-]*id|task)\\s*[:=#]?\\s*#?\\d+\\b");
    private static final Pattern CN_JOB_ID = Pattern.compile("任务\\s*#\\d+");
    private static final Pattern HASH_JOB_ID = Pattern.compile("(?<!\\w)#\\d+\\b");
    private static final Pattern WIN_USER_PATH = Pattern.compile(
            "(?i)[A-Z]:[\\\\/]+(?:Users|Documents and Settings)[\\\\/]+[^\\\\/'\"\\s]+[\\\\/]+"
                    + "(?:AppData[\\\\/]+(?:Local|Roaming)[\\\\/]+Temp[\\\\/]+)?");
    private static final Pattern WIN_WORKTREE_PATH = Pattern.compile(
            "(?i)[A-Z]:[\\\\/]+(?:[^\\\\/'\"\\s]+[\\\\/]+)*?steadtrack-wt[\\\\/]+[^\\\\/'\"\\s]+[\\\\/]*");
    private static final Pattern WIN_ABS_PATH = Pattern.compile(
            "(?i)[A-Z]:[\\\\/]+(?:[^\\\\/'\"\\s]+[\\\\/]+)+");
    private static final Pattern UNIX_USER_PATH = Pattern.compile(
            "(?i)/(?:Users|home)/[^/'\"\\s]+/");
    private static final Pattern UNIX_TMP_PATH = Pattern.compile(
            "(?i)/(?:private/tmp|var/folders|tmp)/(?:[^/'\"\\s]+/)*");
    private static final Pattern UNIX_WORK_PATH = Pattern.compile(
            "(?i)/(?:opt|srv|workspace|workspaces|work|data|app)/(?:[^/'\"\\s]+/)+");
    private static final Pattern TEMP_FILENAME = Pattern.compile(
            "(?i)\\b(?:steadtrack[-_])?(?:prompt|tmp|temp|work|exec|run)[-_][A-Za-z0-9_.-]+"
                    + "(?:\\.(?:txt|md|json|log|tmp|ps1|sh))?\\b");
    private static final Pattern DOT_TMP_FILENAME = Pattern.compile(
            "(?i)\\b[A-Za-z0-9_.-]+\\.tmp\\b");
    private static final Pattern HEX_PREFIXED = Pattern.compile(
            "(?i)\\b0x[0-9a-f]{4,}\\b");
    private static final Pattern HEX_HASH = Pattern.compile(
            "(?i)\\b(?=[0-9a-f]*[a-f])(?=[0-9a-f]*\\d)[0-9a-f]{7,64}\\b");
    private static final Pattern PID_OR_PORT = Pattern.compile(
            "(?i)\\b(pid|port)\\s*[:=]\\s*\\d+\\b");
    private static final Pattern LONG_NUMBER = Pattern.compile("\\b\\d{4,}\\b");
    private static final Pattern MULTI_WHITESPACE = Pattern.compile("\\s+");

    private final AiSanitizer sanitizer;

    public AiErrorFingerprint(AiSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    /**
     * 提取任务原始错误文本：优先 {@code errorMessage}，缺失时回退到 result 中的错误字段。
     */
    public String extractRawErrorText(Job job) {
        if (job == null) {
            return "";
        }
        if (job.errorMessage() != null && !job.errorMessage().isBlank()) {
            return job.errorMessage();
        }
        Object fromResult = job.result().get("errorMessage");
        if (fromResult != null && !String.valueOf(fromResult).isBlank()) {
            return String.valueOf(fromResult);
        }
        Object logTail = job.result().get("logTail");
        if (logTail != null && !String.valueOf(logTail).isBlank()) {
            return String.valueOf(logTail);
        }
        return "";
    }

    /**
     * 对错误详情执行脱敏并截断至 2000 字符上限。
     */
    public String sanitizeDetail(String rawErrorText) {
        if (rawErrorText == null || rawErrorText.isBlank()) {
            return "";
        }
        String masked = sanitizer.mask(rawErrorText).trim();
        if (masked.length() <= MAX_ERROR_DETAIL_LENGTH) {
            return masked;
        }
        return masked.substring(0, MAX_ERROR_DETAIL_LENGTH - 6) + "…（已截断）";
    }

    /**
     * 对单行错误摘要执行脱敏并截断，供列表展示使用。
     */
    public String sanitizeSummary(String rawErrorText) {
        String detail = sanitizeDetail(rawErrorText);
        if (detail.isEmpty()) {
            return "";
        }
        String singleLine = MULTI_WHITESPACE.matcher(detail).replaceAll(" ").trim();
        if (singleLine.length() <= MAX_ERROR_SUMMARY_LENGTH) {
            return singleLine;
        }
        return singleLine.substring(0, MAX_ERROR_SUMMARY_LENGTH - 1) + "…";
    }

    /**
     * 归一化错误文本：脱敏并替换动态字段（时间、UUID、工作项 Key、任务 ID、路径、临时文件、短哈希）。
     */
    public String normalizeErrorText(String rawErrorText) {
        if (rawErrorText == null || rawErrorText.isBlank()) {
            return "";
        }
        String text = sanitizer.mask(rawErrorText)
                .replace("\r\n", "\n")
                .replace('\r', '\n');
        text = ISO_OR_COMMON_TIMESTAMP.matcher(text).replaceAll("<TS>");
        text = UUID_PATTERN.matcher(text).replaceAll("<UUID>");
        text = TEMP_FILENAME.matcher(text).replaceAll("<TMP_FILE>");
        text = DOT_TMP_FILENAME.matcher(text).replaceAll("<TMP_FILE>");
        text = ITEM_KEY_PATTERN.matcher(text).replaceAll("<ITEM>");
        text = LABELED_JOB_ID.matcher(text).replaceAll("<JOB>");
        text = CN_JOB_ID.matcher(text).replaceAll("任务 <JOB>");
        text = HASH_JOB_ID.matcher(text).replaceAll("<JOB>");
        text = WIN_USER_PATH.matcher(text).replaceAll("<USER_PATH>/");
        text = WIN_WORKTREE_PATH.matcher(text).replaceAll("<WORKTREE>/");
        text = WIN_ABS_PATH.matcher(text).replaceAll("<PATH>/");
        text = UNIX_USER_PATH.matcher(text).replaceAll("<USER_PATH>/");
        text = UNIX_TMP_PATH.matcher(text).replaceAll("<TMP_PATH>/");
        text = UNIX_WORK_PATH.matcher(text).replaceAll("<PATH>/");
        text = HEX_PREFIXED.matcher(text).replaceAll("<HEX>");
        text = HEX_HASH.matcher(text).replaceAll("<HEX>");
        text = PID_OR_PORT.matcher(text).replaceAll("$1=<NUM>");
        text = LONG_NUMBER.matcher(text).replaceAll("<NUM>");
        return MULTI_WHITESPACE.matcher(text).replaceAll(" ").trim();
    }

    /**
     * 计算确定性归一化指纹（SHA-256 前 16 位十六进制小写）。
     *
     * <p>维度固定为：同项目 + 同阶段 + 同错误码 + 归一化错误文本。</p>
     */
    public String fingerprint(long projectId, Stage stage, String errorCode, String rawErrorText) {
        String stageKey = stage == null ? "UNKNOWN" : stage.name();
        String codeKey = normalizeErrorCode(errorCode);
        String normalized = normalizeErrorText(rawErrorText).toLowerCase(Locale.ROOT);
        String canonical = projectId + "|" + stageKey + "|" + codeKey + "|" + normalized;
        return AiPrecheckFingerprint.sha256(canonical).substring(0, FINGERPRINT_HEX_LENGTH);
    }

    /** 基于任务对象直接计算归一化指纹。 */
    public String fingerprint(Job job) {
        if (job == null) {
            return "";
        }
        return fingerprint(job.projectId(), job.stage(), job.errorCode(), extractRawErrorText(job));
    }

    /** 归一化错误码；空值统一用 {@code UNKNOWN} 表示。 */
    public static String normalizeErrorCode(String errorCode) {
        if (errorCode == null || errorCode.isBlank()) {
            return "UNKNOWN";
        }
        return errorCode.trim().toUpperCase(Locale.ROOT);
    }

    /** 提取用于默认标题展示的归一化错误核心摘要。 */
    public String buildCoreSummary(String rawErrorText) {
        String normalized = normalizeErrorText(rawErrorText);
        if (normalized.isEmpty()) {
            return "AI 任务执行异常";
        }
        if (normalized.length() <= MAX_TITLE_SUMMARY_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_TITLE_SUMMARY_LENGTH - 1) + "…";
    }

    /** 生成默认 BUG 标题：{@code [AI 异常][<阶段>/<错误码>] <归一化错误核心摘要>}。 */
    public String buildSuggestedTitle(Stage stage, String errorCode, String rawErrorText) {
        String stageName = stage == null ? "UNKNOWN" : stage.name();
        String codeName = normalizeErrorCode(errorCode);
        String summary = buildCoreSummary(rawErrorText);
        String title = "[AI 异常][" + stageName + "/" + codeName + "] " + summary;
        if (title.length() <= MAX_SUGGESTED_TITLE_LENGTH) {
            return title;
        }
        return title.substring(0, MAX_SUGGESTED_TITLE_LENGTH - 1) + "…";
    }

    /** 生成默认脱敏 Markdown 描述（白名单字段 + 关联任务清单表格）。 */
    public String buildSuggestedDescription(Job sourceJob, String sourceItemKey,
            String sourceItemTitle, String errorFingerprint, List<TaskTableRow> relatedRows) {
        String stageLabel = sourceJob.stage() == null ? "未知阶段" : sourceJob.stage().label();
        String stageName = sourceJob.stage() == null ? "UNKNOWN" : sourceJob.stage().name();
        String codeName = normalizeErrorCode(sourceJob.errorCode());
        String leaseOwner = sourceJob.leaseOwner() == null || sourceJob.leaseOwner().isBlank()
                ? "—" : sanitizer.mask(sourceJob.leaseOwner().trim());
        OffsetDateTime occurredAt = sourceJob.finishedAt() != null
                ? sourceJob.finishedAt() : sourceJob.updatedAt();
        String detail = sanitizeDetail(extractRawErrorText(sourceJob));
        if (detail.isEmpty()) {
            detail = "（无错误详情文本）";
        }
        // 避免错误文本内包含三个反引号破坏 Markdown 代码块结构。
        String safeDetail = detail.replace("```", "'''");
        String safeSourceTitle = sanitizer.maskAndTrim(
                sourceItemTitle == null ? "" : sourceItemTitle.trim(), 200);

        StringBuilder md = new StringBuilder();
        md.append("## 异常概览\n\n");
        md.append("- **首个异常任务**：#").append(sourceJob.id()).append('\n');
        md.append("- **来源工作项**：").append(safeInline(sourceItemKey));
        if (safeSourceTitle != null && !safeSourceTitle.isEmpty()) {
            md.append(' ').append(safeInline(safeSourceTitle));
        }
        md.append('\n');
        md.append("- **所属阶段**：").append(stageLabel).append("（").append(stageName).append("）\n");
        md.append("- **错误码**：`").append(codeName).append("`\n");
        md.append("- **执行器节点**：").append(safeInline(leaseOwner)).append('\n');
        md.append("- **发生时间**：").append(formatTime(occurredAt)).append('\n');
        md.append("- **归一化指纹**：`").append(safeInline(errorFingerprint)).append("`\n\n");

        md.append("## 错误详情摘要（已脱敏）\n\n");
        md.append("```text\n").append(safeDetail).append("\n```\n\n");

        md.append("## 待修复关联异常任务清单\n\n");
        md.append("| 任务 ID | 来源工作项 | 阶段 | 执行器节点 | 发生时间 | 状态 |\n");
        md.append("| --- | --- | --- | --- | --- | --- |\n");
        if (relatedRows != null) {
            for (TaskTableRow row : relatedRows) {
                String itemCell = safeTableCell(row.itemKey()
                        + (row.itemTitle() == null || row.itemTitle().isBlank()
                        ? "" : " " + sanitizer.maskAndTrim(row.itemTitle().trim(), 60)));
                String nodeCell = safeTableCell(row.leaseOwner() == null || row.leaseOwner().isBlank()
                        ? "—" : sanitizer.mask(row.leaseOwner().trim()));
                md.append("| #").append(row.jobId())
                        .append(" | ").append(itemCell)
                        .append(" | ").append(safeTableCell(row.stageLabel()))
                        .append(" | ").append(nodeCell)
                        .append(" | ").append(formatTime(row.occurredAt()))
                        .append(" | ").append(safeTableCell(statusLabel(row.status())))
                        .append(" |\n");
            }
        }
        return md.toString();
    }

    private static String formatTime(OffsetDateTime time) {
        if (time == null) {
            return "—";
        }
        return time.withOffsetSameInstant(SHANGHAI).format(TIME_FMT) + " +08:00";
    }

    private static String statusLabel(JobStatus status) {
        if (status == null) {
            return "—";
        }
        return switch (status) {
            case FAILED -> "失败";
            case WAITING_HUMAN -> "等待人工处理";
            case CANCELED -> "已取消";
            case SUCCEEDED -> "成功";
            case RUNNING -> "执行中";
            case QUEUED -> "排队中";
            case PRECHECKING -> "预检中";
            case WAITING_APPROVAL -> "等待发布确认";
        };
    }

    private static String safeInline(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static String safeTableCell(String text) {
        return safeInline(text).replace("|", "\\|");
    }

    /** 描述表格行数据（仅白名单字段）。 */
    public record TaskTableRow(
            long jobId,
            String itemKey,
            String itemTitle,
            String stageLabel,
            String leaseOwner,
            OffsetDateTime occurredAt,
            JobStatus status) {
    }
}
