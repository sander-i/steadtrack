// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.CheckStatus;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.PrecheckCheck;
import com.steadtrack.ai.domain.AiModels.PrecheckResult;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.Stage;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 前置安全预检确定性规则引擎（STEADTRACK-31 §5）。
 *
 * <p>纯函数：不访问数据库、不调用模型、不依赖请求上下文，便于单测覆盖允许/阻断/变更失效。
 * 任一规则 BLOCK 则整体 BLOCK；触发任务时后端会重新执行同一套规则。</p>
 */
@Component
public class AiPrecheckEvaluator {

    /** 规则版本：规则语义或默认值变更时递增，随预检记录落库。 */
    public static final String RULE_VERSION = "2026-12-v1";

    /** 预检输入快照（全部决定结果的字段）。 */
    public record PrecheckInput(
            String itemType,
            String itemTitle,
            String itemDescription,
            boolean itemDeleted,
            String itemStateCategory,
            long itemId,
            long projectId,
            String projectKey,
            String projectStatus,
            boolean projectArchived,
            List<Long> relatedProjectIds,
            List<String> labels,
            String module,
            BigDecimal estimateHours,
            int childCount,
            List<String> crossProjectRefs,
            EffectiveConfig effective,
            String stageRaw,
            String changeCategory,
            Boolean bugSafeConfirmed,
            boolean executorAvailable,
            boolean activeJobExists) {
    }

    public record Evaluation(
            PrecheckResult result,
            List<PrecheckCheck> checks,
            Stage resolvedStage) {

        public List<PrecheckCheck> blocks() {
            return checks.stream().filter(c -> c.status() == CheckStatus.BLOCK).toList();
        }
    }

    /** 根据生效配置解析阶段：显式指定必须已启用且非已停用的 RELEASE；未指定取第一个已启用阶段。 */
    public Stage resolveStage(EffectiveConfig effective, String stageRaw) {
        if (stageRaw != null && !stageRaw.isBlank()) {
            Stage requested = Stage.parse(stageRaw);
            if (requested == null || requested == Stage.RELEASE
                    || !effective.stageEnabled(requested)) {
                return null;
            }
            return requested;
        }
        if (effective.stages() == null) {
            return null;
        }
        for (Stage stage : Stage.ORDER) {
            if (effective.stages().contains(stage)) {
                return stage;
            }
        }
        return null;
    }

    /** 执行全部硬阻断检查。 */
    public Evaluation evaluate(PrecheckInput in) {
        List<PrecheckCheck> checks = new ArrayList<>();
        EffectiveConfig effective = in.effective();
        PrecheckRules rules = effective.precheckRules() == null
                ? PrecheckRules.defaults() : effective.precheckRules();

        checkConfigEnabled(in, effective, checks);
        checkItemType(in, rules, checks);
        checkItemState(in, checks);
        checkProjectStatus(in, checks);
        checkProjectMapping(rules, checks);
        checkExecutor(in, checks);
        Stage resolvedStage = checkStage(in, effective, checks);
        checkActiveJob(in, checks);
        checkCrossProject(in, checks);
        checkLargeRequirement(in, rules, checks);
        checkHighRisk(in, rules, checks);
        checkChangeCategory(in, rules, checks);
        checkDescriptionAndAcceptance(in, checks);

        boolean blocked = checks.stream().anyMatch(c -> c.status() == CheckStatus.BLOCK);
        return new Evaluation(blocked ? PrecheckResult.BLOCK : PrecheckResult.PASS, checks,
                resolvedStage);
    }

    private void checkConfigEnabled(PrecheckInput in, EffectiveConfig effective,
            List<PrecheckCheck> checks) {
        if (!effective.projectEnabled()) {
            checks.add(PrecheckCheck.block("project_enabled", "项目 AI 自动化总开关未开启",
                    Map.of("projectEnabled", false)));
        } else {
            checks.add(PrecheckCheck.pass("project_enabled", "项目 AI 自动化总开关已开启",
                    Map.of("projectEnabled", true)));
        }
        if (!effective.enabled()) {
            String message = effective.itemEnabledOverride() != null
                    && !effective.itemEnabledOverride()
                    ? "当前需求已通过需求级覆盖关闭 AI 自动化"
                    : "当前需求未启用 AI 自动化";
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("itemEnabledOverride", effective.itemEnabledOverride());
            evidence.put("itemOverridden", effective.itemOverridden());
            checks.add(PrecheckCheck.block("item_enabled", message, evidence));
        } else {
            checks.add(PrecheckCheck.pass("item_enabled", "当前需求已启用 AI 自动化",
                    Map.of("itemOverridden", effective.itemOverridden())));
        }
    }

