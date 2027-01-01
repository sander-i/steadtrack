// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.event.WorkItemDomainEvent;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.StateCategory;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.IterationMapper;
import com.steadtrack.project.repository.IterationWorkItemMapper;
import com.steadtrack.project.repository.MilestoneMapper;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemUpdate;
import com.steadtrack.workitem.dto.VersionConflictPayload;
import com.steadtrack.workitem.dto.WorkItemCreateRequest;
import com.steadtrack.workitem.dto.WorkItemPatchRequest;
import com.steadtrack.workitem.dto.WorkItemResponse;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 工作项写操作：创建/取号、PATCH（乐观锁 + 字段级事件）、状态流转、软删/恢复。
 *
 * <p>所有写方法与事件写入同一事务（事件服务为独立 Bean，{@code REQUIRED} 传播）；
 * 事件写失败整体回滚。编辑一律用 {@code UPDATE ... WHERE version = ?}，不加
 * {@code FOR UPDATE}，保证并发修改返回 409 而不是阻塞（架构设计 §5.2.2 / §5.3）。</p>
 */
@Service
public class WorkItemCommandService {

    private static final Logger log = LoggerFactory.getLogger(WorkItemCommandService.class);

    private static final Set<String> TYPES = Set.of("REQUIREMENT", "BUG", "TASK");
    private static final Set<String> PRIORITIES = Set.of("P0", "P1", "P2", "P3");
    private static final Set<String> SEVERITIES = Set.of("blocker", "critical", "major", "minor");
    private static final String DEFAULT_PRIORITY = "P2";
    private static final String TYPE_BUG = "BUG";
    private static final BigDecimal MAX_ESTIMATE_HOURS = new BigDecimal("9999.99");

    private final WorkItemMapper workItemMapper;
    private final WorkItemEventService eventService;
    private final WorkItemQueryService queryService;
    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final IterationMapper iterationMapper;
    private final IterationWorkItemMapper iterationWorkItemMapper;
    private final MilestoneMapper milestoneMapper;
    private final UserQueryPort userQueryPort;
    private final PermissionService permissionService;
    private final WorkItemParentService parentService;
    private final ExternalLinkSyncService externalLinkSyncService;
    private final ApplicationEventPublisher eventPublisher;

