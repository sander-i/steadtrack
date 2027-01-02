// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.api.IterationBranchPort;
import com.steadtrack.project.api.WorkItemLinkPort;
import com.steadtrack.project.api.WorkItemLinkPort.ItemSummary;
import com.steadtrack.project.api.WorkItemStatsPort;
import com.steadtrack.project.api.WorkItemStatsPort.ProjectItemCounts;
import com.steadtrack.project.domain.Iteration;
import com.steadtrack.project.domain.IterationStatus;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.dto.IterationCreateRequest;
import com.steadtrack.project.dto.IterationResponse;
import com.steadtrack.project.dto.IterationUpdateRequest;
import com.steadtrack.project.dto.IterationWorkItemSummary;
import com.steadtrack.project.repository.IterationMapper;
import com.steadtrack.project.repository.IterationWorkItemMapper;
import com.steadtrack.project.repository.ProjectMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 迭代管理：CRUD、七阶段状态、基线分支快照、关联工作项与进度计数。
 *
 * <p>规则：名称项目内唯一（3014）；被工作项引用不可删（3016）；归档项目只读（3003）；
 * 更新阶段只能进入已启用阶段；项目绑定仓库时基线分支必填且必须存在。</p>
 */
@Service
public class IterationService {

    private static final Logger log = LoggerFactory.getLogger(IterationService.class);

    /** 名称列长度上限，与 {@code iteration.name varchar(64)} 一致。 */
    private static final int NAME_MAX_LENGTH = 64;
    private static final int BRANCH_MAX_LENGTH = 255;

    private final ProjectMapper projectMapper;
    private final IterationMapper iterationMapper;
    private final IterationWorkItemMapper iterationWorkItemMapper;
    private final WorkItemStatsPort workItemStatsPort;
    private final WorkItemLinkPort workItemLinkPort;
    private final IterationBranchPort iterationBranchPort;
    private final IterationStageSettingService stageSettingService;
    private final PermissionService permissionService;

    public IterationService(ProjectMapper projectMapper,
            IterationMapper iterationMapper,
            IterationWorkItemMapper iterationWorkItemMapper,
            WorkItemStatsPort workItemStatsPort,
            WorkItemLinkPort workItemLinkPort,
            IterationBranchPort iterationBranchPort,
            IterationStageSettingService stageSettingService,
            PermissionService permissionService) {
        this.projectMapper = projectMapper;
        this.iterationMapper = iterationMapper;
        this.iterationWorkItemMapper = iterationWorkItemMapper;
        this.workItemStatsPort = workItemStatsPort;
        this.workItemLinkPort = workItemLinkPort;
        this.iterationBranchPort = iterationBranchPort;
        this.stageSettingService = stageSettingService;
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
                .map(iteration -> toResponse(project.getId(), iteration,
                        counts.getOrDefault(iteration.getId(), EMPTY_COUNTS)))
                .toList();
    }

    /**
     * 新建迭代：名称重复 3014；阶段必须启用；项目绑定仓库时基线分支必填且存在。
     */
    @Transactional
    public IterationResponse create(String key, IterationCreateRequest request) {
        Project project = requireProject(key);
        requireActive(project);

        String name = normalizeName(request.name());
        IterationStatus status = resolveCreateStatus(project.getId(), request.status());
        requireDateOrder(request.startDate(), request.endDate());

        if (iterationMapper.countByName(project.getId(), name, 0L) > 0) {
            throw new ConflictException(ErrorCode.ITERATION_NAME_DUPLICATE,
                    ErrorCode.ITERATION_NAME_DUPLICATE.message());
        }
        BranchSnapshot branch = resolveCreateBranch(project.getId(), request.baseBranch());
        Set<Long> itemIds = normalizeItemIds(request.itemIds());
        validateItems(project.getId(), itemIds);

        Iteration iteration = new Iteration();
        iteration.setProjectId(project.getId());
        iteration.setName(name);
        iteration.setGoal(normalizeOptional(request.goal()));
        iteration.setStatus(status.name());
        iteration.setBaseBranch(branch.baseBranch());
        iteration.setBaseSha(branch.baseSha());
        iteration.setStartDate(request.startDate());
        iteration.setEndDate(request.endDate());
        iteration.setSort(request.sort() == null ? 0 : request.sort());
        try {
            iterationMapper.insert(iteration);
        } catch (DuplicateKeyException ex) {
            throw translateDuplicate(ex);
        }
        for (Long itemId : itemIds) {
            iterationWorkItemMapper.insertIgnore(project.getId(), iteration.getId(), itemId, null);
        }
        log.info("iteration created key={} iterationId={} status={} baseBranch={} items={}",
                key, iteration.getId(), status.name(), branch.baseBranch(), itemIds.size());
        return toResponse(requireIteration(project.getId(), iteration.getId()));
    }