    private void checkItemType(PrecheckInput in, PrecheckRules rules, List<PrecheckCheck> checks) {
        String type = upper(in.itemType());
        if (!"REQUIREMENT".equals(type) && !"BUG".equals(type)) {
            checks.add(PrecheckCheck.block("item_type", "仅 REQUIREMENT / BUG 类型支持 AI 自动化",
                    Map.of("itemType", type == null ? "" : type)));
        } else {
            checks.add(PrecheckCheck.pass("item_type", "工作项类型支持 AI 自动化",
                    Map.of("itemType", type)));
        }
        List<String> allowed = rules.allowedTypes() == null ? List.of() : rules.allowedTypes();
        boolean allowedByConfig = allowed.stream().anyMatch(t -> type != null
                && type.equalsIgnoreCase(t == null ? "" : t.trim()));
        if (!allowedByConfig) {
            checks.add(PrecheckCheck.block("allowed_types", "项目预检规则未允许该工作项类型",
                    Map.of("itemType", type == null ? "" : type, "allowedTypes", allowed)));
        } else {
            checks.add(PrecheckCheck.pass("allowed_types", "工作项类型在项目允许范围内",
                    Map.of("itemType", type == null ? "" : type)));
        }
    }

    private void checkItemState(PrecheckInput in, List<PrecheckCheck> checks) {
        String category = lower(in.itemStateCategory());
        boolean terminal = "done".equals(category) || "canceled".equals(category)
                || "cancelled".equals(category);
        if (in.itemDeleted() || terminal) {
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("deleted", in.itemDeleted());
            evidence.put("stateCategory", category == null ? "" : category);
            checks.add(PrecheckCheck.block("item_state", "工作项已删除或处于终态，不允许触发 AI 自动化",
                    evidence));
        } else {
            checks.add(PrecheckCheck.pass("item_state", "工作项处于可执行状态",
                    Map.of("stateCategory", category == null ? "" : category)));
        }
    }

    private void checkProjectStatus(PrecheckInput in, List<PrecheckCheck> checks) {
        if (in.projectArchived() || "ARCHIVED".equalsIgnoreCase(in.projectStatus())) {
            checks.add(PrecheckCheck.block("project_status", "项目已归档，不允许触发 AI 自动化",
                    Map.of("projectStatus", in.projectStatus() == null ? "" : in.projectStatus())));
        } else {
            checks.add(PrecheckCheck.pass("project_status", "项目状态正常",
                    Map.of("projectStatus", in.projectStatus() == null ? "" : in.projectStatus())));
        }
    }

    private void checkProjectMapping(PrecheckRules rules, List<PrecheckCheck> checks) {
        if (!rules.mappingConfigured()) {
            List<String> missing = new ArrayList<>();
            if (isBlank(rules.repositoryUrl())) {
                missing.add("repositoryUrl");
            }
            if (isBlank(rules.gitlabProjectId())) {
                missing.add("gitlabProjectId");
            }
            if (isBlank(rules.previewUrlTemplate())) {
                missing.add("previewUrlTemplate");
            }
            checks.add(PrecheckCheck.block("project_mapping", "项目未配置代码仓库 / GitLab / 预览地址映射",
                    Map.of("missing", missing)));
        } else {
            checks.add(PrecheckCheck.pass("project_mapping", "项目代码仓库与预览映射已配置",
                    Map.of("gitlabProjectId", rules.gitlabProjectId())));
        }
    }

    private void checkExecutor(PrecheckInput in, List<PrecheckCheck> checks) {
        if (!in.executorAvailable()) {
            checks.add(PrecheckCheck.block("executor_available", "执行器离线且无可用执行器",
                    Map.of("available", false)));
        } else {
            checks.add(PrecheckCheck.pass("executor_available", "存在可用执行器",
                    Map.of("available", true)));
        }
    }

    private Stage checkStage(PrecheckInput in, EffectiveConfig effective,
            List<PrecheckCheck> checks) {
        Stage resolved = resolveStage(effective, in.stageRaw());
        if (resolved == null) {
            String message;
            if (in.stageRaw() != null && !in.stageRaw().isBlank()) {
                Stage requested = Stage.parse(in.stageRaw());
                if (requested == null) {
                    message = "阶段参数非法：" + in.stageRaw();
                } else if (requested == Stage.RELEASE) {
                    message = "RELEASE 阶段已停用，请到项目「发布」台通过联合迭代完成发布";
                } else {
                    message = "阶段未启用：" + requested.label();
                }
            } else {
                message = "当前需求未启用任何 AI 阶段";
            }
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("requestedStage", in.stageRaw());
            evidence.put("enabledStages", effective.stages() == null
                    ? List.of() : effective.stages().stream().map(Enum::name).toList());
            checks.add(PrecheckCheck.block("stage_enabled", message, evidence));
        } else {
            checks.add(PrecheckCheck.pass("stage_enabled", "阶段已启用：" + resolved.label(),
                    Map.of("stage", resolved.name())));
        }
        return resolved;
    }

