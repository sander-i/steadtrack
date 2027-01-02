package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.CheckStatus;
import com.steadtrack.ai.domain.AiModels.ConfigSource;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.PrecheckCheck;
import com.steadtrack.ai.domain.AiModels.PrecheckResult;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfig;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.service.AiPrecheckEvaluator.Evaluation;
import com.steadtrack.ai.service.AiPrecheckEvaluator.PrecheckInput;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 预检规则确定性单测：允许、硬阻断与配置/指纹变更失效（STEADTRACK-31 §5/§12）。
 */
class AiPrecheckEvaluatorTest {

    private final AiPrecheckEvaluator evaluator = new AiPrecheckEvaluator();

    @Test
    void passesLowRiskRequirementWithCompleteRules() {
        Evaluation evaluation = evaluator.evaluate(baseInput().build());
        assertThat(evaluation.result()).isEqualTo(PrecheckResult.PASS);
        assertThat(evaluation.blocks()).isEmpty();
        assertThat(evaluation.resolvedStage()).isEqualTo(Stage.CODING);
        assertThat(evaluation.checks()).extracting(PrecheckCheck::ruleKey)
                .contains("project_enabled", "item_type", "project_mapping",
                        "executor_available", "stage_enabled", "cross_project",
                        "large_requirement", "high_risk", "change_category",
                        "description_acceptance");
    }

    @Test
    void blocksLargeRequirementByEstimateHoursAndChildrenAndEpicMarker() {
        Evaluation hours = evaluator.evaluate(baseInput()
                .estimateHours(new BigDecimal("20")).build());
        assertThat(hours.result()).isEqualTo(PrecheckResult.BLOCK);
        assertThat(blockedKeys(hours)).contains("large_requirement");

        Evaluation boundary = evaluator.evaluate(baseInput()
                .estimateHours(new BigDecimal("16")).build());
        assertThat(boundary.result()).isEqualTo(PrecheckResult.PASS);

        Evaluation children = evaluator.evaluate(baseInput().childCount(6).build());
        assertThat(blockedKeys(children)).contains("large_requirement");

        Evaluation epic = evaluator.evaluate(baseInput().description("这是一个大型需求。\n验收标准：可用")
                .build());
        assertThat(blockedKeys(epic)).contains("large_requirement");
    }

    @Test
    void blocksCrossProjectMarkersRefsAndRelatedProjects() {
        Evaluation marker = evaluator.evaluate(baseInput()
                .title("实现跨项目联通接口")
                .build());
        assertThat(marker.result()).isEqualTo(PrecheckResult.BLOCK);
        assertThat(blockedKeys(marker)).contains("cross_project");

        Evaluation ref = evaluator.evaluate(baseInput().crossRefs(List.of("NAV-12")).build());
        assertThat(blockedKeys(ref)).contains("cross_project");

        Evaluation related = evaluator.evaluate(baseInput()
                .relatedProjectIds(List.of(1L, 2L)).build());
        assertThat(blockedKeys(related)).contains("cross_project");

        Evaluation sameProject = evaluator.evaluate(baseInput()
                .relatedProjectIds(List.of(1L)).build());
        assertThat(sameProject.result()).isEqualTo(PrecheckResult.PASS);
    }

    @Test
    void blocksHighRiskKeywordsInAnyField() {
        Evaluation title = evaluator.evaluate(baseInput().title("调整登录鉴权逻辑").build());
        assertThat(blockedKeys(title)).contains("high_risk");

        Evaluation labels = evaluator.evaluate(baseInput().labels(List.of("支付")).build());
        assertThat(blockedKeys(labels)).contains("high_risk");

        Evaluation customRule = evaluator.evaluate(baseInput()
                .rules(rules(List.of("自定义敏感词"))).title("包含自定义敏感词").build());
        assertThat(blockedKeys(customRule)).contains("high_risk");
    }

    @Test
    void requirementRequiresKnownAllowedChangeCategory() {
        Evaluation missing = evaluator.evaluate(baseInput().changeCategory(null).build());
        assertThat(blockedKeys(missing)).contains("change_category");

        Evaluation unknown = evaluator.evaluate(baseInput().changeCategory("REWRITE_CORE").build());
        assertThat(blockedKeys(unknown)).contains("change_category");

        Evaluation allowed = evaluator.evaluate(baseInput().changeCategory("PAGE_ADJUST").build());
        assertThat(allowed.result()).isEqualTo(PrecheckResult.PASS);

        Evaluation restricted = evaluator.evaluate(baseInput()
                .rules(new PrecheckRules(List.of("REQUIREMENT"), BigDecimal.valueOf(16), 5,
                        List.of("支付"), List.of("ADD_FIELD"), "https://git.example.com/repo", "42",
                        "https://preview.example.com/{itemKey}"))
                .changeCategory("PAGE_ADJUST").build());
        assertThat(blockedKeys(restricted)).contains("change_category");
    }

