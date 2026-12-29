// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.event.BatchWorkItemEvent;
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
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemUpdate;
import com.steadtrack.workitem.dto.BatchRequest;
import com.steadtrack.workitem.dto.BatchResult;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 批量操作（FR-ITEM-08）：改状态/负责人/优先级。
 *
 * <p><b>每条一个事务</b>（架构设计 §5.5）：用 {@link TransactionTemplate} 逐条执行，
 * 单条失败只计入 failed，不整批回滚。每条在事务内「读当前 version → 条件更新
 * {@code WHERE version = 当前值}」，即 compare-and-swap，能挡住并发写入造成的丢失更新。</p>
 *
 * <p>项目级权限要求 EDIT_ANY（保守）；changes 的合法性在批处理前统一校验一次。</p>
 *
 * <p><b>批量通知合并（设计 §4.4.1 / Q-04）</b>：本类<b>不</b>在 {@code applyOne} 内发布
 * 事件，而是把每条「本次实际变更」的结果收集起来，循环结束后按「收件人 + 类型」
 * 聚合成至多两个 {@link BatchWorkItemEvent}（指派 / 状态变更），各发布一次。</p>
 *
 * <p><b>事务边界</b>：{@link #execute} 本身<b>没有</b> {@code @Transactional}，每条
 * {@code applyOne} 在独立的 {@link TransactionTemplate} 事务中提交。因此循环结束
 * 发布事件时<b>已在所有事务之外</b>，{@code NotificationEventListener} 的
 * {@code AFTER_COMMIT} 阶段不会命中，只能依赖 {@code fallbackExecution = true}
 * 执行——这正是设计 §4.3 期望的路径，事件不会因为某条事务回滚而丢失，也不会
 * 提前读到未提交数据。</p>
 */
@Service
public class BatchService {

    private static final Logger log = LoggerFactory.getLogger(BatchService.class);

    private static final int MAX_BATCH_SIZE = 100;
    private static final Set<String> PRIORITIES = Set.of("P0", "P1", "P2", "P3");

    private final WorkItemMapper workItemMapper;
    private final WorkItemEventService eventService;
    private final WorkItemQueryService queryService;
    private final WorkflowStateMapper workflowStateMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final UserQueryPort userQueryPort;
    private final PermissionService permissionService;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate transactionTemplate;

    public BatchService(WorkItemMapper workItemMapper,
            WorkItemEventService eventService,
            WorkItemQueryService queryService,
            WorkflowStateMapper workflowStateMapper,
            ProjectMemberMapper projectMemberMapper,
            UserQueryPort userQueryPort,
            PermissionService permissionService,
            ApplicationEventPublisher eventPublisher,
            PlatformTransactionManager transactionManager) {
        this.workItemMapper = workItemMapper;
        this.eventService = eventService;
        this.queryService = queryService;
        this.workflowStateMapper = workflowStateMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.userQueryPort = userQueryPort;
        this.permissionService = permissionService;
        this.eventPublisher = eventPublisher;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 执行批量操作；所有条目失败也返回结果（HTTP 200，由 Controller 决定业务码）。
     */
    public BatchResult execute(BatchRequest request, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        if (request.projectKey() == null || request.projectKey().isBlank()) {
            throw validation("projectKey 不能为空");
        }
        Project project = queryService.requireProject(request.projectKey().trim());
        queryService.requireMember(project);
        if (!permissionService.has(project.getKey(), ProjectPermission.EDIT_ANY)) {
            throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                    ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
        }
        queryService.requireActive(project);

        List<String> itemKeys = request.itemKeys();
        if (itemKeys == null || itemKeys.isEmpty()) {
            throw validation("itemKeys 不能为空");
        }
        if (itemKeys.size() > MAX_BATCH_SIZE) {
            throw new BadRequestException(ErrorCode.BATCH_LIMIT_EXCEEDED,
                    "批量操作单次最多 " + MAX_BATCH_SIZE + " 条");
        }
        BatchRequest.BatchChanges changes = request.changes();
        if (changes == null || changes.isEmpty()) {
            throw validation("changes 至少包含 stateId/assigneeId/priority 之一");
        }
        if (!changes.getUnknownFields().isEmpty()) {
            throw validation("changes 只允许 stateId/assigneeId/priority");
        }
        validateChanges(project, changes);

        WorkflowState newState = changes.isStateIdPresent()
                ? workflowStateMapper.findById(changes.getStateId(), project.getId()) : null;

        List<BatchResult.BatchSuccess> success = new ArrayList<>();
        List<BatchResult.BatchFailure> failed = new ArrayList<>();
        List<AppliedChange> applied = new ArrayList<>();
        long actorId = principal.userId();
        // batchId 在一次请求内固定，用于批量通知的 dedupe_key：同一次请求同一收件人只留一条。
        String batchId = UUID.randomUUID().toString();
        for (String itemKey : itemKeys) {
            try {
                AppliedChange change = transactionTemplate.execute(status ->
                        applyOne(project, itemKey, changes, newState, actorId));
                if (change == null) {
                    // 理论不可达：applyOne 对「无变化」也返回结果（version 不变）。
                    continue;
                }
                success.add(new BatchResult.BatchSuccess(itemKey, change.version()));
                applied.add(change);
            } catch (BusinessException ex) {
                failed.add(new BatchResult.BatchFailure(itemKey, ex.getErrorCode().code(),
                        ex.getMessage()));
            }
        }
        // 所有条目事务均已提交，此处发布事件不在任何事务内（见类注释「事务边界」）。
        publishBatchNotifications(project, actorId, batchId, applied);
        log.info("batch executed projectKey={} success={} failed={} actorId={}", project.getKey(),
                success.size(), failed.size(), actorId);
        return new BatchResult(success, failed);
    }

    // ------------------------------------------------------------------
    // 批量通知聚合（设计 §4.4.1）
    // ------------------------------------------------------------------

    /**
     * 按「收件人 + 变更类型」聚合后发布事件。
     *
     * <p>两种类型分别聚合、分别发布：同一批量里既改状态又改负责人时收件人可能
     * 不同（指派只发给新负责人，状态变更发给负责人 + 报告人），合并成一条会
     * 丢失语义（设计 §4.4.1「会产生 2 条通知」）。</p>
     *
     * <p>去重：同一收件人在同类型下被多次命中（如同一人被指派多个工作项、
     * 或既是负责人又是报告人）时只保留一次 itemKey，顺序按出现先后。</p>
     */
    private void publishBatchNotifications(Project project, long actorId, String batchId,
            List<AppliedChange> applied) {
        Map<Long, List<String>> assigned = new LinkedHashMap<>();
        Map<Long, List<String>> stateChanged = new LinkedHashMap<>();
        for (AppliedChange change : applied) {
            if (change.assigneeChanged() && change.assigneeId() != null) {
                addRecipient(assigned, change.assigneeId(), change.itemKey());
            }
            if (change.stateChanged()) {
                // 负责人 + 报告人；Actor 由监听端统一过滤（与单条事件语义一致）。
                addRecipient(stateChanged, change.assigneeId(), change.itemKey());
                addRecipient(stateChanged, change.reporterId(), change.itemKey());
            }
        }
        // priority 变更不在上述任何分支内：批量改优先级不产生通知（设计 §4.4.1 边界）。
        if (!assigned.isEmpty()) {
            eventPublisher.publishEvent(new BatchWorkItemEvent(BatchWorkItemEvent.Type.ASSIGNED,
                    batchId, project.getId(), project.getKey(), actorId, null,
                    assigned, OffsetDateTime.now()));
        }
        if (!stateChanged.isEmpty()) {
            eventPublisher.publishEvent(new BatchWorkItemEvent(
                    BatchWorkItemEvent.Type.STATE_CHANGED, batchId, project.getId(),
                    project.getKey(), actorId, null, stateChanged, OffsetDateTime.now()));
        }
    }

    private static void addRecipient(Map<Long, List<String>> target, Long userId, String itemKey) {
        if (userId == null) {
            return;
        }
        List<String> keys = target.computeIfAbsent(userId, id -> new ArrayList<>());
        if (!keys.contains(itemKey)) {
            keys.add(itemKey);
        }
    }

    // ------------------------------------------------------------------
    // 单条事务
    // ------------------------------------------------------------------

    /**
     * 在独立事务中应用一条变更。
     *
     * @return 本次实际发生的变更；三个字段都没变时返回结果但
     *         {@code assigneeChanged}/{@code stateChanged} 均为 false、版本号不变
     */
    private AppliedChange applyOne(Project project, String itemKey, BatchRequest.BatchChanges changes,
            WorkflowState preloadedState, long actorId) {
        WorkItem item = itemKey == null || itemKey.isBlank()
                ? null : workItemMapper.findByItemKey(itemKey);
        if (item == null || !Objects.equals(item.getProjectId(), project.getId())) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        if (item.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }

        long currentVersion = versionOf(item);
        Long stateId = changes.isStateIdPresent() ? changes.getStateId() : item.getStateId();
        String priority = changes.isPriorityPresent() ? changes.getPriority() : item.getPriority();
        Long assigneeId = changes.isAssigneeIdPresent()
                ? changes.getAssigneeId() : item.getAssigneeId();

        boolean stateChanged = !Objects.equals(item.getStateId(), stateId);
        boolean priorityChanged = !Objects.equals(item.getPriority(), priority);
        boolean assigneeChanged = !Objects.equals(item.getAssigneeId(), assigneeId);
        if (!stateChanged && !priorityChanged && !assigneeChanged) {
            // 值与当前一致：仍算成功（版本不变），但不产生事件与通知。
            return new AppliedChange(item.getItemKey(), currentVersion, false, false,
                    item.getAssigneeId(), item.getReporterId());
        }

        WorkflowState currentState = workflowStateMapper.findById(item.getStateId(),
                project.getId());
        boolean oldDone = currentState != null
                && StateCategory.DONE.value().equals(currentState.getCategory());
        WorkflowState targetState = stateChanged
                ? (preloadedState != null ? preloadedState
                        : workflowStateMapper.findById(stateId, project.getId()))
                : currentState;
        boolean newDone = targetState != null
                && StateCategory.DONE.value().equals(targetState.getCategory());
        if (stateChanged) {
            validateVerificationTransition(project, item, currentState, targetState);
        }

        WorkItemUpdate update = new WorkItemUpdate();
        update.setId(item.getId());
        update.setExpectedVersion(currentVersion);
        update.setStateChanged(stateChanged);
        update.setOldStateDone(oldDone);
        update.setNewStateDone(newDone);
        update.setTitle(item.getTitle());
        update.setDescription(item.getDescription());
        update.setStateId(stateId);
        update.setParentId(item.getParentId());
        update.setPriority(priority);
        update.setSeverity(item.getSeverity());
        update.setAffectedScope(item.getAffectedScope());
        update.setFixVersion(item.getFixVersion());
        update.setAssigneeId(assigneeId);
        update.setIterationId(item.getIterationId());
        update.setMilestoneId(item.getMilestoneId());
        update.setModule(item.getModule());
        update.setLabels(item.getLabels() == null ? new String[0] : item.getLabels());
        update.setEstimateHours(item.getEstimateHours());
        update.setStartDate(item.getStartDate());
        update.setDueDate(item.getDueDate());

        int affected = workItemMapper.updateWithVersion(update);
        if (affected == 0) {
            WorkItem latest = workItemMapper.findByIdIncludingDeleted(item.getId());
            if (latest == null) {
                throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                        ErrorCode.WORK_ITEM_NOT_FOUND.message());
            }
            if (latest.getDeletedAt() != null) {
                throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                        ErrorCode.WORK_ITEM_DELETED.message());
            }
            throw new ConflictException(ErrorCode.VERSION_CONFLICT,
                    "工作项已被他人修改，请刷新后重试");
        }

        if (stateChanged) {
            eventService.append(item.getId(), "state_id", text(item.getStateId()),
                    text(stateId), actorId);
        }
        if (assigneeChanged) {
            eventService.append(item.getId(), "assignee_id", text(item.getAssigneeId()),
                    text(assigneeId), actorId);
        }
        if (priorityChanged) {
            eventService.append(item.getId(), "priority", item.getPriority(), priority, actorId);
        }
        // 带上变更后的负责人 / 报告人：批量通知按收件人聚合时要用，
        // 在事务内顺手带出，避免循环结束后再逐项查库（设计 §4.4.1）。
        // 负责人用「变更后」的值：与单条路径一致——监听端在提交后重读工作项，
        // 看到的本来就是新负责人。
        return new AppliedChange(item.getItemKey(), currentVersion + 1,
                assigneeChanged, stateChanged, assigneeId, item.getReporterId());
    }

    /**
     * 单条变更的实际结果，供批量通知聚合。
     *
     * @param itemKey         工作项编号
     * @param version         变更后的新版本号
     * @param assigneeChanged 负责人是否实际变化
     * @param stateChanged    状态是否实际变化
     * @param assigneeId      变更后的负责人（可空：已清空）
     * @param reporterId      工作项报告人（状态变更通知的收件人之一）
     */
    private record AppliedChange(String itemKey, long version, boolean assigneeChanged,
            boolean stateChanged, Long assigneeId, Long reporterId) {
    }

    // ------------------------------------------------------------------
    // 校验
    // ------------------------------------------------------------------

    /**
     * 批量操作同样必须尊重 BUG 验收流程（STEADTRACK-20）：不能绕过待验证直接完成，
     * 也不能把待验证项批量拖走（验收结论只能由验收接口记录）。
     */
    private void validateVerificationTransition(Project project, WorkItem item,
            WorkflowState currentState, WorkflowState targetState) {
        WorkflowState verificationState = workflowStateMapper.findVerificationState(project.getId());
        if (verificationState == null) {
            return;
        }
        boolean targetVerification = targetState != null
                && Boolean.TRUE.equals(targetState.getVerification());
        if (targetVerification && !"BUG".equals(item.getType())) {
            throw new BadRequestException(ErrorCode.VERIFICATION_TYPE_MISMATCH,
                    "仅 BUG 可进入待验证状态");
        }
        if (!"BUG".equals(item.getType())) {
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

    private void validateChanges(Project project, BatchRequest.BatchChanges changes) {        if (changes.isStateIdPresent()) {
            if (changes.getStateId() == null) {
                throw validation("stateId 不能为空");
            }
            WorkflowState state = workflowStateMapper.findById(changes.getStateId(),
                    project.getId());
            if (state == null || !Boolean.TRUE.equals(state.getActive())) {
                throw validation("stateId 不存在或已停用");
            }
        }
        if (changes.isPriorityPresent()) {
            if (changes.getPriority() == null || !PRIORITIES.contains(changes.getPriority())) {
                throw validation("priority 只允许 P0/P1/P2/P3");
            }
        }
        if (changes.isAssigneeIdPresent() && changes.getAssigneeId() != null) {
            long assigneeId = changes.getAssigneeId();
            if (projectMemberMapper.find(project.getId(), assigneeId) == null) {
                throw validation("负责人必须是项目成员");
            }
            UserAuthSnapshot user = userQueryPort.findById(assigneeId);
            if (user == null || !user.active()) {
                throw validation("负责人账号不可用");
            }
        }
    }

    private static long versionOf(WorkItem item) {
        return item.getVersion() == null ? 0L : item.getVersion();
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static void requirePrincipal(SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
    }

    private static BadRequestException validation(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }
}