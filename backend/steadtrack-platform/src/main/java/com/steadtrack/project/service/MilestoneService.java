// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.api.WorkItemStatsPort;
import com.steadtrack.project.api.WorkItemStatsPort.ProjectItemCounts;
import com.steadtrack.project.domain.Milestone;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.dto.MilestoneCreateRequest;
import com.steadtrack.project.dto.MilestoneResponse;
import com.steadtrack.project.dto.MilestoneUpdateRequest;
import com.steadtrack.project.repository.MilestoneMapper;
import com.steadtrack.project.repository.ProjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 里程碑管理（M3-2 I-02）：增删改查、达成切换、进度计数。
 *
 * <p>规则：名称项目内唯一（3014）；被工作项引用不可删（3016）；归档项目只读（3003）；
 * {@code reached} 切换时服务端同步 {@code reached_at}，满足数据库
 * {@code ck_milestone_reached}（设计 §2 D-5）。</p>
 */
@Service
public class MilestoneService {

    private static final Logger log = LoggerFactory.getLogger(MilestoneService.class);

    /** 名称列长度上限，与 {@code milestone.name varchar(64)} 一致。 */
    private static final int NAME_MAX_LENGTH = 64;

    private final ProjectMapper projectMapper;
    private final MilestoneMapper milestoneMapper;
    private final WorkItemStatsPort workItemStatsPort;
    private final PermissionService permissionService;
    private final ZoneId zoneId;

    public MilestoneService(ProjectMapper projectMapper,
            MilestoneMapper milestoneMapper,
            WorkItemStatsPort workItemStatsPort,
            PermissionService permissionService,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.projectMapper = projectMapper;
        this.milestoneMapper = milestoneMapper;
        this.workItemStatsPort = workItemStatsPort;
        this.permissionService = permissionService;
        this.zoneId = ZoneId.of(timezone);
    }

