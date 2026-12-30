package com.steadtrack.integration.core.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.integration.core.config.IntegrationWebhookProperties;
import com.steadtrack.integration.core.credential.CredentialVaultService;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionScopeType;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.HealthStatus;
import com.steadtrack.integration.core.registry.ProviderRegistry;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link WebhookAuthenticationFilter} 验签与防重放单测。
 */
class WebhookAuthenticationFilterTest {

    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");
    private static final String SECRET = "whsec_test_secret_123456";

    private IntegrationCoreRepository repository;
    private CredentialVaultService credentialVaultService;
    private WebhookAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        repository = mock(IntegrationCoreRepository.class);
        credentialVaultService = mock(CredentialVaultService.class);
        IntegrationWebhookProperties props = new IntegrationWebhookProperties();
        props.setMaxBodyBytes(4096);
        props.setTimestampWindowSeconds(300L);
        filter = new WebhookAuthenticationFilter(
                repository,
                credentialVaultService,
                new ProviderRegistry(),
                props,
                new ObjectMapper(),
                null,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void acceptsValidGitHubHmacSignatureAndRejectsTampered() throws Exception {
        ConnectionRecord conn = connection(1L, "gh-main", "SCM", "github", "v3");
        when(repository.findConnectionByKey("gh-main")).thenReturn(Optional.of(conn));
        when(credentialVaultService.resolveWebhookSecret(1L)).thenReturn(Optional.of(SECRET));

        byte[] body = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        String validSig = "sha256=" + hmacHex(SECRET, body);

        MockHttpServletRequest okReq = new MockHttpServletRequest("POST", "/api/v1/integrations/webhooks/github/gh-main");
        okReq.setContent(body);
        okReq.addHeader("X-Hub-Signature-256", validSig);
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter.doFilter(okReq, okRes, (r, s) -> passed.set(true));
        assertThat(passed).isTrue();
        assertThat(okRes.getStatus()).isEqualTo(200);

        MockHttpServletRequest badReq = new MockHttpServletRequest("POST", "/api/v1/integrations/webhooks/github/gh-main");
        badReq.setContent(body);
        badReq.addHeader("X-Hub-Signature-256", "sha256=deadbeef");
        MockHttpServletResponse badRes = new MockHttpServletResponse();
        AtomicBoolean badPassed = new AtomicBoolean(false);
        filter.doFilter(badReq, badRes, (r, s) -> badPassed.set(true));
        assertThat(badPassed).isFalse();
        assertThat(badRes.getStatus()).isEqualTo(401);
        assertThat(badRes.getContentAsString(StandardCharsets.UTF_8)).contains("10008");
    }

    @Test
    void acceptsValidGitLabToken() throws Exception {
        ConnectionRecord conn = connection(2L, "gl-main", "SCM", "gitlab", "v4");
        when(repository.findConnectionByKey("gl-main")).thenReturn(Optional.of(conn));
        when(credentialVaultService.resolveWebhookSecret(2L)).thenReturn(Optional.of(SECRET));

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/integrations/webhooks/gitlab/gl-main");
        req.setContent("{}".getBytes(StandardCharsets.UTF_8));
        req.addHeader("X-Gitlab-Token", SECRET);
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter.doFilter(req, res, (r, s) -> passed.set(true));
        assertThat(passed).isTrue();
    }

    @Test
    void validatesGiteeTimestampWindowAgainstReplay() throws Exception {
        ConnectionRecord conn = connection(3L, "gt-main", "SCM", "gitee", "v5");
        when(repository.findConnectionByKey("gt-main")).thenReturn(Optional.of(conn));
        when(credentialVaultService.resolveWebhookSecret(3L)).thenReturn(Optional.of(SECRET));

        String validTs = String.valueOf(NOW.toEpochMilli());
        String validToken = giteeSign(SECRET, validTs);
        MockHttpServletRequest okReq = new MockHttpServletRequest("POST", "/api/v1/integrations/webhooks/gitee/gt-main");
        okReq.setContent("{}".getBytes(StandardCharsets.UTF_8));
        okReq.addHeader("X-Gitee-Timestamp", validTs);
        okReq.addHeader("X-Gitee-Token", validToken);
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        AtomicBoolean okPassed = new AtomicBoolean(false);
        filter.doFilter(okReq, okRes, (r, s) -> okPassed.set(true));
        assertThat(okPassed).isTrue();

        // 过期时间戳（超过 300s 窗口）必须拒绝
        String staleTs = String.valueOf(NOW.minusSeconds(600).toEpochMilli());
        String staleToken = giteeSign(SECRET, staleTs);
        MockHttpServletRequest staleReq = new MockHttpServletRequest("POST", "/api/v1/integrations/webhooks/gitee/gt-main");
        staleReq.setContent("{}".getBytes(StandardCharsets.UTF_8));
        staleReq.addHeader("X-Gitee-Timestamp", staleTs);
        staleReq.addHeader("X-Gitee-Token", staleToken);
        MockHttpServletResponse staleRes = new MockHttpServletResponse();
        AtomicBoolean stalePassed = new AtomicBoolean(false);
        filter.doFilter(staleReq, staleRes, (r, s) -> stalePassed.set(true));
        assertThat(stalePassed).isFalse();
        assertThat(staleRes.getStatus()).isEqualTo(401);
    }

    @Test
    void rejectsOversizedWebhookPayload() throws Exception {
        MockHttpServletRequest bigReq = new MockHttpServletRequest("POST", "/api/v1/integrations/webhooks/github/gh-main");
        bigReq.setContent(new byte[5000]);
        MockHttpServletResponse bigRes = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter.doFilter(bigReq, bigRes, (r, s) -> passed.set(true));
        assertThat(passed).isFalse();
        assertThat(bigRes.getStatus()).isEqualTo(413);
    }

    private static ConnectionRecord connection(long id, String key, String domain, String vendor, String ver) {
        return new ConnectionRecord(
                id, key, null, ConnectionScopeType.GLOBAL, null,
                domain, vendor, ver, key, "https://example.test",
                Map.of(), null, Map.of(), null, null, null,
                true, HealthStatus.UNKNOWN, null, null,
                0L, 1L, 1L, NOW, NOW, List.of(), false, null, List.of());
    }

    private static String hmacHex(String secret, byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload));
    }

    private static String giteeSign(String secret, String timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String stringToSign = timestamp + "\n" + secret;
        String base64 = Base64.getEncoder().encodeToString(
                mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8)));
        return URLEncoder.encode(base64, StandardCharsets.UTF_8);
    }
}
