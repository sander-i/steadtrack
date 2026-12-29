// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.api.StatsArchiveHook;
import com.steadtrack.project.api.WorkItemStatsPort;
import com.steadtrack.project.api.WorkItemStatsPort.ProjectItemCounts;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectMember;
import com.steadtrack.project.domain.ProjectRow;
import com.steadtrack.project.domain.ProjectStatus;
import com.steadtrack.project.domain.StateCategory;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.dto.MyRoleResponse;
import com.steadtrack.project.dto.ProjectCreateRequest;
import com.steadtrack.project.dto.ProjectResponse;
import com.steadtrack.project.dto.ProjectUpdateRequest;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目 CRUD 与归档（FR-PROJ-01 / FR-PROJ-04）。
 *
 * <p>创建项目时在同一事务内：插入项目 → 插入 {@code project_member(owner, OWNER)} →
 * 插入 4 个默认状态（待办/进行中/已完成/已取消），满足 FR-PROJ-03 的
 * 「每项目至少 1 个 done 类别状态」。</p>
 */
@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);

    /** FR-PROJ-01 / 架构设计 §5.6.3：2–10 位大写字母。 */
    private static final Pattern KEY_PATTERN = Pattern.compile("^[A-Z]{2,10}$");

    /** 默认状态定义：名称、类别、排序（sort 10/20/30/40）。 */
    private static final List<DefaultState> DEFAULT_STATES = List.of(
            new DefaultState("待办", StateCategory.TODO, 10),
            new DefaultState("进行中", StateCategory.DOING, 20),
            new DefaultState("已完成", StateCategory.DONE, 30),
            new DefaultState("已取消", StateCategory.CANCELED, 40));

    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final WorkItemStatsPort workItemStatsPort;
    private final UserQueryPort userQueryPort;
    private final PermissionService permissionService;
    private final ProjectRolePort projectRolePort;
    private final StatsArchiveHook statsArchiveHook;

    public ProjectService(ProjectMapper projectMapper,
            ProjectMemberMapper projectMemberMapper,
            WorkflowStateMapper workflowStateMapper,
            WorkItemStatsPort workItemStatsPort,
            UserQueryPort userQueryPort,
            PermissionService permissionService,
            ProjectRolePort projectRolePort,
            StatsArchiveHook statsArchiveHook) {
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.workItemStatsPort = workItemStatsPort;
        this.userQueryPort = userQueryPort;
        this.permissionService = permissionService;
        this.projectRolePort = projectRolePort;
        this.statsArchiveHook = statsArchiveHook;
    }

    /**
     * 项目列表（FR-PROJ-01）：默认排除归档；status=ALL（大小写不敏感）不按状态过滤；
     * 非系统管理员只返回自己参与的项目。
     */
    public PageResult<ProjectResponse> list(String status, String keyword, boolean mine, String sort,
            int page, int size, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
        String statusFilter = ProjectStatus.ACTIVE.name();
        if (status != null && !status.isBlank()) {
            String normalized = status.trim().toUpperCase(Locale.ROOT);
            if ("ALL".equals(normalized)) {
                // null 表示不追加 status 条件（search / countSearch 的 <if> 分支）。
                statusFilter = null;
            } else {
                ProjectStatus parsed = ProjectStatus.from(normalized);
                if (parsed == null) {
                    throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                            "status 只允许 ALL、ACTIVE 或 ARCHIVED");
                }
                statusFilter = parsed.name();
            }
        }
        String kw = blankToNull(keyword);
        // 系统管理员默认查看全部项目；mine=true 时同样按成员关系收敛（「我参与的」）。
        Long memberUserId = principal.systemAdmin() && !mine ? null : principal.userId();
        String sortField = "updatedAt";
        String sortDirection = "desc";
        if (sort != null && !sort.isBlank()) {
            String[] parts = sort.trim().split(",", -1);
            if (parts.length > 2) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                        "sort 格式应为 field,asc|desc");
            }
            sortField = parts[0].trim();
            if (parts.length == 2) {
                sortDirection = parts[1].trim().toLowerCase(Locale.ROOT);
            }
            if (!("updatedAt".equals(sortField) || "name".equals(sortField)
                    || "key".equals(sortField))
                    || !("asc".equals(sortDirection) || "desc".equals(sortDirection))) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                        "sort 只允许 updatedAt/name/key + asc/desc");
            }
        }
        long total = projectMapper.countSearch(statusFilter, memberUserId, kw);
        List<ProjectRow> rows = total == 0
                ? List.of()
                : projectMapper.search(statusFilter, memberUserId, kw, sortField, sortDirection,
                        size, (long) (page - 1) * size);
        fillItemCounts(rows);
        List<ProjectResponse> list = rows.stream().map(this::toResponse).toList();
        return new PageResult<>(list, total, page, size);
    }

    /**
     * 创建项目（FR-PROJ-01）：key 格式 3004、重复 3002、非系统管理员 2009。
     */
    @Transactional
    public ProjectResponse create(ProjectCreateRequest request, SteadTrackPrincipal principal) {
        if (principal == null || !principal.systemAdmin()) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "只有系统管理员可以创建项目");
        }
        String key = request.key() == null ? null : request.key().trim();
        if (key == null || !KEY_PATTERN.matcher(key).matches()) {
            throw new BadRequestException(ErrorCode.PROJECT_KEY_INVALID,
                    "项目 key 必须为 2–10 位大写字母");
        }
        if (projectMapper.findByKey(key) != null) {
            throw new ConflictException(ErrorCode.PROJECT_KEY_DUPLICATE,
                    ErrorCode.PROJECT_KEY_DUPLICATE.message());
        }
        long ownerId = request.ownerId() == null ? principal.userId() : request.ownerId();
        requireUser(ownerId);

        Project project = new Project();
        project.setKey(key);
        project.setName(request.name().trim());
        project.setDescription(blankToNull(request.description()));
        project.setOwnerId(ownerId);
        project.setStatus(ProjectStatus.ACTIVE.name());
        project.setSeqCounter(0L);
        try {
            projectMapper.insert(project);
        } catch (DuplicateKeyException ex) {
            // 并发创建同 key：唯一索引 uk_project_key 兜底
            throw new ConflictException(ErrorCode.PROJECT_KEY_DUPLICATE,
                    ErrorCode.PROJECT_KEY_DUPLICATE.message());
        }

        projectMemberMapper.insert(project.getId(), ownerId, ProjectRole.OWNER.name());
        insertDefaultStates(project.getId());

        log.info("project created key={} ownerId={} actorId={}", key, ownerId, principal.userId());
        return toResponse(requireProject(key));
    }

    /**
     * 项目详情：归档项目仍可查询；非成员（且非系统管理员）403 3010。
     */
    public ProjectResponse get(String key) {
        Project project = requireProject(key);
        if (!permissionService.isMember(key)) {
            throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                    ErrorCode.NOT_PROJECT_MEMBER.message());
        }
        return toResponse(project);
    }

    /**
     * 更新项目基本信息（PATCH）；归档项目只读 3003。
     */
    @Transactional
    public ProjectResponse update(String key, ProjectUpdateRequest request) {
        Project project = requireProject(key);
        requireActive(project);

        String name = project.getName();
        if (request.name() != null) {
            String trimmed = request.name().trim();
            if (trimmed.isEmpty()) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "项目名称不能为空");
            }
            name = trimmed;
        }
        String description = project.getDescription();
        if (request.description() != null) {
            description = blankToNull(request.description());
        }
        long ownerId = project.getOwnerId();
        Long requestedOwner = request.ownerId();
        if (requestedOwner != null) {
            requireUser(requestedOwner);
            ownerId = requestedOwner;
        }
        boolean fourEyes = request.bugVerificationFourEyes() == null
                ? !Boolean.FALSE.equals(project.getBugVerificationFourEyes())
                : request.bugVerificationFourEyes();

        boolean changed = !Objects.equals(name, project.getName())
                || !Objects.equals(description, project.getDescription())
                || ownerId != project.getOwnerId()
                || fourEyes != !Boolean.FALSE.equals(project.getBugVerificationFourEyes());
        if (!changed) {
            return toResponse(project);
        }

        projectMapper.updateBasic(project.getId(), name, description, ownerId, fourEyes);
        if (requestedOwner != null) {
            syncOwnerRoles(project.getId(), project.getOwnerId(), requestedOwner);
        }
        log.info("project updated key={} ownerId={} actorRoleChange={}", key, ownerId,
                requestedOwner != null);
        return toResponse(requireProject(key));
    }

    /**
     * 归档（FR-PROJ-04）：先执行最终统计重建占位钩子，再置 ARCHIVED + archived_at。
     */
    @Transactional
    public void archive(String key) {
        Project project = requireProject(key);
        requireActive(project);
        statsArchiveHook.rebuildBeforeArchive(project.getId(), project.getKey());
        int updated = projectMapper.archive(project.getId());
        if (updated == 0) {
            // 并发归档兜底
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
        log.info("project archived key={} projectId={}", key, project.getId());
    }

    /**
     * 当前用户项目角色；系统管理员返回 ADMIN，非成员 403 3010（前端路由守卫用）。
     */
    public MyRoleResponse myRole(String key, SteadTrackPrincipal principal) {
        requireProject(key);
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
        if (principal.systemAdmin()) {
            return new MyRoleResponse(ProjectRole.ADMIN.name());
        }
        ProjectRole role = projectRolePort.roleOf(key, principal.userId());
        if (role == null) {
            throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                    ErrorCode.NOT_PROJECT_MEMBER.message());
        }
        return new MyRoleResponse(role.name());
    }

    /**
     * 负责人变更的成员角色同步：新负责人 OWNER；旧负责人若原本 OWNER 则降 MEMBER。
     */
    private void syncOwnerRoles(long projectId, long oldOwnerId, long newOwnerId) {
        upsertRole(projectId, newOwnerId, ProjectRole.OWNER);
        if (oldOwnerId != newOwnerId) {
            ProjectMember oldOwner = projectMemberMapper.find(projectId, oldOwnerId);
            if (oldOwner != null && ProjectRole.OWNER.name().equals(oldOwner.getRole())) {
                projectMemberMapper.updateRole(projectId, oldOwnerId, ProjectRole.MEMBER.name());
            }
        }
    }

    private void upsertRole(long projectId, long userId, ProjectRole role) {
        ProjectMember member = projectMemberMapper.find(projectId, userId);
        if (member == null) {
            projectMemberMapper.insert(projectId, userId, role.name());
        } else if (!role.name().equals(member.getRole())) {
            projectMemberMapper.updateRole(projectId, userId, role.name());
        }
    }

    private void insertDefaultStates(long projectId) {
        for (DefaultState definition : DEFAULT_STATES) {
            WorkflowState state = new WorkflowState();
            state.setProjectId(projectId);
            state.setName(definition.name());
            state.setCategory(definition.category().value());
            state.setSort(definition.sort());
            state.setActive(true);
            workflowStateMapper.insert(state);
        }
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
        if (project.isArchived()) {
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    private void requireUser(long userId) {
        if (userQueryPort.findById(userId) == null) {
            throw new NotFoundException(ErrorCode.USER_NOT_FOUND, ErrorCode.USER_NOT_FOUND.message());
        }
    }

    private ProjectResponse toResponse(ProjectRow row) {
        return buildResponse(row.getId(), row.getKey(), row.getName(), row.getDescription(),
                row.getOwnerId(), row.getStatus(),
                !Boolean.FALSE.equals(row.getBugVerificationFourEyes()),
                row.getArchivedAt(), row.getCreatedAt(),
                row.getUpdatedAt(), row.getMemberCount(), row.getItemCount(),
                row.getDoneItemCount());
    }

    private ProjectResponse toResponse(Project project) {
        // 单个项目详情：成员数 + 端口一次批量查询工作项计数。
        ProjectItemCounts counts = workItemStatsPort
                .countsByProjectIds(List.of(project.getId()))
                .getOrDefault(project.getId(), EMPTY_COUNTS);
        return buildResponse(project.getId(), project.getKey(), project.getName(),
                project.getDescription(), project.getOwnerId(), project.getStatus(),
                !Boolean.FALSE.equals(project.getBugVerificationFourEyes()),
                project.getArchivedAt(), project.getCreatedAt(), project.getUpdatedAt(),
                (int) projectMemberMapper.countByProjectId(project.getId()),
                counts.itemCount(), counts.doneItemCount());
    }

    /**
     * 列表批量填充工作项计数（一条 SQL），避免逐项目查询。
     */
    private void fillItemCounts(List<ProjectRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        Map<Long, ProjectItemCounts> counts = workItemStatsPort.countsByProjectIds(
                rows.stream().map(ProjectRow::getId).toList());
        for (ProjectRow row : rows) {
            ProjectItemCounts value = counts.getOrDefault(row.getId(), EMPTY_COUNTS);
            row.setItemCount(value.itemCount());
            row.setDoneItemCount(value.doneItemCount());
        }
    }

    private static final ProjectItemCounts EMPTY_COUNTS = new ProjectItemCounts(0, 0);

    private ProjectResponse buildResponse(long id, String key, String name, String description,
            long ownerId, String status, boolean bugVerificationFourEyes,
            java.time.OffsetDateTime archivedAt,
            java.time.OffsetDateTime createdAt, java.time.OffsetDateTime updatedAt,
            int memberCount, int itemCount, int doneItemCount) {
        UserAuthSnapshot owner = userQueryPort.findById(ownerId);
        return new ProjectResponse(
                id,
                key,
                name,
                description,
                ownerId,
                owner == null ? null : owner.displayName(),
                owner == null ? null : owner.avatarUrl(),
                status,
                bugVerificationFourEyes,
                archivedAt,
                createdAt,
                updatedAt,
                memberCount,
                itemCount,
                doneItemCount);
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** 默认状态定义。 */
    private record DefaultState(String name, StateCategory category, int sort) {
    }
}
