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
import com.steadtrack.project.domain.Iteration;
import com.steadtrack.project.domain.IterationStatus;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.dto.IterationCreateRequest;
import com.steadtrack.project.dto.IterationResponse;
import com.steadtrack.project.dto.IterationUpdateRequest;
import com.steadtrack.project.repository.IterationMapper;
import com.steadtrack.project.repository.ProjectMapper;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 迭代管理（M3-2 I-01）：增删改查、状态切换、进度计数。
 *
 * <p>规则：名称项目内唯一（3014）；一个项目最多一个 ACTIVE 迭代（3015）；
 * 被工作项引用不可删（3016）；归档项目只读（3003）。</p>
 */
@Service
public class IterationService {

    private static final Logger log = LoggerFactory.getLogger(IterationService.class);

    /** 名称列长度上限，与 {@code iteration.name varchar(64)} 一致。 */
    private static final int NAME_MAX_LENGTH = 64;

    private final ProjectMapper projectMapper;
    private final IterationMapper iterationMapper;
    private final WorkItemStatsPort workItemStatsPort;
    private final PermissionService permissionService;

    public IterationService(ProjectMapper projectMapper,
            IterationMapper iterationMapper,
            WorkItemStatsPort workItemStatsPort,
            PermissionService permissionService) {
        this.projectMapper = projectMapper;
        this.iterationMapper = iterationMapper;
        this.workItemStatsPort = workItemStatsPort;
        this.permissionService = permissionService;
    }