    private void checkActiveJob(PrecheckInput in, List<PrecheckCheck> checks) {
        if (in.activeJobExists()) {
            checks.add(PrecheckCheck.block("active_job", "当前需求已有进行中的 AI 任务",
                    Map.of("activeJobExists", true)));
        } else {
            checks.add(PrecheckCheck.pass("active_job", "当前无进行中的 AI 任务",
                    Map.of("activeJobExists", false)));
        }
    }

    private void checkCrossProject(PrecheckInput in, List<PrecheckCheck> checks) {
        List<String> reasons = new ArrayList<>();
        List<Long> related = in.relatedProjectIds() == null ? List.of() : in.relatedProjectIds();
        List<Long> otherProjects = related.stream()
                .filter(id -> id != null && id != in.projectId())
                .distinct().toList();
        if (!otherProjects.isEmpty()) {
            reasons.add("存在跨项目父子关系");
        }
        List<String> refs = in.crossProjectRefs() == null ? List.of() : in.crossProjectRefs();
        if (!refs.isEmpty()) {
            reasons.add("引用了其他项目工作项：" + String.join(", ", refs));
        }
        String text = joinForSearch(in.itemTitle(), in.itemDescription(), in.module(),
                in.labels() == null ? "" : String.join(" ", in.labels()));
        List<String> hitMarkers = new ArrayList<>();
        for (String marker : AiModels.CROSS_PROJECT_MARKERS) {
            if (text.toLowerCase(Locale.ROOT).contains(marker.toLowerCase(Locale.ROOT))) {
                hitMarkers.add(marker);
            }
        }
        if (!hitMarkers.isEmpty()) {
            reasons.add("标题/描述/标签含跨项目标记：" + String.join(", ", hitMarkers));
        }
        if (!reasons.isEmpty()) {
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("otherProjectIds", otherProjects);
            evidence.put("crossProjectRefs", refs);
            evidence.put("markers", hitMarkers);
            checks.add(PrecheckCheck.block("cross_project",
                    "包含跨项目联通或依赖，必须转人工处理", evidence));
        } else {
            checks.add(PrecheckCheck.pass("cross_project", "未发现跨项目联通或依赖", Map.of()));
        }
    }

    private void checkLargeRequirement(PrecheckInput in, PrecheckRules rules,
            List<PrecheckCheck> checks) {
        List<String> reasons = new ArrayList<>();
        BigDecimal threshold = rules.estimateThresholdHours() == null
                ? BigDecimal.valueOf(16) : rules.estimateThresholdHours();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("estimateHours", in.estimateHours());
        evidence.put("estimateThresholdHours", threshold);
        if (in.estimateHours() != null && in.estimateHours().compareTo(threshold) > 0) {
            reasons.add("预估工时 " + in.estimateHours().stripTrailingZeros().toPlainString()
                    + " 小时超过阈值 " + threshold.stripTrailingZeros().toPlainString() + " 小时");
        }
        evidence.put("childCount", in.childCount());
        evidence.put("childThreshold", rules.childThreshold());
        if (in.childCount() > rules.childThreshold()) {
            reasons.add("子项数 " + in.childCount() + " 超过阈值 " + rules.childThreshold());
        }
        String text = joinForSearch(in.itemTitle(), in.itemDescription());
        List<String> epicMarkers = new ArrayList<>();
        for (String marker : AiModels.EPIC_MARKERS) {
            if (text.toLowerCase(Locale.ROOT).contains(marker.toLowerCase(Locale.ROOT))) {
                epicMarkers.add(marker);
            }
        }
        if (!epicMarkers.isEmpty()) {
            reasons.add("描述或标题标记为大型需求：" + String.join(", ", epicMarkers));
        }
        evidence.put("epicMarkers", epicMarkers);
        if (!reasons.isEmpty()) {
            evidence.put("reasons", reasons);
            checks.add(PrecheckCheck.block("large_requirement",
                    "大需求判定命中：" + String.join("；", reasons), evidence));
        } else {
            checks.add(PrecheckCheck.pass("large_requirement", "未命中大需求判定", evidence));
        }
    }

