// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.common.web.BadRequestException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agent 执行器节点平台化策略校验与时间窗口判定工具（STEADTRACK-51）。
 *
 * <p>集中维护以下规则：</p>
 * <ul>
 *   <li>节点并发上限 {@code maxConcurrency}（1..10）；</li>
 *   <li>执行时间窗口 {@code scheduleWindow}（如 {@code 22:00-08:00}、{@code 09:00-18:00}，
 *       支持跨午夜，空/ALL/24x7/00:00-24:00 表示全天）；</li>
 *   <li>结构化节点运行策略 {@code runtimeConfig}（执行模式、CLI 引擎、模型/推理强度、
 *       超时/重试/退避、可执行阶段白名单、合并集运行开关、项目标签亲和性、质量门禁、
 *       交付策略分级、工作空间策略、凭据引用别名）；</li>
 *   <li>配置 ETag 生成与敏感信息防落库校验。</li>
 * </ul>
 */
public final class AiNodePolicySupport {

    public static final int MIN_CONCURRENCY = 1;
    public static final int MAX_CONCURRENCY = 10;
    public static final String DEFAULT_TIMEZONE = "Asia/Shanghai";
    /** 推理强度默认值：auto 表示不传 --effort，跟随 CLI 自身默认强度。 */
    public static final String DEFAULT_REASONING_EFFORT = "auto";

