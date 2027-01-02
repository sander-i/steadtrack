// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.NodeAuthRow;
import com.steadtrack.ai.service.AiExecutorRegistry.AuthFailureKind;
import com.steadtrack.ai.service.AiExecutorRegistry.AuthResult;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** T-04/T-06/T-08：REGENT 鉴权、401 五类原因与 token 宽限期单测。 */
class AiExecutorRegistryRegentAuthTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private AiRepository repository;
    private AiExecutorRegistry registry;

    @BeforeEach
    void setUp() {
        repository = mock(AiRepository.class);
        registry = new AiExecutorRegistry(new AiProperties(), repository,
                new AiRuntimeSettings(new AiProperties(), repository));
    }

    private AiExecutorRegistry registryWithRuntime() {
        AiProperties props = new AiProperties();
        AiRuntimeSettings settings = mock(AiRuntimeSettings.class);
        return new AiExecutorRegistry(props, repository, settings);
    }

    @Test
    void activeRegentTokenAuthenticatesWithProtocol() {
        String token = "regent-token-1234567890";
        when(repository.findNodeByTokenHash(AiExecutorRegistry.hashToken(token)))
                .thenReturn(Optional.of(new NodeAuthRow(7L, "node-a", "ONLINE", "REGENT", null,
                        null)));
        AuthResult result = registry.authenticateDetailed(token);
        assertThat(result.ok()).isTrue();
        assertThat(result.principal().regent()).isTrue();
        assertThat(result.principal().nodeName()).isEqualTo("node-a");
    }

    @Test
    void disabledNodeIsReportedWithDisabledReason() {
        String token = "regent-token-disabled";
        when(repository.findNodeByTokenHash(AiExecutorRegistry.hashToken(token)))
                .thenReturn(Optional.of(new NodeAuthRow(8L, "node-off", "DISABLED", "REGENT",
                        null, null)));
        AuthResult result = registry.authenticateDetailed(token);
        assertThat(result.ok()).isFalse();
        assertThat(result.failureKind()).isEqualTo(AuthFailureKind.DISABLED);
        assertThat(AiExecutorRegistry.authFailureMessage(result.failureKind(), result.nodeName()))
                .isEqualTo("执行节点已禁用：node-off，请联系管理员启用或重新签发令牌");
        assertThat(result.apiProtocol()).isEqualTo("REGENT");
    }

    @Test
    void deletedNodeTombstoneProducesDeletedMessage() {
        String token = "deleted-token";
        when(repository.findNodeByTokenHash(AiExecutorRegistry.hashToken(token)))
                .thenReturn(Optional.empty());
        when(repository.findNodeByPreviousTokenHash(AiExecutorRegistry.hashToken(token)))
                .thenReturn(Optional.empty());
        when(repository.findDeletedNodeNameByTokenHash(AiExecutorRegistry.hashToken(token)))
                .thenReturn(Optional.of("gone-node"));
        AuthResult result = registry.authenticateDetailed(token);
        assertThat(result.failureKind()).isEqualTo(AuthFailureKind.DELETED);
        assertThat(AiExecutorRegistry.authFailureMessage(result.failureKind(), result.nodeName()))
                .isEqualTo("执行节点已不存在：gone-node，请重新 enroll 注册节点");
    }

    @Test
    void previousTokenWithinGraceIsAcceptedAndExpiredGetsRotatedMessage() {
        String oldToken = "old-token-123456";
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        when(repository.findNodeByTokenHash(AiExecutorRegistry.hashToken(oldToken)))
                .thenReturn(Optional.empty());
        when(repository.findNodeByPreviousTokenHash(AiExecutorRegistry.hashToken(oldToken)))
                .thenReturn(Optional.of(new NodeAuthRow(9L, "node-r", "ONLINE", "REGENT",
                        AiExecutorRegistry.hashToken(oldToken), now.plusMinutes(5))));
        AuthResult within = registry.authenticateDetailed(oldToken);
        assertThat(within.ok()).isTrue();
        assertThat(within.principal().nodeId()).isEqualTo(9L);

        when(repository.findNodeByPreviousTokenHash(AiExecutorRegistry.hashToken(oldToken)))
                .thenReturn(Optional.of(new NodeAuthRow(9L, "node-r", "ONLINE", "REGENT",
                        AiExecutorRegistry.hashToken(oldToken), now.minusMinutes(1))));
        AuthResult expired = registry.authenticateDetailed(oldToken);
        assertThat(expired.failureKind()).isEqualTo(AuthFailureKind.TOKEN_ROTATED_EXPIRED);
        assertThat(AiExecutorRegistry.authFailureMessage(expired.failureKind(), "node-r"))
                .isEqualTo("令牌已轮换且超过 5 分钟宽限期：请改用最近一次 enroll 或 rotate 返回的新令牌");
    }

    @Test
    void missingAndUnknownTokensUseExactMessages() {
        AiExecutorRegistry r = registryWithRuntime();
        AuthResult missing = r.authenticateDetailed("  ");
        assertThat(missing.failureKind()).isEqualTo(AuthFailureKind.MISSING_TOKEN);
        assertThat(AiExecutorRegistry.authFailureMessage(missing.failureKind(), null))
                .isEqualTo("缺少 Authorization Bearer 令牌：请在请求头携带 Authorization: Bearer <节点令牌>");

        String unknown = "unknown-token";
        when(repository.findNodeByTokenHash(AiExecutorRegistry.hashToken(unknown)))
                .thenReturn(Optional.empty());
        when(repository.findNodeByPreviousTokenHash(AiExecutorRegistry.hashToken(unknown)))
                .thenReturn(Optional.empty());
        when(repository.findDeletedNodeNameByTokenHash(AiExecutorRegistry.hashToken(unknown)))
                .thenReturn(Optional.empty());
        AuthResult invalid = r.authenticateDetailed(unknown);
        assertThat(invalid.failureKind()).isEqualTo(AuthFailureKind.INVALID);
        assertThat(AiExecutorRegistry.authFailureMessage(invalid.failureKind(), null))
                .isEqualTo("令牌无效或已被吊销：未匹配到任何有效执行节点，请使用管理员重新签发的接入码或凭据重新 enroll");
    }
}