    /**
     * 迭代列表（按 sort、id 升序），进度计数走端口批量查询避免 N+1。
     */
    public List<IterationResponse> list(String key) {
        Project project = requireProject(key);
        if (!permissionService.isMember(key)) {
            throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                    ErrorCode.NOT_PROJECT_MEMBER.message());
        }
        List<Iteration> iterations = iterationMapper.findByProjectId(project.getId());
        Map<Long, ProjectItemCounts> counts = workItemStatsPort.countsByIterationIds(
                iterations.stream().map(Iteration::getId).toList());
        return iterations.stream()
                .map(iteration -> toResponse(iteration,
                        counts.getOrDefault(iteration.getId(), EMPTY_COUNTS)))
                .toList();
    }

    /**
     * 新建迭代：名称重复 3014；ACTIVE 冲突 3015；日期倒挂 1001。
     */
    @Transactional
    public IterationResponse create(String key, IterationCreateRequest request) {
        Project project = requireProject(key);
        requireActive(project);

        String name = normalizeName(request.name());
        IterationStatus status = request.status() == null
                ? IterationStatus.PLANNED
                : IterationStatus.from(request.status());
        if (status == null) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "status 只允许 PLANNED/ACTIVE/COMPLETED");
        }
        requireDateOrder(request.startDate(), request.endDate());

        if (iterationMapper.countByName(project.getId(), name, 0L) > 0) {
            throw new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                    ErrorCode.ITERATION_NAME_DUPLICATE.message());
        }
        if (status == IterationStatus.ACTIVE
                && iterationMapper.countActive(project.getId(), 0L) > 0) {
            throw new ConflictException(ErrorCode.ITERATION_ACTIVE_CONFLICT,
                    ErrorCode.ITERATION_ACTIVE_CONFLICT.message());
        }

        Iteration iteration = new Iteration();
        iteration.setProjectId(project.getId());
        iteration.setName(name);
        iteration.setGoal(normalizeOptional(request.goal()));
        iteration.setStatus(status.name());
        iteration.setStartDate(request.startDate());
        iteration.setEndDate(request.endDate());
        iteration.setSort(request.sort() == null ? 0 : request.sort());
        try {
            iterationMapper.insert(iteration);
        } catch (DuplicateKeyException ex) {
            // 并发兜底：部分唯一索引 uk_iteration_one_active 与名称唯一索引都可能触发，
            // 按约束名区分，避免把「已有进行中迭代」误报成「名称重复」。
            throw translateDuplicate(ex);
        }
        log.info("iteration created key={} iterationId={} status={}", key, iteration.getId(),
                status.name());
        return toResponse(requireIteration(project.getId(), iteration.getId()));
    }

    /**
     * 更新迭代：名称唯一、ACTIVE 唯一、日期倒挂校验同新建。
     */
    @Transactional
    public IterationResponse update(String key, long iterationId, IterationUpdateRequest request) {
        Project project = requireProject(key);
        requireActive(project);
        Iteration iteration = requireIteration(project.getId(), iterationId);

        String name = iteration.getName();
        if (request.name() != null) {
            name = normalizeName(request.name());
        }
        String goal = request.goal() == null ? iteration.getGoal() : normalizeOptional(request.goal());
        IterationStatus status = iteration.getStatus() == null
                ? IterationStatus.PLANNED
                : IterationStatus.from(iteration.getStatus());
        if (request.status() != null) {
            IterationStatus requested = IterationStatus.from(request.status());
            if (requested == null) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                        "status 只允许 PLANNED/ACTIVE/COMPLETED");
            }
            status = requested;
        }
        LocalDate startDate = request.startDate() == null
                ? iteration.getStartDate() : request.startDate();
        LocalDate endDate = request.endDate() == null ? iteration.getEndDate() : request.endDate();
        requireDateOrder(startDate, endDate);
        int currentSort = iteration.getSort() == null ? 0 : iteration.getSort();
        int sort = request.sort() == null ? currentSort : request.sort();

        boolean nameChanged = !Objects.equals(name, iteration.getName());
        if (nameChanged && iterationMapper.countByName(project.getId(), name, iterationId) > 0) {
            throw new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                    ErrorCode.ITERATION_NAME_DUPLICATE.message());
        }
        boolean becomingActive = status == IterationStatus.ACTIVE
                && !IterationStatus.ACTIVE.name().equals(iteration.getStatus());
        if (becomingActive && iterationMapper.countActive(project.getId(), iterationId) > 0) {
            throw new ConflictException(ErrorCode.ITERATION_ACTIVE_CONFLICT,
                    ErrorCode.ITERATION_ACTIVE_CONFLICT.message());
        }

        boolean changed = nameChanged
                || !Objects.equals(goal, iteration.getGoal())
                || !status.name().equals(iteration.getStatus())
                || !Objects.equals(startDate, iteration.getStartDate())
                || !Objects.equals(endDate, iteration.getEndDate())
                || sort != currentSort;
        if (changed) {
            try {
                iterationMapper.updateIteration(iterationId, project.getId(), name, goal,
                        status.name(), startDate, endDate, sort);
            } catch (DuplicateKeyException ex) {
                throw translateDuplicate(ex);
            }
            log.info("iteration updated key={} iterationId={} status={}", key, iterationId,
                    status.name());
        }
        return toResponse(requireIteration(project.getId(), iterationId));
    }

    /**
     * 删除迭代：被工作项引用 3016。
     *
     * <p>计数口径为「未删除工作项」（设计 §4.1）。软删工作项仍持有 iteration_id，
     * 由外键 {@code ON DELETE SET NULL} 兜底清理，不阻塞删除。</p>
     */
    @Transactional
    public void delete(String key, long iterationId) {
        Project project = requireProject(key);
        requireActive(project);
        requireIteration(project.getId(), iterationId);

        ProjectItemCounts counts = workItemStatsPort
                .countsByIterationIds(List.of(iterationId))
                .getOrDefault(iterationId, EMPTY_COUNTS);
        if (counts.itemCount() > 0) {
            throw new ConflictException(ErrorCode.ITERATION_IN_USE,
                    ErrorCode.ITERATION_IN_USE.message());
        }
        iterationMapper.deleteIteration(iterationId, project.getId());
        log.info("iteration deleted key={} iterationId={}", key, iterationId);
    }

    private Iteration requireIteration(long projectId, long iterationId) {
        Iteration iteration = iterationMapper.findById(iterationId, projectId);
        if (iteration == null) {
            throw new NotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "迭代不存在");
        }
        return iteration;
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
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "迭代名称不能为空");
        }
        if (trimmed.length() > NAME_MAX_LENGTH) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "迭代名称过长");
        }
        return trimmed;
    }

    /**
     * 可选文本：trim 后空串存 NULL，避免出现「空白 goal」。
     */
    private static String normalizeOptional(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void requireDateOrder(LocalDate startDate, LocalDate endDate) {
        if (startDate != null && endDate != null && endDate.isBefore(startDate)) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "结束日期不能早于开始日期");
        }
    }

    /**
     * 把数据库唯一约束冲突翻译成业务码：名称唯一 → 3014，ACTIVE 唯一 → 3015。
     */
    private static ConflictException translateDuplicate(DuplicateKeyException ex) {
        String message = ex.getMostSpecificCause() == null
                ? "" : Objects.toString(ex.getMostSpecificCause().getMessage(), "");
        if (message.contains("uk_iteration_one_active")) {
            return new ConflictException(ErrorCode.ITERATION_ACTIVE_CONFLICT,
                    ErrorCode.ITERATION_ACTIVE_CONFLICT.message());
        }
        return new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                ErrorCode.ITERATION_NAME_DUPLICATE.message());
    }

    private IterationResponse toResponse(Iteration iteration) {
        ProjectItemCounts counts = workItemStatsPort
                .countsByIterationIds(List.of(iteration.getId()))
                .getOrDefault(iteration.getId(), EMPTY_COUNTS);
        return toResponse(iteration, counts);
    }

    private static IterationResponse toResponse(Iteration iteration, ProjectItemCounts counts) {
        return new IterationResponse(
                iteration.getId(),
                iteration.getName(),
                iteration.getGoal(),
                iteration.getStatus(),
                iteration.getStartDate(),
                iteration.getEndDate(),
                iteration.getSort() == null ? 0 : iteration.getSort(),
                counts.itemCount(),
                counts.doneItemCount(),
                iteration.getCreatedAt(),
                iteration.getUpdatedAt());
    }

    private static final ProjectItemCounts EMPTY_COUNTS = new ProjectItemCounts(0, 0);
}