    private static final Pattern WINDOW_PATTERN =
            Pattern.compile("^(\\d{2}):(\\d{2})\\s*-\\s*(\\d{2}):(\\d{2})$");
    private static final Pattern CREDENTIAL_REF_PATTERN =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,63}$");
    private static final Pattern SUSPECT_SECRET_PREFIX =
            Pattern.compile("^(glpat-|ghp_|gho_|github_pat_|sk-|xox[baprs]-|bearer\\s)",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,48}$");

    private static final Set<String> ALLOWED_EXECUTION_MODES = Set.of("auto-exec", "inbox-queue");
    private static final Set<String> ALLOWED_CLI_ENGINES = Set.of("agy", "claude", "codex");
    private static final Set<String> ALLOWED_REASONING_EFFORTS =
            Set.of("auto", "low", "medium", "high", "xhigh");
    private static final Set<String> ALLOWED_DELIVERY_STRATEGIES =
            Set.of("PUSH_ONLY", "CREATE_MR", "AUTO_MERGE_PREVIEW");
    private static final Set<String> ALLOWED_WORK_ROOT_POLICIES =
            Set.of("AUTO", "EXISTING_ONLY");

    private AiNodePolicySupport() {
    }

    /** 校验并返回节点最大并发数（默认 1，范围 1..10）。 */
    public static int validateMaxConcurrency(Integer raw, int fallback) {
        int value = raw == null ? fallback : raw;
        if (value < MIN_CONCURRENCY || value > MAX_CONCURRENCY) {
            throw new BadRequestException("节点并发上限需在 1–10 之间");
        }
        return value;
    }

    /**
     * 归一化执行时间窗口。
     *
     * <p>空串、ALL、24x7、00:00-24:00 均归一化为 {@code null}（表示全天允许）；
     * 非法格式抛出 400。</p>
     */
    public static String normalizeScheduleWindow(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()
                || "ALL".equalsIgnoreCase(trimmed)
                || "24X7".equalsIgnoreCase(trimmed)
                || "24H".equalsIgnoreCase(trimmed)
                || "00:00-24:00".equals(trimmed)) {
            return null;
        }
        ParsedWindow parsed = parseWindow(trimmed);
        return String.format("%02d:%02d-%02d:%02d",
                parsed.startMinutes() / 60, parsed.startMinutes() % 60,
                parsed.endMinutes() / 60, parsed.endMinutes() % 60);
    }

    /** 校验并归一化时区（空串回退 Asia/Shanghai）。 */
    public static String normalizeTimezone(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TIMEZONE;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64) {
            throw new BadRequestException("执行窗口时区名称不能超过 64 字符");
        }
        try {
            return ZoneId.of(trimmed).getId();
        } catch (Exception ex) {
            throw new BadRequestException("执行窗口时区非法：" + trimmed);
        }
    }

    /** 判断指定时刻是否处于节点允许执行的时间窗口内。 */
    public static boolean isWithinWindow(String scheduleWindow, String timezone, Instant now) {
        if (scheduleWindow == null || scheduleWindow.isBlank()) {
            return true;
        }
        String normalized;
        try {
            normalized = normalizeScheduleWindow(scheduleWindow);
        } catch (BadRequestException ex) {
            // 历史或异常数据兜底不阻断兼容，仅在写入口严格校验。
            return true;
        }
        if (normalized == null) {
            return true;
        }
        ParsedWindow parsed = parseWindow(normalized);
        ZoneId zoneId;
        try {
            zoneId = ZoneId.of(timezone == null || timezone.isBlank()
                    ? DEFAULT_TIMEZONE : timezone.trim());
        } catch (Exception ex) {
            zoneId = ZoneId.of(DEFAULT_TIMEZONE);
        }
        LocalTime localTime = ZonedDateTime.ofInstant(now == null ? Instant.now() : now, zoneId)
                .toLocalTime();
        int currentMinutes = localTime.getHour() * 60 + localTime.getMinute();
        int start = parsed.startMinutes();
        int end = parsed.endMinutes();
        if (start < end) {
            return currentMinutes >= start && currentMinutes < end;
        }
        // 跨午夜窗口，如 22:00-08:00：22:00..23:59 或 00:00..07:59
        return currentMinutes >= start || currentMinutes < end;
    }

    /** 判断字符串值是否疑似明文密钥或 Bearer 令牌。 */
    public static boolean looksLikeSecretValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        return SUSPECT_SECRET_PREFIX.matcher(raw.trim()).find();
    }

    /** 生成节点配置 ETag（供心跳响应与前端回显）。 */
    public static String configEtag(long nodeId, long configVersion) {
        long safeVersion = Math.max(1L, configVersion);
        return "\"node-" + nodeId + "-v" + safeVersion + "\"";
    }

    /**
     * 校验并归一化节点平台化运行策略（runtimeConfig）。
     *
     * <p>只保留受支持的安全白名单键，并严禁在凭据引用别名中写入明文密钥。</p>
     */
    public static Map<String, Object> normalizeRuntimeConfig(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of("reasoningEffort", DEFAULT_REASONING_EFFORT);
        }
        Map<String, Object> result = new LinkedHashMap<>();

        String executionMode = stringValue(raw.get("executionMode"));
        if (executionMode != null) {
            String lower = executionMode.toLowerCase(Locale.ROOT);
            if (!ALLOWED_EXECUTION_MODES.contains(lower)) {
                throw new BadRequestException("执行模式仅支持 auto-exec 或 inbox-queue");
            }
            result.put("executionMode", lower);
        }

        String cliEngine = stringValue(raw.get("cliEngine"));
        if (cliEngine != null) {
            String lower = cliEngine.toLowerCase(Locale.ROOT);
            if (!ALLOWED_CLI_ENGINES.contains(lower)) {
                throw new BadRequestException("CLI 引擎仅支持 agy、claude 或 codex");
            }
            result.put("cliEngine", lower);
        }

        String defaultModel = stringValue(raw.get("defaultModel"));
        if (defaultModel != null) {
            if (defaultModel.length() > 100) {
                throw new BadRequestException("默认模型名称不能超过 100 字符");
            }
            result.put("defaultModel", defaultModel);
        }

        String reasoningEffort = stringValue(raw.get("reasoningEffort"));
        if (reasoningEffort != null) {
            String lower = reasoningEffort.toLowerCase(Locale.ROOT);
            if (!ALLOWED_REASONING_EFFORTS.contains(lower)) {
                throw new BadRequestException("推理强度仅支持 auto、low、medium、high 或 xhigh");
            }
            result.put("reasoningEffort", lower);
        }

        Integer jobTimeoutMinutes = intValue(raw.get("jobTimeoutMinutes"), "单任务最大超时时间");
        if (jobTimeoutMinutes != null) {
            if (jobTimeoutMinutes < 1 || jobTimeoutMinutes > 1440) {
                throw new BadRequestException("单任务最大超时时间需在 1–1440 分钟之间");
            }
            result.put("jobTimeoutMinutes", jobTimeoutMinutes);
        }

        Integer maxRetries = intValue(raw.get("maxRetries"), "节点自动重试次数");
        if (maxRetries != null) {
            if (maxRetries < 0 || maxRetries > 10) {
                throw new BadRequestException("节点自动重试次数需在 0–10 之间");
            }
            result.put("maxRetries", maxRetries);
        }

        Integer retryBackoffSeconds = intValue(raw.get("retryBackoffSeconds"), "重试退避秒数");
        if (retryBackoffSeconds != null) {
            if (retryBackoffSeconds < 1 || retryBackoffSeconds > 3600) {
                throw new BadRequestException("重试退避秒数需在 1–3600 秒之间");
            }
            result.put("retryBackoffSeconds", retryBackoffSeconds);
        }

        List<String> allowedStages = parseStages(raw.get("allowedStages"));
        if (!allowedStages.isEmpty()) {
            result.put("allowedStages", allowedStages);
        }

        Boolean releaseRunsEnabled = booleanValue(raw.get("releaseRunsEnabled"), "发布运行开关");
        Boolean mergeRunsEnabled = booleanValue(raw.get("mergeRunsEnabled"), "合并集运行开关");
        Boolean effectiveReleaseRuns = releaseRunsEnabled != null ? releaseRunsEnabled : mergeRunsEnabled;
        if (effectiveReleaseRuns != null) {
            result.put("releaseRunsEnabled", effectiveReleaseRuns);
            result.put("mergeRunsEnabled", effectiveReleaseRuns);
        }

        List<String> projectTags = parseTags(raw.get("projectTags"), true, 20, "项目标签亲和性");
        if (!projectTags.isEmpty()) {
            result.put("projectTags", projectTags);
        }

        List<String> qualityGates = parseTags(raw.get("qualityGates"), false, 10, "必过质量门禁");
        if (!qualityGates.isEmpty()) {
            result.put("qualityGates", qualityGates);
        }

        String deliveryStrategy = stringValue(raw.get("deliveryStrategy"));
        if (deliveryStrategy != null) {
            String upper = deliveryStrategy.toUpperCase(Locale.ROOT);
            if (!ALLOWED_DELIVERY_STRATEGIES.contains(upper)) {
                throw new BadRequestException(
                        "交付策略仅支持 PUSH_ONLY、CREATE_MR 或 AUTO_MERGE_PREVIEW");
            }
            result.put("deliveryStrategy", upper);
        }

        String workRootPolicy = stringValue(raw.get("workRootPolicy"));
        if (workRootPolicy != null) {
            String upper = workRootPolicy.toUpperCase(Locale.ROOT);
            if (!ALLOWED_WORK_ROOT_POLICIES.contains(upper)) {
                throw new BadRequestException("工作空间策略仅支持 AUTO 或 EXISTING_ONLY");
            }
            result.put("workRootPolicy", upper);
        }

        String credentialRef = stringValue(raw.get("credentialRef"));
        if (credentialRef != null) {
            if (SUSPECT_SECRET_PREFIX.matcher(credentialRef).find()
                    || !CREDENTIAL_REF_PATTERN.matcher(credentialRef).matches()) {
                throw new BadRequestException(
                        "凭据引用别名仅允许环境变量或 Secret 名称（字母/数字/下划线/点/短横线），严禁填写明文密钥");
            }
            result.put("credentialRef", credentialRef);
        }

        result.putIfAbsent("reasoningEffort", DEFAULT_REASONING_EFFORT);
        return result;
    }

    /**
     * 为下发给执行器或返回前端的 runtimeConfig 补齐推理强度默认值。
     *
     * <p>历史节点未保存 reasoningEffort 时视为未手动填写，统一补 {@code auto}，
     * 保证执行器始终收到明确取值（auto 表示使用 CLI 默认强度）。</p>
     */
    public static Map<String, Object> withDefaultReasoningEffort(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of("reasoningEffort", DEFAULT_REASONING_EFFORT);
        }
        Object existing = raw.get("reasoningEffort");
        if (existing instanceof String text && !text.isBlank()) {
            return raw;
        }
        Map<String, Object> copy = new LinkedHashMap<>(raw);
        copy.put("reasoningEffort", DEFAULT_REASONING_EFFORT);
        return copy;
    }

    /** 从节点 runtimeConfig 读取可执行阶段白名单（空表示不限制）。 */
    public static List<String> allowedStages(Map<String, Object> runtimeConfig) {
        if (runtimeConfig == null || runtimeConfig.isEmpty()) {
            return List.of();
        }
        try {
            return parseStages(runtimeConfig.get("allowedStages"));
        } catch (BadRequestException ex) {
            return List.of();
        }
    }

    /**
     * 判断节点是否允许领取联合迭代发布运行（release run）及旧兼容合并运行。
     *
     * <p>显式列 {@code allowReleaseRuns == false} 优先禁止；其次查看 {@code runtimeConfig} 中的
     * {@code releaseRunsEnabled}/{@code mergeRunsEnabled}；均未显式关闭时仅允许未限制阶段
     * （{@code allowedStages} 为空）的节点领取。</p>
     */
    public static boolean releaseRunsAllowed(boolean columnAllowReleaseRuns,
            Map<String, Object> runtimeConfig) {
        if (!columnAllowReleaseRuns) {
            return false;
        }
        return mergeRunsAllowed(runtimeConfig);
    }

    /**
     * 从 {@code runtimeConfig} 判断节点是否允许领取合并/发布运行（兼容旧方法名）。
     *
     * <p>显式 {@code releaseRunsEnabled} 或 {@code mergeRunsEnabled} 布尔值优先；
     * 未配置时仅允许未限制阶段（{@code allowedStages} 为空）的节点领取，
     * 避免仅执行部分阶段的节点（如仅 CODING）绕过阶段白名单。</p>
     */
    public static boolean mergeRunsAllowed(Map<String, Object> runtimeConfig) {
        if (runtimeConfig == null || runtimeConfig.isEmpty()) {
            return true;
        }
        Object raw = runtimeConfig.containsKey("releaseRunsEnabled")
                ? runtimeConfig.get("releaseRunsEnabled")
                : runtimeConfig.get("mergeRunsEnabled");
        if (raw instanceof Boolean bool) {
            return bool;
        }
        if (raw != null) {
            String text = stringValue(raw);
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
        }
        return allowedStages(runtimeConfig).isEmpty();
    }

    /** 从节点 runtimeConfig 读取项目亲和性白名单（大写项目键，空表示不限制）。 */
    public static List<String> projectTags(Map<String, Object> runtimeConfig) {
        if (runtimeConfig == null || runtimeConfig.isEmpty()) {
            return List.of();
        }
        try {
            return parseTags(runtimeConfig.get("projectTags"), true, 20, "项目标签亲和性");
        } catch (BadRequestException ex) {
            return List.of();
        }
    }

    /** 节点当前是否允许自动领单（仅看执行模式：inbox-queue 仅人工队列，不自动领单）。 */
    public static boolean isInboxQueueMode(Map<String, Object> runtimeConfig) {
        if (runtimeConfig == null) {
            return false;
        }
        String mode = stringValue(runtimeConfig.get("executionMode"));
        return "inbox-queue".equalsIgnoreCase(mode);
    }

    private static ParsedWindow parseWindow(String text) {
        Matcher matcher = WINDOW_PATTERN.matcher(text);
        if (!matcher.matches()) {
            throw new BadRequestException("执行时间窗口格式需为 HH:mm-HH:mm（例如 22:00-08:00）");
        }
        int startHour = Integer.parseInt(matcher.group(1));
        int startMinute = Integer.parseInt(matcher.group(2));
        int endHour = Integer.parseInt(matcher.group(3));
        int endMinute = Integer.parseInt(matcher.group(4));
        if (startHour < 0 || startHour > 23 || startMinute < 0 || startMinute > 59) {
            throw new BadRequestException("执行窗口开始时间非法：" + text);
        }
        boolean endIs24 = (endHour == 24 && endMinute == 0);
        if (!endIs24 && (endHour < 0 || endHour > 23 || endMinute < 0 || endMinute > 59)) {
            throw new BadRequestException("执行窗口结束时间非法：" + text);
        }
        int startMinutes = startHour * 60 + startMinute;
        int endMinutes = endIs24 ? 24 * 60 : endHour * 60 + endMinute;
        if (startMinutes == endMinutes) {
            throw new BadRequestException("执行窗口开始与结束时间不能相同，全天请留空");
        }
        return new ParsedWindow(startMinutes, endMinutes);
    }

    private static List<String> parseStages(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new BadRequestException("可执行阶段白名单需为数组");
        }
        Set<String> set = new LinkedHashSet<>();
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            String text = String.valueOf(item).trim();
            if (text.isEmpty()) {
                continue;
            }
            Stage stage = Stage.parse(text);
            if (stage == null) {
                throw new BadRequestException("未知阶段：" + text);
            }
            set.add(stage.name());
        }
        return new ArrayList<>(set);
    }

    private static List<String> parseTags(Object raw, boolean upper, int maxItems, String label) {
        if (raw == null) {
            return List.of();
        }
        List<?> list;
        if (raw instanceof List<?> rawList) {
            list = rawList;
        } else if (raw instanceof String str) {
            String[] parts = str.split("[,，\\s]+");
            List<String> split = new ArrayList<>();
            for (String p : parts) {
                if (!p.isBlank()) {
                    split.add(p.trim());
                }
            }
            list = split;
        } else {
            throw new BadRequestException(label + "需为字符串数组");
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            String text = String.valueOf(item).trim();
            if (text.isEmpty()) {
                continue;
            }
            if (upper) {
                text = text.toUpperCase(Locale.ROOT);
            }
            if (!TAG_PATTERN.matcher(text).matches()) {
                throw new BadRequestException(label + "包含非法标识：" + text);
            }
            result.add(text);
            if (result.size() > maxItems) {
                throw new BadRequestException(label + "不能超过 " + maxItems + " 项");
            }
        }
        return new ArrayList<>(result);
    }

    private static String stringValue(Object raw) {
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? null : text;
    }

    private static Boolean booleanValue(Object raw, String label) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean bool) {
            return bool;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        if ("true".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text)) {
            return false;
        }
        throw new BadRequestException(label + "必须为布尔值 true 或 false");
    }

    private static Integer intValue(Object raw, String label) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.intValue();
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ex) {
            throw new BadRequestException(label + "必须为整数");
        }
    }

    private record ParsedWindow(int startMinutes, int endMinutes) {
    }
}
