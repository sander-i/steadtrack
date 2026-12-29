// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.ProjectWorkspace;
import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceUpdateRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目工作区配置（STEADTRACK-38）。
 *
 * <p>保存代码仓库 / GitLab 项目 / 默认分支 / 预览模板；非空的仓库映射字段会覆盖项目预检规则中的
 * 对应字段。本服务不依赖 AI 功能开关，项目成员可读，项目负责人或系统管理员可写。</p>
 */
@Service
public class ProjectWorkspaceService {

    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_FIELD_LENGTH = 500;
    private static final int MAX_BRANCH_LENGTH = 200;
    private static final Pattern DIGITS = Pattern.compile("^[0-9]+$");

    private final AiRepository repository;
    private final WorkItemQueryService workItemQueryService;
    private final PermissionService permissionService;
    private final AiAuditService auditService;

    public ProjectWorkspaceService(AiRepository repository,
            WorkItemQueryService workItemQueryService, PermissionService permissionService,
            AiAuditService auditService) {
        this.repository = repository;
        this.workItemQueryService = workItemQueryService;
        this.permissionService = permissionService;
        this.auditService = auditService;
    }

    /** 读取项目工作区；无记录返回默认值（name 回退项目名称，version=0）。 */
    @Transactional(readOnly = true)
    public ProjectWorkspaceResponse getWorkspace(String projectKey) {
        Project project = workItemQueryService.requireProject(projectKey);
        workItemQueryService.requireMember(project);
        workItemQueryService.requirePermission(project, ProjectPermission.VIEW);
        Optional<ProjectWorkspace> found = repository.findProjectWorkspace(project.getId());
        if (found == null || found.isEmpty()) {
            return toResponse(project, ProjectWorkspace.defaults(project.getId(), project.getName()));
        }
        return toResponse(project, found.get());
    }

    /** 保存项目工作区：If-Match 乐观锁 + 校验 + 审计。 */
    @Transactional(rollbackFor = Exception.class)
    public ProjectWorkspaceResponse updateWorkspace(String projectKey, long expectedVersion,
            ProjectWorkspaceUpdateRequest request, SteadTrackPrincipal principal) {
        Project project = workItemQueryService.requireProject(projectKey);
        requireCanManage(project, principal);
        workItemQueryService.requireActive(project);
        if (expectedVersion < 0) {
            throw new BadRequestException("配置版本号非法");
        }
        ProjectWorkspaceUpdateRequest req = request == null
                ? new ProjectWorkspaceUpdateRequest(null, null, null, null, null, null)
                : request;
        String name = trimToEmpty(req.name(), MAX_NAME_LENGTH, "工作区名称");
        if (name.isEmpty()) {
            name = trimToEmpty(project.getName(), MAX_NAME_LENGTH, "工作区名称");
        }
        String workspacePath = trimToEmpty(req.workspacePath(), MAX_FIELD_LENGTH, "工作区路径");
        String repositoryUrl = trimToEmpty(req.repositoryUrl(), MAX_FIELD_LENGTH, "仓库地址");
        String gitlabProjectId = trimToEmpty(req.gitlabProjectId(), MAX_FIELD_LENGTH,
                "GitLab 项目 ID");
        String defaultBranch = trimToEmpty(req.defaultBranch(), MAX_BRANCH_LENGTH, "默认分支");
        String previewUrlTemplate = trimToEmpty(req.previewUrlTemplate(), MAX_FIELD_LENGTH,
                "预览地址模板");
        validateRepositoryFields(repositoryUrl, gitlabProjectId);

        Optional<ProjectWorkspace> foundBefore = repository.findProjectWorkspace(project.getId());
        ProjectWorkspace before = foundBefore == null ? null : foundBefore.orElse(null);
        long actorId = principal == null ? 0L : principal.userId();
        ProjectWorkspace desired = new ProjectWorkspace(
                0L,
                project.getId(),
                name,
                workspacePath,
                repositoryUrl,
                gitlabProjectId,
                defaultBranch,
                previewUrlTemplate,
                0L,
                actorId,
                null);
        boolean ok = repository.upsertProjectWorkspace(desired, expectedVersion);
        if (!ok) {
            long actualVersion = repository.findProjectWorkspace(project.getId())
                    .map(ProjectWorkspace::version).orElse(0L);
            throw versionConflict(actualVersion, expectedVersion);
        }
        ProjectWorkspace saved = repository.findProjectWorkspace(project.getId())
                .orElseThrow(() -> new IllegalStateException("项目工作区保存后未找到记录"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actorId", actorId);
        data.put("projectId", project.getId());
        data.put("projectKey", project.getKey());
        data.put("beforeVersion", expectedVersion);
        data.put("version", saved.version());
        data.put("workspace", workspaceSnapshot(saved));
        if (before != null) {
            data.put("before", workspaceSnapshot(before));
        }
        auditService.appendConfigEvent(project.getId(), "PROJECT_WORKSPACE_UPDATED",
                "更新项目工作区「" + saved.name() + "」（版本 " + saved.version() + "）", data);
        return toResponse(project, saved);
    }

    private void requireCanManage(Project project, SteadTrackPrincipal principal) {
        if (principal != null && principal.systemAdmin()) {
            return;
        }
        if (!permissionService.has(project.getKey(), ProjectPermission.MANAGE_PROJECT)) {
            throw new BusinessException(ErrorCode.AI_PERMISSION_DENIED, "无权限：需要项目负责人");
        }
    }

    private static void validateRepositoryFields(String repositoryUrl, String gitlabProjectId) {
        boolean hasUrl = !repositoryUrl.isEmpty();
        boolean hasGitlabId = !gitlabProjectId.isEmpty();
        if (hasUrl != hasGitlabId) {
            throw new BadRequestException("仓库地址与 GitLab 项目 ID 需同时填写或同时留空");
        }
        if (hasUrl) {
            String lower = repositoryUrl.toLowerCase(Locale.ROOT);
            boolean validPrefix = lower.startsWith("http://") || lower.startsWith("https://")
                    || repositoryUrl.startsWith("git@");
            if (!validPrefix) {
                throw new BadRequestException(
                        "仓库地址仅支持 http://、https:// 或 git@ 开头");
            }
        }
        if (hasGitlabId && !DIGITS.matcher(gitlabProjectId).matches()) {
            throw new BadRequestException("GitLab 项目 ID 必须为纯数字");
        }
    }

    private static String trimToEmpty(String value, int maxLength, String label) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.length() > maxLength) {
            throw new BadRequestException(label + "不能超过 " + maxLength + " 字符");
        }
        return trimmed;
    }

