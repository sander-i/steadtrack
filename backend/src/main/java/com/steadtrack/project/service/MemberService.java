// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectMember;
import com.steadtrack.project.domain.ProjectStatus;
import com.steadtrack.project.dto.MemberInviteRequest;
import com.steadtrack.project.dto.MemberResponse;
import com.steadtrack.project.dto.MemberRoleUpdateRequest;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserCandidate;
import com.steadtrack.user.api.UserQueryPort;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目成员管理（FR-PROJ-02）：邀请、改角色、移除。
 *
 * <p>M0 不启用权限缓存，移除成员后下一次请求即按主键点查返回非成员（立即失效）。
 * 变更写结构化应用日志（评审决策 D-02）。</p>
 */
@Service
public class MemberService {

    private static final Logger log = LoggerFactory.getLogger(MemberService.class);

    private static final int DEFAULT_CANDIDATE_LIMIT = 20;
    private static final int MAX_CANDIDATE_LIMIT = 50;

    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final UserQueryPort userQueryPort;
    private final PermissionService permissionService;

    public MemberService(ProjectMapper projectMapper,
            ProjectMemberMapper projectMemberMapper,
            UserQueryPort userQueryPort,
            PermissionService permissionService) {
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.userQueryPort = userQueryPort;
        this.permissionService = permissionService;
    }

    /**
     * 成员列表（含用户摘要），按角色 ADMIN、OWNER、MEMBER、VIEWER，再按用户名排序。
     */
    public List<MemberResponse> list(String key) {
        Project project = requireProject(key);
        if (!permissionService.isMember(key)) {
            throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                    ErrorCode.NOT_PROJECT_MEMBER.message());
        }
        return projectMemberMapper.findByProjectId(project.getId()).stream()
                .map(this::toResponse)
                .sorted(Comparator
                        .comparingInt((MemberResponse row) -> roleRank(row.role()))
                        .thenComparing(row -> row.username() == null ? "" : row.username(),
                                String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /**
     * 邀请候选用户：ACTIVE、未删除，且尚未加入本项目。
     *
     * <p>只读查询，归档项目也允许调用；项目不存在 3001。</p>
     *
     * @param keyword 登录名 / 昵称 / 邮箱模糊关键字；空表示返回最近用户
     * @param limit   返回条数，默认 20、上限 50
     */
    public List<UserCandidate> inviteCandidates(String key, String keyword, int limit) {
        Project project = requireProject(key);
        int safeLimit = limit <= 0 ? DEFAULT_CANDIDATE_LIMIT
                : Math.min(limit, MAX_CANDIDATE_LIMIT);
        Set<Long> memberIds = projectMemberMapper.findByProjectId(project.getId()).stream()
                .map(ProjectMember::getUserId)
                .collect(Collectors.toSet());
        String normalized = keyword == null || keyword.isBlank() ? null : keyword.trim();
        // 多取「成员数」条，保证排除已是成员的用户后仍能凑满 safeLimit。
        return userQueryPort.searchActive(normalized, safeLimit + memberIds.size()).stream()
                .filter(candidate -> !memberIds.contains(candidate.userId()))
                .limit(safeLimit)
                .toList();
    }

    /**
     * 邀请成员：用户不存在 2020；已是成员 3013；role 非法 3021。
     */
    @Transactional
    public MemberResponse invite(String key, MemberInviteRequest request) {
        Project project = requireProject(key);
        requireActive(project);
        ProjectRole role = parseRole(request.role());
        UserAuthSnapshot user = userQueryPort.findById(request.userId());
        if (user == null) {
            throw new NotFoundException(ErrorCode.USER_NOT_FOUND, ErrorCode.USER_NOT_FOUND.message());
        }
        if (projectMemberMapper.find(project.getId(), request.userId()) != null) {
            throw new ConflictException(ErrorCode.MEMBER_EXISTS, ErrorCode.MEMBER_EXISTS.message());
        }
        try {
            projectMemberMapper.insert(project.getId(), request.userId(), role.name());
        } catch (DuplicateKeyException ex) {
            // 并发邀请：复合主键兜底
            throw new ConflictException(ErrorCode.MEMBER_EXISTS, ErrorCode.MEMBER_EXISTS.message());
        }
        log.info("project member invited key={} userId={} role={}", key, request.userId(), role);
        return toResponse(requireMember(project.getId(), request.userId()));
    }

    /**
     * 修改成员角色；项目负责人（{@code project.owner_id}）不可改角色 3012。
     */
    @Transactional
    public MemberResponse updateRole(String key, long userId, MemberRoleUpdateRequest request) {
        Project project = requireProject(key);
        requireActive(project);
        ProjectRole role = parseRole(request.role());
        ProjectMember member = requireMember(project.getId(), userId);
        if (userId == project.getOwnerId() && !role.name().equals(member.getRole())) {
            throw new ConflictException(ErrorCode.CANNOT_REMOVE_OWNER,
                    ErrorCode.CANNOT_REMOVE_OWNER.message());
        }
        if (!role.name().equals(member.getRole())) {
            projectMemberMapper.updateRole(project.getId(), userId, role.name());
            log.info("project member role changed key={} userId={} role={}", key, userId, role);
        }
        return toResponse(requireMember(project.getId(), userId));
    }

    /**
     * 移除成员：负责人不可移除 3012；不存在时幂等返回。
     */
    @Transactional
    public void remove(String key, long userId) {
        Project project = requireProject(key);
        requireActive(project);
        if (userId == project.getOwnerId()) {
            throw new ConflictException(ErrorCode.CANNOT_REMOVE_OWNER,
                    ErrorCode.CANNOT_REMOVE_OWNER.message());
        }
        int removed = projectMemberMapper.delete(project.getId(), userId);
        if (removed > 0) {
            log.info("project member removed key={} userId={}", key, userId);
        }
    }

    private ProjectMember requireMember(long projectId, long userId) {
        ProjectMember member = projectMemberMapper.find(projectId, userId);
        if (member == null) {
            throw new NotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "成员不存在");
        }
        return member;
    }

    private MemberResponse toResponse(ProjectMember member) {
        UserAuthSnapshot user = userQueryPort.findById(member.getUserId());
        return new MemberResponse(
                member.getUserId(),
                user == null ? null : user.username(),
                user == null ? null : user.displayName(),
                user == null ? null : user.avatarUrl(),
                member.getRole(),
                member.getCreatedAt());
    }

    private Project requireProject(String key) {
        Project project = key == null ? null : projectMapper.findByKey(key);
        if (project == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        return project;
    }

    private void requireActive(Project project) {
        if (ProjectStatus.ARCHIVED.name().equals(project.getStatus())) {
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    private static ProjectRole parseRole(String raw) {
        if (raw == null) {
            throw new BadRequestException(ErrorCode.STATE_CATEGORY_INVALID,
                    "角色只允许 ADMIN/OWNER/MEMBER/VIEWER");
        }
        try {
            return ProjectRole.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException(ErrorCode.STATE_CATEGORY_INVALID,
                    "角色只允许 ADMIN/OWNER/MEMBER/VIEWER");
        }
    }

    private static int roleRank(String role) {
        if (ProjectRole.ADMIN.name().equals(role)) {
            return 0;
        }
        if (ProjectRole.OWNER.name().equals(role)) {
            return 1;
        }
        if (ProjectRole.MEMBER.name().equals(role)) {
            return 2;
        }
        if (ProjectRole.VIEWER.name().equals(role)) {
            return 3;
        }
        return 4;
    }
}