    /**
     * 里程碑列表（按 sort、id 升序），进度计数走端口批量查询避免 N+1。
     */
    public List<MilestoneResponse> list(String key) {
        Project project = requireProject(key);
        if (!permissionService.isMember(key)) {
            throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                    ErrorCode.NOT_PROJECT_MEMBER.message());
        }
        List<Milestone> milestones = milestoneMapper.findByProjectId(project.getId());
        Map<Long, ProjectItemCounts> counts = workItemStatsPort.countsByMilestoneIds(
                milestones.stream().map(Milestone::getId).toList());
        return milestones.stream()
                .map(milestone -> toResponse(milestone,
                        counts.getOrDefault(milestone.getId(), EMPTY_COUNTS)))
                .toList();
    }

    /**
     * 新建里程碑：名称重复 3014；新建时固定未达成。
     */
    @Transactional
    public MilestoneResponse create(String key, MilestoneCreateRequest request) {
        Project project = requireProject(key);
        requireActive(project);

        String name = normalizeName(request.name());
        if (milestoneMapper.countByName(project.getId(), name, 0L) > 0) {
            throw new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                    ErrorCode.ITERATION_NAME_DUPLICATE.message());
        }

        Milestone milestone = new Milestone();
        milestone.setProjectId(project.getId());
        milestone.setName(name);
        milestone.setDescription(normalizeOptional(request.description()));
        milestone.setDueDate(request.dueDate());
        milestone.setReached(false);
        milestone.setReachedAt(null);
        milestone.setSort(request.sort() == null ? 0 : request.sort());
        try {
            milestoneMapper.insert(milestone);
        } catch (DuplicateKeyException ex) {
            throw new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                    ErrorCode.ITERATION_NAME_DUPLICATE.message());
        }
        log.info("milestone created key={} milestoneId={}", key, milestone.getId());
        return toResponse(requireMilestone(project.getId(), milestone.getId()));
    }

    /**
     * 更新里程碑：{@code reached} 由 false → true 写 {@code reached_at = now()}，
     * true → false 清空；已达成时再次提交 true 保留原达成时间（幂等，不刷新时间）。
     */
    @Transactional
    public MilestoneResponse update(String key, long milestoneId, MilestoneUpdateRequest request) {
        Project project = requireProject(key);
        requireActive(project);
        Milestone milestone = requireMilestone(project.getId(), milestoneId);

        String name = milestone.getName();
        if (request.name() != null) {
            name = normalizeName(request.name());
        }
        String description = request.description() == null
                ? milestone.getDescription() : normalizeOptional(request.description());
        var dueDate = request.dueDate() == null ? milestone.getDueDate() : request.dueDate();
        int currentSort = milestone.getSort() == null ? 0 : milestone.getSort();
        int sort = request.sort() == null ? currentSort : request.sort();

        boolean currentReached = Boolean.TRUE.equals(milestone.getReached());
        boolean reached = request.reached() == null ? currentReached : request.reached();
        OffsetDateTime reachedAt;
        if (reached && !currentReached) {
            reachedAt = OffsetDateTime.now(zoneId);
        } else if (reached) {
            // 已达成且仍为达成：保留原时间，避免重复勾选把达成日期改掉。
            reachedAt = milestone.getReachedAt();
        } else {
            reachedAt = null;
        }

        boolean nameChanged = !Objects.equals(name, milestone.getName());
        if (nameChanged && milestoneMapper.countByName(project.getId(), name, milestoneId) > 0) {
            throw new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                    ErrorCode.ITERATION_NAME_DUPLICATE.message());
        }

        boolean changed = nameChanged
                || !Objects.equals(description, milestone.getDescription())
                || !Objects.equals(dueDate, milestone.getDueDate())
                || reached != currentReached
                || sort != currentSort;
        if (changed) {
            try {
                milestoneMapper.updateMilestone(milestoneId, project.getId(), name, description,
                        dueDate, reached, reachedAt, sort);
            } catch (DuplicateKeyException ex) {
                throw new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                        ErrorCode.ITERATION_NAME_DUPLICATE.message());
            }
            log.info("milestone updated key={} milestoneId={} reached={}", key, milestoneId,
                    reached);
        }
        return toResponse(requireMilestone(project.getId(), milestoneId));
    }

    /**
     * 删除里程碑：被工作项引用 3016。
     */
    @Transactional
    public void delete(String key, long milestoneId) {
        Project project = requireProject(key);
        requireActive(project);
        requireMilestone(project.getId(), milestoneId);

        ProjectItemCounts counts = workItemStatsPort
                .countsByMilestoneIds(List.of(milestoneId))
                .getOrDefault(milestoneId, EMPTY_COUNTS);
        if (counts.itemCount() > 0) {
            throw new ConflictException(ErrorCode.ITERATION_IN_USE,
                    ErrorCode.ITERATION_IN_USE.message());
        }
        milestoneMapper.deleteMilestone(milestoneId, project.getId());
        log.info("milestone deleted key={} milestoneId={}", key, milestoneId);
    }

    private Milestone requireMilestone(long projectId, long milestoneId) {
        Milestone milestone = milestoneMapper.findById(milestoneId, projectId);
        if (milestone == null) {
            throw new NotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "里程碑不存在");
        }
        return milestone;
    }

    private Project requireProject(String key) {
        Project project = key == null ? null : projectMapper.findByKey(key);
        if (project == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        return project;
    }

    /**
     * 归档项目只读（与 {@code WorkflowStateService#requireActive} 同语义，返回 3003）。
     */
    private void requireActive(Project project) {
        if (project.isArchived()) {
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    private static String normalizeName(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "里程碑名称不能为空");
        }
        if (trimmed.length() > NAME_MAX_LENGTH) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "里程碑名称过长");
        }
        return trimmed;
    }

    private static String normalizeOptional(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private MilestoneResponse toResponse(Milestone milestone) {
        ProjectItemCounts counts = workItemStatsPort
                .countsByMilestoneIds(List.of(milestone.getId()))
                .getOrDefault(milestone.getId(), EMPTY_COUNTS);
        return toResponse(milestone, counts);
    }

    private static MilestoneResponse toResponse(Milestone milestone, ProjectItemCounts counts) {
        return new MilestoneResponse(
                milestone.getId(),
                milestone.getName(),
                milestone.getDescription(),
                milestone.getDueDate(),
                Boolean.TRUE.equals(milestone.getReached()),
                milestone.getReachedAt(),
                milestone.getSort() == null ? 0 : milestone.getSort(),
                counts.itemCount(),
                counts.doneItemCount(),
                milestone.getCreatedAt(),
                milestone.getUpdatedAt());
    }

    private static final ProjectItemCounts EMPTY_COUNTS = new ProjectItemCounts(0, 0);
}
