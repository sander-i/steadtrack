package com.steadtrack.integration.core.dto;

import com.steadtrack.integration.core.domain.IntegrationCoreModels.CicdTriggerPolicyRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionScopeType;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.HealthStatus;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ProjectBindingRecord;
import com.steadtrack.integration.core.registry.PluginRuntimeStatus;
import com.steadtrack.integration.spi.capability.ProviderCapability;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 集成治理层 REST API 请求/响应 DTO 集合。
 */
public final class IntegrationDtos {

    private IntegrationDtos() {
    }

    // ------------------------------------------------------------------
    // 连接管理
    // ------------------------------------------------------------------

    public record CreateConnectionRequest(
            @NotBlank @Size(max = 64) String connectionKey,
            ConnectionScopeType scopeType,
            String ownerProjectKey,
            @NotBlank String domain,
            @NotBlank @Size(max = 32) String vendor,
            @NotBlank @Size(max = 32) String apiVersion,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 500) String baseUrl,
            Map<String, Object> config,
            @Size(max = 500) String tlsCaCertPath,
            Map<String, Object> rateLimitConfig,
            String webhookSecret,
            Boolean enabled,
            List<Long> allowedProjectIds) {
    }

    public record UpdateConnectionRequest(
            ConnectionScopeType scopeType,
            String ownerProjectKey,
            @Size(max = 128) String name,
            @Size(max = 500) String baseUrl,
            Map<String, Object> config,
            @Size(max = 500) String tlsCaCertPath,
            Map<String, Object> rateLimitConfig,
            String webhookSecret,
            Boolean enabled,
            List<Long> allowedProjectIds) {
    }

    public record UpsertCredentialRequest(
            @NotBlank String authType,
            String secret,
            String refreshToken,
            String username,
            String headerName,
            String headerPrefix,
            String signingPrivateKeyPem,
            Map<String, Object> metadata,
            List<String> scopes,
            Instant expiresAt) {
    }

    public record ConnectionResponse(
            long id,
            String connectionKey,
            ConnectionScopeType scopeType,
            Long ownerProjectId,
            String domain,
            String vendor,
            String apiVersion,
            String name,
            String baseUrl,
            Map<String, Object> config,
            String tlsCaCertPath,
            Map<String, Object> rateLimitConfig,
            boolean hasWebhookSecret,
            boolean enabled,
            HealthStatus healthStatus,
            Instant lastCheckedAt,
            String lastError,
            long version,
            List<Long> allowedProjectIds,
            boolean hasCredential,
            String credentialAuthType,
            List<String> credentialScopes,
            Instant createdAt,
            Instant updatedAt) {

        public static ConnectionResponse from(ConnectionRecord r) {
            return new ConnectionResponse(
                    r.id(),
                    r.connectionKey(),
                    r.scopeType(),
                    r.ownerProjectId(),
                    r.domain(),
                    r.vendor(),
                    r.apiVersion(),
                    r.name(),
                    r.baseUrl(),
                    r.config(),
                    r.tlsCaCertPath(),
                    r.rateLimitConfig(),
                    r.webhookSecretEnc() != null && r.webhookSecretEnc().length > 0,
                    r.enabled(),
                    r.healthStatus(),
                    r.lastCheckedAt(),
                    r.lastError(),
                    r.version(),
                    r.allowedProjectIds(),
                    r.hasCredential(),
                    r.credentialAuthType(),
                    r.credentialScopes(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }

    public record ConnectionCheckResponse(
            boolean healthy,
            String status,
            String message,
            Set<String> grantedScopes,
            Set<String> missingScopes,
            Set<ProviderCapability> detectedCapabilities,
            long latencyMs,
            Instant checkedAt) {
    }

    // ------------------------------------------------------------------
    // 项目绑定与 CI/CD 触发策略
    // ------------------------------------------------------------------

    public record CreateBindingRequest(
            Long connectionId,
            @NotBlank String domain,
            String bindingRole,
            @NotBlank @Size(max = 500) String externalRef,
            @Size(max = 255) String externalId,
            Map<String, Object> config,
            Boolean enabled) {
    }

    public record UpdateBindingRequest(
            Long connectionId,
            @Size(max = 500) String externalRef,
            @Size(max = 255) String externalId,
            Map<String, Object> config,
            Boolean enabled) {
    }

    public record BindingResponse(
            long id,
            long projectId,
            long connectionId,
            String connectionKey,
            String connectionName,
            String vendor,
            String apiVersion,
            String domain,
            String bindingRole,
            String externalRef,
            String externalId,
            Map<String, Object> config,
            boolean enabled,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        public static BindingResponse from(ProjectBindingRecord r) {
            return new BindingResponse(
                    r.id(), r.projectId(), r.connectionId(), r.connectionKey(),
                    r.connectionName(), r.vendor(), r.apiVersion(), r.domain(),
                    r.bindingRole(), r.externalRef(), r.externalId(), r.config(),
                    r.enabled(), r.version(), r.createdAt(), r.updatedAt());
        }
    }

    public record UpsertCicdPolicyRequest(
            long bindingId,
            @Size(max = 64) String envKey,
            Set<String> allowedRoles,
            Set<Long> allowedUserIds,
            List<String> allowedJobPatterns,
            Boolean enabled) {
    }

    public record CicdPolicyResponse(
            long id,
            long projectId,
            long bindingId,
            String envKey,
            Set<String> allowedRoles,
            Set<Long> allowedUserIds,
            List<String> allowedJobPatterns,
            boolean enabled,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        public static CicdPolicyResponse from(CicdTriggerPolicyRecord r) {
            return new CicdPolicyResponse(
                    r.id(), r.projectId(), r.bindingId(), r.envKey(),
                    r.allowedRoles(), r.allowedUserIds(), r.allowedJobPatterns(),
                    r.enabled(), r.version(), r.createdAt(), r.updatedAt());
        }
    }

    // ------------------------------------------------------------------
    // 插件管理与 Webhook
    // ------------------------------------------------------------------

    public record PluginUnloadResponse(String pluginId, boolean drainedCleanly) {
    }

    public record PluginReloadResponse(PluginRuntimeStatus.ReloadReport report) {
    }

    public record WebhookAcceptedResponse(boolean accepted, boolean duplicate, String deliveryId) {
    }
}
