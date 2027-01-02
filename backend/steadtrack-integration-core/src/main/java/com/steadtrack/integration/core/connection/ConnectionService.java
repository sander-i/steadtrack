package com.steadtrack.integration.core.connection;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ProjectIdentityPort;
import com.steadtrack.common.security.ProjectIdentityPort.ProjectRef;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.integration.core.credential.CredentialVaultService;
import com.steadtrack.integration.core.credential.EnvelopeEncryptor.EncryptedPayload;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionScopeType;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.HealthStatus;
import com.steadtrack.integration.core.dto.IntegrationDtos.ConnectionCheckResponse;
import com.steadtrack.integration.core.dto.IntegrationDtos.CreateConnectionRequest;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpdateConnectionRequest;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpsertCredentialRequest;
import com.steadtrack.integration.core.http.ConnectionResilienceRegistry;
import com.steadtrack.integration.core.http.SsrfGuard;
import com.steadtrack.integration.core.registry.ProviderRegistry;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import com.steadtrack.integration.core.audit.SecretRedactor;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import com.steadtrack.integration.spi.exception.ProviderException;
import com.steadtrack.integration.spi.http.CredentialSlot;
import com.steadtrack.integration.spi.model.ConnectionCheckResult;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.port.CiCdProvider;
import com.steadtrack.integration.spi.port.KnowledgeDocProvider;
import com.steadtrack.integration.spi.port.NotificationChannelProvider;
import com.steadtrack.integration.spi.port.SourceCodeProvider;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 集成连接实例管理服务（支持三级可见性、凭据轮换与插件探活检测）。
 */
@Service
public class ConnectionService {

    private final IntegrationCoreRepository repository;
    private final CredentialVaultService credentialVaultService;
    private final ProviderRegistry providerRegistry;
    private final ConnectionResilienceRegistry resilienceRegistry;
    private final ProjectIdentityPort projectIdentityPort;
    private final Clock clock;
    private final SecretRedactor redactor;

