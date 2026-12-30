// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.Etag;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.dto.JointIterationDtos.ProjectReleasePolicyResponse;
import com.steadtrack.release.dto.JointIterationDtos.UpdateProjectReleasePolicyRequest;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.repository.JointIterationRepository.WorkspaceConfig;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目级联合迭代发布策略管理服务。
 *
 * <p>当项目尚未持久化策略行时，按 {@code V31__joint_iteration_release.sql} 约定的安全默认值返回；
 * 更新时强制要求 {@code If-Match} 乐观锁版本号与 {@code MANAGE_PROJECT} 权限。</p>
 */
@Service
public class ProjectReleasePolicyService {

    private static final int MIN_RESOLVE_ATTEMPTS = 1;
    private static final int MAX_RESOLVE_ATTEMPTS = 20;

    private final JointIterationRepository repository;
    private final ProjectMapper projectMapper;
    private final ProjectRolePort projectRolePort;

    public ProjectReleasePolicyService(JointIterationRepository repository,
            ProjectMapper projectMapper,
            ProjectRolePort projectRolePort) {
        this.repository = repository;
        this.projectMapper = projectMapper;
        this.projectRolePort = projectRolePort;
    }

    /**
     * 查询项目级联合迭代发布策略（需具备项目查看权限）。
     *
     * @param projectKey 项目 Key
     * @param principal 当前登录用户
     * @return 发布策略响应 DTO
     */
    public ProjectReleasePolicyResponse getPolicy(String projectKey, SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requirePermission(project, principal, ProjectPermission.VIEW);
        ProjectReleasePolicy policy = getEffectivePolicy(project.getId());
        return toResponse(project, policy);
    }

    /**
     * 获取项目有效发布策略（若尚未落库则返回安全默认值）。
     *
     * @param projectId 项目 ID
     * @return 有效发布策略
     */
    public ProjectReleasePolicy getEffectivePolicy(long projectId) {
        return repository.findProjectPolicy(projectId)
                .orElseGet(() -> defaultPolicy(projectId));
    }

    /**
     * 更新项目级联合迭代发布策略（需 {@code MANAGE_PROJECT} 权限与 {@code If-Match} 乐观锁）。
     *
     * @param projectKey 项目 Key
     * @param ifMatchHeader {@code If-Match} 乐观锁头
     * @param request 更新请求
     * @param principal 当前登录用户
     * @return 更新后的发布策略响应 DTO
     */
    @Transactional
    public ProjectReleasePolicyResponse updatePolicy(String projectKey, String ifMatchHeader,
            UpdateProjectReleasePolicyRequest request, SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requireActiveProject(project);
        requirePermission(project, principal, ProjectPermission.MANAGE_PROJECT);
        if (request == null) {
            throw ManifestRevisionRules.badRequest("请求体不能为空");
        }
        long expectedVersion = Etag.parse(ifMatchHeader);

        ProjectReleasePolicy defaults = defaultPolicy(project.getId());
        ProjectReleasePolicy current = repository.lockOrInitProjectPolicy(project.getId(), defaults);
        if (current.getVersion() != expectedVersion) {
            throw ManifestRevisionRules.policyVersionConflict(
                    "项目发布策略已被他人修改，期望版本 " + expectedVersion + "，当前版本 " + current.getVersion());
        }

        if (request.defaultBaseRef() != null) {
            String baseRef = ManifestRevisionRules.trimToNull(request.defaultBaseRef());
            if (baseRef == null) {
                throw ManifestRevisionRules.badRequest("defaultBaseRef 不能为空白");
            }
            current.setDefaultBaseRef(ManifestRevisionRules.normalizeBaseRef(baseRef));
        }
        if (request.queueDriftPolicy() != null) {
            current.setQueueDriftPolicy(request.queueDriftPolicy());
        }
        if (request.mergeStrategy() != null) {
            current.setMergeStrategy(request.mergeStrategy());
        }
        if (request.requireApprovalForLowRisk() != null) {
            current.setRequireApprovalForLowRisk(request.requireApprovalForLowRisk());
        }
        if (request.aiAutoResolveEnabled() != null) {
            current.setAiAutoResolveEnabled(request.aiAutoResolveEnabled());
        }
        if (request.maxResolveAttempts() != null) {
            int attempts = request.maxResolveAttempts();
            if (attempts < MIN_RESOLVE_ATTEMPTS || attempts > MAX_RESOLVE_ATTEMPTS) {
                throw ManifestRevisionRules.badRequest(
                        "maxResolveAttempts 必须在 " + MIN_RESOLVE_ATTEMPTS
                                + " 到 " + MAX_RESOLVE_ATTEMPTS + " 之间");
            }
            current.setMaxResolveAttempts(attempts);
        }
        if (request.autoCreateSingleItemRelease() != null) {
            current.setAutoCreateSingleItemRelease(request.autoCreateSingleItemRelease());
        }
        if (request.highRiskPathPatterns() != null) {
            current.setHighRiskPathPatterns(new ArrayList<>(
                    ManifestRevisionRules.normalizePaths(request.highRiskPathPatterns())));
        }
        if (request.mediumRiskPathPatterns() != null) {
            current.setMediumRiskPathPatterns(new ArrayList<>(
                    ManifestRevisionRules.normalizePaths(request.mediumRiskPathPatterns())));
        }
        if (request.previewStrategy() != null) {
            current.setPreviewStrategy(request.previewStrategy());
        }
        current.setUpdatedBy(principal == null ? null : principal.userId());

        int updated = repository.updateProjectPolicyWithVersion(current, expectedVersion);
        if (updated == 0) {
            throw ManifestRevisionRules.policyVersionConflict("项目发布策略乐观锁更新冲突，请刷新后重试");
        }
        ProjectReleasePolicy fresh = repository.findProjectPolicy(project.getId()).orElse(current);
        return toResponse(project, fresh);
    }

