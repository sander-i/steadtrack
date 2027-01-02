package com.steadtrack.integration.core.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.integration.core.audit.AuditRecordSink.AuditRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.CicdTriggerPolicyRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionScopeType;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.CredentialRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.HealthStatus;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ProjectBindingRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.WebhookInboxRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 集成治理层 PostgreSQL 仓储（显式列名，严禁 {@code SELECT *}）。
 */
@Repository
public class IntegrationCoreRepository {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Long>> LONG_LIST_TYPE = new TypeReference<>() {};

    private static final String CONNECTION_SELECT_COLS = """
            c.id, c.connection_key, c.org_id, c.scope_type, c.owner_project_id,
            c.domain, c.vendor, c.api_version, c.name, c.base_url,
            c.config_json::text AS config_json, c.tls_ca_cert_path,
            c.rate_limit_json::text AS rate_limit_json,
            c.webhook_secret_enc, c.webhook_secret_iv, c.webhook_key_ver,
            c.enabled, c.health_status, c.last_checked_at, c.last_error,
            c.version, c.created_by, c.updated_by, c.created_at, c.updated_at,
            cr.id AS cred_id, cr.auth_type AS cred_auth_type, cr.scopes::text AS cred_scopes
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public IntegrationCoreRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------
    // integration_connection & integration_connection_project
    // ------------------------------------------------------------------

    public long insertConnection(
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
            byte[] webhookSecretEnc,
            byte[] webhookSecretIv,
            Integer webhookKeyVer,
            boolean enabled,
            Long actorId) {
        String sql = """
                INSERT INTO integration_connection (
                    connection_key, scope_type, owner_project_id, domain, vendor, api_version,
                    name, base_url, config_json, tls_ca_cert_path, rate_limit_json,
                    webhook_secret_enc, webhook_secret_iv, webhook_key_ver,
                    enabled, created_by, updated_by
                ) VALUES (
                    :connectionKey, :scopeType, :ownerProjectId, :domain, :vendor, :apiVersion,
                    :name, :baseUrl, CAST(:configJson AS jsonb), :tlsCaCertPath, CAST(:rateLimitJson AS jsonb),
                    :webhookSecretEnc, :webhookSecretIv, :webhookKeyVer,
                    :enabled, :actorId, :actorId
                )
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("connectionKey", connectionKey)
                .addValue("scopeType", scopeType.name())
                .addValue("ownerProjectId", ownerProjectId)
                .addValue("domain", domain)
                .addValue("vendor", vendor)
                .addValue("apiVersion", apiVersion)
                .addValue("name", name)
                .addValue("baseUrl", baseUrl)
                .addValue("configJson", toJson(config == null ? Map.of() : config))
                .addValue("tlsCaCertPath", tlsCaCertPath)
                .addValue("rateLimitJson", toJson(rateLimitConfig == null ? Map.of() : rateLimitConfig))
                .addValue("webhookSecretEnc", webhookSecretEnc)
                .addValue("webhookSecretIv", webhookSecretIv)
                .addValue("webhookKeyVer", webhookKeyVer)
                .addValue("enabled", enabled)
                .addValue("actorId", actorId);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(sql, params, keyHolder, new String[] {"id"});
        Number id = keyHolder.getKey();
        if (id == null) {
            throw new IllegalStateException("创建集成连接未返回主键 ID");
        }
        return id.longValue();
    }

    public boolean updateConnection(
            long id,
            long expectedVersion,
            ConnectionScopeType scopeType,
            Long ownerProjectId,
            String name,
            String baseUrl,
            Map<String, Object> config,
            String tlsCaCertPath,
            Map<String, Object> rateLimitConfig,
            boolean updateWebhookSecret,
            byte[] webhookSecretEnc,
            byte[] webhookSecretIv,
            Integer webhookKeyVer,
            boolean enabled,
            Long actorId) {
        String secretClause = updateWebhookSecret
                ? "webhook_secret_enc = :webhookSecretEnc, webhook_secret_iv = :webhookSecretIv, webhook_key_ver = :webhookKeyVer,"
                : "";
        String sql = """
                UPDATE integration_connection
                SET scope_type = :scopeType, owner_project_id = :ownerProjectId,
                    name = :name,
                    base_url = :baseUrl,
                    config_json = CAST(:configJson AS jsonb),
                    tls_ca_cert_path = :tlsCaCertPath,
                    rate_limit_json = CAST(:rateLimitJson AS jsonb),
                    """ + secretClause + """
                    enabled = :enabled,
                    version = version + 1,
                    updated_by = :actorId,
                    updated_at = now()
                WHERE id = :id AND version = :expectedVersion
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("expectedVersion", expectedVersion)
                .addValue("scopeType", scopeType.name())
                .addValue("ownerProjectId", ownerProjectId)
                .addValue("name", name)
                .addValue("baseUrl", baseUrl)
                .addValue("configJson", toJson(config == null ? Map.of() : config))
                .addValue("tlsCaCertPath", tlsCaCertPath)
                .addValue("rateLimitJson", toJson(rateLimitConfig == null ? Map.of() : rateLimitConfig))
                .addValue("enabled", enabled)
                .addValue("actorId", actorId);
        if (updateWebhookSecret) {
            params.addValue("webhookSecretEnc", webhookSecretEnc)
                    .addValue("webhookSecretIv", webhookSecretIv)
                    .addValue("webhookKeyVer", webhookKeyVer);
        }
        return jdbc.update(sql, params) > 0;
    }

    public boolean deleteConnection(long id) {
        return jdbc.update("DELETE FROM integration_connection WHERE id = :id",
                Map.of("id", id)) > 0;
    }

    public void updateConnectionHealth(long id, HealthStatus status, String lastError, Instant checkedAt) {
        jdbc.update("""
                UPDATE integration_connection
                SET health_status = :status,
                    last_error = :lastError,
                    last_checked_at = :checkedAt,
                    updated_at = now()
                WHERE id = :id
                """,
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("status", status.name())
                        .addValue("lastError", lastError)
                        .addValue("checkedAt", Timestamp.from(checkedAt)));
    }

    public Optional<ConnectionRecord> findConnectionById(long id) {
        String sql = "SELECT " + CONNECTION_SELECT_COLS + """
                FROM integration_connection c
                LEFT JOIN integration_credential cr ON cr.connection_id = c.id
                WHERE c.id = :id
                """;
        List<ConnectionRecord> rows = jdbc.query(sql, Map.of("id", id), this::mapConnection);
        return rows.stream().findFirst();
    }

    public Optional<ConnectionRecord> findConnectionByKey(String connectionKey) {
        String sql = "SELECT " + CONNECTION_SELECT_COLS + """
                FROM integration_connection c
                LEFT JOIN integration_credential cr ON cr.connection_id = c.id
                WHERE c.connection_key = :connectionKey
                """;
        List<ConnectionRecord> rows = jdbc.query(sql, Map.of("connectionKey", connectionKey),
                this::mapConnection);
        return rows.stream().findFirst();
    }

    public List<ConnectionRecord> listConnections(String domain, String vendor, Long visibleToProjectId) {
        StringBuilder sql = new StringBuilder("SELECT ").append(CONNECTION_SELECT_COLS)
                .append("""
                        FROM integration_connection c
                        LEFT JOIN integration_credential cr ON cr.connection_id = c.id
                        WHERE 1 = 1
                        """);
        MapSqlParameterSource params = new MapSqlParameterSource();
        if (domain != null && !domain.isBlank()) {
            sql.append(" AND c.domain = :domain");
            params.addValue("domain", domain.trim().toUpperCase());
        }
        if (vendor != null && !vendor.isBlank()) {
            sql.append(" AND c.vendor = :vendor");
            params.addValue("vendor", vendor.trim().toLowerCase());
        }
        if (visibleToProjectId != null) {
            sql.append("""
                     AND (
                         c.scope_type = 'GLOBAL'
                         OR (c.scope_type = 'PROJECT_OWNED' AND c.owner_project_id = :projectId)
                         OR (c.scope_type = 'PROJECT_RESTRICTED' AND EXISTS (
                             SELECT 1 FROM integration_connection_project cp
                             WHERE cp.connection_id = c.id AND cp.project_id = :projectId
                         ))
                     )
                    """);
            params.addValue("projectId", visibleToProjectId);
        }
        sql.append(" ORDER BY c.id ASC");
        return jdbc.query(sql.toString(), params, this::mapConnection);
    }

    public void replaceAllowedProjects(long connectionId, Collection<Long> projectIds, Long actorId) {
        jdbc.update("DELETE FROM integration_connection_project WHERE connection_id = :connectionId",
                Map.of("connectionId", connectionId));
        if (projectIds == null || projectIds.isEmpty()) {
            return;
        }
        Set<Long> unique = new LinkedHashSet<>(projectIds);
        for (Long projectId : unique) {
            if (projectId == null || projectId <= 0) {
                continue;
            }
            jdbc.update("""
                    INSERT INTO integration_connection_project (connection_id, project_id, created_by)
                    VALUES (:connectionId, :projectId, :actorId)
                    ON CONFLICT (connection_id, project_id) DO NOTHING
                    """,
                    new MapSqlParameterSource()
                            .addValue("connectionId", connectionId)
                            .addValue("projectId", projectId)
                            .addValue("actorId", actorId));
        }
    }

    public List<Long> listAllowedProjectIds(long connectionId) {
        return jdbc.queryForList("""
                SELECT project_id FROM integration_connection_project
                WHERE connection_id = :connectionId
                ORDER BY project_id ASC
                """, Map.of("connectionId", connectionId), Long.class);
    }

    public boolean isProjectAllowedForConnection(long connectionId, long projectId) {
        Integer found = jdbc.queryForObject("""
                SELECT COUNT(1) FROM integration_connection_project
                WHERE connection_id = :connectionId AND project_id = :projectId
                """, Map.of("connectionId", connectionId, "projectId", projectId), Integer.class);
        return found != null && found > 0;
    }

    // ------------------------------------------------------------------
    // integration_credential
    // ------------------------------------------------------------------

    public void upsertCredential(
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
            Long actorId) {
        jdbc.update("""
                INSERT INTO integration_credential (
                    connection_id, auth_type, ciphertext, iv, key_version,
                    refresh_ciphertext, refresh_iv, metadata_json, scopes,
                    expires_at, rotated_at, updated_by
                ) VALUES (
                    :connectionId, :authType, :ciphertext, :iv, :keyVersion,
                    :refreshCiphertext, :refreshIv, CAST(:metadataJson AS jsonb), CAST(:scopesJson AS jsonb),
                    :expiresAt, now(), :actorId
                )
                ON CONFLICT (connection_id) DO UPDATE SET
                    auth_type = EXCLUDED.auth_type,
                    ciphertext = EXCLUDED.ciphertext,
                    iv = EXCLUDED.iv,
                    key_version = EXCLUDED.key_version,
                    refresh_ciphertext = EXCLUDED.refresh_ciphertext,
                    refresh_iv = EXCLUDED.refresh_iv,
                    metadata_json = EXCLUDED.metadata_json,
                    scopes = EXCLUDED.scopes,
                    expires_at = EXCLUDED.expires_at,
                    rotated_at = now(),
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                """,
                new MapSqlParameterSource()
                        .addValue("connectionId", connectionId)
                        .addValue("authType", authType)
                        .addValue("ciphertext", ciphertext)
                        .addValue("iv", iv)
                        .addValue("keyVersion", keyVersion)
                        .addValue("refreshCiphertext", refreshCiphertext)
                        .addValue("refreshIv", refreshIv)
                        .addValue("metadataJson", toJson(metadata == null ? Map.of() : metadata))
                        .addValue("scopesJson", toJson(scopes == null ? List.of() : scopes))
                        .addValue("expiresAt", expiresAt == null ? null : Timestamp.from(expiresAt))
                        .addValue("actorId", actorId));
    }

    public Optional<CredentialRecord> findCredentialByConnectionId(long connectionId) {
        List<CredentialRecord> rows = jdbc.query("""
                SELECT id, connection_id, auth_type, ciphertext, iv, key_version,
                       refresh_ciphertext, refresh_iv, metadata_json::text AS metadata_json,
                       scopes::text AS scopes_json, expires_at, rotated_at, updated_by
                FROM integration_credential
                WHERE connection_id = :connectionId
                """, Map.of("connectionId", connectionId), this::mapCredential);
        return rows.stream().findFirst();
    }

    public void updateCredentialScopes(long connectionId, Collection<String> scopes) {
        jdbc.update("""
                UPDATE integration_credential
                SET scopes = CAST(:scopesJson AS jsonb), updated_at = now()
                WHERE connection_id = :connectionId
                """,
                new MapSqlParameterSource()
                        .addValue("connectionId", connectionId)
                        .addValue("scopesJson", toJson(scopes == null ? List.of() : List.copyOf(scopes))));
    }

    public void acquireCredentialRefreshLock(long connectionId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext('integration_cred_refresh:' || :id::text))",
                Map.of("id", connectionId), rs -> null);
    }

    // ------------------------------------------------------------------
    // project_integration_binding
    // ------------------------------------------------------------------

    public long insertBinding(
            long projectId,
            long connectionId,
            String domain,
            String bindingRole,
            String externalRef,
            String externalId,
            Map<String, Object> config,
            boolean enabled,
            Long actorId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update("""
                INSERT INTO project_integration_binding (
                    project_id, connection_id, domain, binding_role, external_ref,
                    external_id, config_json, enabled, updated_by
                ) VALUES (
                    :projectId, :connectionId, :domain, :bindingRole, :externalRef,
                    :externalId, CAST(:configJson AS jsonb), :enabled, :actorId
                )
                """,
                new MapSqlParameterSource()
                        .addValue("projectId", projectId)
                        .addValue("connectionId", connectionId)
                        .addValue("domain", domain)
                        .addValue("bindingRole", bindingRole)
                        .addValue("externalRef", externalRef)
                        .addValue("externalId", externalId)
                        .addValue("configJson", toJson(config == null ? Map.of() : config))
                        .addValue("enabled", enabled)
                        .addValue("actorId", actorId),
                keyHolder,
                new String[] {"id"});
        Number id = keyHolder.getKey();
        if (id == null) {
            throw new IllegalStateException("创建项目集成绑定未返回主键 ID");
        }
        return id.longValue();
    }

    public boolean updateBinding(
            long id,
            long projectId,
            long expectedVersion,
            long connectionId,
            String externalRef,
            String externalId,
            Map<String, Object> config,
            boolean enabled,
            Long actorId) {
        return jdbc.update("""
                UPDATE project_integration_binding
                SET connection_id = :connectionId,
                    external_ref = :externalRef,
                    external_id = :externalId,
                    config_json = CAST(:configJson AS jsonb),
                    enabled = :enabled,
                    version = version + 1,
                    updated_by = :actorId,
                    updated_at = now()
                WHERE id = :id AND project_id = :projectId AND version = :expectedVersion
                """,
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("projectId", projectId)
                        .addValue("expectedVersion", expectedVersion)
                        .addValue("connectionId", connectionId)
                        .addValue("externalRef", externalRef)
                        .addValue("externalId", externalId)
                        .addValue("configJson", toJson(config == null ? Map.of() : config))
                        .addValue("enabled", enabled)
                        .addValue("actorId", actorId)) > 0;
    }

    public boolean deleteBinding(long id, long projectId) {
        return jdbc.update("""
                DELETE FROM project_integration_binding
                WHERE id = :id AND project_id = :projectId
                """, Map.of("id", id, "projectId", projectId)) > 0;
    }

    public Optional<ProjectBindingRecord> findBindingById(long id, long projectId) {
        List<ProjectBindingRecord> rows = jdbc.query("""
                SELECT b.id, b.project_id, b.connection_id,
                       c.connection_key, c.name AS connection_name, c.vendor, c.api_version,
                       b.domain, b.binding_role, b.external_ref, b.external_id,
                       b.config_json::text AS config_json, b.enabled, b.version,
                       b.updated_by, b.created_at, b.updated_at
                FROM project_integration_binding b
                JOIN integration_connection c ON c.id = b.connection_id
                WHERE b.id = :id AND b.project_id = :projectId
                """, Map.of("id", id, "projectId", projectId), this::mapBinding);
        return rows.stream().findFirst();
    }

    public Optional<ProjectBindingRecord> findBindingByRole(long projectId, String domain, String bindingRole) {
        List<ProjectBindingRecord> rows = jdbc.query("""
                SELECT b.id, b.project_id, b.connection_id,
                       c.connection_key, c.name AS connection_name, c.vendor, c.api_version,
                       b.domain, b.binding_role, b.external_ref, b.external_id,
                       b.config_json::text AS config_json, b.enabled, b.version,
                       b.updated_by, b.created_at, b.updated_at
                FROM project_integration_binding b
                JOIN integration_connection c ON c.id = b.connection_id
                WHERE b.project_id = :projectId AND b.domain = :domain AND b.binding_role = :bindingRole
                """, Map.of("projectId", projectId, "domain", domain, "bindingRole", bindingRole),
                this::mapBinding);
        return rows.stream().findFirst();
    }

    public List<ProjectBindingRecord> listBindingsByProject(long projectId) {
        return jdbc.query("""
                SELECT b.id, b.project_id, b.connection_id,
                       c.connection_key, c.name AS connection_name, c.vendor, c.api_version,
                       b.domain, b.binding_role, b.external_ref, b.external_id,
                       b.config_json::text AS config_json, b.enabled, b.version,
                       b.updated_by, b.created_at, b.updated_at
                FROM project_integration_binding b
                JOIN integration_connection c ON c.id = b.connection_id
                WHERE b.project_id = :projectId
                ORDER BY b.domain ASC, b.binding_role ASC, b.id ASC
                """, Map.of("projectId", projectId), this::mapBinding);
    }

    // ------------------------------------------------------------------
    // project_cicd_trigger_policy
    // ------------------------------------------------------------------

    /** 每次授权均回查项目、绑定和连接当前可见性，防止旧绑定在白名单撤销后继续生效。 */
    public boolean isActiveCicdBinding(long projectId, long bindingId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM project_integration_binding b
                    JOIN integration_connection c ON c.id = b.connection_id AND c.domain = b.domain
                    WHERE b.id = :bindingId AND b.project_id = :projectId AND b.domain = 'CICD'
                      AND b.enabled AND c.enabled AND (
                          c.scope_type = 'GLOBAL'
                          OR (c.scope_type = 'PROJECT_OWNED' AND c.owner_project_id = b.project_id)
                          OR (c.scope_type = 'PROJECT_RESTRICTED' AND EXISTS (
                              SELECT 1 FROM integration_connection_project cp
                              WHERE cp.connection_id = c.id AND cp.project_id = b.project_id
                          ))
                      )
                )
                """, Map.of("projectId", projectId, "bindingId", bindingId), Boolean.class));
    }

    public long upsertCicdPolicy(
            long projectId,
            long bindingId,
            String envKey,
            Set<String> allowedRoles,
            Set<Long> allowedUserIds,
            List<String> allowedJobPatterns,
            boolean enabled,
            Long actorId) {
        return jdbc.queryForObject("""
                INSERT INTO project_cicd_trigger_policy (
                    project_id, binding_id, env_key, allowed_roles, allowed_user_ids,
                    allowed_job_patterns, enabled, updated_by
                ) VALUES (
                    :projectId, :bindingId, :envKey, CAST(:rolesJson AS jsonb), CAST(:usersJson AS jsonb),
                    CAST(:patternsJson AS jsonb), :enabled, :actorId
                )
                ON CONFLICT (binding_id, env_key) DO UPDATE SET
                    allowed_roles = EXCLUDED.allowed_roles,
                    allowed_user_ids = EXCLUDED.allowed_user_ids,
                    allowed_job_patterns = EXCLUDED.allowed_job_patterns,
                    enabled = EXCLUDED.enabled,
                    version = project_cicd_trigger_policy.version + 1,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """,
                new MapSqlParameterSource()
                        .addValue("projectId", projectId)
                        .addValue("bindingId", bindingId)
                        .addValue("envKey", envKey)
                        .addValue("rolesJson", toJson(allowedRoles == null ? List.of() : List.copyOf(allowedRoles)))
                        .addValue("usersJson", toJson(allowedUserIds == null ? List.of() : List.copyOf(allowedUserIds)))
                        .addValue("patternsJson", toJson(allowedJobPatterns == null ? List.of() : allowedJobPatterns))
                        .addValue("enabled", enabled)
                        .addValue("actorId", actorId),
                Long.class);
    }

    public Optional<CicdTriggerPolicyRecord> findCicdPolicy(long bindingId, String envKey) {
        List<CicdTriggerPolicyRecord> rows = jdbc.query("""
                SELECT id, project_id, binding_id, env_key,
                       allowed_roles::text AS allowed_roles,
                       allowed_user_ids::text AS allowed_user_ids,
                       allowed_job_patterns::text AS allowed_job_patterns,
                       enabled, version, updated_by, created_at, updated_at
                FROM project_cicd_trigger_policy
                WHERE binding_id = :bindingId AND env_key = :envKey
                """, Map.of("bindingId", bindingId, "envKey", envKey), this::mapCicdPolicy);
        return rows.stream().findFirst();
    }

    public List<CicdTriggerPolicyRecord> listCicdPoliciesByProject(long projectId) {
        return jdbc.query("""
                SELECT id, project_id, binding_id, env_key,
                       allowed_roles::text AS allowed_roles,
                       allowed_user_ids::text AS allowed_user_ids,
                       allowed_job_patterns::text AS allowed_job_patterns,
                       enabled, version, updated_by, created_at, updated_at
                FROM project_cicd_trigger_policy
                WHERE project_id = :projectId
                ORDER BY binding_id ASC, env_key ASC
                """, Map.of("projectId", projectId), this::mapCicdPolicy);
    }

    // ------------------------------------------------------------------
    // integration_webhook_inbox & integration_audit_log
    // ------------------------------------------------------------------

    /**
     * 幂等插入 Webhook 收件箱；若已存在相同 {@code (connection_id, external_delivery_id)} 返回 empty。
     */
    public Optional<Long> insertWebhookInboxIfAbsent(WebhookInboxRecord record) {
        List<Long> ids = jdbc.query("""
                INSERT INTO integration_webhook_inbox (
                    connection_id, vendor, external_delivery_id, event_type,
                    signature_valid, headers_redacted, payload, normalized_event,
                    status, error_message, trace_id
                ) VALUES (
                    :connectionId, :vendor, :deliveryId, :eventType,
                    :signatureValid, CAST(:headersJson AS jsonb), CAST(:payloadJson AS jsonb),
                    CAST(:normalizedJson AS jsonb), :status, :errorMessage, :traceId
                )
                ON CONFLICT (connection_id, external_delivery_id) DO NOTHING
                RETURNING id
                """,
                new MapSqlParameterSource()
                        .addValue("connectionId", record.connectionId())
                        .addValue("vendor", record.vendor())
                        .addValue("deliveryId", record.externalDeliveryId())
                        .addValue("eventType", record.eventType())
                        .addValue("signatureValid", record.signatureValid())
                        .addValue("headersJson", toJson(record.headersRedacted() == null ? Map.of() : record.headersRedacted()))
                        .addValue("payloadJson", record.payloadJson() == null ? "{}" : record.payloadJson())
                        .addValue("normalizedJson", record.normalizedEventJson())
                        .addValue("status", record.status())
                        .addValue("errorMessage", record.errorMessage())
                        .addValue("traceId", record.traceId()),
                (rs, rowNum) -> rs.getLong("id"));
        return ids.stream().findFirst();
    }

    /** 事务内领取指定投递或超时未处理的单条记录，多个实例不互相等待。 */
    public Optional<WebhookInboxRecord> claimPendingWebhook(Long id) {
        String criterion = id == null ? "received_at < now() - interval '1 minute'" : "id = :id";
        String sql = """
                SELECT id, connection_id, vendor, external_delivery_id, event_type,
                       headers_redacted::text AS headers_json, payload::text AS payload_json, trace_id
                FROM integration_webhook_inbox
                WHERE status = 'PENDING' AND signature_valid AND %s
                ORDER BY received_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """.formatted(criterion);
        return jdbc.query(sql, new MapSqlParameterSource("id", id), (rs, rowNum) -> {
            Map<String, String> headers = new LinkedHashMap<>();
            parseMap(rs.getString("headers_json")).forEach((k, v) -> headers.put(k, String.valueOf(v)));
            return new WebhookInboxRecord(rs.getLong("id"), nullableLong(rs, "connection_id"),
                    rs.getString("vendor"), rs.getString("external_delivery_id"), rs.getString("event_type"),
                    true, headers, rs.getString("payload_json"), null, "PENDING", null, rs.getString("trace_id"));
        }).stream().findFirst();
    }

    public void updateWebhookInboxResult(long id, String status, String normalizedJson, String errorMessage) {
        jdbc.update("""
                UPDATE integration_webhook_inbox
                SET status = :status,
                    normalized_event = CAST(:normalizedJson AS jsonb),
                    error_message = :errorMessage,
                    processed_at = now()
                WHERE id = :id
                """,
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("status", status)
                        .addValue("normalizedJson", normalizedJson)
                        .addValue("errorMessage", errorMessage));
    }

    public void insertAuditLog(AuditRecord entry) {
        jdbc.update("""
                INSERT INTO integration_audit_log (
                    trace_id, connection_id, project_id, domain, vendor, operation,
                    http_method, target_path_redacted, http_status, outcome,
                    duration_ms, error_kind, actor_id
                ) VALUES (
                    :traceId, :connectionId, :projectId, :domain, :vendor, :operation,
                    :httpMethod, :targetPath, :httpStatus, :outcome,
                    :durationMs, :errorKind, :actorId
                )
                """,
                new MapSqlParameterSource()
                        .addValue("traceId", entry.traceId())
                        .addValue("connectionId", entry.connectionId())
                        .addValue("projectId", entry.projectId())
                        .addValue("domain", entry.domain() == null ? "UNKNOWN" : entry.domain())
                        .addValue("vendor", entry.vendor() == null ? "unknown" : entry.vendor())
                        .addValue("operation", entry.operation() == null ? "http" : entry.operation())
                        .addValue("httpMethod", entry.httpMethod())
                        .addValue("targetPath", truncate(entry.targetPathRedacted(), 512))
                        .addValue("httpStatus", entry.httpStatus())
                        .addValue("outcome", entry.outcome() == null ? "FAILED" : entry.outcome())
                        .addValue("durationMs", entry.durationMs())
                        .addValue("errorKind", entry.errorKind())
                        .addValue("actorId", entry.actorId()));
    }

    public int purgeExpiredAuditLogs(int keepDays) {
        return jdbc.update("""
                DELETE FROM integration_audit_log
                WHERE created_at < now() - (:keepDays * interval '1 day')
                """, Map.of("keepDays", Math.max(1, keepDays)));
    }

    // ------------------------------------------------------------------
    // Row mappers & JSON helpers
    // ------------------------------------------------------------------

    private ConnectionRecord mapConnection(ResultSet rs, int rowNum) throws SQLException {
        long id = rs.getLong("id");
        String credScopesJson = rs.getString("cred_scopes");
        return new ConnectionRecord(
                id,
                rs.getString("connection_key"),
                nullableLong(rs, "org_id"),
                ConnectionScopeType.valueOf(rs.getString("scope_type")),
                nullableLong(rs, "owner_project_id"),
                rs.getString("domain"),
                rs.getString("vendor"),
                rs.getString("api_version"),
                rs.getString("name"),
                rs.getString("base_url"),
                parseMap(rs.getString("config_json")),
                rs.getString("tls_ca_cert_path"),
                parseMap(rs.getString("rate_limit_json")),
                rs.getBytes("webhook_secret_enc"),
                rs.getBytes("webhook_secret_iv"),
                nullableInt(rs, "webhook_key_ver"),
                rs.getBoolean("enabled"),
                HealthStatus.valueOf(rs.getString("health_status")),
                toInstant(rs.getTimestamp("last_checked_at")),
                rs.getString("last_error"),
                rs.getLong("version"),
                nullableLong(rs, "created_by"),
                nullableLong(rs, "updated_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")),
                listAllowedProjectIds(id),
                rs.getObject("cred_id") != null,
                rs.getString("cred_auth_type"),
                credScopesJson == null ? List.of() : parseStringList(credScopesJson));
    }

    private CredentialRecord mapCredential(ResultSet rs, int rowNum) throws SQLException {
        return new CredentialRecord(
                rs.getLong("id"),
                rs.getLong("connection_id"),
                rs.getString("auth_type"),
                rs.getBytes("ciphertext"),
                rs.getBytes("iv"),
                rs.getInt("key_version"),
                rs.getBytes("refresh_ciphertext"),
                rs.getBytes("refresh_iv"),
                parseMap(rs.getString("metadata_json")),
                parseStringList(rs.getString("scopes_json")),
                toInstant(rs.getTimestamp("expires_at")),
                toInstant(rs.getTimestamp("rotated_at")),
                nullableLong(rs, "updated_by"));
    }

    private ProjectBindingRecord mapBinding(ResultSet rs, int rowNum) throws SQLException {
        return new ProjectBindingRecord(
                rs.getLong("id"),
                rs.getLong("project_id"),
                rs.getLong("connection_id"),
                rs.getString("connection_key"),
                rs.getString("connection_name"),
                rs.getString("vendor"),
                rs.getString("api_version"),
                rs.getString("domain"),
                rs.getString("binding_role"),
                rs.getString("external_ref"),
                rs.getString("external_id"),
                parseMap(rs.getString("config_json")),
                rs.getBoolean("enabled"),
                rs.getLong("version"),
                nullableLong(rs, "updated_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private CicdTriggerPolicyRecord mapCicdPolicy(ResultSet rs, int rowNum) throws SQLException {
        return new CicdTriggerPolicyRecord(
                rs.getLong("id"),
                rs.getLong("project_id"),
                rs.getLong("binding_id"),
                rs.getString("env_key"),
                new LinkedHashSet<>(parseStringList(rs.getString("allowed_roles"))),
                new LinkedHashSet<>(parseLongList(rs.getString("allowed_user_ids"))),
                parseStringList(rs.getString("allowed_job_patterns")),
                rs.getBoolean("enabled"),
                rs.getLong("version"),
                nullableLong(rs, "updated_by"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : new LinkedHashMap<>(parsed);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(json, STRING_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<Long> parseLongList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Long> parsed = objectMapper.readValue(json, LONG_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }
}
