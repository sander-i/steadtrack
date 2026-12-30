package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.repository.AiRepository;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiRuntimeSettingsTest {

    @Test
    void nullRuntimeConfigFallsBackToEnvironmentDefaults() {
        AiProperties properties = new AiProperties();
        properties.setLeaseSeconds(45);
        properties.setHeartbeatIntervalSeconds(10);
        properties.setExecutorHeartbeatTimeoutSeconds(30);
        properties.setPollIntervalMs(2500);
        properties.setMaxGlobalConcurrency(7);
        properties.setScheduleEnabled(false);
        properties.setScheduleTickMs(5000);
        properties.setScheduleMaxSlotsPerProject(4);

        AiRuntimeSettings.Effective effective =
                AiRuntimeSettings.effective(null, properties);

        assertThat(effective.leaseSeconds()).isEqualTo(45);
        assertThat(effective.heartbeatIntervalSeconds()).isEqualTo(10);
        assertThat(effective.executorHeartbeatTimeoutSeconds()).isEqualTo(30);
        assertThat(effective.pollIntervalMs()).isEqualTo(2500);
        assertThat(effective.maxGlobalConcurrency()).isEqualTo(7);
        assertThat(effective.scheduleEnabled()).isFalse();
        assertThat(effective.scheduleTickMs()).isEqualTo(5000);
        assertThat(effective.scheduleMaxSlotsPerProject()).isEqualTo(4);
    }

    @Test
    void persistedRuntimeFieldsOverridePropertiesIndividually() {
        AiProperties properties = new AiProperties();
        RuntimeConfig runtime = new RuntimeConfig(120, null, 50, 1500L, null, true, null, 3);

        AiRuntimeSettings.Effective effective =
                AiRuntimeSettings.effective(runtime, properties);

        assertThat(effective.leaseSeconds()).isEqualTo(120);
        assertThat(effective.heartbeatIntervalSeconds())
                .isEqualTo(properties.getHeartbeatIntervalSeconds());
        assertThat(effective.executorHeartbeatTimeoutSeconds()).isEqualTo(50);
        assertThat(effective.pollIntervalMs()).isEqualTo(1500);
        assertThat(effective.maxGlobalConcurrency())
                .isEqualTo(properties.getMaxGlobalConcurrency());
        assertThat(effective.scheduleEnabled()).isTrue();
        assertThat(effective.scheduleTickMs()).isEqualTo(properties.getScheduleTickMs());
        assertThat(effective.scheduleMaxSlotsPerProject()).isEqualTo(3);
    }

    @Test
    void effectiveReadsGlobalConfigFromRepositoryEachTime() {
        AiProperties properties = new AiProperties();
        AiRepository repository = mock(AiRepository.class);
        GlobalConfig config = new GlobalConfig(1L, List.of(Stage.CODING), true, true, 1, 7200,
                2, PrecheckRules.defaults(), false, "0 0 2 * * *", Stage.CODING,
                "NEW_FEATURE_LOW_RISK", 3L, 1L, OffsetDateTime.now(),
                new RuntimeConfig(100, 12, 40, 750L, 2, false, 2500L, 6));
        when(repository.findGlobalConfig()).thenReturn(config);
        AiRuntimeSettings settings = new AiRuntimeSettings(properties, repository);

        assertThat(settings.leaseSeconds()).isEqualTo(100);
        assertThat(settings.heartbeatIntervalSeconds()).isEqualTo(12);
        assertThat(settings.executorHeartbeatTimeoutSeconds()).isEqualTo(40);
        assertThat(settings.pollIntervalMs()).isEqualTo(750);
        assertThat(settings.maxGlobalConcurrency()).isEqualTo(2);
        assertThat(settings.scheduleEnabled()).isFalse();
        assertThat(settings.scheduleTickMs()).isEqualTo(2500);
        assertThat(settings.scheduleMaxSlotsPerProject()).isEqualTo(6);
        assertThat(settings.executorMode()).isEqualTo("REMOTE_AGENT");
    }

    @Test
    void executorModeFallsBackToPropertiesAndNormalizesCase() {
        AiProperties properties = new AiProperties();
        properties.getExecutor().setMode(" local_mock ");

        AiRuntimeSettings.Effective fromEnv =
                AiRuntimeSettings.effective(null, properties);
        assertThat(fromEnv.executorMode()).isEqualTo("LOCAL_MOCK");

        properties.getExecutor().setMode("");
        AiRuntimeSettings.Effective fallback =
                AiRuntimeSettings.effective(RuntimeConfig.empty(), properties);
        assertThat(fallback.executorMode()).isEqualTo("REMOTE_AGENT");
    }

    @Test
    void persistedExecutorModeOverridesPropertiesAndBlankFallsBack() {
        AiProperties properties = new AiProperties();
        properties.getExecutor().setMode("LOCAL_MOCK");

        RuntimeConfig remote = new RuntimeConfig(90, 10, 30, 800L, 2, true, 1200L, 4,
                "  remote_agent ");
        AiRuntimeSettings.Effective overridden =
                AiRuntimeSettings.effective(remote, properties);
        assertThat(overridden.executorMode()).isEqualTo("REMOTE_AGENT");

        RuntimeConfig blank = new RuntimeConfig(90, 10, 30, 800L, 2, true, 1200L, 4, "   ");
        AiRuntimeSettings.Effective fromEnv =
                AiRuntimeSettings.effective(blank, properties);
        assertThat(fromEnv.executorMode()).isEqualTo("LOCAL_MOCK");
    }

    @Test
    void effectiveReadsExecutorModeFromRepositoryEachTime() {
        AiProperties properties = new AiProperties();
        AiRepository repository = mock(AiRepository.class);
        GlobalConfig localMock = new GlobalConfig(1L, List.of(Stage.CODING), true, true, 1, 7200,
                2, PrecheckRules.defaults(), false, "0 0 2 * * *", Stage.CODING,
                "NEW_FEATURE_LOW_RISK", 1L, 1L, OffsetDateTime.now(),
                new RuntimeConfig(null, null, null, null, null, null, null, null,
                        "LOCAL_MOCK"));
        GlobalConfig remote = new GlobalConfig(1L, List.of(Stage.CODING), true, true, 1, 7200,
                2, PrecheckRules.defaults(), false, "0 0 2 * * *", Stage.CODING,
                "NEW_FEATURE_LOW_RISK", 2L, 1L, OffsetDateTime.now(),
                new RuntimeConfig(null, null, null, null, null, null, null, null,
                        "REMOTE_AGENT"));
        when(repository.findGlobalConfig()).thenReturn(localMock, remote);
        AiRuntimeSettings settings = new AiRuntimeSettings(properties, repository);

        assertThat(settings.executorMode()).isEqualTo("LOCAL_MOCK");
        assertThat(settings.executorMode()).isEqualTo("REMOTE_AGENT");
    }
}