    private ProjectReleasePolicy defaultPolicy(long projectId) {
        ProjectReleasePolicy policy = new ProjectReleasePolicy();
        policy.setProjectId(projectId);
        WorkspaceConfig ws = repository.findProjectWorkspaceConfig(projectId).orElse(null);
        String defaultBranch = ws == null ? null : ws.defaultBranch();
        policy.setDefaultBaseRef(ManifestRevisionRules.resolveBaseRef(null, null, defaultBranch));
        return policy;
    }

    private ProjectReleasePolicyResponse toResponse(Project project, ProjectReleasePolicy p) {
        return new ProjectReleasePolicyResponse(
                project.getId(),
                project.getKey(),
                p.getDefaultBaseRef(),
                p.getQueueDriftPolicy(),
                p.getMergeStrategy(),
                p.isRequireApprovalForLowRisk(),
                p.isAiAutoResolveEnabled(),
                p.getMaxResolveAttempts(),
                p.isAutoCreateSingleItemRelease(),
                p.getHighRiskPathPatterns() == null ? List.of() : List.copyOf(p.getHighRiskPathPatterns()),
                p.getMediumRiskPathPatterns() == null
                        ? List.of() : List.copyOf(p.getMediumRiskPathPatterns()),
                p.getPreviewStrategy(),
                p.getVersion(),
                p.getUpdatedBy(),
                p.getUpdatedAt());
    }

    private Project requireProject(String projectKey) {
        Project project = projectKey == null ? null : projectMapper.findByKey(projectKey.trim());
        if (project == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        return project;
    }

    private void requireActiveProject(Project project) {
        if (project.isArchived()) {
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    private void requirePermission(Project project, SteadTrackPrincipal principal,
            ProjectPermission permission) {
        if (principal == null) {
            throw ManifestRevisionRules.forbidden("未登录用户无权访问发布策略");
        }
        if (principal.systemAdmin()) {
            return;
        }
        ProjectRole role = projectRolePort.roleOf(project.getKey(), principal.userId());
        if (role == null || !role.allows(permission)) {
            throw ManifestRevisionRules.forbidden("缺少项目发布权限：" + permission.name());
        }
    }
}
