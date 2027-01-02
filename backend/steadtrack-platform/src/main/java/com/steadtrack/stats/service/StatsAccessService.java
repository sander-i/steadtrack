// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.api.StatsProjectPort;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import java.time.ZoneId;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 统计查询的项目范围解析（契约：指定项目需 VIEW；未指定聚合可访问 ACTIVE 项目）。
 */
@Service
public class StatsAccessService {

    /** 统计固定时区（FR-STAT-07）。 */
    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final StatsProjectPort projectPort;
    private final PermissionService permissionService;

    public StatsAccessService(StatsProjectPort projectPort,
            PermissionService permissionService) {
        this.projectPort = projectPort;
        this.permissionService = permissionService;
    }

    /**
     * 解析统计范围。
     *
     * @param projectKey 可选项目 key；空白表示聚合
     */
    public StatsScope resolve(String projectKey, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
        if (projectKey != null && !projectKey.isBlank()) {
            ProjectRef project = projectPort.findByKey(projectKey.trim());
            if (project == null) {
                throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                        ErrorCode.PROJECT_NOT_FOUND.message());
            }
            // 归档项目仍可查询（FR-PROJ-04）；权限按项目成员判定。
            if (!permissionService.isMember(project.key())) {
                throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                        ErrorCode.NOT_PROJECT_MEMBER.message());
            }
            return new StatsScope(project.key(), List.of(project));
        }
        List<ProjectRef> projects = projectPort.activeProjectsFor(principal.userId(),
                principal.systemAdmin());
        return new StatsScope(null, projects);
    }

    /**
     * 解析统计范围：指定项目需 {@code EXPORT} 能力（四种项目角色均具备），
     * 非成员 3010；未指定时与统计接口一致（管理员全部 ACTIVE / 普通用户参与的 ACTIVE）。
     *
     * <p>归档项目仍可导出（导历史数据），不做 ACTIVE 校验。</p>
     */
    public StatsScope resolveExport(String projectKey, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
        if (projectKey != null && !projectKey.isBlank()) {
            ProjectRef project = projectPort.findByKey(projectKey.trim());
            if (project == null) {
                throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                        ErrorCode.PROJECT_NOT_FOUND.message());
            }
            if (!permissionService.isMember(project.key())) {
                throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                        ErrorCode.NOT_PROJECT_MEMBER.message());
            }
            if (!permissionService.has(project.key(), ProjectPermission.EXPORT)) {
                throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                        ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
            }
            return new StatsScope(project.key(), List.of(project));
        }
        List<ProjectRef> projects = projectPort.activeProjectsFor(principal.userId(),
                principal.systemAdmin());
        return new StatsScope(null, projects);
    }

    /**
     * 统计范围：指定项目时 {@code projectKey} 非空且 projects 只有一项；
     * 聚合时 {@code projectKey=null}，projects 为可访问的 ACTIVE 项目。
     */
    public record StatsScope(String projectKey, List<ProjectRef> projects) {

        public List<Long> projectIds() {
            return projects.stream().map(ProjectRef::id).toList();
        }
    }
}