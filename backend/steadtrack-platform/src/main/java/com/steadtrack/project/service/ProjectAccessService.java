package com.steadtrack.project.service;

import com.steadtrack.common.security.ProjectIdentityPort;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectStatus;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * {@link ProjectRolePort} 与 {@link ProjectIdentityPort} 的 project 模块实现。
 *
 * <p>M0 不缓存：每次按 {@code (project_key → project_id, user_id)} 两次点查，
 * 保证成员移除后权限立即失效（FR-PROJ-02）。M2 压测后再评估缓存。</p>
 */
@Service
public class ProjectAccessService implements ProjectRolePort, ProjectIdentityPort {

    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;

    public ProjectAccessService(ProjectMapper projectMapper,
            ProjectMemberMapper projectMemberMapper) {
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
    }

    @Override
    public ProjectRole roleOf(String projectKey, long userId) {
        if (projectKey == null || projectKey.isBlank()) {
            return null;
        }
        Project project = projectMapper.findByKey(projectKey);
        if (project == null) {
            return null;
        }
        return parseRole(projectMemberMapper.findRole(project.getId(), userId));
    }

    @Override
    public Optional<ProjectRef> findActiveByKey(String projectKey) {
        if (projectKey == null || projectKey.isBlank()) {
            return Optional.empty();
        }
        Project project = projectMapper.findByKey(projectKey);
        return Optional.ofNullable(project).map(ProjectAccessService::toRef);
    }

    @Override
    public Optional<ProjectRef> findActiveById(long projectId) {
        Project project = projectMapper.findByIdActive(projectId);
        return Optional.ofNullable(project).map(ProjectAccessService::toRef);
    }

    @Override
    public ProjectRole roleOfProjectId(long projectId, long userId) {
        Project project = projectMapper.findByIdActive(projectId);
        if (project == null) {
            return null;
        }
        return parseRole(projectMemberMapper.findRole(project.getId(), userId));
    }

    private static ProjectRef toRef(Project project) {
        boolean archived = ProjectStatus.ARCHIVED.name().equalsIgnoreCase(project.getStatus());
        return new ProjectRef(project.getId(), project.getKey(), project.getName(), archived);
    }

    private static ProjectRole parseRole(String role) {
        if (role == null) {
            return null;
        }
        try {
            return ProjectRole.valueOf(role);
        } catch (IllegalArgumentException ex) {
            // 数据库 CHECK 已限制取值；防御异常数据，按非成员处理。
            return null;
        }
    }
}
