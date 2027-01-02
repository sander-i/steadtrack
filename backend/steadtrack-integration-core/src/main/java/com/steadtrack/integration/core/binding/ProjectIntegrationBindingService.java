package com.steadtrack.integration.core.binding;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ProjectIdentityPort;
import com.steadtrack.common.security.ProjectIdentityPort.ProjectRef;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ConnectionRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ProjectBindingRecord;
import com.steadtrack.integration.core.dto.IntegrationDtos.CreateBindingRequest;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpdateBindingRequest;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目级集成绑定服务（统一替代旧 {@code project_workspace}）。
 */
@Service
public class ProjectIntegrationBindingService {

    public static final String DEFAULT_BINDING_ROLE = "PRIMARY";

    private final IntegrationCoreRepository repository;
    private final ProjectIdentityPort projectIdentityPort;

    public ProjectIntegrationBindingService(
            IntegrationCoreRepository repository,
            ProjectIdentityPort projectIdentityPort) {
        this.repository = repository;
        this.projectIdentityPort = projectIdentityPort;
    }

    /** 列出项目全部集成绑定。 */
    @Transactional(readOnly = true)
    public List<ProjectBindingRecord> listByProject(String projectKey, SteadTrackPrincipal principal) {
        ProjectRef project = requireProject(projectKey);
        requireMember(project, principal);
        return repository.listBindingsByProject(project.id());
    }