    private void checkHighRisk(PrecheckInput in, PrecheckRules rules, List<PrecheckCheck> checks) {
        String haystack = joinForSearch(in.itemTitle(), in.itemDescription(), in.module(),
                in.labels() == null ? "" : String.join(" ", in.labels()));
        String lower = haystack.toLowerCase(Locale.ROOT);
        List<String> keywords = rules.highRiskKeywords() == null ? List.of() : rules.highRiskKeywords();
        List<String> hits = new ArrayList<>();
        for (String keyword : keywords) {
            if (keyword != null && !keyword.isBlank()
                    && lower.contains(keyword.trim().toLowerCase(Locale.ROOT))) {
                hits.add(keyword.trim());
            }
        }
        if (!hits.isEmpty()) {
            checks.add(PrecheckCheck.block("high_risk",
                    "命中高风险关键词：" + String.join("、", hits), Map.of("hits", hits)));
        } else {
            checks.add(PrecheckCheck.pass("high_risk", "未命中高风险关键词", Map.of("hits", List.of())));
        }
    }

    private void checkChangeCategory(PrecheckInput in, PrecheckRules rules,
            List<PrecheckCheck> checks) {
        String type = upper(in.itemType());
        String category = in.changeCategory() == null || in.changeCategory().isBlank()
                ? null : in.changeCategory().trim().toUpperCase(Locale.ROOT);
        Set<String> known = AiModels.KNOWN_CHANGE_CATEGORIES;
        List<String> allowed = rules.allowedChangeCategories() == null
                ? List.of() : rules.allowedChangeCategories().stream()
                        .map(c -> c == null ? "" : c.trim().toUpperCase(Locale.ROOT)).toList();

        if ("BUG".equals(type)) {
            if (!Boolean.TRUE.equals(in.bugSafeConfirmed())) {
                checks.add(PrecheckCheck.block("change_category",
                        "BUG 必须确认「修复不影响正常业务」", Map.of("bugSafeConfirmed", false)));
                return;
            }
            if (category != null && (!known.contains(category) || !allowed.contains(category))) {
                checks.add(PrecheckCheck.block("change_category",
                        "改动的类别不在允许列表：" + category,
                        Map.of("changeCategory", category, "allowedChangeCategories", allowed)));
                return;
            }
            checks.add(PrecheckCheck.pass("change_category", "BUG 已确认不影响正常业务",
                    Map.of("bugSafeConfirmed", true, "changeCategory", category == null ? "" : category)));
            return;
        }

        if (category == null) {
            checks.add(PrecheckCheck.block("change_category",
                    "需求必须选择低风险改动类别", Map.of("changeCategory", "")));
            return;
        }
        if (!known.contains(category) || !allowed.contains(category)) {
            checks.add(PrecheckCheck.block("change_category",
                    "改动的类别不在允许列表：" + category,
                    Map.of("changeCategory", category, "allowedChangeCategories", allowed)));
            return;
        }
        checks.add(PrecheckCheck.pass("change_category", "改动类别属于允许的低风险范围",
                Map.of("changeCategory", category)));
    }

    private void checkDescriptionAndAcceptance(PrecheckInput in, List<PrecheckCheck> checks) {
        String description = in.itemDescription();
        if (isBlank(description)) {
            checks.add(PrecheckCheck.block("description_acceptance", "工作项描述为空，无法进行安全预检",
                    Map.of("descriptionBlank", true)));
            return;
        }
        boolean isRequirement = "REQUIREMENT".equals(upper(in.itemType()));
        if (isRequirement && !hasAcceptanceCriteria(description)) {
            checks.add(PrecheckCheck.block("description_acceptance",
                    "需求缺少可验证的验收标准（如「验收标准」「验收条件」或检查清单）",
                    Map.of("acceptanceMissing", true)));
            return;
        }
        checks.add(PrecheckCheck.pass("description_acceptance", "描述与验收条件完整",
                Map.of("hasAcceptanceCriteria", hasAcceptanceCriteria(description))));
    }

    /** 验收条件：显式验收标记或 Markdown 检查清单。 */
    public boolean hasAcceptanceCriteria(String description) {
        if (description == null) {
            return false;
        }
        String lower = description.toLowerCase(Locale.ROOT);
        for (String marker : AiModels.ACCEPTANCE_MARKERS) {
            if (lower.contains(marker.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return description.contains("- [ ]") || description.contains("- [x]")
                || description.contains("* [ ]") || description.contains("* [x]");
    }

    private static String joinForSearch(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part != null && !part.isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(part);
            }
        }
        return sb.toString();
    }

    private static String upper(String value) {
        return value == null ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String lower(String value) {
        return value == null ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
