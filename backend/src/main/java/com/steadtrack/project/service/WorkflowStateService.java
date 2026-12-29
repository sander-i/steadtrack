// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.api.WorkItemStatsPort;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectStatus;
import com.steadtrack.project.domain.StateCategory;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.dto.StateCreateRequest;
import com.steadtrack.project.dto.StateResponse;
import com.steadtrack.project.dto.StateUpdateRequest;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 状态配置（FR-PROJ-03）：增删改、停用、排序。
 *
 * <p>规则：类别锁定 4 类且创建后不可改（3024）；状态名项目内唯一；
 * 被工作项引用不可删（3023）；删除后至少保留 1 个 done 类别（3022）。</p>
 */
@Service
public class WorkflowStateService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowStateService.class);

    private final ProjectMapper projectMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final WorkItemStatsPort workItemStatsPort;
    private final PermissionService permissionService;

    public WorkflowStateService(ProjectMapper projectMapper,
            WorkflowStateMapper workflowStateMapper,
            WorkItemStatsPort workItemStatsPort,
            PermissionService permissionService) {
        this.projectMapper = projectMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.workItemStatsPort = workItemStatsPort;
        this.permissionService = permissionService;
    }

    /**
     * 状态列表（按 sort、id，升序）。
     */
    public List<StateResponse> list(String key) {
        Project project = requireProject(key);
        if (!permissionService.isMember(key)) {
            throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                    ErrorCode.NOT_PROJECT_MEMBER.message());
        }
        List<WorkflowState> states = workflowStateMapper.findByProjectId(project.getId());
        Map<Long, Long> counts = workItemStatsPort.stateItemCounts(project.getId());
        return states.stream()
                .map(state -> toResponse(state,
                        counts.getOrDefault(state.getId(), 0L).intValue()))
                .toList();
    }

    /**
     * 新建状态：category 非法 3021；名称重复 1010（数据库唯一约束的语义）。
     */
    @Transactional
    public StateResponse create(String key, StateCreateRequest request) {
        Project project = requireProject(key);
        requireActive(project);
        StateCategory category = StateCategory.from(request.category());
        if (category == null) {
            throw new BadRequestException(ErrorCode.STATE_CATEGORY_INVALID,
                    "category 只允许 todo/doing/done/canceled");
        }
        String name = request.name().trim();
        if (workflowStateMapper.countByName(project.getId(), name, 0L) > 0) {
            // 状态名唯一性由 uk_state_project_name 保证，语义上是数据库约束冲突（1010）。
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "状态名称已存在");
        }
        boolean verification = Boolean.TRUE.equals(request.verification());
        if (verification && category != StateCategory.DOING) {
            throw new BadRequestException(ErrorCode.STATE_CATEGORY_INVALID,
                    "验收状态必须归入 doing 类别");
        }
        if (verification
                && workflowStateMapper.countActiveVerificationStates(project.getId(), 0L) > 0) {
            throw new ConflictException(ErrorCode.STATE_VERIFICATION_CONFLICT,
                    ErrorCode.STATE_VERIFICATION_CONFLICT.message());
        }
        WorkflowState state = new WorkflowState();
        state.setProjectId(project.getId());
        state.setName(name);
        state.setCategory(category.value());
        state.setSort(request.sort() == null ? 0 : request.sort());
        state.setActive(true);
        state.setVerification(verification);
        try {
            workflowStateMapper.insert(state);
        } catch (DuplicateKeyException ex) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "状态名称已存在");
        }
        log.info("workflow state created key={} stateId={} category={}", key, state.getId(),
                category.value());
        return toResponse(requireState(project.getId(), state.getId()));
    }

    /**
     * 更新状态：请求携带 category 且与现值不同 → 3024；名称重复 → 1010。
     */
    @Transactional
    public StateResponse update(String key, long stateId, StateUpdateRequest request) {
        Project project = requireProject(key);
        requireActive(project);
        WorkflowState state = requireState(project.getId(), stateId);

        if (request.category() != null && !request.category().equals(state.getCategory())) {
            throw new ConflictException(ErrorCode.STATE_CATEGORY_IMMUTABLE,
                    ErrorCode.STATE_CATEGORY_IMMUTABLE.message());
        }

        String name = state.getName();
        if (request.name() != null) {
            String trimmed = request.name().trim();
            if (trimmed.isEmpty()) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "状态名称不能为空");
            }
            name = trimmed;
        }
        int currentSort = state.getSort() == null ? 0 : state.getSort();
        int sort = request.sort() == null ? currentSort : request.sort();
        boolean active = request.active() == null
                ? Boolean.TRUE.equals(state.getActive())
                : request.active();
        boolean verification = request.verification() == null
                ? Boolean.TRUE.equals(state.getVerification())
                : request.verification();
        if (verification && !StateCategory.DOING.value().equals(state.getCategory())) {
            throw new BadRequestException(ErrorCode.STATE_CATEGORY_INVALID,
                    "验收状态必须归入 doing 类别");
        }
        if (verification && active
                && workflowStateMapper.countActiveVerificationStates(project.getId(), stateId) > 0) {
            throw new ConflictException(ErrorCode.STATE_VERIFICATION_CONFLICT,
                    ErrorCode.STATE_VERIFICATION_CONFLICT.message());
        }

        boolean nameChanged = !Objects.equals(name, state.getName());
        if (nameChanged && workflowStateMapper.countByName(project.getId(), name, stateId) > 0) {
            throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                    "状态名称已存在");
        }

        boolean changed = nameChanged
                || sort != currentSort
                || active != Boolean.TRUE.equals(state.getActive())
                || verification != Boolean.TRUE.equals(state.getVerification());
        if (changed) {
            try {
                workflowStateMapper.updateState(stateId, project.getId(), name, sort, active,
                        verification);
            } catch (DuplicateKeyException ex) {
                throw new ConflictException(ErrorCode.DATABASE_CONSTRAINT_VIOLATION,
                        "状态名称已存在");
            }
            log.info("workflow state updated key={} stateId={} active={}", key, stateId, active);
        }
        return toResponse(requireState(project.getId(), stateId));
    }

    /**
     * 删除状态：被引用 3023；删除后无 done 类别 3022。
     *
     * <p>先查引用再判 done：若唯一 done 状态仍被工作项引用，优先返回更具体的 3023。</p>
     */
    @Transactional
    public void delete(String key, long stateId) {
        Project project = requireProject(key);
        requireActive(project);
        WorkflowState state = requireState(project.getId(), stateId);

        long references = workItemStatsPort.countByStateId(stateId);
        if (references > 0) {
            throw new ConflictException(ErrorCode.STATE_IN_USE, ErrorCode.STATE_IN_USE.message());
        }
        if (StateCategory.DONE.value().equals(state.getCategory())
                && workflowStateMapper.countByCategory(project.getId(), StateCategory.DONE.value()) <= 1) {
            throw new ConflictException(ErrorCode.LAST_DONE_STATE_REQUIRED,
                    ErrorCode.LAST_DONE_STATE_REQUIRED.message());
        }
        workflowStateMapper.deleteState(stateId, project.getId());
        log.info("workflow state deleted key={} stateId={}", key, stateId);
    }

    private WorkflowState requireState(long projectId, long stateId) {
        WorkflowState state = workflowStateMapper.findById(stateId, projectId);
        if (state == null) {
            throw new NotFoundException(ErrorCode.STATE_NOT_FOUND, ErrorCode.STATE_NOT_FOUND.message());
        }
        return state;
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

    /**
     * 单状态响应：引用计数走端口点查（列表走 {@link #list(String)} 的批量计数）。
     */
    private StateResponse toResponse(WorkflowState state) {
        return toResponse(state, (int) workItemStatsPort.countByStateId(state.getId()));
    }

    private static StateResponse toResponse(WorkflowState state, int itemCount) {
        return new StateResponse(
                state.getId(),
                state.getName(),
                state.getCategory(),
                state.getSort() == null ? 0 : state.getSort(),
                Boolean.TRUE.equals(state.getActive()),
                Boolean.TRUE.equals(state.getVerification()),
                itemCount,
                state.getCreatedAt(),
                state.getUpdatedAt());
    }
}
