package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.GlobalConfig;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.RuntimeConfig;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.repository.AiRepository;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * STEADTRACK-64：{@link AiTargetNodeResolver} 目标节点保留与回退策略单元测试。
 */
class AiTargetNodeResolverTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private AiRepository repository;
    private AiProperties properties;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        properties = new AiProperties();
        properties.getExecutor().setMode(AiModels.EXECUTOR_MODE_REMOTE_AGENT);
        properties.getExecutor().setNodeName("local-mock");
    }

    @Test
    void returnsNoneWhenAllCandidatesBlankOrNull() {
        AiTargetNodeResolver.Resolution res = AiTargetNodeResolver.resolve(
                repository, properties, null, "   ", "");

        assertThat(res.targetNode()).isNull();
        assertThat(res.retained()).isFalse();
        assertThat(res.fallbackToAny()).isFalse();
        assertThat(res.notice()).isNull();
    }

    @Test
    void selectsFirstNonBlankCandidateAndRetainsOnlineNode() {
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "ONLINE", Map.of(),
                        OffsetDateTime.now(SHANGHAI), 0, true)));

        AiTargetNodeResolver.Resolution res = AiTargetNodeResolver.resolve(
                repository, properties, "  ", " win-gemini ", "worker-02");

        assertThat(res.targetNode()).isEqualTo("win-gemini");
        assertThat(res.retained()).isTrue();
        assertThat(res.fallbackToAny()).isFalse();
        assertThat(res.notice()).isNull();
    }

    @Test
    void retainsNodeWhenManualOverrideOnlineEvenIfHeartbeatOffline() {
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "OFFLINE", Map.of(), null, 0, true,
                        "ONLINE", 1L, OffsetDateTime.now(SHANGHAI), "人工标在线")));

        AiTargetNodeResolver.Resolution res = AiTargetNodeResolver.resolve(
                repository, properties, "win-gemini");

        assertThat(res.targetNode()).isEqualTo("win-gemini");
        assertThat(res.retained()).isTrue();
        assertThat(res.notice()).isNull();
    }

    @Test
    void releasesHeartbeatOfflineNodeAfterGracePeriodAndRetainsWithinGrace() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        // 超过默认 heartbeatTimeout(45s) + offlineGrace(60s) = 105s，应自动释放
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "OFFLINE", Map.of(),
                        now.minusSeconds(120), 0, false)));

        AiTargetNodeResolver.Resolution expired = AiTargetNodeResolver.resolve(
                repository, properties, "win-gemini");

        assertThat(expired.targetNode()).isNull();
        assertThat(expired.retained()).isFalse();
        assertThat(expired.fallbackToAny()).isTrue();
        assertThat(expired.releaseReasonCode()).isEqualTo("NODE_HEARTBEAT_OFFLINE");
        assertThat(expired.notice()).contains("win-gemini").contains("超过宽限期");

        // 刚离线 60s（在 45+60=105s 宽限期内），暂时保留绑定
        when(repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new ExecutorNode(14L, "win-gemini", "OFFLINE", Map.of(),
                        now.minusSeconds(60), 0, false)));

        AiTargetNodeResolver.Resolution grace = AiTargetNodeResolver.resolve(
                repository, properties, "win-gemini");

        assertThat(grace.targetNode()).isEqualTo("win-gemini");
        assertThat(grace.retained()).isTrue();
        assertThat(grace.fallbackToAny()).isFalse();
        assertThat(grace.notice()).contains("win-gemini").contains("宽限期内");
    }

    @Test
    void fallsBackToAnyNodeWhenDisabledOrManuallyOfflineOrMissing() {
        when(repository.findNodeByName("disabled-node")).thenReturn(Optional.of(
                new ExecutorNode(1L, "disabled-node", "DISABLED", Map.of(), null, 0, false)));
        AiTargetNodeResolver.Resolution disabled = AiTargetNodeResolver.resolve(
                repository, properties, "disabled-node");
        assertThat(disabled.targetNode()).isNull();
        assertThat(disabled.fallbackToAny()).isTrue();
        assertThat(disabled.notice()).contains("disabled-node").contains("已禁用");

        when(repository.findNodeByName("manual-off")).thenReturn(Optional.of(
                new ExecutorNode(2L, "manual-off", "ONLINE", Map.of(),
                        OffsetDateTime.now(SHANGHAI), 0, true,
                        "OFFLINE", 1L, OffsetDateTime.now(SHANGHAI), "维护")));
        AiTargetNodeResolver.Resolution manualOffline = AiTargetNodeResolver.resolve(
                repository, properties, "manual-off");
        assertThat(manualOffline.targetNode()).isNull();
        assertThat(manualOffline.fallbackToAny()).isTrue();
        assertThat(manualOffline.notice()).contains("manual-off").contains("手动下线");

        when(repository.findNodeByName("gone-node")).thenReturn(Optional.empty());
        AiTargetNodeResolver.Resolution missing = AiTargetNodeResolver.resolve(
                repository, properties, "gone-node");
        assertThat(missing.targetNode()).isNull();
        assertThat(missing.fallbackToAny()).isTrue();
        assertThat(missing.notice()).contains("gone-node").contains("已不存在");
    }

    @Test
    void retainsLocalMockNodeInStaticAndRuntimeOverrideModes() {
        when(repository.findNodeByName("local-mock")).thenReturn(Optional.empty());

        // 1) 静态配置为 LOCAL_MOCK
        properties.getExecutor().setMode(AiModels.EXECUTOR_MODE_LOCAL_MOCK);
        AiTargetNodeResolver.Resolution staticMock = AiTargetNodeResolver.resolve(
                repository, properties, "local-mock");
        assertThat(staticMock.targetNode()).isEqualTo("local-mock");
        assertThat(staticMock.retained()).isTrue();
        assertThat(staticMock.notice()).isNull();

        // 2) 静态配置为 REMOTE_AGENT，但全局运行时配置切换为 LOCAL_MOCK
        properties.getExecutor().setMode(AiModels.EXECUTOR_MODE_REMOTE_AGENT);
        RuntimeConfig runtime = new RuntimeConfig(null, null, null, null, null, null, null, null,
                AiModels.EXECUTOR_MODE_LOCAL_MOCK);
        GlobalConfig global = new GlobalConfig(1L, List.of(Stage.CODING), true, true,
                1, 7200, 2, PrecheckRules.defaults(), false, null, Stage.CODING,
                "NEW_FEATURE_LOW_RISK", 1L, 1L, OffsetDateTime.now(SHANGHAI), runtime);
        when(repository.findGlobalConfig()).thenReturn(global);

        AiTargetNodeResolver.Resolution runtimeMock = AiTargetNodeResolver.resolve(
                repository, properties, "local-mock");
        assertThat(runtimeMock.targetNode()).isEqualTo("local-mock");
        assertThat(runtimeMock.retained()).isTrue();
        assertThat(runtimeMock.notice()).isNull();
    }
}