    /**
     * 更新迭代：名称唯一、阶段启用校验、基线分支校验与关联工作项替换。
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
        IterationStatus currentStatus = IterationStatus.from(iteration.getStatus());
        IterationStatus status = currentStatus == null ? IterationStatus.defaultStatus() : currentStatus;
        if (request.status() != null) {
            IterationStatus requested = parseStatus(request.status());
            boolean statusChanged = !Objects.equals(requested.name(), iteration.getStatus());
            if (statusChanged) {
                requireStageEnabled(project.getId(), requested);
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

        String baseBranch = iteration.getBaseBranch();
        String baseSha = iteration.getBaseSha();
        if (request.baseBranch() != null) {
            BranchSnapshot branch = resolveUpdateBranch(project.getId(), request.baseBranch());
            baseBranch = branch.baseBranch();
            baseSha = branch.baseSha();
        }
        Set<Long> itemIds = request.itemIds() == null ? null : normalizeItemIds(request.itemIds());
        if (itemIds != null) {
            validateItems(project.getId(), itemIds);
        }

        boolean changed = nameChanged
                || !Objects.equals(goal, iteration.getGoal())
                || !status.name().equals(iteration.getStatus())
                || !Objects.equals(baseBranch, iteration.getBaseBranch())
                || !Objects.equals(baseSha, iteration.getBaseSha())
                || !Objects.equals(startDate, iteration.getStartDate())
                || !Objects.equals(endDate, iteration.getEndDate())
                || sort != currentSort;
        if (changed) {
            try {
                iterationMapper.updateIteration(iterationId, project.getId(), name, goal,
                        status.name(), baseBranch, baseSha, startDate, endDate, sort);
            } catch (DuplicateKeyException ex) {
                throw translateDuplicate(ex);
            }
        }
        if (itemIds != null && itemIdsDiffer(iterationId, itemIds)) {
            iterationWorkItemMapper.deleteByIterationId(iterationId);
            for (Long itemId : itemIds) {
                iterationWorkItemMapper.insertIgnore(project.getId(), iterationId, itemId, null);
            }
        }
        if (changed) {
            log.info("iteration updated key={} iterationId={} status={} baseBranch={}", key,
                    iterationId, status.name(), baseBranch);
        }
        return toResponse(requireIteration(project.getId(), iterationId));
    }

    /**
     * 删除迭代：被未删除工作项关联引用 3016。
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

    private boolean itemIdsDiffer(long iterationId, Set<Long> desired) {
        Set<Long> existing = new LinkedHashSet<>(
                iterationWorkItemMapper.findWorkItemIdsByIterationId(iterationId));
        return !existing.equals(desired);
    }

    private IterationStatus resolveCreateStatus(long projectId, String raw) {
        if (raw == null || raw.isBlank()) {
            List<IterationStatus> enabled = stageSettingService.enabledStages(projectId);
            if (!enabled.isEmpty()) {
                return enabled.get(0);
            }
            return IterationStatus.defaultStatus();
        }
        IterationStatus status = parseStatus(raw);
        requireStageEnabled(projectId, status);
        return status;
    }

    private static IterationStatus parseStatus(String raw) {
        IterationStatus status = IterationStatus.from(raw);
        if (status == null) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "status 只允许 DEV/SELF_TEST/INTEGRATION_TEST/PRODUCT_ACCEPTANCE/"
                            + "PRE_RELEASE_VERIFY/GRAY/RELEASED");
        }
        return status;
    }

    private void requireStageEnabled(long projectId, IterationStatus status) {
        if (!stageSettingService.isStageEnabled(projectId, status)) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "迭代阶段未启用：" + status.label() + "（" + status.name() + "）");
        }
    }

    private BranchSnapshot resolveCreateBranch(long projectId, String rawBranch) {
        String branch = trimToNull(rawBranch);
        if (iterationBranchPort.repositoryConfigured(projectId)) {
            if (branch == null) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                        "项目已绑定仓库，baseBranch 必填");
            }
            return resolveExistingBranch(projectId, branch);
        }
        return new BranchSnapshot(branch, null);
    }

    private BranchSnapshot resolveUpdateBranch(long projectId, String rawBranch) {
        String branch = trimToNull(rawBranch);
        boolean configured = iterationBranchPort.repositoryConfigured(projectId);
        if (branch == null) {
            if (configured) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                        "项目已绑定仓库，baseBranch 必填");
            }
            return new BranchSnapshot(null, null);
        }
        if (!configured) {
            return new BranchSnapshot(branch, null);
        }
        return resolveExistingBranch(projectId, branch);
    }

    private BranchSnapshot resolveExistingBranch(long projectId, String branch) {
        if (branch.length() > BRANCH_MAX_LENGTH) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "基线分支名称过长");
        }
        String sha = iterationBranchPort.resolveBranchHeadSha(projectId, branch);
        if (sha == null || sha.isBlank()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "基线分支不存在：" + branch);
        }
        return new BranchSnapshot(branch, sha.trim());
    }

    private Set<Long> normalizeItemIds(List<Long> rawIds) {
        Set<Long> ids = new LinkedHashSet<>();
        if (rawIds == null) {
            return ids;
        }
        for (Long id : rawIds) {
            if (id == null || id <= 0) {
                throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                        "itemIds 含非法工作项 ID");
            }
            ids.add(id);
        }
        return ids;
    }

    private Map<Long, ItemSummary> validateItems(long projectId, Set<Long> itemIds) {
        Map<Long, ItemSummary> result = new HashMap<>();
        if (itemIds.isEmpty()) {
            return result;
        }
        List<ItemSummary> found = workItemLinkPort.findActiveItems(projectId, itemIds);
        for (ItemSummary summary : found) {
            result.put(summary.id(), summary);
        }
        if (result.size() != itemIds.size()) {
            List<Long> missing = new ArrayList<>();
            for (Long id : itemIds) {
                if (!result.containsKey(id)) {
                    missing.add(id);
                }
            }
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "工作项不存在、已删除或不属于当前项目：" + missing);
        }
        return result;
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

    private static String normalizeOptional(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String trimToNull(String raw) {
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

    private IterationResponse toResponse(long projectId, Iteration iteration,
            ProjectItemCounts counts) {
        Map<Long, ItemSummary> itemMap = new LinkedHashMap<>();
        for (ItemSummary summary : workItemLinkPort.findMountedItems(projectId, iteration.getId())) {
            itemMap.put(summary.id(), summary);
        }
        return toResponseWithCounts(iteration, counts, itemMap);
    }

    private IterationResponse toResponse(Iteration iteration) {
        ProjectItemCounts counts = workItemStatsPort
                .countsByIterationIds(List.of(iteration.getId()))
                .getOrDefault(iteration.getId(), EMPTY_COUNTS);
        Map<Long, ItemSummary> itemMap = new LinkedHashMap<>();
        for (ItemSummary summary : workItemLinkPort.findMountedItems(iteration.getProjectId(),
                iteration.getId())) {
            itemMap.put(summary.id(), summary);
        }
        return toResponseWithCounts(iteration, counts, itemMap);
    }

    private static IterationResponse toResponseWithCounts(Iteration iteration,
            ProjectItemCounts counts, Map<Long, ItemSummary> itemMap) {
        List<IterationWorkItemSummary> items = new ArrayList<>();
        for (ItemSummary summary : itemMap.values()) {
            items.add(new IterationWorkItemSummary(summary.id(), summary.itemKey(),
                    summary.title(), summary.type()));
        }
        IterationStatus parsed = IterationStatus.from(iteration.getStatus());
        String statusLabel = parsed == null ? iteration.getStatus() : parsed.label();
        return new IterationResponse(
                iteration.getId(),
                iteration.getName(),
                iteration.getGoal(),
                iteration.getStatus(),
                statusLabel,
                iteration.getBaseBranch(),
                iteration.getBaseSha(),
                iteration.getStartDate(),
                iteration.getEndDate(),
                iteration.getSort() == null ? 0 : iteration.getSort(),
                counts.itemCount(),
                counts.doneItemCount(),
                items,
                iteration.getCreatedAt(),
                iteration.getUpdatedAt());
    }

    private record BranchSnapshot(String baseBranch, String baseSha) {
    }

    private static final ProjectItemCounts EMPTY_COUNTS = new ProjectItemCounts(0, 0);
}
