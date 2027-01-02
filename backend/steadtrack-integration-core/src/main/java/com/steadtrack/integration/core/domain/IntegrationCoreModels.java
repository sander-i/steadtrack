package com.steadtrack.integration.core.domain;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 集成治理层内部持久化模型。
 */
public final class IntegrationCoreModels {

    private IntegrationCoreModels() {
    }

    /** 连接可见范围。 */
    public enum ConnectionScopeType {
        GLOBAL,
        PROJECT_RESTRICTED,
        PROJECT_OWNED
    }

    /** 连接健康状态。 */
    public enum HealthStatus {
        UNKNOWN,
        HEALTHY,
        DEGRADED,
        UNHEALTHY
    }

    /** 集成连接实体记录。 */
    public record ConnectionRecord(
            long id,
            String connectionKey,
            Long orgId,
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
            byte[] webhookSecretEnc,
            byte[] webhookSecretIv,
            Integer webhookKeyVer,
            boolean enabled,
            HealthStatus healthStatus,
            Instant lastCheckedAt,
            String lastError,
            long version,
            Long createdBy,
            Long updatedBy,
            Instant createdAt,
            Instant updatedAt,
            List<Long> allowedProjectIds,
            boolean hasCredential,
            String credentialAuthType,
            List<String> credentialScopes) {

        public boolean visibleTo(long projectId) {
            return switch (scopeType) {
                case GLOBAL -> true;
                case PROJECT_OWNED -> ownerProjectId != null && ownerProjectId == projectId;
                case PROJECT_RESTRICTED -> allowedProjectIds != null && allowedProjectIds.contains(projectId);
            };
        }
    }

    /** 加密凭据记录。 */
    public record CredentialRecord(
            long id,
            long connectionId,
            String authType,
            byte[] ciphertext,
            byte[] iv,
            int keyVersion,
            byte[] refreshCiphertext,
            byte[] refreshIv,
            Map<String, Object> metadata,
            List<String> scopes,
            Instant expiresAt,
            Instant rotatedAt,
            Long updatedBy) {
    }

    /** 项目集成绑定记录。 */
    public record ProjectBindingRecord(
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
            Long updatedBy,
            Instant createdAt,
            Instant updatedAt) {
    }

    /** CI/CD 触发权限策略记录。 */
    public record CicdTriggerPolicyRecord(
            long id,
            long projectId,
            long bindingId,
            String envKey,
            Set<String> allowedRoles,
            Set<Long> allowedUserIds,
            List<String> allowedJobPatterns,
            boolean enabled,
            long version,
            Long updatedBy,
            Instant createdAt,
            Instant updatedAt) {
    }

    /** Webhook 收件箱记录。 */
    public record WebhookInboxRecord(
            Long id,
            Long connectionId,
            String vendor,
            String externalDeliveryId,
            String eventType,
            boolean signatureValid,
            Map<String, String> headersRedacted,
            String payloadJson,
            String normalizedEventJson,
            String status,
            String errorMessage,
            String traceId) {
    }
}