    @Test
    void bugRequiresSafeConfirmationAndAllowsNoCategory() {
        Evaluation unconfirmed = evaluator.evaluate(baseInput()
                .itemType("BUG").bugSafeConfirmed(false).changeCategory(null).build());
        assertThat(unconfirmed.result()).isEqualTo(PrecheckResult.BLOCK);
        assertThat(blockedKeys(unconfirmed)).contains("change_category");

        Evaluation nullConfirm = evaluator.evaluate(baseInput()
                .itemType("BUG").bugSafeConfirmed(null).build());
        assertThat(blockedKeys(nullConfirm)).contains("change_category");

        Evaluation confirmed = evaluator.evaluate(baseInput()
                .itemType("BUG").bugSafeConfirmed(true).changeCategory(null).build());
        assertThat(confirmed.result()).isEqualTo(PrecheckResult.PASS);
    }

    @Test
    void blocksUnsupportedItemTypeAndTask() {
        Evaluation task = evaluator.evaluate(baseInput().itemType("TASK").build());
        assertThat(task.result()).isEqualTo(PrecheckResult.BLOCK);
        assertThat(blockedKeys(task)).contains("item_type", "allowed_types");
    }

    @Test
    void blocksMissingMappingExecutorOfflineActiveJobAndDisabledConfig() {
        PrecheckRules noMapping = new PrecheckRules(List.of("REQUIREMENT", "BUG"),
                BigDecimal.valueOf(16), 5, List.of("支付"), List.of("ADD_FIELD", "PAGE_ADJUST"),
                "", "", "");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().rules(noMapping).build())))
                .contains("project_mapping");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().executorAvailable(false).build())))
                .contains("executor_available");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().activeJob(true).build())))
                .contains("active_job");

        EffectiveConfig projectOff = effective(true, false, Stage.ORDER);
        Evaluation projectBlocked = evaluator.evaluate(baseInput().effective(projectOff).build());
        assertThat(blockedKeys(projectBlocked)).contains("project_enabled");
        assertThat(projectBlocked.result()).isEqualTo(PrecheckResult.BLOCK);

        EffectiveConfig projectAndItemOff = effective(false, false, Stage.ORDER);
        Evaluation bothOff = evaluator.evaluate(baseInput().effective(projectAndItemOff).build());
        assertThat(blockedKeys(bothOff)).contains("project_enabled", "item_enabled");

        EffectiveConfig itemOff = new EffectiveConfig(1L, false, true, false, true, Stage.ORDER,
                ConfigSource.ITEM_OVERRIDE, Map.of(), true, true, 1, 7200,2,
                configuredRules(), projectConfig(true), null);
        Evaluation overrideOff = evaluator.evaluate(baseInput().effective(itemOff).build());
        assertThat(blockedKeys(overrideOff)).contains("item_enabled");
        assertThat(overrideOff.result()).isEqualTo(PrecheckResult.BLOCK);
    }

    @Test
    void blocksDisabledRequestedStageAndResolvesFirstEnabledStage() {
        EffectiveConfig onlyTest = effective(true, true, List.of(Stage.TESTING, Stage.RELEASE));
        Evaluation requestedCoding = evaluator.evaluate(baseInput().effective(onlyTest)
                .stageRaw("CODING").build());
        assertThat(blockedKeys(requestedCoding)).contains("stage_enabled");
        assertThat(requestedCoding.resolvedStage()).isNull();

        Evaluation auto = evaluator.evaluate(baseInput().effective(onlyTest).build());
        assertThat(auto.result()).isEqualTo(PrecheckResult.PASS);
        assertThat(auto.resolvedStage()).isEqualTo(Stage.TESTING);

        Evaluation none = evaluator.evaluate(baseInput()
                .effective(effective(true, true, List.of())).build());
        assertThat(blockedKeys(none)).contains("stage_enabled");

        Evaluation invalid = evaluator.evaluate(baseInput().stageRaw("DEPLOY").build());
        assertThat(blockedKeys(invalid)).contains("stage_enabled");
    }

    @Test
    void blocksTerminalDeletedArchivedAndMissingAcceptance() {
        assertThat(blockedKeys(evaluator.evaluate(baseInput().itemDeleted(true).build())))
                .contains("item_state");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().stateCategory("done").build())))
                .contains("item_state");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().stateCategory("canceled").build())))
                .contains("item_state");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().archived(true).build())))
                .contains("project_status");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().description("没有验收描述").build())))
                .contains("description_acceptance");
        assertThat(blockedKeys(evaluator.evaluate(baseInput().description("").build())))
                .contains("description_acceptance");

        Evaluation checklist = evaluator.evaluate(baseInput()
                .description("实现字段展示\n- [ ] 页面正常").build());
        assertThat(checklist.result()).isEqualTo(PrecheckResult.PASS);
    }

    @Test
    void rulesMappingAndDefaultsAreParsedTolerantly() {
        PrecheckRules defaults = PrecheckRules.defaults();
        assertThat(defaults.mappingConfigured()).isFalse();
        assertThat(defaults.allowedChangeCategories()).contains("ADD_FIELD");

        PrecheckRules parsed = PrecheckRules.fromMap(Map.of(
                "estimateThresholdHours", "8",
                "childThreshold", 3,
                "allowedTypes", List.of("BUG"),
                "repositoryUrl", "https://git.example.com/repo",
                "gitlabProjectId", "9",
                "previewUrlTemplate", "https://preview.example.com/{itemKey}"));
        assertThat(parsed.mappingConfigured()).isTrue();
        assertThat(parsed.estimateThresholdHours()).isEqualByComparingTo("8");
        assertThat(parsed.childThreshold()).isEqualTo(3);
        assertThat(parsed.allowedTypes()).containsExactly("BUG");
        assertThat(parsed.highRiskKeywords()).isEqualTo(defaults.highRiskKeywords());

        PrecheckRules bad = PrecheckRules.fromMap(Map.of(
                "estimateThresholdHours", "-1",
                "childThreshold", -2,
                "allowedTypes", "not-a-list"));
        assertThat(bad.estimateThresholdHours()).isEqualByComparingTo("16");
        assertThat(bad.childThreshold()).isEqualTo(5);
        assertThat(bad.allowedTypes()).containsExactly("REQUIREMENT", "BUG");
    }

    @Test
    void jobStatusAndStageHelpers() {
        assertThat(Stage.CODING.next()).isEqualTo(Stage.TESTING);
        assertThat(Stage.RELEASE.next()).isNull();
        assertThat(Stage.parse(" testing ")).isEqualTo(Stage.TESTING);
        assertThat(Stage.parse("unknown")).isNull();
        assertThat(AiModels.JobStatus.QUEUED.isActive()).isTrue();
        assertThat(AiModels.JobStatus.WAITING_HUMAN.isActive()).isFalse();
        assertThat(AiModels.JobStatus.WAITING_HUMAN.isTerminal()).isTrue();
        assertThat(AiModels.ProjectConfig.defaults(7L).enabled()).isFalse();
        assertThat(AiModels.ProjectConfig.defaults(7L).releaseRequireApproval()).isTrue();
        assertThat(AiModels.ProjectConfig.defaults(7L).maxRetries()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private static List<String> blockedKeys(Evaluation evaluation) {
        return evaluation.blocks().stream()
                .filter(c -> c.status() == CheckStatus.BLOCK)
                .map(PrecheckCheck::ruleKey).toList();
    }

    private static PrecheckRules configuredRules() {
        return new PrecheckRules(List.of("REQUIREMENT", "BUG"), BigDecimal.valueOf(16), 5,
                PrecheckRules.DEFAULT_RISK_KEYWORDS, PrecheckRules.DEFAULT_CHANGE_CATEGORIES,
                "https://git.example.com/group/app.git", "42",
                "https://preview.example.com/{projectKey}/{itemKey}");
    }

    private static PrecheckRules rules(List<String> keywords) {
        return new PrecheckRules(List.of("REQUIREMENT", "BUG"), BigDecimal.valueOf(16), 5,
                keywords, PrecheckRules.DEFAULT_CHANGE_CATEGORIES,
                "https://git.example.com/group/app.git", "42",
                "https://preview.example.com/{projectKey}/{itemKey}");
    }

    private static ProjectConfig projectConfig(boolean enabled) {
        return new ProjectConfig(1L, enabled, Stage.ORDER, true, true, 1, 7200, 2,
                configuredRules(), 1L, null, null);
    }

    private static EffectiveConfig effective(boolean enabled, boolean projectEnabled,
            List<Stage> stages) {
        return new EffectiveConfig(1L, enabled, projectEnabled, null, false, stages,
                ConfigSource.PROJECT_DEFAULT, Map.of(), true, true, 1, 7200, 2,
                configuredRules(), projectConfig(projectEnabled), null);
    }

    private static InputBuilder baseInput() {
        return new InputBuilder();
    }

    private static final class InputBuilder {
        private String itemType = "REQUIREMENT";
        private String title = "新增客户列表排序字段";
        private String description = "为列表新增排序字段展示。\n验收标准：列表可按创建时间排序。";
        private boolean itemDeleted;
        private String stateCategory = "todo";
        private long itemId = 11L;
        private long projectId = 1L;
        private String projectKey = "PAY";
        private String projectStatus = "ACTIVE";
        private boolean archived;
        private List<Long> relatedProjectIds = new ArrayList<>();
        private List<String> labels = new ArrayList<>(List.of("backend"));
        private String module = "order";
        private BigDecimal estimateHours = BigDecimal.valueOf(2);
        private int childCount;
        private List<String> crossRefs = new ArrayList<>();
        private EffectiveConfig effective = AiPrecheckEvaluatorTest.effective(true, true,
                Stage.ORDER);
        private PrecheckRules rules;
        private String stageRaw;
        private String changeCategory = "ADD_FIELD";
        private Boolean bugSafeConfirmed;
        private boolean executorAvailable = true;
        private boolean activeJob;

        InputBuilder itemType(String v) {
            this.itemType = v;
            return this;
        }

        InputBuilder title(String v) {
            this.title = v;
            return this;
        }

        InputBuilder description(String v) {
            this.description = v;
            return this;
        }

        InputBuilder itemDeleted(boolean v) {
            this.itemDeleted = v;
            return this;
        }

        InputBuilder stateCategory(String v) {
            this.stateCategory = v;
            return this;
        }

        InputBuilder archived(boolean v) {
            this.archived = v;
            return this;
        }

        InputBuilder relatedProjectIds(List<Long> v) {
            this.relatedProjectIds = new ArrayList<>(v);
            return this;
        }

        InputBuilder labels(List<String> v) {
            this.labels = new ArrayList<>(v);
            return this;
        }

        InputBuilder estimateHours(BigDecimal v) {
            this.estimateHours = v;
            return this;
        }

        InputBuilder childCount(int v) {
            this.childCount = v;
            return this;
        }

        InputBuilder crossRefs(List<String> v) {
            this.crossRefs = new ArrayList<>(v);
            return this;
        }

        InputBuilder effective(EffectiveConfig v) {
            this.effective = v;
            return this;
        }

        InputBuilder rules(PrecheckRules v) {
            this.rules = v;
            this.effective = new EffectiveConfig(1L, true, true, null, false,
                    this.effective.stages(), ConfigSource.PROJECT_DEFAULT, Map.of(), true, true,
                    1, 7200, 2, v,
                    new ProjectConfig(1L, true, this.effective.stages(), true, true, 1, 7200, 2,
                            v, 1L, null, null),
                    null);
            return this;
        }

        InputBuilder stageRaw(String v) {
            this.stageRaw = v;
            return this;
        }

        InputBuilder changeCategory(String v) {
            this.changeCategory = v;
            return this;
        }

        InputBuilder bugSafeConfirmed(Boolean v) {
            this.bugSafeConfirmed = v;
            return this;
        }

        InputBuilder executorAvailable(boolean v) {
            this.executorAvailable = v;
            return this;
        }

        InputBuilder activeJob(boolean v) {
            this.activeJob = v;
            return this;
        }

        PrecheckInput build() {
            return new PrecheckInput(itemType, title, description, itemDeleted, stateCategory,
                    itemId, projectId, projectKey, projectStatus, archived, relatedProjectIds,
                    labels, module, estimateHours, childCount, crossRefs, effective, stageRaw,
                    changeCategory, bugSafeConfirmed, executorAvailable, activeJob);
        }
    }
}