    public ConnectionService(
            IntegrationCoreRepository repository,
            CredentialVaultService credentialVaultService,
            ProviderRegistry providerRegistry,
            ConnectionResilienceRegistry resilienceRegistry,
            ProjectIdentityPort projectIdentityPort,
            SecretRedactor redactor,
            @org.springframework.beans.factory.annotation.Autowired(required = false) Clock clock) {
        this.repository = repository;
        this.credentialVaultService = credentialVaultService;
        this.providerRegistry = providerRegistry;
        this.resilienceRegistry = resilienceRegistry;
        this.projectIdentityPort = projectIdentityPort;
        this.redactor = redactor;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 查询连接列表（按项目 Key 过滤可见范围；非管理员必须传入可见项目 Key）。 */
    @Transactional(readOnly = true)
    public List<ConnectionRecord> list(
            String domain, String vendor, String projectKey, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, ErrorCode.ACCESS_TOKEN_MISSING.message());
        }
        Long visibleProjectId = null;
        if (projectKey != null && !projectKey.isBlank()) {
            ProjectRef project = requireProject(projectKey);
            if (!principal.systemAdmin()
                    && projectIdentityPort.roleOfProjectId(project.id(), principal.userId()) == null) {
                throw new BusinessException(ErrorCode.NOT_PROJECT_MEMBER, ErrorCode.NOT_PROJECT_MEMBER.message());
            }
            visibleProjectId = project.id();
        } else if (!principal.systemAdmin()) {
            throw new ForbiddenException("非系统管理员查询连接列表须指定 projectKey");
        }
        return repository.listConnections(domain, vendor, visibleProjectId);
    }

    /** 查询单个连接详情。 */
    @Transactional(readOnly = true)
    public ConnectionRecord get(long id, SteadTrackPrincipal principal) {
        ConnectionRecord conn = requireConnection(id);
        requireCanRead(conn, principal);
        return conn;
    }

    /** 创建集成连接。 */
    @Transactional(rollbackFor = Exception.class)
    public ConnectionRecord create(CreateConnectionRequest request, SteadTrackPrincipal principal) {
        requireAuthenticated(principal);
        ConnectionScopeType scopeType = request.scopeType() == null
                ? ConnectionScopeType.GLOBAL : request.scopeType();
        Long ownerProjectId = null;
        if (scopeType == ConnectionScopeType.PROJECT_OWNED) {
            if (request.ownerProjectKey() == null || request.ownerProjectKey().isBlank()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "PROJECT_OWNED 连接必须指定 ownerProjectKey");
            }
            ProjectRef ownerProject = requireProject(request.ownerProjectKey());
            requireCanManageProject(ownerProject.id(), principal);
            ownerProjectId = ownerProject.id();
        } else {
            requireSystemAdmin(principal);
        }

        String connectionKey = request.connectionKey().trim().toLowerCase(Locale.ROOT);
        String domain = normalizeDomain(request.domain());
        String vendor = request.vendor().trim().toLowerCase(Locale.ROOT);
        String apiVersion = request.apiVersion().trim().toLowerCase(Locale.ROOT);
        String baseUrl = validateBaseUrl(request.baseUrl());
        EncryptedPayload webhookEnc = credentialVaultService.encryptWebhookSecret(
                connectionKey, request.webhookSecret());
        boolean enabled = request.enabled() == null || request.enabled();

        try {
            long id = repository.insertConnection(
                    connectionKey,
                    scopeType,
                    ownerProjectId,
                    domain,
                    vendor,
                    apiVersion,
                    request.name().trim(),
                    baseUrl,
                    request.config() == null ? Map.of() : request.config(),
                    trimToNull(request.tlsCaCertPath()),
                    request.rateLimitConfig() == null ? Map.of() : request.rateLimitConfig(),
                    webhookEnc == null ? null : webhookEnc.ciphertext(),
                    webhookEnc == null ? null : webhookEnc.iv(),
                    webhookEnc == null ? null : webhookEnc.keyVersion(),
                    enabled,
                    principal.userId());
            if (scopeType == ConnectionScopeType.PROJECT_RESTRICTED) {
                repository.replaceAllowedProjects(id, request.allowedProjectIds(), principal.userId());
            }
            return requireConnection(id);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "连接键已存在：" + connectionKey);
        }
    }

    /** 更新集成连接（If-Match 乐观锁）。 */
    @Transactional(rollbackFor = Exception.class)
    public ConnectionRecord update(
            long id, long expectedVersion, UpdateConnectionRequest request, SteadTrackPrincipal principal) {
        ConnectionRecord existing = requireConnection(id);
        requireCanManageConnection(existing, principal);

        ConnectionScopeType targetScope = request.scopeType() == null
                ? existing.scopeType() : request.scopeType();
        if (targetScope != existing.scopeType() && !principal.systemAdmin()) {
            throw new ForbiddenException("仅系统管理员可变更连接可见作用域");
        }
        Long ownerId = null;
        if (targetScope == ConnectionScopeType.PROJECT_OWNED) {
            ownerId = existing.ownerProjectId();
            if (request.ownerProjectKey() != null && !request.ownerProjectKey().isBlank()) {
                ownerId = requireProject(request.ownerProjectKey()).id();
                if (!principal.systemAdmin() && !ownerId.equals(existing.ownerProjectId())) {
                    throw new ForbiddenException("仅系统管理员可转移连接所属项目");
                }
            }
            if (ownerId == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "PROJECT_OWNED 连接必须指定 ownerProjectKey");
            }
        }
        String name = request.name() == null || request.name().isBlank()
                ? existing.name() : request.name().trim();
        String baseUrl = request.baseUrl() == null || request.baseUrl().isBlank()
                ? existing.baseUrl() : validateBaseUrl(request.baseUrl());
        Map<String, Object> config = request.config() == null ? existing.config() : request.config();
        String tlsCaCertPath = request.tlsCaCertPath() == null
                ? existing.tlsCaCertPath() : trimToNull(request.tlsCaCertPath());
        Map<String, Object> rateLimitConfig = request.rateLimitConfig() == null
                ? existing.rateLimitConfig() : request.rateLimitConfig();
        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();

        boolean updateSecret = request.webhookSecret() != null;
        EncryptedPayload webhookEnc = null;
        if (updateSecret && !request.webhookSecret().isBlank()) {
            webhookEnc = credentialVaultService.encryptWebhookSecret(
                    existing.connectionKey(), request.webhookSecret());
        }

        boolean ok = repository.updateConnection(
                id, expectedVersion, targetScope, ownerId, name, baseUrl, config, tlsCaCertPath,
                rateLimitConfig, updateSecret,
                webhookEnc == null ? null : webhookEnc.ciphertext(),
                webhookEnc == null ? null : webhookEnc.iv(),
                webhookEnc == null ? null : webhookEnc.keyVersion(),
                enabled, principal.userId());
        if (!ok) {
            throw new BusinessException(ErrorCode.CONCURRENT_MODIFICATION, "连接版本冲突，请刷新后重试");
        }
        if (targetScope == ConnectionScopeType.PROJECT_RESTRICTED && request.allowedProjectIds() != null) {
            repository.replaceAllowedProjects(id, request.allowedProjectIds(), principal.userId());
        } else if (targetScope != ConnectionScopeType.PROJECT_RESTRICTED) {
            repository.replaceAllowedProjects(id, List.of(), principal.userId());
        }
        resilienceRegistry.evict(id);
        return requireConnection(id);
    }

    /** 删除集成连接。 */
    @Transactional(rollbackFor = Exception.class)
    public void delete(long id, SteadTrackPrincipal principal) {
        ConnectionRecord existing = requireConnection(id);
        requireCanManageConnection(existing, principal);
        try {
            repository.deleteConnection(id);
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            throw new BusinessException(ErrorCode.INTEGRATION_BINDING_CONFLICT, "连接仍有项目绑定，请先解除绑定");
        }
        resilienceRegistry.evict(id);
    }

    /** 设置或轮换加密凭据。 */
    @Transactional(rollbackFor = Exception.class)
    public void upsertCredential(long id, UpsertCredentialRequest request, SteadTrackPrincipal principal) {
        ConnectionRecord existing = requireConnection(id);
        requireCanManageConnection(existing, principal);
        credentialVaultService.upsertCredential(id, request, principal.userId());
        resilienceRegistry.evict(id);
    }

    /** 执行连接连通性与凭据作用域检测。 */
    public ConnectionCheckResponse checkConnection(long id, SteadTrackPrincipal principal) {
        ConnectionRecord conn = requireConnection(id);
        requireCanManageConnection(conn, principal);
        Instant now = clock.instant();
        ProviderDomain domain = ProviderDomain.valueOf(conn.domain());
        IntegrationCallContext ctx = new IntegrationCallContext(
                conn.connectionKey(), TraceIds.current(), conn.ownerProjectId(),
                conn.config(), Map.of(), CredentialSlot.DEFAULT, null);

        try {
            ConnectionCheckResult result = switch (domain) {
                case SCM -> providerRegistry.executeWithLease(
                        domain, conn.vendor(), conn.apiVersion(), SourceCodeProvider.class,
                        p -> p.testConnection(ctx));
                case CICD -> providerRegistry.executeWithLease(
                        domain, conn.vendor(), conn.apiVersion(), CiCdProvider.class,
                        p -> p.testConnection(ctx));
                case KNOWLEDGE_DOC -> providerRegistry.executeWithLease(
                        domain, conn.vendor(), conn.apiVersion(), KnowledgeDocProvider.class,
                        p -> p.testConnection(ctx));
                case NOTIFICATION -> providerRegistry.executeWithLease(
                        domain, conn.vendor(), conn.apiVersion(), NotificationChannelProvider.class,
                        p -> p.testConnection(ctx));
            };
            HealthStatus health = result.healthy()
                    ? (result.missingScopes().isEmpty() ? HealthStatus.HEALTHY : HealthStatus.DEGRADED)
                    : HealthStatus.UNHEALTHY;
            repository.updateConnectionHealth(id, health, result.healthy() ? null : redactor.redact(result.message()), now);
            if (!result.grantedScopes().isEmpty()) {
                credentialVaultService.updateScopes(id, result.grantedScopes());
            }
            return new ConnectionCheckResponse(
                    result.healthy(), result.status(), redactor.redact(result.message()),
                    result.grantedScopes(), result.missingScopes(),
                    result.detectedCapabilities(), result.latencyMs(), now);
        } catch (RuntimeException ex) {
            String message = redactor.redact(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            repository.updateConnectionHealth(id, HealthStatus.UNHEALTHY, message, now);
            return new ConnectionCheckResponse(
                    false, "UNAVAILABLE", message, Set.of(), Set.of(), Set.of(), 0L, now);
        }
    }

    public ConnectionRecord requireConnection(long id) {
        return repository.findConnectionById(id)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND,
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND.message()));
    }

    private String validateBaseUrl(String baseUrl) {
        try {
            return SsrfGuard.validateBaseUrl(baseUrl).toString();
        } catch (ProviderException | IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ex.getMessage());
        }
    }

    private static String normalizeDomain(String domain) {
        try {
            return ProviderDomain.valueOf(domain.trim().toUpperCase(Locale.ROOT)).name();
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "非法集成领域：" + domain);
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private ProjectRef requireProject(String projectKey) {
        return projectIdentityPort.findActiveByKey(projectKey)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.PROJECT_NOT_FOUND, ErrorCode.PROJECT_NOT_FOUND.message()));
    }

    private static void requireAuthenticated(SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, ErrorCode.ACCESS_TOKEN_MISSING.message());
        }
    }

    private static void requireSystemAdmin(SteadTrackPrincipal principal) {
        if (principal == null || !principal.systemAdmin()) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN.message());
        }
    }

    private void requireCanRead(ConnectionRecord conn, SteadTrackPrincipal principal) {
        requireAuthenticated(principal);
        if (principal.systemAdmin()) {
            return;
        }
        boolean visible = switch (conn.scopeType()) {
            case GLOBAL -> true;
            case PROJECT_OWNED -> conn.ownerProjectId() != null
                    && projectIdentityPort.roleOfProjectId(conn.ownerProjectId(), principal.userId()) != null;
            case PROJECT_RESTRICTED -> conn.allowedProjectIds().stream()
                    .anyMatch(id -> projectIdentityPort.roleOfProjectId(id, principal.userId()) != null);
        };
        if (visible) {
            return;
        }
        throw new ForbiddenException(ErrorCode.INTEGRATION_CONNECTION_ACCESS_DENIED.message());
    }

    private void requireCanManageConnection(ConnectionRecord conn, SteadTrackPrincipal principal) {
        requireAuthenticated(principal);
        if (principal.systemAdmin()) {
            return;
        }
        if (conn.scopeType() == ConnectionScopeType.PROJECT_OWNED && conn.ownerProjectId() != null) {
            requireCanManageProject(conn.ownerProjectId(), principal);
            return;
        }
        throw new ForbiddenException(ErrorCode.FORBIDDEN.message());
    }

    private void requireCanManageProject(long projectId, SteadTrackPrincipal principal) {
        if (principal.systemAdmin()) {
            return;
        }
        ProjectRole role = projectIdentityPort.roleOfProjectId(projectId, principal.userId());
        if (role != ProjectRole.ADMIN && role != ProjectRole.OWNER) {
            throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
        }
    }
}