    private static BusinessException versionConflict(long actual, long expected) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("currentVersion", actual);
        payload.put("expectedVersion", expected);
        return new BusinessException(ErrorCode.AI_CONFIG_VERSION_CONFLICT,
                "配置版本冲突，请刷新后重试", payload);
    }

    /** 供全局配置页转换工作区列表行（无记录返回默认值）。 */
    public static ProjectWorkspaceResponse toResponse(AiRepository.ProjectWorkspaceRow row) {
        ProjectWorkspace workspace = row.workspace();
        if (workspace == null) {
            workspace = ProjectWorkspace.defaults(row.projectId(), row.projectName());
        }
        return buildResponse(row.projectId(), row.projectKey(), row.projectName(), workspace,
                row.updatedByName());
    }

    private ProjectWorkspaceResponse toResponse(Project project, ProjectWorkspace workspace) {
        String updatedByName = workspace.updatedBy() == null
                ? null : auditService.displayName(workspace.updatedBy());
        return buildResponse(project.getId(), project.getKey(), project.getName(), workspace,
                updatedByName);
    }

    private static ProjectWorkspaceResponse buildResponse(long projectId, String projectKey,
            String projectName, ProjectWorkspace workspace, String updatedByName) {
        String name = workspace.name();
        if (name == null || name.isBlank()) {
            name = projectName == null ? "" : projectName;
        }
        String workspacePath = nullToEmpty(workspace.workspacePath());
        String repositoryUrl = nullToEmpty(workspace.repositoryUrl());
        String gitlabProjectId = nullToEmpty(workspace.gitlabProjectId());
        String defaultBranch = nullToEmpty(workspace.defaultBranch());
        String previewUrlTemplate = nullToEmpty(workspace.previewUrlTemplate());
        boolean hasRepositoryLink = !repositoryUrl.isBlank() && !gitlabProjectId.isBlank();
        boolean hasPreviewTemplate = !previewUrlTemplate.isBlank();
        boolean repositoryMappingComplete = hasRepositoryLink && hasPreviewTemplate;
        return new ProjectWorkspaceResponse(
                projectId,
                projectKey,
                projectName == null ? "" : projectName,
                name,
                workspacePath,
                repositoryUrl,
                gitlabProjectId,
                defaultBranch,
                previewUrlTemplate,
                hasRepositoryLink,
                hasPreviewTemplate,
                repositoryMappingComplete,
                workspace.version(),
                workspace.updatedBy(),
                updatedByName,
                workspace.updatedAt());
    }

    private static Map<String, Object> workspaceSnapshot(ProjectWorkspace workspace) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("name", workspace.name());
        snapshot.put("workspacePath", workspace.workspacePath());
        snapshot.put("repositoryUrl", workspace.repositoryUrl());
        snapshot.put("gitlabProjectId", workspace.gitlabProjectId());
        snapshot.put("defaultBranch", workspace.defaultBranch());
        snapshot.put("previewUrlTemplate", workspace.previewUrlTemplate());
        snapshot.put("version", workspace.version());
        return snapshot;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
