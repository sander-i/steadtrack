package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ConfigSource;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfig;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.ProjectWorkspace;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * STEADTRACK-38 单测：项目工作区覆盖生效 precheckRules（GLOBAL/CUSTOM 均生效）、
 * DEFAULT 分支与工作区路径解析。
 */
class AiConfigServiceWorkspaceEffectiveTest {

    private static final long PROJECT_ID = 10L;

    private final AiRepository repository = mock(AiRepository.class);
    private final AiExecutorRegistry executorRegistry = mock(AiExecutorRegistry.class);
    private final AiProperties properties = new AiProperties();
    private AiConfigService service;

    @BeforeEach
    void setUp() {
        properties.setEnabled(true);
        when(repository.findGlobalConfig()).thenReturn(GlobalConfig.defaults());
        when(repository.listProjectConfigRows(anyBoolean(), anyLong())).thenReturn(List.of());
        when(repository.findItemOverride(anyLong())).thenReturn(Optional.empty());
        service = new AiConfigService(properties, repository, executorRegistry,
                mock(AiAuditService.class), mock(AiJobViewService.class),
                mock(AiPrecheckFingerprint.class), mock(PermissionService.class),
                mock(WorkItemQueryService.class));
    }

    @Test
    void workspaceMappingOverridesCustomPrecheckRulesAndEntersEffectiveConfig() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-20T09:00:00+08:00");
        PrecheckRules customRules = new PrecheckRules(List.of("BUG"), BigDecimal.valueOf(8), 3,
                List.of("kw"), List.of("ADD_FIELD"), "custom-url", "custom-id",
                "custom-preview");
        ProjectConfig saved = new ProjectConfig(PROJECT_ID, true, List.of(Stage.CODING), true,
                false, 2, 100, 1, customRules, 4L, 9L, now, ProjectConfigMode.CUSTOM, true,
                "0 0 3 * * *", Stage.TESTING, "ADD_FIELD");
        when(repository.findProjectConfig(PROJECT_ID)).thenReturn(Optional.of(saved));
        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.of(
                new ProjectWorkspace(1L, PROJECT_ID, "w", "/ws", " https://ws.example.com/git ", " 88 ",
                        "main", " https://ws.example.com/preview ", 1L, 1L, now)));

        ProjectConfig effective = service.effectiveProjectConfig(PROJECT_ID);

        PrecheckRules rules = effective.precheckRules();
        assertThat(rules.repositoryUrl()).isEqualTo("https://ws.example.com/git");
        assertThat(rules.gitlabProjectId()).isEqualTo("88");
        assertThat(rules.previewUrlTemplate()).isEqualTo("https://ws.example.com/preview");
        assertThat(rules.mappingConfigured()).isTrue();
        assertThat(rules.allowedTypes()).containsExactly("BUG");
        assertThat(rules.estimateThresholdHours()).isEqualByComparingTo("8");
        assertThat(rules.childThreshold()).isEqualTo(3);
        assertThat(rules.highRiskKeywords()).containsExactly("kw");
        assertThat(rules.allowedChangeCategories()).containsExactly("ADD_FIELD");
        assertThat(effective.enabled()).isTrue();
        assertThat(effective.maxConcurrency()).isEqualTo(2);
        assertThat(effective.cronExpression()).isEqualTo("0 0 3 * * *");
        assertThat(effective.defaultStage()).isEqualTo(Stage.TESTING);
        assertThat(effective.configMode()).isEqualTo(ProjectConfigMode.CUSTOM);
        assertThat(effective.version()).isEqualTo(4L);

        EffectiveConfig resolved = service.effective(PROJECT_ID, 55L);
        assertThat(resolved.precheckRules().repositoryUrl()).isEqualTo("https://ws.example.com/git");
        assertThat(resolved.precheckRules().gitlabProjectId()).isEqualTo("88");
        assertThat(resolved.precheckRules().previewUrlTemplate())
                .isEqualTo("https://ws.example.com/preview");
        assertThat(resolved.precheckRules().mappingConfigured()).isTrue();
        assertThat(resolved.source()).isEqualTo(ConfigSource.PROJECT_DEFAULT);
    }

    @Test
    void workspaceMappingOverridesGlobalModeAndBlankFieldsKeepMergedRules() {
        PrecheckRules globalRules = new PrecheckRules(List.of("REQUIREMENT", "BUG"),
                BigDecimal.valueOf(32), 7, List.of("g"), List.of("PAGE_ADJUST"), "g-url",
                "g-id", "g-prev");
        GlobalConfig global = new GlobalConfig(1L, List.of(Stage.CODING, Stage.TESTING), true,
                true, 1, 7200, 2, globalRules, false, "0 0 2 * * *", Stage.CODING,
                "NEW_FEATURE_LOW_RISK", 6L, 1L, OffsetDateTime.now(),
                GlobalConfig.defaults().runtimeConfig());
        when(repository.findGlobalConfig()).thenReturn(global);
        PrecheckRules savedRules = new PrecheckRules(List.of("BUG"), BigDecimal.valueOf(1), 1,
                List.of("s"), List.of("ADD_FIELD"), "s-url", "s-id", "s-prev");
        ProjectConfig saved = new ProjectConfig(PROJECT_ID, true, List.of(Stage.RELEASE), true,
                true, 9, 999, 9, savedRules, 2L, 1L, OffsetDateTime.now(),
                ProjectConfigMode.GLOBAL, false, "0 0 9 * * *", Stage.RELEASE, "ADD_FIELD");
        when(repository.findProjectConfig(PROJECT_ID)).thenReturn(Optional.of(saved));
        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.of(
                new ProjectWorkspace(1L, PROJECT_ID, "w", "", " w-url ", "  ", "",
                        " w-prev ", 1L, 1L, OffsetDateTime.now())));

        ProjectConfig effective = service.effectiveProjectConfig(PROJECT_ID);

        PrecheckRules rules = effective.precheckRules();
        assertThat(rules.repositoryUrl()).isEqualTo("w-url");
        assertThat(rules.gitlabProjectId()).isEqualTo("s-id");
        assertThat(rules.previewUrlTemplate()).isEqualTo("w-prev");
        assertThat(rules.allowedTypes()).containsExactly("REQUIREMENT", "BUG");
        assertThat(rules.estimateThresholdHours()).isEqualByComparingTo("32");
        assertThat(rules.childThreshold()).isEqualTo(7);
        assertThat(rules.highRiskKeywords()).containsExactly("g");
        assertThat(rules.allowedChangeCategories()).containsExactly("PAGE_ADJUST");
        assertThat(effective.stages()).containsExactly(Stage.CODING, Stage.TESTING);
        assertThat(effective.maxConcurrency()).isEqualTo(1);
        assertThat(effective.configMode()).isEqualTo(ProjectConfigMode.GLOBAL);
        assertThat(effective.cronExpression()).isEqualTo("0 0 2 * * *");
        assertThat(effective.defaultStage()).isEqualTo(Stage.CODING);
        assertThat(effective.enabled()).isTrue();
    }

    @Test
    void blankWorkspaceOrMissingWorkspaceKeepsOriginalRules() {
        PrecheckRules customRules = new PrecheckRules(List.of("BUG"), BigDecimal.valueOf(8), 3,
                List.of("kw"), List.of("ADD_FIELD"), "keep-url", "keep-id", "keep-preview");
        ProjectConfig saved = new ProjectConfig(PROJECT_ID, true, List.of(Stage.CODING), true,
                false, 2, 100, 1, customRules, 4L, 9L, OffsetDateTime.now(),
                ProjectConfigMode.CUSTOM, true, "0 0 3 * * *", Stage.TESTING, "ADD_FIELD");
        when(repository.findProjectConfig(PROJECT_ID)).thenReturn(Optional.of(saved));

        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.of(
                new ProjectWorkspace(1L, PROJECT_ID, "w", "/ws", "  ", "", " ", "", 1L, 1L,
                        OffsetDateTime.now())));
        PrecheckRules blankRules = service.effectiveProjectConfig(PROJECT_ID).precheckRules();
        assertThat(blankRules.repositoryUrl()).isEqualTo("keep-url");
        assertThat(blankRules.gitlabProjectId()).isEqualTo("keep-id");
        assertThat(blankRules.previewUrlTemplate()).isEqualTo("keep-preview");

        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.empty());
        PrecheckRules missingRules = service.effectiveProjectConfig(PROJECT_ID).precheckRules();
        assertThat(missingRules.repositoryUrl()).isEqualTo("keep-url");
        assertThat(missingRules.gitlabProjectId()).isEqualTo("keep-id");
        assertThat(missingRules.previewUrlTemplate()).isEqualTo("keep-preview");
    }

    @Test
    void projectBaseBranchPrefersTrimmedWorkspaceDefaultBranchElseFallback() {
        OffsetDateTime now = OffsetDateTime.now();
        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.of(
                new ProjectWorkspace(1L, PROJECT_ID, "w", "", "", "", "  release/v1  ", "",
                        1L, 1L, now)));
        assertThat(service.projectBaseBranch(PROJECT_ID, "main")).isEqualTo("release/v1");

        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.of(
                new ProjectWorkspace(1L, PROJECT_ID, "w", "", "", "", "   ", "", 1L, 1L, now)));
        assertThat(service.projectBaseBranch(PROJECT_ID, "main")).isEqualTo("main");
        assertThat(service.projectBaseBranch(PROJECT_ID, "develop")).isEqualTo("develop");

        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.empty());
        assertThat(service.projectBaseBranch(PROJECT_ID, "main")).isEqualTo("main");
    }

    @Test
    void projectWorkspacePathReturnsTrimmedPathOnlyWhenNonBlank() {
        OffsetDateTime now = OffsetDateTime.now();
        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.of(
                new ProjectWorkspace(1L, PROJECT_ID, "w", "  /srv/app  ", "", "", "", "",
                        1L, 1L, now)));
        assertThat(service.projectWorkspacePath(PROJECT_ID)).isEqualTo("/srv/app");

        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.of(
                new ProjectWorkspace(1L, PROJECT_ID, "w", "   ", "", "", "", "", 1L, 1L, now)));
        assertThat(service.projectWorkspacePath(PROJECT_ID)).isNull();

        when(repository.findProjectWorkspace(PROJECT_ID)).thenReturn(Optional.empty());
        assertThat(service.projectWorkspacePath(PROJECT_ID)).isNull();
    }
}
