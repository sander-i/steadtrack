// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.project.api.StatsProjectPort;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * {@link StatsProjectPort} 的 project 模块实现（P5）。
 *
 * <p>只读查询，不缓存：统计查询与调度每次都拿最新项目状态，归档后在夜间
 * 任务中的过滤立即生效（评审决策 D-07）。</p>
 */
@Service
public class ProjectStatsAdapter implements StatsProjectPort {

    private final ProjectMapper projectMapper;

    public ProjectStatsAdapter(ProjectMapper projectMapper) {
        this.projectMapper = projectMapper;
    }

    @Override
    public List<ProjectRef> activeProjectsFor(long userId, boolean systemAdmin) {
        List<Project> projects = systemAdmin
                ? projectMapper.findActive()
                : projectMapper.findActiveForMember(userId);
        return projects.stream().map(ProjectStatsAdapter::toRef).toList();
    }

    @Override
    public ProjectRef findByKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        Project project = projectMapper.findByKey(key);
        return project == null ? null : toRef(project);
    }

    private static ProjectRef toRef(Project project) {
        return new ProjectRef(project.getId(), project.getKey(), project.getName(),
                project.getStatus());
    }
}