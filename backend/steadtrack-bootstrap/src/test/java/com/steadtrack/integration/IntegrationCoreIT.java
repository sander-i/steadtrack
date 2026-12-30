package com.steadtrack.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.integration.core.binding.CicdTriggerPolicyService;
import com.steadtrack.integration.core.credential.CredentialVaultService;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import com.steadtrack.integration.core.webhook.WebhookInboxService;
import com.steadtrack.support.ApiTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Phase 1 集成治理内核端到端集成测试（Testcontainers PostgreSQL 16）。
 */
class IntegrationCoreIT extends ApiTestSupport {

    @Autowired private WebhookInboxService inbox;
    @Autowired private CredentialVaultService vault;
    @Autowired private IntegrationCoreRepository repository;
    @Autowired private TransactionTemplate transactions;
    @Autowired private CicdTriggerPolicyService policies;

    private static final String TEST_MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @DynamicPropertySource
    static void registerIntegrationProps(DynamicPropertyRegistry registry) {
        registry.add("steadtrack.integrations.crypto.master-key", () -> TEST_MASTER_KEY);
        registry.add("steadtrack.integrations.plugins.auto-load-on-startup", () -> "false");
    }

    @Test
    void connectionCredentialBindingPolicyAndWebhookFlow() throws Exception {
        String adminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        String projectKey = "INTCORE";

        ResponseEntity<String> projResp = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(Map.of("key", projectKey, "name", "Integration Test Project"), adminToken));
        assertThat(projResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        long projectId = body(projResp).path("data").path("id").asLong();

        String webhookSecret = "it_whsec_987654321";
        String plainPat = "ghp_superSecretPlainTokenValueForIt";

        // 1. 创建 GLOBAL GitHub 连接（含 Webhook Secret）
        ResponseEntity<String> createConnResp = exchange("/api/v1/integrations/connections",
                HttpMethod.POST,
                jsonEntity(Map.of(
                        "connectionKey", "it-gh-" + projectId,
                        "scopeType", "GLOBAL",
                        "domain", "SCM",
                        "vendor", "github",
                        "apiVersion", "v3",
                        "name", "IT GitHub",
                        "baseUrl", "https://api.github.com",
                        "webhookSecret", webhookSecret), adminToken));
        assertThat(createConnResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode connData = body(createConnResp).path("data");
        long connId = connData.path("id").asLong();
        String connKey = connData.path("connectionKey").asText();
        assertThat(connData.path("hasWebhookSecret").asBoolean()).isTrue();

        // 2. 写入加密凭据并断言数据库密文不含明文 Token
        ResponseEntity<String> credResp = exchange(
                "/api/v1/integrations/connections/" + connId + "/credential",
                HttpMethod.PUT,
                jsonEntity(Map.of("authType", "PAT", "secret", plainPat, "scopes", List.of("repo")), adminToken));
        assertThat(credResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        byte[] storedCipher = jdbcTemplate.queryForObject(
                "SELECT ciphertext FROM integration_credential WHERE connection_id = ?",
                byte[].class, connId);
        assertThat(storedCipher).isNotNull().isNotEmpty();
        assertThat(new String(storedCipher, StandardCharsets.UTF_8)).doesNotContain(plainPat);

        // 3. 项目绑定
        ResponseEntity<String> bindResp = exchange(
                "/api/v1/projects/" + projectKey + "/integrations/bindings",
                HttpMethod.POST,
                jsonEntity(Map.of("connectionId", connId, "domain", "SCM", "bindingRole", "PRIMARY",
                        "externalRef", "org/steadtrack-it"), adminToken));
        assertThat(bindResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // 4. Webhook 入站：合法签名 202 + 重复投递幂等去重 + 错误签名 401
        String payload = "{\"ref\":\"refs/heads/main\"}";
        String sig = "sha256=" + hmacHex(webhookSecret, payload.getBytes(StandardCharsets.UTF_8));
        HttpHeaders whHeaders = new HttpHeaders();
        whHeaders.setContentType(MediaType.APPLICATION_JSON);
        whHeaders.add("X-GitHub-Event", "push");
        whHeaders.add("X-GitHub-Delivery", "deliv-" + connId);
        whHeaders.add("X-Hub-Signature-256", sig);

        ResponseEntity<String> wh1 = exchange(
                "/api/v1/integrations/webhooks/github/" + connKey,
                HttpMethod.POST, new HttpEntity<>(payload, whHeaders));
        assertThat(wh1.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(body(wh1).path("data").path("duplicate").asBoolean()).isFalse();

        ResponseEntity<String> wh2 = exchange(
                "/api/v1/integrations/webhooks/github/" + connKey,
                HttpMethod.POST, new HttpEntity<>(payload, whHeaders));
        assertThat(wh2.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(body(wh2).path("data").path("duplicate").asBoolean()).isTrue();

        HttpHeaders badHeaders = new HttpHeaders();
        badHeaders.setContentType(MediaType.APPLICATION_JSON);
        badHeaders.add("X-Hub-Signature-256", "sha256=bad");
        ResponseEntity<String> whBad = exchange(
                "/api/v1/integrations/webhooks/github/" + connKey,
                HttpMethod.POST, new HttpEntity<>(payload, badHeaders));
        assertThat(whBad.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM integration_webhook_inbox WHERE connection_id = ?", Long.class, connId))
                .isEqualTo(1L);
        long inboxId = jdbcTemplate.queryForObject(
                "SELECT id FROM integration_webhook_inbox WHERE connection_id = ? AND status = 'IGNORED'",
                Long.class, connId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT headers_redacted::text FROM integration_webhook_inbox WHERE id = ?", String.class, inboxId))
                .doesNotContain(sig);
        jdbcTemplate.update("""
                UPDATE integration_webhook_inbox SET status = 'PENDING', received_at = now() - interval '2 minutes'
                WHERE id = ?
                """, inboxId);
        transactions.executeWithoutResult(status -> {
            assertThat(repository.claimPendingWebhook(inboxId)).isPresent();
            var blocked = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> transactions.execute(tx -> repository.claimPendingWebhook(inboxId).isEmpty()));
            assertThat(blocked.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join()).isTrue();
        });
        inbox.recoverPending();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM integration_webhook_inbox WHERE id = ?", String.class, inboxId))
                .isEqualTo("IGNORED");
        boolean present = vault.refreshWithAdvisoryLock(connId, record -> record.isPresent());
        assertThat(present).isTrue();
    }

    @Test
    void scopeChangesControlBindingAndEnvironmentPolicies() {
        String admin = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        long projectId = createProject("INTACCESS", admin);
        long otherId = createProject("INTOTHER", admin);
        String connections = "/api/v1/integrations/connections";
        String project = "/api/v1/projects/INTACCESS/integrations";
        String other = "/api/v1/projects/INTOTHER/integrations";
        var created = exchange(connections, HttpMethod.POST, jsonEntity(Map.of(
                "connectionKey", "it-cicd", "name", "CI", "domain", "CICD", "vendor", "test",
                "apiVersion", "v1", "baseUrl", "https://ci.example.test", "scopeType", "PROJECT_RESTRICTED",
                "allowedProjectIds", List.of(projectId)), admin));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long id = body(created).path("data").path("id").asLong();
        String url = connections + "/" + id;
        assertThat(body(exchange(connections + "?projectKey=INTOTHER", HttpMethod.GET, emptyEntity(admin)))
                .path("data").findValuesAsText("connectionKey")).doesNotContain("it-cicd");
        var request = jsonEntity(Map.of("connectionId", id, "domain", "CICD", "externalRef", "deploy/api"), admin);
        var denied = exchange(other + "/bindings", HttpMethod.POST, request);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(denied).path("code").asInt()).isEqualTo(10010);
        var binding = exchange(project + "/bindings", HttpMethod.POST, request);
        assertThat(binding.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long bindingId = body(binding).path("data").path("id").asLong();
        var policy = exchange(project + "/cicd-policies", HttpMethod.PUT, jsonEntity(Map.of(
                "bindingId", bindingId, "envKey", "PROD", "allowedRoles", List.of("OWNER"),
                "allowedUserIds", List.of(42), "allowedJobPatterns", List.of("deploy/**")), admin));
        assertThat(policy.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(policy).path("data").path("envKey").asText()).isEqualTo("prod");
        assertThat(body(policy).path("data").path("allowedUserIds").get(0).asLong()).isEqualTo(42);
        var actor = new com.steadtrack.common.security.SteadTrackPrincipal(1L, "admin", true);
        assertThat(policies.canTrigger(projectId, bindingId, "prod", "deploy/api", actor)).isTrue();
        assertThat(policies.canTrigger(otherId, bindingId, "prod", "deploy/api", actor)).isFalse();
        assertThat(exchange(url, HttpMethod.DELETE, emptyEntity(admin)).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        var changed = patch(url, Map.of("scopeType", "PROJECT_OWNED", "ownerProjectKey", "INTOTHER"),
                created.getHeaders().getETag(), admin);
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(changed).path("data").path("ownerProjectId").asLong()).isEqualTo(otherId);
        assertThat(policies.canTrigger(projectId, bindingId, "prod", "deploy/api", actor)).isFalse();
        var global = patch(url, Map.of("scopeType", "GLOBAL"), changed.getHeaders().getETag(), admin);
        assertThat(global.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(global).path("data").path("ownerProjectId").isNull()).isTrue();
        var updated = patch(project + "/bindings/" + bindingId, Map.of("externalRef", "deploy/ui"),
                binding.getHeaders().getETag(), admin);
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(updated).path("data").path("externalRef").asText()).isEqualTo("deploy/ui");
        assertThat(exchange(project + "/bindings/" + bindingId, HttpMethod.DELETE, emptyEntity(admin))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange(url, HttpMethod.DELETE, emptyEntity(admin)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange(url, HttpMethod.GET, emptyEntity(admin)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/api/v1/integrations/plugins", HttpMethod.GET, emptyEntity(admin))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private long createProject(String key, String admin) {
        var response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(Map.of("key", key, "name", key), admin));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private ResponseEntity<String> patch(String url, Object payload, String etag, String admin) {
        var json = jsonEntity(payload, admin);
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(json.getHeaders());
        headers.setIfMatch(etag);
        return exchange(url, HttpMethod.PATCH, new HttpEntity<>(json.getBody(), headers));
    }

    private static String hmacHex(String secret, byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload));
    }
}