    public WorkItemCommandService(WorkItemMapper workItemMapper,
            WorkItemEventService eventService,
            WorkItemQueryService queryService,
            ProjectMapper projectMapper,
            ProjectMemberMapper projectMemberMapper,
            WorkflowStateMapper workflowStateMapper,
            IterationMapper iterationMapper,
            IterationWorkItemMapper iterationWorkItemMapper,
            MilestoneMapper milestoneMapper,
            UserQueryPort userQueryPort,
            PermissionService permissionService,
            WorkItemParentService parentService,
            ExternalLinkSyncService externalLinkSyncService,
            ApplicationEventPublisher eventPublisher) {
        this.workItemMapper = workItemMapper;
        this.eventService = eventService;
        this.queryService = queryService;
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.iterationMapper = iterationMapper;
        this.iterationWorkItemMapper = iterationWorkItemMapper;
        this.milestoneMapper = milestoneMapper;
        this.userQueryPort = userQueryPort;
        this.permissionService = permissionService;
        this.parentService = parentService;
        this.externalLinkSyncService = externalLinkSyncService;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 创建工作项（FR-ITEM-01）：同事务取号 + 插入 + created/state_id 事件；
     * 创建即指派时追加 assignee_id 事件并发布 ASSIGNED 通知。
     */
    @Transactional(rollbackFor = Exception.class)
    public WorkItemResponse create(String projectKey, WorkItemCreateRequest request,
            SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        Project project = queryService.requireProject(projectKey);
        queryService.requireActive(project);

        String type = requireType(request.getType());
        String title = requireTitle(request.getTitle());
        boolean bug = TYPE_BUG.equals(type);

        if (!bug && (request.isSeverityPresent() || request.isAffectedScopePresent()
                || request.isFixVersionPresent())) {
            throw typeFieldMismatch();
        }
        String severity = null;
        if (bug) {
            if (!request.isSeverityPresent() || request.getSeverity() == null) {
                throw validation("BUG 必须填写 severity");
            }
            severity = requireSeverity(request.getSeverity());
        }
        String affectedScope = bug
                ? validateText(request.getAffectedScope(), 128, "affectedScope") : null;
        String fixVersion = bug
                ? validateText(request.getFixVersion(), 32, "fixVersion") : null;

        String priority = request.getPriority() == null
                ? DEFAULT_PRIORITY : requirePriority(request.getPriority());
        String module = validateText(request.getModule(), 64, "module");
        String[] labels = normalizeLabels(request.getLabels());
        BigDecimal estimateHours = validateEstimateHours(request.getEstimateHours());
        validateDates(request.getStartDate(), request.getDueDate());
        if (request.getAssigneeId() != null) {
            validateAssignee(project.getId(), request.getAssigneeId());
        }
        validateIteration(project.getId(), request.getIterationId());
        validateMilestone(project.getId(), request.getMilestoneId());

        WorkflowState defaultState = workflowStateMapper.findDefaultTodoState(project.getId());
        if (defaultState == null) {
            // 阶段计划明确：409 + 3021；错误码自带 HTTP 400，这里显式覆盖状态码。
            throw new BusinessException(ErrorCode.STATE_CATEGORY_INVALID,
                    "项目缺少可用的待办状态", null, 409);
        }

        Long seq = projectMapper.nextSeq(project.getId());
        if (seq == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }

        WorkItem item = new WorkItem();
        item.setProjectId(project.getId());
        item.setSeq(seq);
        item.setItemKey(project.getKey() + "-" + seq);
        item.setType(type);
        item.setTitle(title);
        item.setDescription(trimToNull(request.getDescription()));
        item.setStateId(defaultState.getId());
        item.setPriority(priority);
        item.setSeverity(severity);
        item.setAffectedScope(affectedScope);
        item.setFixVersion(fixVersion);
        item.setAssigneeId(request.getAssigneeId());
        item.setIterationId(request.getIterationId());
        item.setMilestoneId(request.getMilestoneId());
        item.setReporterId(principal.userId());
        item.setModule(module);
        item.setLabels(labels);
        item.setEstimateHours(estimateHours);
        item.setStartDate(request.getStartDate());
        item.setDueDate(request.getDueDate());
        item.setVersion(0L);
        workItemMapper.insert(item);

        long actorId = principal.userId();
        if (item.getIterationId() != null) {
            iterationWorkItemMapper.insertIgnore(project.getId(), item.getIterationId(),
                    item.getId(), actorId);
        }
        eventService.append(item.getId(), "created", null, item.getItemKey(), actorId);
        // 必须同时写初始状态事件：old_value IS NULL 是区间重建判定初始状态的唯一依据。
        eventService.append(item.getId(), "state_id", null,
                String.valueOf(defaultState.getId()), actorId);
        // 创建即指派与 PATCH 的字段事件/通知语义保持一致：补写 assignee_id 事件，
        // 并以该事件 ID 作为 dedupe_key 发布 ASSIGNED；操作人给自己指派时不发通知。
        Long assigneeId = item.getAssigneeId();
        if (assigneeId != null) {
            long assigneeEventId = eventService.append(item.getId(), "assignee_id", null,
                    text(assigneeId), actorId);
            if (assigneeId != actorId) {
                publish(item, project, WorkItemDomainEvent.Type.ASSIGNED, actorId,
                        null, assigneeId, item.getStateId(), item.getStateId(),
                        null, null, assigneeEventId);
            }
        }

        syncExternalLinks(item.getId(), item.getDescription(), actorId);

        log.info("work item created key={} itemKey={} type={} actorId={}", projectKey,
                item.getItemKey(), type, actorId);
        return queryService.toResponse(item.getId());
    }

    /**
     * 编辑工作项（FR-ITEM-02/03/04）：If-Match 版本校验 + 部分更新 + 字段级事件。
     */
    @Transactional(rollbackFor = Exception.class)
    public WorkItemResponse patch(String itemKey, long expectedVersion,
            WorkItemPatchRequest request, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        WorkItem item = context.item();
        Project project = context.project();
        if (item.getDeletedAt() != null) {
            throw deleted();
        }
        queryService.requireMember(project);
        requireEditPermission(project, item, principal);
        queryService.requireActive(project);

        if ("REQUIREMENT".equals(item.getType()) && request.isEstimateHoursPresent()) {
            throw new BadRequestException(ErrorCode.STAGE_EFFORT_ESTIMATE_DERIVED,
                    ErrorCode.STAGE_EFFORT_ESTIMATE_DERIVED.message());
        }

        if (expectedVersion != versionOf(item)) {
            throw versionConflict(item, expectedVersion);
        }
        if (request.isEmpty()) {
            // 空对象：返回当前项，不升版本、不写事件。
            return queryService.toResponse(item.getId());
        }

        boolean bug = TYPE_BUG.equals(item.getType());
        if (!bug && (request.isSeverityPresent() || request.isAffectedScopePresent()
                || request.isFixVersionPresent())) {
            throw typeFieldMismatch();
        }
        if (bug && request.isSeverityPresent() && request.getSeverity() == null) {
            throw validation("BUG 必须填写 severity");
        }

        String title = request.isTitlePresent()
                ? requireTitle(request.getTitle()) : item.getTitle();
        String description = request.isDescriptionPresent()
                ? trimToNull(request.getDescription()) : item.getDescription();

        Long stateId = item.getStateId();
        WorkflowState newState = null;
        if (request.isStateIdPresent()) {
            if (request.getStateId() == null) {
                throw validation("stateId 不能为空");
            }
            newState = workflowStateMapper.findById(request.getStateId(), project.getId());
            if (newState == null) {
                throw new NotFoundException(ErrorCode.STATE_NOT_FOUND,
                        ErrorCode.STATE_NOT_FOUND.message());
            }
            if (!Boolean.TRUE.equals(newState.getActive())) {
                throw validation("状态已停用");
            }
            stateId = newState.getId();
        }

        String priority = request.isPriorityPresent()
                ? requirePriority(request.getPriority()) : item.getPriority();
        String severity = request.isSeverityPresent()
                ? requireSeverity(request.getSeverity()) : item.getSeverity();
        String affectedScope = request.isAffectedScopePresent()
                ? validateText(request.getAffectedScope(), 128, "affectedScope")
                : item.getAffectedScope();
        String fixVersion = request.isFixVersionPresent()
                ? validateText(request.getFixVersion(), 32, "fixVersion")
                : item.getFixVersion();

        Long assigneeId = item.getAssigneeId();
        if (request.isAssigneeIdPresent()) {
            assigneeId = request.getAssigneeId();
            if (assigneeId != null) {
                validateAssignee(project.getId(), assigneeId);
            }
        }
        String module = request.isModulePresent()
                ? validateText(request.getModule(), 64, "module") : item.getModule();
        String[] labels = request.isLabelsPresent()
                ? normalizeLabels(request.getLabels()) : normalizeExistingLabels(item.getLabels());
        BigDecimal estimateHours = request.isEstimateHoursPresent()
                ? validateEstimateHours(request.getEstimateHours()) : item.getEstimateHours();
        LocalDate startDate = request.isStartDatePresent()
                ? request.getStartDate() : item.getStartDate();
        LocalDate dueDate = request.isDueDatePresent()
                ? request.getDueDate() : item.getDueDate();
        validateDates(startDate, dueDate);

        Long parentId = item.getParentId();
        if (request.isParentIdPresent()) {
            parentService.validateParentForPatch(project, item, request.getParentId());
            parentId = request.getParentId();
        }

        // 迭代/里程碑：present 语义与 assignee 一致——出现且 null 表示清空归属。
        Long iterationId = item.getIterationId();
        if (request.isIterationIdPresent()) {
            validateIteration(project.getId(), request.getIterationId());
            iterationId = request.getIterationId();
        }
        Long milestoneId = item.getMilestoneId();
        if (request.isMilestoneIdPresent()) {
            validateMilestone(project.getId(), request.getMilestoneId());
            milestoneId = request.getMilestoneId();
        }

        boolean stateChanged = !Objects.equals(item.getStateId(), stateId);
        boolean oldStateDone = false;
        boolean newStateDone = false;
        if (stateChanged) {
            WorkflowState currentState = workflowStateMapper.findById(item.getStateId(),
                    project.getId());
            oldStateDone = currentState != null
                    && StateCategory.DONE.value().equals(currentState.getCategory());
            newStateDone = newState != null
                    && StateCategory.DONE.value().equals(newState.getCategory());
            validateVerificationStateTransition(project, item, currentState, newState);
        }
        boolean titleChanged = !Objects.equals(item.getTitle(), title);
        boolean descriptionChanged = !Objects.equals(item.getDescription(), description);
        boolean priorityChanged = !Objects.equals(item.getPriority(), priority);
        boolean severityChanged = !Objects.equals(item.getSeverity(), severity);
        boolean affectedScopeChanged = !Objects.equals(item.getAffectedScope(), affectedScope);
        boolean fixVersionChanged = !Objects.equals(item.getFixVersion(), fixVersion);
        boolean assigneeChanged = !Objects.equals(item.getAssigneeId(), assigneeId);
        boolean moduleChanged = !Objects.equals(item.getModule(), module);
        boolean labelsChanged = !Arrays.equals(normalizeExistingLabels(item.getLabels()), labels);
        boolean estimateChanged = !estimateEquals(item.getEstimateHours(), estimateHours);
        boolean startDateChanged = !Objects.equals(item.getStartDate(), startDate);
        boolean dueDateChanged = !Objects.equals(item.getDueDate(), dueDate);
        boolean parentChanged = !Objects.equals(item.getParentId(), parentId);
        boolean iterationChanged = !Objects.equals(item.getIterationId(), iterationId);
        boolean milestoneChanged = !Objects.equals(item.getMilestoneId(), milestoneId);

        boolean anyChanged = stateChanged || titleChanged || descriptionChanged
                || priorityChanged || severityChanged || affectedScopeChanged
                || fixVersionChanged || assigneeChanged || moduleChanged
                || labelsChanged || estimateChanged || startDateChanged || dueDateChanged
                || parentChanged || iterationChanged || milestoneChanged;
        if (!anyChanged) {
            // 字段都出现但值与当前一致：不升版本、不写事件。
            return queryService.toResponse(item.getId());
        }

        WorkItemUpdate update = new WorkItemUpdate();
        update.setId(item.getId());
        update.setExpectedVersion(expectedVersion);
        update.setStateChanged(stateChanged);
        update.setOldStateDone(oldStateDone);
        update.setNewStateDone(newStateDone);
        update.setTitle(title);
        update.setDescription(description);
        update.setStateId(stateId);
        update.setPriority(priority);
        update.setSeverity(severity);
        update.setAffectedScope(affectedScope);
        update.setFixVersion(fixVersion);
        update.setAssigneeId(assigneeId);
        update.setIterationId(iterationId);
        update.setMilestoneId(milestoneId);
        update.setModule(module);
        update.setLabels(labels);
        update.setEstimateHours(estimateHours);
        update.setStartDate(startDate);
        update.setDueDate(dueDate);
        update.setParentId(parentId);

        int affected = workItemMapper.updateWithVersion(update);
        if (affected == 0) {
            WorkItem latest = workItemMapper.findByIdIncludingDeleted(item.getId());
            if (latest == null) {
                throw notFound();
            }
            if (latest.getDeletedAt() != null) {
                throw deleted();
            }
            throw versionConflict(latest, expectedVersion);
        }

        long actorId = principal.userId();
        if (request.isIterationIdPresent()) {
            // 兼容旧单迭代字段：显式 PATCH iterationId 时以单值覆盖关联表。
            iterationWorkItemMapper.deleteByWorkItemId(item.getId());
            if (iterationId != null) {
                iterationWorkItemMapper.insertIgnore(project.getId(), iterationId, item.getId(),
                        actorId);
            }
        }
        appendIfChanged(item.getId(), "title", item.getTitle(), title, actorId, titleChanged);
        appendIfChanged(item.getId(), "description", item.getDescription(), description,
                actorId, descriptionChanged);
        // 指派/状态变更的事件在此显式写入并复用其 ID 作为通知 dedupe_key：
        // 同一次操作不重复、不同次操作不合并（设计 §3.2）。顺序与历史保持一致。
        Long stateEventId = stateChanged
                ? eventService.append(item.getId(), "state_id",
                        text(item.getStateId()), text(stateId), actorId)
                : null;
        appendIfChanged(item.getId(), "priority", item.getPriority(), priority,
                actorId, priorityChanged);
        appendIfChanged(item.getId(), "severity", item.getSeverity(), severity,
                actorId, severityChanged);
        Long assigneeEventId = assigneeChanged
                ? eventService.append(item.getId(), "assignee_id",
                        text(item.getAssigneeId()), text(assigneeId), actorId)
                : null;
        appendIfChanged(item.getId(), "module", item.getModule(), module, actorId, moduleChanged);
        appendIfChanged(item.getId(), "labels", labelsText(item.getLabels()), labelsText(labels),
                actorId, labelsChanged);
        appendIfChanged(item.getId(), "estimate_hours", estimateText(item.getEstimateHours()),
                estimateText(estimateHours), actorId, estimateChanged);
        appendIfChanged(item.getId(), "start_date", text(item.getStartDate()), text(startDate),
                actorId, startDateChanged);
        appendIfChanged(item.getId(), "due_date", text(item.getDueDate()), text(dueDate),
                actorId, dueDateChanged);
        appendIfChanged(item.getId(), "parent_id", text(item.getParentId()), text(parentId),
                actorId, parentChanged);
        appendIfChanged(item.getId(), "iteration_id", text(item.getIterationId()),
                text(iterationId), actorId, iterationChanged);
        appendIfChanged(item.getId(), "milestone_id", text(item.getMilestoneId()),
                text(milestoneId), actorId, milestoneChanged);
        appendIfChanged(item.getId(), "affected_scope", item.getAffectedScope(), affectedScope,
                actorId, affectedScopeChanged);
        appendIfChanged(item.getId(), "fix_version", item.getFixVersion(), fixVersion,
                actorId, fixVersionChanged);

        if (descriptionChanged) {
            syncExternalLinks(item.getId(), description, actorId);
        }

        // 通知事件在业务事务提交后由 NotificationEventListener 消费（M3 §4.3）。
        // 事件只带 ID 与变更值：状态名由监听端查询，保持发布点改动最小。
        if (assigneeChanged && assigneeId != null && assigneeId != actorId) {
            publish(item, project, WorkItemDomainEvent.Type.ASSIGNED, actorId,
                    item.getAssigneeId(), assigneeId, item.getStateId(), stateId,
                    null, null, assigneeEventId);
        }
        if (stateChanged && stateId != null) {
            publish(item, project, WorkItemDomainEvent.Type.STATE_CHANGED, actorId,
                    item.getAssigneeId(), assigneeId, item.getStateId(), stateId,
                    null, null, stateEventId);
        }

        log.info("work item patched itemKey={} version={} actorId={}", item.getItemKey(),
                expectedVersion + 1, actorId);
        return queryService.toResponse(item.getId());
    }

    /**
     * 软删除（FR-ITEM-07）：幂等；已删除项直接返回，不写事件。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(String itemKey, Long expectedVersion, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        WorkItem item = context.item();
        Project project = context.project();
        queryService.requireMember(project);
        queryService.requirePermission(project, ProjectPermission.DELETE_ITEM);
        queryService.requireActive(project);

        if (expectedVersion != null && expectedVersion != versionOf(item)) {
            throw versionConflict(item, expectedVersion);
        }
        if (item.getDeletedAt() != null) {
            return;
        }
        int affected = expectedVersion == null
                ? workItemMapper.softDelete(item.getId())
                : workItemMapper.softDeleteWithVersion(item.getId(), expectedVersion);
        if (affected == 0) {
            WorkItem latest = workItemMapper.findByIdIncludingDeleted(item.getId());
            if (latest == null) {
                throw notFound();
            }
            if (latest.getDeletedAt() != null) {
                return;
            }
            throw versionConflict(latest,
                    expectedVersion == null ? versionOf(latest) : expectedVersion);
        }
        eventService.append(item.getId(), "deleted", null, null, principal.userId());
        log.info("work item deleted itemKey={} actorId={}", item.getItemKey(),
                principal.userId());
    }

    /**
     * 恢复软删除（FR-ITEM-07）：未删除时幂等返回当前项，不写事件。
     */
    @Transactional(rollbackFor = Exception.class)
    public WorkItemResponse restore(String itemKey, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        WorkItem item = context.item();
        Project project = context.project();
        queryService.requireMember(project);
        queryService.requirePermission(project, ProjectPermission.DELETE_ITEM);
        queryService.requireActive(project);

        if (item.getDeletedAt() == null) {
            return queryService.toResponse(item.getId());
        }
        int affected = workItemMapper.restore(item.getId());
        if (affected == 0) {
            WorkItem latest = workItemMapper.findByIdIncludingDeleted(item.getId());
            if (latest == null) {
                throw notFound();
            }
            if (latest.getDeletedAt() != null) {
                throw new ConflictException(ErrorCode.VERSION_CONFLICT,
                        "工作项恢复冲突，请刷新后重试");
            }
            return queryService.toResponse(latest.getId());
        }
        long eventId = eventService.append(item.getId(), "restored", null, null,
                principal.userId());
        publish(item, project, WorkItemDomainEvent.Type.RESTORED, principal.userId(),
                item.getAssigneeId(), item.getAssigneeId(), item.getStateId(), item.getStateId(),
                null, null, eventId);
        syncExternalLinks(item.getId(), item.getDescription(), principal.userId());
        log.info("work item restored itemKey={} actorId={}", item.getItemKey(),
                principal.userId());
        return queryService.toResponse(item.getId());
    }

    /**
     * 描述变化后同步 Docmost 自动外链；同步在独立保存点中执行，失败只告警，
     * 不得影响工作项保存。
     */
    private void syncExternalLinks(long itemId, String description, long actorId) {
        try {
            externalLinkSyncService.syncFromDescription(itemId, description, actorId);
        } catch (RuntimeException ex) {
            log.warn("external link sync failed itemId={} error={}", itemId,
                    ex.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------
    // 通知事件
    // ------------------------------------------------------------------

    /**
     * 发布工作项领域事件；{@code eventId} 为对应 {@code work_item_event.id}。
     *
     * <p>用 {@code ApplicationEventPublisher} 而非直接调用通知服务：workitem 不能
     * 依赖 notification（ArchUnit），事件类放在 common，方向才是单向的。</p>
     */
    private void publish(WorkItem item, Project project, WorkItemDomainEvent.Type type,
            long actorId, Long oldAssigneeId, Long newAssigneeId, Long oldStateId,
            Long newStateId, Long commentId, String commentBody, long eventId) {
        eventPublisher.publishEvent(new WorkItemDomainEvent(
                type,
                item.getId(),
                project.getId(),
                item.getItemKey(),
                actorId,
                null,
                oldAssigneeId,
                newAssigneeId,
                oldStateId,
                newStateId,
                null,
                null,
                commentId,
                commentBody,
                eventId,
                OffsetDateTime.now()));
    }

    // ------------------------------------------------------------------
    // 权限与状态判定
    // ------------------------------------------------------------------

    private void requireEditPermission(Project project, WorkItem item, SteadTrackPrincipal principal) {
        String key = project.getKey();
        if (permissionService.has(key, ProjectPermission.EDIT_ANY)) {
            return;
        }
        long userId = principal.userId();
        boolean own = Objects.equals(userId, item.getReporterId())
                || Objects.equals(userId, item.getAssigneeId());
        if (permissionService.has(key, ProjectPermission.EDIT_OWN) && own) {
            return;
        }
        throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
    }

    /**
     * BUG 验收状态流转约束（STEADTRACK-20）：配置了验收状态的项目里，
     * BUG 只能通过验收接口离开「待验证」，且不能绕过验收直接完成。
     *
     * <p>进入「待验证」仍走普通 PATCH（修复人提交验证）；但非 BUG 不允许进入。
     * 未配置验收状态的项目保持原工作流。</p>
     */
    private void validateVerificationStateTransition(Project project, WorkItem item,
            WorkflowState currentState, WorkflowState targetState) {
        WorkflowState verificationState = workflowStateMapper.findVerificationState(project.getId());
        if (verificationState == null) {
            return;
        }
        boolean targetVerification = targetState != null
                && Boolean.TRUE.equals(targetState.getVerification());
        if (targetVerification && !TYPE_BUG.equals(item.getType())) {
            throw new BadRequestException(ErrorCode.VERIFICATION_TYPE_MISMATCH,
                    "仅 BUG 可进入待验证状态");
        }
        if (!TYPE_BUG.equals(item.getType())) {
            return;
        }
        boolean currentVerification = currentState != null
                && Boolean.TRUE.equals(currentState.getVerification());
        if (currentVerification) {
            throw new ConflictException(ErrorCode.INVALID_STATE_TRANSITION,
                    "待验证的 BUG 请通过验收接口提交结论后流转");
        }
        boolean targetDone = targetState != null
                && StateCategory.DONE.value().equals(targetState.getCategory());
        boolean currentDone = currentState != null
                && StateCategory.DONE.value().equals(currentState.getCategory());
        if (targetDone && !currentDone) {
            throw new ConflictException(ErrorCode.INVALID_STATE_TRANSITION,
                    "BUG 修复后须先进入「待验证」，由验证人提交结论后再完成");
        }
    }

    private static void requirePrincipal(SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
    }

    // ------------------------------------------------------------------
    // 字段校验
    // ------------------------------------------------------------------

    private static String requireType(String raw) {
        if (raw == null || !TYPES.contains(raw)) {
            throw validation("type 只允许 REQUIREMENT/BUG/TASK");
        }
        return raw;
    }

    private static String requireTitle(String raw) {
        if (raw == null) {
            throw validation("title 不能为空");
        }
        String title = raw.trim();
        if (title.isEmpty() || title.length() > 256) {
            throw validation("title 长度必须为 1–256");
        }
        return title;
    }

    private static String requirePriority(String raw) {
        if (raw == null || !PRIORITIES.contains(raw)) {
            throw validation("priority 只允许 P0/P1/P2/P3");
        }
        return raw;
    }

    private static String requireSeverity(String raw) {
        if (raw == null || !SEVERITIES.contains(raw)) {
            throw validation("severity 只允许 blocker/critical/major/minor");
        }
        return raw;
    }

    private static String validateText(String raw, int maxLength, String field) {
        String value = trimToNull(raw);
        if (value != null && value.length() > maxLength) {
            throw validation(field + " 长度不能超过 " + maxLength);
        }
        return value;
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        return value.isEmpty() ? null : value;
    }

    private static String[] normalizeLabels(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return new String[0];
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String element : raw) {
            if (element == null) {
                throw validation("标签不能为空");
            }
            String label = element.trim();
            if (label.isEmpty()) {
                throw validation("标签不能为空");
            }
            if (label.length() > 32) {
                throw validation("单个标签长度不能超过 32");
            }
            unique.add(label);
        }
        if (unique.size() > 10) {
            throw validation("标签最多 10 个");
        }
        return unique.toArray(new String[0]);
    }

    private static String[] normalizeExistingLabels(String[] labels) {
        return labels == null ? new String[0] : labels;
    }

    private static BigDecimal validateEstimateHours(BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.signum() < 0) {
            throw validation("estimateHours 不能为负");
        }
        if (value.compareTo(MAX_ESTIMATE_HOURS) > 0) {
            throw validation("estimateHours 不能超过 9999.99");
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw validation("estimateHours 最多 2 位小数");
        }
        return value;
    }

    private static void validateDates(LocalDate startDate, LocalDate dueDate) {
        if (startDate != null && dueDate != null && dueDate.isBefore(startDate)) {
            throw validation("dueDate 不能早于 startDate");
        }
    }

    private void validateAssignee(long projectId, long assigneeId) {
        if (projectMemberMapper.find(projectId, assigneeId) == null) {
            throw validation("负责人必须是项目成员");
        }
        UserAuthSnapshot user = userQueryPort.findById(assigneeId);
        if (user == null || !user.active()) {
            throw validation("负责人账号不可用");
        }
    }

    /**
     * 迭代必须存在且属于同一项目（否则 3017）；{@code null} 表示不归属，直接放行。
     */
    private void validateIteration(long projectId, Long iterationId) {
        if (iterationId != null && iterationMapper.findById(iterationId, projectId) == null) {
            throw new BadRequestException(ErrorCode.ITERATION_PROJECT_MISMATCH,
                    ErrorCode.ITERATION_PROJECT_MISMATCH.message());
        }
    }

    /**
     * 里程碑必须存在且属于同一项目（否则 3017）；{@code null} 表示不关联，直接放行。
     */
    private void validateMilestone(long projectId, Long milestoneId) {
        if (milestoneId != null && milestoneMapper.findById(milestoneId, projectId) == null) {
            throw new BadRequestException(ErrorCode.ITERATION_PROJECT_MISMATCH,
                    ErrorCode.ITERATION_PROJECT_MISMATCH.message());
        }
    }

    // ------------------------------------------------------------------
    // 事件文本化与冲突上下文
    // ------------------------------------------------------------------

    private void appendIfChanged(long itemId, String field, String oldValue, String newValue,
            long actorId, boolean changed) {
        if (changed) {
            eventService.append(itemId, field, oldValue, newValue, actorId);
        }
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String labelsText(String[] labels) {
        return labels == null ? null : String.join(",", labels);
    }

    private static String estimateText(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private static boolean estimateEquals(BigDecimal left, BigDecimal right) {
        if (left == null || right == null) {
            return left == right;
        }
        return left.compareTo(right) == 0;
    }

    private static long versionOf(WorkItem item) {
        return item.getVersion() == null ? 0L : item.getVersion();
    }

    private static ConflictException versionConflict(WorkItem current, long yourVersion) {
        VersionConflictPayload payload = new VersionConflictPayload(
                current.getItemKey(), yourVersion, versionOf(current), current.getUpdatedAt());
        return new ConflictException(ErrorCode.VERSION_CONFLICT,
                "工作项已被他人修改，请刷新后重试", payload);
    }

    private static BadRequestException validation(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }

    private static BadRequestException typeFieldMismatch() {
        return new BadRequestException(ErrorCode.TYPE_FIELD_MISMATCH,
                "仅 BUG 类型允许 severity/affectedScope/fixVersion");
    }

    private static NotFoundException notFound() {
        return new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                ErrorCode.WORK_ITEM_NOT_FOUND.message());
    }

    private static NotFoundException deleted() {
        return new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                ErrorCode.WORK_ITEM_DELETED.message());
    }
}