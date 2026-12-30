package com.steadtrack.ai.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.ItemOverride;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfig;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.StageOverride;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AiModelsTest {

    @Test
    void defaultGlobalAndProjectConfigsMatchRequirement() {
        GlobalConfig global = GlobalConfig.defaults();
        assertThat(global.id()).isEqualTo(1L);
        assertThat(global.version()).isZero();
        assertThat(global.stages()).containsExactly(Stage.CODING, Stage.TESTING,
                Stage.ACCEPTANCE);
        assertThat(Stage.ACCEPTANCE.next()).isNull();
        assertThat(Stage.RELEASE.next()).isNull();
        assertThat(global.autoAdvance()).isTrue();
        assertThat(global.releaseRequireApproval()).isTrue();
        assertThat(global.maxConcurrency()).isEqualTo(1);
        assertThat(global.stageTimeoutSeconds()).isEqualTo(7200);
        assertThat(global.maxRetries()).isEqualTo(2);
        assertThat(global.cronEnabled()).isFalse();
        assertThat(global.cronExpression()).isEqualTo("0 0 2 * * *");
        assertThat(global.defaultStage()).isEqualTo(Stage.CODING);
        assertThat(global.defaultChangeCategory()).isEqualTo("NEW_FEATURE_LOW_RISK");
        assertThat(global.precheckRules()).isEqualTo(PrecheckRules.defaults());

        ProjectConfig project = ProjectConfig.defaults(9L);
        assertThat(project.projectId()).isEqualTo(9L);
        assertThat(project.enabled()).isFalse();
        assertThat(project.stages()).containsExactly(Stage.CODING, Stage.TESTING,
                Stage.ACCEPTANCE);
        assertThat(project.configMode()).isEqualTo(ProjectConfigMode.GLOBAL);
        assertThat(project.cronEnabled()).isFalse();
        assertThat(project.cronExpression()).isEqualTo("0 0 2 * * *");
        assertThat(project.defaultStage()).isEqualTo(Stage.CODING);
        assertThat(project.defaultChangeCategory()).isEqualTo("NEW_FEATURE_LOW_RISK");
        assertThat(project.withConfigMode(ProjectConfigMode.CUSTOM).configMode())
                .isEqualTo(ProjectConfigMode.CUSTOM);
    }

    @Test
    void legacyProjectConfigConstructorDefaultsToCustomAndDefaults() {
        ProjectConfig legacy = new ProjectConfig(9L, true, List.of(Stage.TESTING), false,
                false, 2, 3600, 1, PrecheckRules.defaults(), 3L, 5L, null);
        assertThat(legacy.configMode()).isEqualTo(ProjectConfigMode.CUSTOM);
        assertThat(legacy.cronEnabled()).isFalse();
        assertThat(legacy.cronExpression()).isEqualTo(AiModels.DEFAULT_CRON_EXPRESSION);
        assertThat(legacy.defaultStage()).isEqualTo(Stage.CODING);
        assertThat(legacy.defaultChangeCategory()).isEqualTo(AiModels.DEFAULT_CHANGE_CATEGORY);
        assertThat(legacy.enabled()).isTrue();
    }

    @Test
    void itemOverrideReportsBugSafeConfirmationAndOverrides() {
        ItemOverride inherited = new ItemOverride(1L, 2L, null,
                Map.of(Stage.CODING.name(), StageOverride.INHERIT), null, 0L, null, null, false);
        assertThat(inherited.hasAnyOverride()).isFalse();

        ItemOverride bugConfirmed = new ItemOverride(1L, 2L, null, Map.of(), null, 0L, null,
                null, true);
        assertThat(bugConfirmed.hasAnyOverride()).isTrue();

        ItemOverride disabled = new ItemOverride(1L, 2L, false, Map.of(), null, 0L, null, null,
                false);
        assertThat(disabled.hasAnyOverride()).isTrue();

        ItemOverride stageDisabled = new ItemOverride(1L, 2L, null,
                Map.of(Stage.CODING.name(), StageOverride.DISABLED), null, 0L, null, null, false);
        assertThat(stageDisabled.hasAnyOverride()).isTrue();

        ItemOverride legacy = new ItemOverride(1L, 2L, null, null, null, 0L, null, null);
        assertThat(legacy.bugSafeConfirmed()).isFalse();
        assertThat(legacy.hasAnyOverride()).isFalse();
    }

    @Test
    void modeAndTriggerParsingIsLenientWhereRequired() {
        assertThat(ProjectConfigMode.parse(null)).isNull();
        assertThat(ProjectConfigMode.parse(" ")).isNull();
        assertThat(ProjectConfigMode.parse("global")).isEqualTo(ProjectConfigMode.GLOBAL);
        assertThat(ProjectConfigMode.parse("custom")).isEqualTo(ProjectConfigMode.CUSTOM);
        assertThat(ProjectConfigMode.parse("other")).isNull();

        assertThat(AiModels.TriggerMode.parse(null)).isEqualTo(AiModels.TriggerMode.MANUAL);
        assertThat(AiModels.TriggerMode.parse("scheduled"))
                .isEqualTo(AiModels.TriggerMode.SCHEDULED);
        assertThat(AiModels.TriggerMode.parse("unknown"))
                .isEqualTo(AiModels.TriggerMode.MANUAL);
    }
}
