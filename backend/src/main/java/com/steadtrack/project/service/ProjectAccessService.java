// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import org.springframework.stereotype.Service;

/**
 * {@link ProjectRolePort} 的 project 模块实现（架构设计 §5.2.2、§5.2.3）。
 *
 * <p>M0 不缓存：每次按 {@code (project_key → project_id, user_id)} 两次点查，
 * 保证成员移除后权限立即失效（FR-PROJ-02）。M2 压测后再评估缓存。</p>
 */
@Service
public class ProjectAccessService implements ProjectRolePort {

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
        String role = projectMemberMapper.findRole(project.getId(), userId);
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