    /** 创建项目集成绑定，强制校验目标连接可见性与领域匹配。 */
    @Transactional(rollbackFor = Exception.class)
    public ProjectBindingRecord create(
            String projectKey, CreateBindingRequest request, SteadTrackPrincipal principal) {
        ProjectRef project = requireProject(projectKey);
        requireCanManage(project, principal);
        requireActive(project);
        if (request.connectionId() == null || request.connectionId() <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "connectionId 不能为空");
        }
        String domain = normalizeDomain(request.domain());
        String role = normalizeBindingRole(request.bindingRole());
        ConnectionRecord connection = requireAccessibleConnection(request.connectionId(), project.id());
        if (!connection.domain().equalsIgnoreCase(domain)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "连接领域 " + connection.domain() + " 与绑定领域 " + domain + " 不匹配");
        }
        boolean enabled = request.enabled() == null || request.enabled();
        Long actorId = principal == null ? null : principal.userId();
        try {
            long id = repository.insertBinding(
                    project.id(),
                    connection.id(),
                    domain,
                    role,
                    request.externalRef().trim(),
                    trimToNull(request.externalId()),
                    request.config() == null ? Map.of() : request.config(),
                    enabled,
                    actorId);
            return repository.findBindingById(id, project.id())
                    .orElseThrow(() -> new IllegalStateException("绑定创建后未找到记录"));
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.INTEGRATION_BINDING_CONFLICT,
                    "该项目在领域 " + domain + " 下已存在角色为 " + role + " 的绑定");
        }
    }

    /** 更新项目集成绑定（If-Match 乐观锁）。 */
    @Transactional(rollbackFor = Exception.class)
    public ProjectBindingRecord update(
            String projectKey,
            long bindingId,
            long expectedVersion,
            UpdateBindingRequest request,
            SteadTrackPrincipal principal) {
        ProjectRef project = requireProject(projectKey);
        requireCanManage(project, principal);
        requireActive(project);
        ProjectBindingRecord existing = repository.findBindingById(bindingId, project.id())
                .orElseThrow(() -> new NotFoundException("项目集成绑定不存在"));
        long targetConnId = request.connectionId() == null ? existing.connectionId() : request.connectionId();
        ConnectionRecord connection = requireAccessibleConnection(targetConnId, project.id());
        if (!connection.domain().equalsIgnoreCase(existing.domain())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "连接领域 " + connection.domain() + " 与原绑定领域 " + existing.domain() + " 不匹配");
        }
        String externalRef = request.externalRef() == null || request.externalRef().isBlank()
                ? existing.externalRef() : request.externalRef().trim();
        String externalId = request.externalId() == null ? existing.externalId() : trimToNull(request.externalId());
        Map<String, Object> config = request.config() == null ? existing.config() : request.config();
        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();
        Long actorId = principal == null ? null : principal.userId();

        boolean updated = repository.updateBinding(
                bindingId, project.id(), expectedVersion, targetConnId,
                externalRef, externalId, config, enabled, actorId);
        if (!updated) {
            throw new BusinessException(ErrorCode.INTEGRATION_BINDING_CONFLICT,
                    "集成绑定版本冲突，请刷新后重试");
        }
        return repository.findBindingById(bindingId, project.id())
                .orElseThrow(() -> new IllegalStateException("绑定更新后未找到记录"));
    }

    /** 删除项目集成绑定。 */
    @Transactional(rollbackFor = Exception.class)
    public void delete(String projectKey, long bindingId, SteadTrackPrincipal principal) {
        ProjectRef project = requireProject(projectKey);
        requireCanManage(project, principal);
        requireActive(project);
        if (!repository.deleteBinding(bindingId, project.id())) {
            throw new NotFoundException("项目集成绑定不存在");
        }
    }

    /**
     * 按项目、领域与角色解析启用的绑定记录（供业务层与 {@code ProviderRegistry} 调用）。
     */
    @Transactional(readOnly = true)
    public Optional<ProjectBindingRecord> findActiveBinding(
            long projectId, ProviderDomain domain, String bindingRole) {
        return repository.findBindingByRole(
                        projectId, domain.name(), normalizeBindingRole(bindingRole))
                .filter(ProjectBindingRecord::enabled);
    }

    /**
     * 校验指定连接是否对目标项目可见且可用。
     */
    public ConnectionRecord requireAccessibleConnection(long connectionId, long projectId) {
        ConnectionRecord connection = repository.findConnectionById(connectionId)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND,
                        ErrorCode.INTEGRATION_CONNECTION_NOT_FOUND.message()));
        if (!connection.enabled() || !isConnectionVisibleToProject(connection, projectId)) {
            throw new BusinessException(
                    ErrorCode.INTEGRATION_CONNECTION_ACCESS_DENIED,
                    ErrorCode.INTEGRATION_CONNECTION_ACCESS_DENIED.message());
        }
        return connection;
    }

    public boolean isConnectionVisibleToProject(ConnectionRecord connection, long projectId) {
        return connection != null && connection.visibleTo(projectId);
    }

    private static String normalizeDomain(String domain) {
        try {
            return ProviderDomain.valueOf(domain.trim().toUpperCase(Locale.ROOT)).name();
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "非法集成领域：" + domain);
        }
    }

    private static String normalizeBindingRole(String bindingRole) {
        if (bindingRole == null || bindingRole.isBlank()) {
            return DEFAULT_BINDING_ROLE;
        }
        return bindingRole.trim().toUpperCase(Locale.ROOT);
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

    private static void requireActive(ProjectRef project) {
        if (project.archived()) {
            throw new BusinessException(ErrorCode.PROJECT_ARCHIVED, ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    private void requireMember(ProjectRef project, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, ErrorCode.ACCESS_TOKEN_MISSING.message());
        }
        if (principal.systemAdmin()) {
            return;
        }
        if (projectIdentityPort.roleOfProjectId(project.id(), principal.userId()) == null) {
            throw new BusinessException(ErrorCode.NOT_PROJECT_MEMBER, ErrorCode.NOT_PROJECT_MEMBER.message());
        }
    }

    private void requireCanManage(ProjectRef project, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, ErrorCode.ACCESS_TOKEN_MISSING.message());
        }
        if (principal.systemAdmin()) {
            return;
        }
        ProjectRole role = projectIdentityPort.roleOfProjectId(project.id(), principal.userId());
        if (role != ProjectRole.ADMIN && role != ProjectRole.OWNER) {
            throw new BusinessException(ErrorCode.PROJECT_ROLE_INSUFFICIENT, ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
        }
    }
}
