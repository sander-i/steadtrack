// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.event.WorkItemDomainEvent;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectStatus;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.StageEffortAssignmentRow;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemStage;
import com.steadtrack.workitem.domain.WorkItemStageAiAttempt;
import com.steadtrack.workitem.domain.WorkItemStageAssignment;
import com.steadtrack.workitem.dto.StageAssignRequest;
import com.steadtrack.workitem.dto.StageEffortAiWritebackCommand;
import com.steadtrack.workitem.dto.StageEffortAiWritebackResult;
import com.steadtrack.workitem.dto.StageEffortConflictPayload;
import com.steadtrack.workitem.dto.StageEffortRecordResponse;
import com.steadtrack.workitem.dto.StageEffortResponse;
import com.steadtrack.workitem.dto.StageEffortStageResponse;
import com.steadtrack.workitem.dto.StageEffortTopTotals;
import com.steadtrack.workitem.dto.StageEffortTotal;
import com.steadtrack.workitem.dto.StageHumanUpdateRequest;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.repository.WorkItemStageAiAttemptMapper;
import com.steadtrack.workitem.repository.WorkItemStageAssignmentMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 需求阶段任务分配与阶段工时（STEADTRACK-32）。
 *
 * <p>核心口径：</p>
 * <ul>
 *   <li>仅 REQUIREMENT；固定 7 阶段；人工 + AI 混合，AI 每阶段聚合为一条；</li>
 *   <li>开发统计工时 = 开发 + 自测；需求总工时 = 其余阶段 + 开发（含自测），
 *       自测不重复计入；</li>
 *   <li>所有改变有效阶段预估的操作先锁 {@code work_item} 行，再同事务重算并回写
 *       {@code work_item.estimate_hours}（无有效预估写 NULL，不写 0）；</li>
 *   <li>AI 生命周期通过 {@link #writebackAi(StageEffortAiWritebackCommand)} 回写，
 *       不依赖 STEADTRACK-31 的 {@code ai_job} 表或代码。</li>
 * </ul>
 */
@Service
public class StageEffortService {

    private static final Logger log = LoggerFactory.getLogger(StageEffortService.class);

    private static final String TYPE_REQUIREMENT = "REQUIREMENT";
    private static final String HUMAN = "HUMAN";
    private static final String AI = "AI";
    private static final String MANUAL = "MANUAL";
    private static final String AI_AUTO = "AI_AUTO";
    private static final String EVENT_STAGE_EFFORT = "stage_effort";
    private static final String EVENT_ROLLUP = "stage_effort_rollup";
    private static final long SYSTEM_ACTOR = 0L;
    private static final BigDecimal MAX_HOURS = new BigDecimal("9999.99");
    private static final BigDecimal BUFFER_MIN_FACTOR = new BigDecimal("5");
    private static final long MAX_ACTUAL_SECONDS = 35_999_964L;
    private static final int NOTE_MAX_LENGTH = 512;
    private static final int ATTEMPT_KEY_MAX_LENGTH = 128;
    private static final int EXECUTOR_NAME_MAX_LENGTH = 128;

    private final WorkItemMapper workItemMapper;
    private final WorkItemStageAssignmentMapper assignmentMapper;
    private final WorkItemStageAiAttemptMapper aiAttemptMapper;
    private final WorkItemQueryService queryService;
    private final WorkItemEventService eventService;
    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final UserQueryPort userQueryPort;
    private final PermissionService permissionService;
    private final ApplicationEventPublisher eventPublisher;

    public StageEffortService(WorkItemMapper workItemMapper,
            WorkItemStageAssignmentMapper assignmentMapper,
            WorkItemStageAiAttemptMapper aiAttemptMapper,
            WorkItemQueryService queryService,
            WorkItemEventService eventService,
            ProjectMapper projectMapper,
            ProjectMemberMapper projectMemberMapper,
            UserQueryPort userQueryPort,
            PermissionService permissionService,
            ApplicationEventPublisher eventPublisher) {
        this.workItemMapper = workItemMapper;
        this.assignmentMapper = assignmentMapper;
        this.aiAttemptMapper = aiAttemptMapper;
        this.queryService = queryService;
        this.eventService = eventService;
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.userQueryPort = userQueryPort;
        this.permissionService = permissionService;
        this.eventPublisher = eventPublisher;
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 查询需求阶段工时：固定 7 阶段顺序、人工/AI 记录、阶段小计与需求合计。
     *
     * <p>已软删需求只读保留（成员 + VIEW 可读）；归档项目只读可查；非 REQUIREMENT 8001。</p>
     */
    public StageEffortResponse get(String itemKey, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        Project project = context.project();
        WorkItem item = context.item();
        queryService.requireMember(project);
        queryService.requirePermission(project, ProjectPermission.VIEW);
        requireRequirement(item);

        List<StageEffortAssignmentRow> rows = assignmentMapper.findActiveByItemId(item.getId());
        Map<WorkItemStage, List<StageEffortAssignmentRow>> byStage =
                new EnumMap<>(WorkItemStage.class);
        for (StageEffortAssignmentRow row : rows) {
            WorkItemStage stage = WorkItemStage.fromCode(row.getStage());
            if (stage != null) {
                byStage.computeIfAbsent(stage, key -> new ArrayList<>()).add(row);
            }
        }

        boolean archived = isArchived(project);
        boolean deleted = item.getDeletedAt() != null;
        boolean manager = isManager(project, item, principal);

        List<StageEffortStageResponse> stages = new ArrayList<>();
        for (WorkItemStage stage : WorkItemStage.values()) {
            List<StageEffortAssignmentRow> stageRows =
                    byStage.getOrDefault(stage, List.of());
            List<StageEffortRecordResponse> records = stageRows.stream()
                    .map(row -> toRecordResponse(row, principal, manager, archived, deleted))
                    .toList();
            StageEffortTotal totals = summarize(stageRows);
            StageEffortTotal humanTotals = summarize(filterType(stageRows, HUMAN));
            StageEffortTotal aiTotals = summarize(filterType(stageRows, AI));
            StageEffortTotal effectiveTotals = stage == WorkItemStage.DEVELOPMENT
                    ? combine(summarize(byStage.getOrDefault(WorkItemStage.DEVELOPMENT, List.of())),
                            summarize(byStage.getOrDefault(WorkItemStage.SELF_TEST, List.of())))
                    : null;
            List<String> rollupIncludes = stage == WorkItemStage.DEVELOPMENT
                    ? List.of(WorkItemStage.SELF_TEST.name()) : null;
            String rolledInto = stage == WorkItemStage.SELF_TEST
                    ? WorkItemStage.DEVELOPMENT.name() : null;
            stages.add(new StageEffortStageResponse(
                    stage.name(), stage.label(), rollupIncludes, rolledInto, records,
                    totals, effectiveTotals, humanTotals, aiTotals));
        }

        StageEffortTotal allTotals = summarize(rows);
        StageEffortTotal humanTotals = summarize(filterType(rows, HUMAN));
        StageEffortTotal aiTotals = summarize(filterType(rows, AI));
        StageEffortTotal developmentEffective = combine(
                summarize(byStage.getOrDefault(WorkItemStage.DEVELOPMENT, List.of())),
                summarize(byStage.getOrDefault(WorkItemStage.SELF_TEST, List.of())));
        // 需求总预估/实际：所有 7 阶段各计一次（自测通过开发统计口径计入，未重复）。
        StageEffortTopTotals topTotals = new StageEffortTopTotals(
                allTotals.estimatedHours(),
                allTotals.actualHours(),
                allTotals.missingEstimateCount(),
                allTotals.missingActualCount(),
                developmentEffective,
                humanTotals,
                aiTotals);
        return new StageEffortResponse(item.getItemKey(), stages, topTotals);
    }

    // ------------------------------------------------------------------
    // 批量指派
    // ------------------------------------------------------------------

    /**
     * 批量指派阶段成员：整批原子校验（任一用户不存在/非项目有效成员 → 8007），
     * 去重并幂等跳过已在当前阶段有效指派的人工成员；初始工时为空。
     */
    @Transactional(rollbackFor = Exception.class)
    public List<StageEffortRecordResponse> assign(String itemKey, String stageCode,
            StageAssignRequest request, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        Project project = context.project();
        queryService.requireMember(project);
        requireRequirement(context.item());
        WorkItemStage stage = requireStage(stageCode);
        if (!isManager(project, context.item(), principal)) {
            throw forbidden();
        }
        requireNotDeleted(context.item());
        queryService.requireActive(project);

        WorkItem locked = lockItem(context.item().getId());
        requireNotDeleted(locked);
        if (!isManager(project, locked, principal)) {
            throw forbidden();
        }

        if (request.getUserIds() == null || request.getUserIds().isEmpty()) {
            throw validation("userIds 不能为空");
        }
        List<Long> userIds = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (String raw : request.getUserIds()) {
            long userId = parseUserId(raw);
            if (seen.add(userId)) {
                userIds.add(userId);
            }
        }

        // 整批原子校验：先校验全部用户，任一非法则整批 8007，不产生部分写入。
        Map<Long, UserAuthSnapshot> users = new LinkedHashMap<>();
        for (Long userId : userIds) {
            UserAuthSnapshot user = userQueryPort.findById(userId);
            if (user == null || !user.active()
                    || projectMemberMapper.find(project.getId(), userId) == null) {
                throw assigneeInvalid();
            }
            users.put(userId, user);
        }

        Set<Long> existingActive = new HashSet<>();
        for (StageEffortAssignmentRow row : assignmentMapper
                .findActiveByItemIdAndStage(locked.getId(), stage.name())) {
            if (HUMAN.equals(row.getAssigneeType()) && row.getUserId() != null) {
                existingActive.add(row.getUserId());
            }
        }

        long actorId = principal.userId();
        String actorName = resolveActorName(principal);
        for (Long userId : userIds) {
            if (existingActive.contains(userId)) {
                continue;
            }
            UserAuthSnapshot user = users.get(userId);
            String displayName = displayName(user);
            WorkItemStageAssignment assignment = new WorkItemStageAssignment();
            assignment.setItemId(locked.getId());
            assignment.setProjectId(locked.getProjectId());
            assignment.setStage(stage.name());
            assignment.setAssigneeType(HUMAN);
            assignment.setUserId(userId);
            assignment.setSource(MANUAL);
            assignment.setVersion(0L);
            assignment.setCreatedBy(actorId);
            assignment.setUpdatedBy(actorId);
            assignmentMapper.insert(assignment);

            long eventId = eventService.append(locked.getId(), EVENT_STAGE_EFFORT, null,
                    humanAssignText(stage, userId, displayName), actorId);
            eventPublisher.publishEvent(new WorkItemDomainEvent(
                    WorkItemDomainEvent.Type.ASSIGNED,
                    locked.getId(),
                    project.getId(),
                    locked.getItemKey(),
                    actorId,
                    actorName,
                    null,
                    userId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    eventId,
                    OffsetDateTime.now()));
            log.info("stage effort assigned itemKey={} stage={} userId={} actorId={}",
                    locked.getItemKey(), stage, userId, actorId);
        }

        boolean archived = isArchived(project);
        return assignmentMapper.findActiveByItemIdAndStage(locked.getId(), stage.name()).stream()
                .filter(row -> HUMAN.equals(row.getAssigneeType()))
                .map(row -> toRecordResponse(row, principal, true, archived, false))
                .toList();
    }

    // ------------------------------------------------------------------
    // 人工工时更新 / 移除
    // ------------------------------------------------------------------

    /**
     * 更新已存在的人工阶段工时（整体覆盖；预估两项必须成对）。
     *
     * <p>权限：项目管理角色（管理员 / MANAGE_PROJECT / 需求负责人）可改任意成员；
     * 被指派成员只能改自己的记录；不存在有效指派返回 8008（不自动创建）；
     * {@code If-Match} 版本不匹配返回 8006。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public StageEffortRecordResponse updateHuman(String itemKey, String stageCode, long userId,
            long expectedVersion, StageHumanUpdateRequest request, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        Project project = context.project();
        queryService.requireMember(project);
        requireRequirement(context.item());
        WorkItemStage stage = requireStage(stageCode);
        boolean selfTarget = principal.userId() == userId;
        if (!isManager(project, context.item(), principal) && !selfTarget) {
            throw forbidden();
        }
        requireNotDeleted(context.item());
        queryService.requireActive(project);

        WorkItem locked = lockItem(context.item().getId());
        requireNotDeleted(locked);
        boolean manager = isManager(project, locked, principal);
        if (!manager && !selfTarget) {
            throw forbidden();
        }

        StageEffortAssignmentRow existing =
                assignmentMapper.findActiveHuman(locked.getId(), stage.name(), userId);
        if (existing == null) {
            throw notAssigned();
        }
        long currentVersion = versionOf(existing);
        if (expectedVersion != currentVersion) {
            throw versionConflict(existing, expectedVersion, itemKey, stage, userId);
        }

        Hours hours = validateHumanHours(request);
        String note = normalizeNote(request.getNote());

        int updated = assignmentMapper.updateHuman(existing.getId(), currentVersion,
                hours.base(), hours.buffer(), hours.estimated(), hours.actual(), note,
                principal.userId());
        StageEffortAssignmentRow after =
                assignmentMapper.findActiveHuman(locked.getId(), stage.name(), userId);
        if (updated != 1) {
            if (after == null) {
                throw notAssigned();
            }
            throw versionConflict(after, expectedVersion, itemKey, stage, userId);
        }
        if (after == null) {
            throw notAssigned();
        }

        long actorId = principal.userId();
        eventService.append(locked.getId(), EVENT_STAGE_EFFORT,
                humanStateText(stage, existing), humanStateText(stage, after), actorId);

        boolean estimateChanged = !estimateEquals(existing.getBaseEstimatedHours(),
                after.getBaseEstimatedHours())
                || !estimateEquals(existing.getBufferHours(), after.getBufferHours())
                || !estimateEquals(existing.getEstimatedHours(), after.getEstimatedHours());
        if (estimateChanged) {
            recomputeAndWriteback(locked, actorId);
        }
        log.info("stage effort updated itemKey={} stage={} userId={} version={} actorId={}",
                itemKey, stage, userId, currentVersion + 1, actorId);
        return toRecordResponse(after, principal, manager, false, false);
    }

    /**
     * 移除人工阶段指派（软删除；仅管理角色可操作；目标不存在/已移除幂等 204）。
     *
     * <p>只影响目标成员记录；旧预估非空时同事务重算并回写需求预估。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void removeHuman(String itemKey, String stageCode, long userId,
            SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        Project project = context.project();
        queryService.requireMember(project);
        requireRequirement(context.item());
        WorkItemStage stage = requireStage(stageCode);
        if (!isManager(project, context.item(), principal)) {
            throw forbidden();
        }
        requireNotDeleted(context.item());
        queryService.requireActive(project);

        WorkItem locked = lockItem(context.item().getId());
        requireNotDeleted(locked);
        if (!isManager(project, locked, principal)) {
            throw forbidden();
        }

        StageEffortAssignmentRow existing =
                assignmentMapper.findActiveHuman(locked.getId(), stage.name(), userId);
        if (existing == null) {
            return;
        }
        int removed = assignmentMapper.softDeleteHuman(existing.getId(), principal.userId());
        if (removed != 1) {
            return;
        }
        long actorId = principal.userId();
        eventService.append(locked.getId(), EVENT_STAGE_EFFORT,
                humanStateText(stage, existing),
                humanRemovedText(stage, existing), actorId);
        if (existing.getEstimatedHours() != null) {
            recomputeAndWriteback(locked, actorId);
        }
        log.info("stage effort removed itemKey={} stage={} userId={} actorId={}",
                itemKey, stage, userId, actorId);
    }

    /**
     * AI 记录不可手工修改/移除（统一返回 8005）。
     *
     * <p>用于 PUT/DELETE {@code .../{stage}/ai} 入口：先按普通阶段接口做基础校验，
     * 再固定拒绝，避免前端误以为可写。</p>
     */
    public void rejectAiManualEdit(String itemKey, String stageCode, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        queryService.requireMember(context.project());
        requireRequirement(context.item());
        requireStage(stageCode);
        throw new ForbiddenException(ErrorCode.STAGE_EFFORT_AI_READONLY,
                ErrorCode.STAGE_EFFORT_AI_READONLY.message());
    }

    // ------------------------------------------------------------------
    // AI 生命周期回写（幂等接口，不依赖 STEADTRACK-31）
    // ------------------------------------------------------------------

    /**
     * AI 阶段工时回写入口（STEADTRACK-32 §4.3）。
     *
     * <p>由 AI 生命周期（STEADTRACK-31 接入时）在生成/更新/重试/完成时调用，也可在测试中
     * 直接调用。语义：</p>
     * <ul>
     *   <li>阶段：{@code effortStage} 显式指定优先（非法 8002）；否则按
     *       {@code aiTaskType} 默认映射（CODING→开发、TESTING→质量检验、
     *       ACCEPTANCE→产品验收）；RELEASE / 未映射类型直接忽略；</li>
     *   <li>同一 {@code (itemId, stage, aiJobId, attemptKey)} 幂等：重复回调不重复累计
     *       实际耗时、不重复写审计/回写；</li>
     *   <li>同一阶段多次 attempt 实际耗时（秒）求和后按 2 位小数 HALF_UP 换算小时；
     *       预估取 {@code estimateReportedAt} 最新的有效值；</li>
     *   <li>预估无效（单项、越界、缓冲不足等）时不写入预估（已有有效预估保留），仍可
     *       记录实际耗时并写审计；</li>
     *   <li>AI 聚合实际 &gt; 总预估时保留记录并写超预估审计；</li>
     *   <li>仅当 AI 聚合总预估变化时回写 {@code work_item.estimate_hours}。</li>
     * </ul>
     */
    @Transactional(rollbackFor = Exception.class)
    public StageEffortAiWritebackResult writebackAi(StageEffortAiWritebackCommand command) {
        if (command == null) {
            throw validation("command 不能为空");
        }
        Long jobId = command.aiJobId();
        if (jobId == null || jobId <= 0) {
            throw validation("aiJobId 必须大于 0");
        }
        WorkItem item = resolveAiItem(command);
        Project project = projectMapper.findByIdActive(item.getProjectId());
        if (project == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        requireNotDeleted(item);
        requireRequirement(item);
        queryService.requireActive(project);

        WorkItemStage stage = resolveAiStage(command);
        if (stage == null) {
            return new StageEffortAiWritebackResult(item.getItemKey(), null, jobId,
                    command.attemptKey(), false, false, false,
                    "SKIPPED: 阶段未映射或 RELEASE 不计入阶段工时");
        }
        String attemptKey = normalizeAttemptKey(command.attemptKey());
        Long actualSeconds = resolveActualSeconds(command.actualSeconds(), command.actualHours());
        EstimateInspection estimate = inspectEstimate(
                command.baseEstimatedHours(), command.bufferHours());
        String executor = normalizeExecutor(command.executorName());
        OffsetDateTime reportedAt =
                command.reportedAt() == null ? OffsetDateTime.now() : command.reportedAt();

        WorkItem locked = lockItem(item.getId());
        requireNotDeleted(locked);
        long itemId = locked.getId();

        List<WorkItemStageAiAttempt> attempts =
                new ArrayList<>(aiAttemptMapper.findByItemStage(itemId, stage.name()));
        StageEffortAssignmentRow oldAi = assignmentMapper.findActiveAi(itemId, stage.name());
        WorkItemStageAiAttempt existing = attempts.stream()
                .filter(a -> Objects.equals(a.getAiJobId(), jobId)
                        && attemptKey.equals(a.getAttemptKey()))
                .findFirst()
                .orElse(null);

        boolean invalidEstimate = estimate.status() == EstimateStatus.INVALID;

        WorkItemStageAiAttempt attempt = existing;
        boolean isNew = false;
        boolean attemptChanged = false;
        // 无效预估、仅有实际上报同样落 attempt 行（预估列为空），用于累计与重复回调幂等。
        if (attempt == null
                && (estimate.status() != EstimateStatus.ABSENT || actualSeconds != null)) {
            attempt = new WorkItemStageAiAttempt();
            attempt.setItemId(itemId);
            attempt.setStage(stage.name());
            attempt.setAiJobId(jobId);
            attempt.setAttemptKey(attemptKey);
            isNew = true;
        }
        if (attempt != null && actualSeconds != null) {
            if (isNew || !Objects.equals(attempt.getActualSeconds(), actualSeconds)) {
                attempt.setActualSeconds(actualSeconds);
                attempt.setActualReportedAt(reportedAt);
                attemptChanged = true;
            }
        }
        if (attempt != null && estimate.status() == EstimateStatus.VALID) {
            boolean sameEstimate = estimateEquals(attempt.getBaseEstimatedHours(), estimate.base())
                    && estimateEquals(attempt.getBufferHours(), estimate.buffer())
                    && estimateEquals(attempt.getEstimatedHours(), estimate.estimated());
            if (isNew || !sameEstimate) {
                attempt.setBaseEstimatedHours(estimate.base());
                attempt.setBufferHours(estimate.buffer());
                attempt.setEstimatedHours(estimate.estimated());
                attempt.setEstimateReportedAt(reportedAt);
                attemptChanged = true;
            }
        }
        if (isNew) {
            attemptChanged = true;
        }
        // 无效预估：首次/有变化/已有有效预估时写审计；完全重复的无效回调不重复审计。
        boolean hadValidEstimate = existing != null && existing.getEstimatedHours() != null;
        if (invalidEstimate && (isNew || attemptChanged || hadValidEstimate)) {
            eventService.append(itemId, EVENT_STAGE_EFFORT, null,
                    aiInvalidText(stage, jobId, attemptKey, executor, estimate, reportedAt),
                    SYSTEM_ACTOR);
        }
        if (isNew) {
            aiAttemptMapper.insert(attempt);
            attempts.add(attempt);
        } else if (attempt != null && attemptChanged) {
            aiAttemptMapper.updateAttempt(attempt.getId(),
                    attempt.getActualSeconds(), attempt.getActualReportedAt(),
                    attempt.getBaseEstimatedHours(), attempt.getBufferHours(),
                    attempt.getEstimatedHours(), attempt.getEstimateReportedAt());
        }

        AiAggregate aggregate = aggregateAttempts(attempts);
        BigDecimal newActual = aggregate.totalSeconds() == null
                ? null : secondsToHours(aggregate.totalSeconds());
        WorkItemStageAiAttempt latest = aggregate.latestEstimate();
        BigDecimal newBase = latest == null ? null : latest.getBaseEstimatedHours();
        BigDecimal newBuffer = latest == null ? null : latest.getBufferHours();
        BigDecimal newEstimated = latest == null ? null : latest.getEstimatedHours();

        BigDecimal oldBase = oldAi == null ? null : oldAi.getBaseEstimatedHours();
        BigDecimal oldBuffer = oldAi == null ? null : oldAi.getBufferHours();
        BigDecimal oldEstimated = oldAi == null ? null : oldAi.getEstimatedHours();
        BigDecimal oldActual = oldAi == null ? null : oldAi.getActualHours();
        String newExecutor = executor != null
                ? executor : (oldAi == null ? null : oldAi.getExecutorName());

        boolean hasValue = newEstimated != null || newActual != null;
        boolean rowChanged = false;
        if (oldAi == null) {
            if (hasValue) {
                WorkItemStageAssignment aiRow = new WorkItemStageAssignment();
                aiRow.setItemId(itemId);
                aiRow.setProjectId(locked.getProjectId());
                aiRow.setStage(stage.name());
                aiRow.setAssigneeType(AI);
                aiRow.setUserId(null);
                aiRow.setExecutorName(newExecutor);
                aiRow.setBaseEstimatedHours(newBase);
                aiRow.setBufferHours(newBuffer);
                aiRow.setEstimatedHours(newEstimated);
                aiRow.setActualHours(newActual);
                aiRow.setSource(AI_AUTO);
                aiRow.setAiJobId(jobId);
                aiRow.setVersion(0L);
                assignmentMapper.insert(aiRow);
                rowChanged = true;
            }
        } else {
            boolean changed = !estimateEquals(oldBase, newBase)
                    || !estimateEquals(oldBuffer, newBuffer)
                    || !estimateEquals(oldEstimated, newEstimated)
                    || !estimateEquals(oldActual, newActual)
                    || !Objects.equals(oldAi.getAiJobId(), jobId)
                    || !Objects.equals(oldAi.getExecutorName(), newExecutor)
                    || oldAi.getUserId() != null
                    || oldAi.getRemovedAt() != null;
            if (changed) {
                assignmentMapper.updateAi(oldAi.getId(), newExecutor,
                        newBase, newBuffer, newEstimated, newActual, jobId);
                rowChanged = true;
            }
        }

        boolean estimateChanged = !estimateEquals(oldEstimated, newEstimated);
        boolean overEstimate = newEstimated != null && newActual != null
                && newActual.compareTo(newEstimated) > 0;
        if (rowChanged) {
            eventService.append(itemId, EVENT_STAGE_EFFORT,
                    oldAi == null ? null : aiStateText(stage, oldAi),
                    aiStateText(stage, jobId, attemptKey, newExecutor,
                            newBase, newBuffer, newEstimated, newActual, reportedAt),
                    SYSTEM_ACTOR);
            if (overEstimate) {
                eventService.append(itemId, EVENT_STAGE_EFFORT, null,
                        aiOverText(stage, jobId, attemptKey, newExecutor,
                                newEstimated, newActual, reportedAt),
                        SYSTEM_ACTOR);
            }
            if (estimateChanged) {
                recomputeAndWriteback(locked, SYSTEM_ACTOR);
            }
        }

        boolean applied = attemptChanged || rowChanged;
        String message = invalidEstimate ? (applied ? "INVALID_ESTIMATE" : "UNCHANGED")
                : (applied ? "APPLIED" : "UNCHANGED");
        log.info("stage effort AI writeback itemKey={} stage={} aiJobId={} attemptKey={} "
                        + "applied={} invalidEstimate={} overEstimate={}",
                locked.getItemKey(), stage, jobId, attemptKey, applied,
                invalidEstimate, overEstimate);
        return new StageEffortAiWritebackResult(locked.getItemKey(), stage.name(), jobId,
                attemptKey, applied, invalidEstimate, overEstimate, message);
    }

    // ------------------------------------------------------------------
    // 回写与聚合
    // ------------------------------------------------------------------

    /**
     * 重算需求总预估并回写 {@code work_item.estimate_hours}（调用方已持有 work_item 行锁）。
     *
     * <p>无有效预估写 NULL（不写 0）；值未变化时不更新、不写事件；有变化时递增
     * {@code work_item.version} 并写 {@code stage_effort_rollup} 系统事件。</p>
     */
    private void recomputeAndWriteback(WorkItem lockedItem, long actorId) {
        List<StageEffortAssignmentRow> rows =
                assignmentMapper.findActiveByItemId(lockedItem.getId());
        BigDecimal total = computeRequirementTotal(rows);
        if (total != null && total.compareTo(MAX_HOURS) > 0) {
            throw hoursInvalid("需求阶段工时合计超过 9999.99，无法回写预估工时");
        }
        BigDecimal oldTotal = lockedItem.getEstimateHours();
        if (estimateEquals(oldTotal, total)) {
            return;
        }
        int updated = workItemMapper.updateEstimateHours(lockedItem.getId(), total);
        if (updated != 1) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        eventService.append(lockedItem.getId(), EVENT_ROLLUP,
                plainOrNull(oldTotal), plainOrNull(total), actorId);
        lockedItem.setEstimateHours(total);
        lockedItem.setVersion(versionOfItem(lockedItem) + 1);
    }

    /**
     * 需求总预估：所有 7 个阶段的有效记录各计一次。
     *
     * <p>开发统计工时 = 开发 + 自测；需求总预估 = 评审 + 系分 + 开发统计 + 联调 +
     * 质量检验 + 产品验收，等价于全部阶段记录之和（自测经开发统计计入一次，不重复）。
     * 无任何有效预估返回 {@code null}，不伪造 0。</p>
     */
    static BigDecimal computeRequirementTotal(List<StageEffortAssignmentRow> rows) {
        BigDecimal total = null;
        for (StageEffortAssignmentRow row : rows) {
            if (row.getEstimatedHours() != null) {
                total = total == null ? row.getEstimatedHours()
                        : total.add(row.getEstimatedHours());
            }
        }
        return total;
    }

    private AiAggregate aggregateAttempts(List<WorkItemStageAiAttempt> attempts) {
        Long totalSeconds = null;
        WorkItemStageAiAttempt latest = null;
        for (WorkItemStageAiAttempt attempt : attempts) {
            if (attempt.getActualSeconds() != null) {
                try {
                    totalSeconds = totalSeconds == null ? attempt.getActualSeconds()
                            : Math.addExact(totalSeconds, attempt.getActualSeconds());
                } catch (ArithmeticException ex) {
                    throw hoursInvalid("AI 实际耗时合计溢出");
                }
                if (totalSeconds > MAX_ACTUAL_SECONDS) {
                    throw hoursInvalid("AI 阶段实际工时合计不能超过 9999.99");
                }
            }
            if (attempt.getEstimatedHours() != null
                    && (latest == null || compareReportTime(attempt, latest) > 0)) {
                latest = attempt;
            }
        }
        return new AiAggregate(totalSeconds, latest);
    }

    private static int compareReportTime(WorkItemStageAiAttempt left,
            WorkItemStageAiAttempt right) {
        OffsetDateTime lt = left.getEstimateReportedAt();
        OffsetDateTime rt = right.getEstimateReportedAt();
        if (lt != null && rt != null) {
            int cmp = lt.compareTo(rt);
            if (cmp != 0) {
                return cmp;
            }
        } else if (lt != null) {
            return 1;
        } else if (rt != null) {
            return -1;
        }
        long leftId = left.getId() == null ? Long.MIN_VALUE : left.getId();
        long rightId = right.getId() == null ? Long.MIN_VALUE : right.getId();
        return Long.compare(leftId, rightId);
    }

    static BigDecimal secondsToHours(long seconds) {
        return BigDecimal.valueOf(seconds)
                .divide(BigDecimal.valueOf(3600), 2, RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------
    // AI 命令解析与校验
    // ------------------------------------------------------------------

    private WorkItem resolveAiItem(StageEffortAiWritebackCommand command) {
        WorkItem item = null;
        if (command.itemId() != null) {
            item = workItemMapper.findByIdIncludingDeleted(command.itemId());
        }
        if (item == null && command.itemKey() != null && !command.itemKey().isBlank()) {
            item = workItemMapper.findByItemKey(command.itemKey().trim());
        }
        if (item == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        return item;
    }

    /**
     * 解析 AI 任务对应的阶段：显式 effortStage 优先（非法 8002）；否则默认映射：
     * CODING→DEVELOPMENT、TESTING→QUALITY_CHECK、ACCEPTANCE→PRODUCT_ACCEPTANCE；
     * RELEASE 或未映射返回 {@code null}（忽略）。
     */
    private static WorkItemStage resolveAiStage(StageEffortAiWritebackCommand command) {
        String effortStage = command.effortStage();
        if (effortStage != null && !effortStage.isBlank()) {
            WorkItemStage stage = WorkItemStage.fromCode(effortStage.trim());
            if (stage == null) {
                throw stageInvalid();
            }
            return stage;
        }
        String taskType = command.aiTaskType() == null
                ? "" : command.aiTaskType().trim().toUpperCase(Locale.ROOT);
        return switch (taskType) {
            case "CODING" -> WorkItemStage.DEVELOPMENT;
            case "TESTING" -> WorkItemStage.QUALITY_CHECK;
            case "ACCEPTANCE" -> WorkItemStage.PRODUCT_ACCEPTANCE;
            case "RELEASE" -> null;
            default -> WorkItemStage.fromCode(taskType);
        };
    }

    private static String normalizeAttemptKey(String attemptKey) {
        if (attemptKey == null || attemptKey.isBlank()) {
            return "default";
        }
        String trimmed = attemptKey.trim();
        if (trimmed.length() > ATTEMPT_KEY_MAX_LENGTH) {
            throw validation("attemptKey 长度不能超过 128");
        }
        return trimmed;
    }

    private static String normalizeExecutor(String executorName) {
        if (executorName == null || executorName.isBlank()) {
            return null;
        }
        String trimmed = executorName.trim();
        return trimmed.length() > EXECUTOR_NAME_MAX_LENGTH
                ? trimmed.substring(0, EXECUTOR_NAME_MAX_LENGTH) : trimmed;
    }

    private static Long resolveActualSeconds(Long actualSeconds, BigDecimal actualHours) {
        if (actualSeconds != null) {
            if (actualSeconds < 0 || actualSeconds > MAX_ACTUAL_SECONDS) {
                throw hoursInvalid("actualSeconds 必须在 0 到 35999964 之间");
            }
            return actualSeconds;
        }
        if (actualHours != null) {
            validateActualHours(actualHours);
            return actualHours.multiply(BigDecimal.valueOf(3600)).longValueExact();
        }
        return null;
    }

    private static void validateActualHours(BigDecimal actualHours) {
        if (!hasAtMostTwoDecimals(actualHours)) {
            throw hoursInvalid("实际工时最多 2 位小数");
        }
        if (actualHours.signum() < 0 || actualHours.compareTo(MAX_HOURS) > 0) {
            throw hoursInvalid("实际工时必须在 0 到 9999.99 之间");
        }
    }

    private static EstimateInspection inspectEstimate(BigDecimal base, BigDecimal buffer) {
        if (base == null && buffer == null) {
            return new EstimateInspection(EstimateStatus.ABSENT, null, null, null, null);
        }
        String reason = estimateInvalidReason(base, buffer);
        if (reason != null) {
            return new EstimateInspection(EstimateStatus.INVALID, base, buffer, null, reason);
        }
        return new EstimateInspection(EstimateStatus.VALID, base, buffer,
                base.add(buffer), null);
    }

    /**
     * 校验预估对：两项必须同时提供；各自 &gt; 0 且 ≤ 9999.99、最多 2 位小数；
     * {@code buffer >= base * 20%}（即 {@code buffer * 5 >= base}）；合计 ≤ 9999.99。
     *
     * @return 非法原因；合法返回 {@code null}
     */
    static String estimateInvalidReason(BigDecimal base, BigDecimal buffer) {
        if (base == null || buffer == null) {
            return "基础预估与缓冲工时必须同时填写";
        }
        if (!hasAtMostTwoDecimals(base) || !hasAtMostTwoDecimals(buffer)) {
            return "预估工时最多 2 位小数";
        }
        if (base.signum() <= 0 || buffer.signum() <= 0) {
            return "基础预估与缓冲工时必须大于 0";
        }
        if (base.compareTo(MAX_HOURS) > 0 || buffer.compareTo(MAX_HOURS) > 0) {
            return "单值不能超过 9999.99";
        }
        if (buffer.multiply(BUFFER_MIN_FACTOR).compareTo(base) < 0) {
            return "缓冲工时不得低于基础预估的 20%";
        }
        BigDecimal total = base.add(buffer);
        if (total.compareTo(MAX_HOURS) > 0) {
            return "总预估不能超过 9999.99";
        }
        return null;
    }

    static boolean hasAtMostTwoDecimals(BigDecimal value) {
        return value != null && value.stripTrailingZeros().scale() <= 2;
    }

    // ------------------------------------------------------------------
    // 人工请求校验与通用校验
    // ------------------------------------------------------------------

    private static Hours validateHumanHours(StageHumanUpdateRequest request) {
        BigDecimal base = request.getBaseEstimatedHours();
        BigDecimal buffer = request.getBufferHours();
        BigDecimal actual = request.getActualHours();
        BigDecimal estimated = null;
        if (base != null || buffer != null) {
            String reason = estimateInvalidReason(base, buffer);
            if (reason != null) {
                throw hoursInvalid(reason);
            }
            estimated = base.add(buffer);
        }
        if (actual != null) {
            validateActualHours(actual);
        }
        return new Hours(base, buffer, estimated, actual);
    }

    private static String normalizeNote(String note) {
        if (note == null) {
            return null;
        }
        String trimmed = note.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > NOTE_MAX_LENGTH) {
            throw validation("备注长度不能超过 512");
        }
        return trimmed;
    }

    private static long parseUserId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw assigneeInvalid();
        }
        try {
            long userId = Long.parseLong(raw.trim());
            if (userId <= 0) {
                throw assigneeInvalid();
            }
            return userId;
        } catch (NumberFormatException ex) {
            throw assigneeInvalid();
        }
    }

    private static void requirePrincipal(SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.message());
        }
    }

    private static void requireRequirement(WorkItem item) {
        if (item == null || !TYPE_REQUIREMENT.equals(item.getType())) {
            throw new BadRequestException(ErrorCode.STAGE_EFFORT_TYPE_UNSUPPORTED,
                    ErrorCode.STAGE_EFFORT_TYPE_UNSUPPORTED.message());
        }
    }

    private static void requireNotDeleted(WorkItem item) {
        if (item == null || item.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
    }

    private static WorkItemStage requireStage(String stageCode) {
        WorkItemStage stage = stageCode == null ? null : WorkItemStage.fromCode(stageCode);
        if (stage == null) {
            throw stageInvalid();
        }
        return stage;
    }

    private WorkItem lockItem(long itemId) {
        WorkItem locked = workItemMapper.lockById(itemId);
        if (locked == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        return locked;
    }

    private static boolean isArchived(Project project) {
        return project.isArchived()
                || ProjectStatus.ARCHIVED.name().equals(project.getStatus());
    }

    private boolean isManager(Project project, WorkItem item, SteadTrackPrincipal principal) {
        if (principal.systemAdmin()) {
            return true;
        }
        if (permissionService.has(project.getKey(), ProjectPermission.MANAGE_PROJECT)) {
            return true;
        }
        return Objects.equals(item.getAssigneeId(), principal.userId());
    }

    private String resolveActorName(SteadTrackPrincipal principal) {
        UserAuthSnapshot actor = userQueryPort.findById(principal.userId());
        if (actor != null) {
            String name = displayName(actor);
            if (name != null && !name.isBlank()) {
                return name;
            }
        }
        return principal.username();
    }

    private static String displayName(UserAuthSnapshot user) {
        if (user == null) {
            return null;
        }
        if (user.displayName() != null && !user.displayName().isBlank()) {
            return user.displayName();
        }
        return user.username();
    }

    // ------------------------------------------------------------------
    // 响应组装与汇总
    // ------------------------------------------------------------------

    private static StageEffortRecordResponse toRecordResponse(StageEffortAssignmentRow row,
            SteadTrackPrincipal principal, boolean manager, boolean archived, boolean deleted) {
        boolean human = HUMAN.equals(row.getAssigneeType());
        boolean editable = human && !archived && !deleted
                && (manager || Objects.equals(row.getUserId(), principal.userId()));
        return new StageEffortRecordResponse(
                row.getId() == null ? 0L : row.getId(),
                row.getAssigneeType(),
                row.getUserId(),
                row.getUserName(),
                row.getExecutorName(),
                row.getBaseEstimatedHours(),
                row.getBufferHours(),
                row.getEstimatedHours(),
                row.getActualHours(),
                row.getSource(),
                row.getAiJobId(),
                row.getNote(),
                editable,
                versionOf(row),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }

    private static StageEffortTotal summarize(List<StageEffortAssignmentRow> rows) {
        BigDecimal estimated = null;
        BigDecimal actual = null;
        int missingEstimate = 0;
        int missingActual = 0;
        for (StageEffortAssignmentRow row : rows) {
            if (row.getEstimatedHours() == null) {
                missingEstimate++;
            } else {
                estimated = estimated == null ? row.getEstimatedHours()
                        : estimated.add(row.getEstimatedHours());
            }
            if (row.getActualHours() == null) {
                missingActual++;
            } else {
                actual = actual == null ? row.getActualHours()
                        : actual.add(row.getActualHours());
            }
        }
        return new StageEffortTotal(estimated, actual, missingEstimate, missingActual);
    }

    private static List<StageEffortAssignmentRow> filterType(
            List<StageEffortAssignmentRow> rows, String type) {
        return rows.stream().filter(row -> type.equals(row.getAssigneeType())).toList();
    }

    private static StageEffortTotal combine(StageEffortTotal left, StageEffortTotal right) {
        return new StageEffortTotal(
                addNullable(left.estimatedHours(), right.estimatedHours()),
                addNullable(left.actualHours(), right.actualHours()),
                left.missingEstimateCount() + right.missingEstimateCount(),
                left.missingActualCount() + right.missingActualCount());
    }

    private static BigDecimal addNullable(BigDecimal left, BigDecimal right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.add(right);
    }

    private static boolean estimateEquals(BigDecimal left, BigDecimal right) {
        if (left == null || right == null) {
            return left == right;
        }
        return left.compareTo(right) == 0;
    }

    private static long versionOf(StageEffortAssignmentRow row) {
        return row.getVersion() == null ? 0L : row.getVersion();
    }

    private static long versionOfItem(WorkItem item) {
        return item.getVersion() == null ? 0L : item.getVersion();
    }

    private static ConflictException versionConflict(StageEffortAssignmentRow current,
            long yourVersion, String itemKey, WorkItemStage stage, long userId) {
        StageEffortConflictPayload payload = new StageEffortConflictPayload(
                itemKey, stage.name(), userId, yourVersion, versionOf(current),
                current.getUpdatedAt());
        return new ConflictException(ErrorCode.STAGE_EFFORT_VERSION_CONFLICT,
                ErrorCode.STAGE_EFFORT_VERSION_CONFLICT.message(), payload);
    }

    // ------------------------------------------------------------------
    // 业务异常工厂
    // ------------------------------------------------------------------

    private static BadRequestException validation(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }

    private static BadRequestException hoursInvalid(String message) {
        return new BadRequestException(ErrorCode.STAGE_EFFORT_HOURS_INVALID, message);
    }

    private static BadRequestException stageInvalid() {
        return new BadRequestException(ErrorCode.STAGE_EFFORT_STAGE_INVALID,
                ErrorCode.STAGE_EFFORT_STAGE_INVALID.message());
    }

    private static BadRequestException assigneeInvalid() {
        return new BadRequestException(ErrorCode.STAGE_EFFORT_ASSIGNEE_INVALID,
                ErrorCode.STAGE_EFFORT_ASSIGNEE_INVALID.message());
    }

    private static ForbiddenException forbidden() {
        return new ForbiddenException(ErrorCode.STAGE_EFFORT_FORBIDDEN,
                ErrorCode.STAGE_EFFORT_FORBIDDEN.message());
    }

    private static ConflictException notAssigned() {
        return new ConflictException(ErrorCode.STAGE_EFFORT_NOT_ASSIGNED,
                ErrorCode.STAGE_EFFORT_NOT_ASSIGNED.message());
    }

    // ------------------------------------------------------------------
    // 事件文本（审计可读；AI 事件含 jobId/执行器/耗时/回报时间）
    // ------------------------------------------------------------------

    private static String humanAssignText(WorkItemStage stage, long userId, String name) {
        return "阶段=" + stage.label() + "(" + stage.name() + ");执行人="
                + (name == null ? "用户#" + userId : name) + "(userId=" + userId
                + ");操作=指派;工时=未填写";
    }

    private static String humanStateText(WorkItemStage stage, StageEffortAssignmentRow row) {
        return "阶段=" + stage.label() + "(" + stage.name() + ");执行人=" + userLabel(row)
                + ";基础预估=" + numText(row.getBaseEstimatedHours())
                + ";缓冲=" + numText(row.getBufferHours())
                + ";总预估=" + numText(row.getEstimatedHours())
                + ";实际=" + numText(row.getActualHours())
                + ";备注=" + (row.getNote() == null ? "" : row.getNote());
    }

    private static String humanRemovedText(WorkItemStage stage, StageEffortAssignmentRow row) {
        return "阶段=" + stage.label() + "(" + stage.name() + ");执行人=" + userLabel(row)
                + ";操作=移除";
    }

    private static String userLabel(StageEffortAssignmentRow row) {
        String name = row.getUserName();
        if (name == null || name.isBlank()) {
            name = "用户#" + row.getUserId();
        }
        return name + "(userId=" + row.getUserId() + ")";
    }

    private static String aiStateText(WorkItemStage stage, StageEffortAssignmentRow row) {
        return "来源=" + row.getSource() + ";阶段=" + stage.label() + "(" + stage.name()
                + ");aiJobId=" + row.getAiJobId()
                + ";执行器=" + (row.getExecutorName() == null ? "" : row.getExecutorName())
                + ";基础预估=" + numText(row.getBaseEstimatedHours())
                + ";缓冲=" + numText(row.getBufferHours())
                + ";总预估=" + numText(row.getEstimatedHours())
                + ";实际=" + numText(row.getActualHours())
                + ";更新时间=" + (row.getUpdatedAt() == null ? "" : row.getUpdatedAt());
    }

    private static String aiStateText(WorkItemStage stage, long jobId, String attemptKey,
            String executorName, BigDecimal base, BigDecimal buffer, BigDecimal estimated,
            BigDecimal actual, OffsetDateTime reportedAt) {
        return "来源=" + AI_AUTO + ";阶段=" + stage.label() + "(" + stage.name()
                + ");aiJobId=" + jobId + ";attempt=" + attemptKey
                + ";执行器=" + (executorName == null ? "" : executorName)
                + ";基础预估=" + numText(base)
                + ";缓冲=" + numText(buffer)
                + ";总预估=" + numText(estimated)
                + ";实际=" + numText(actual)
                + ";回报时间=" + reportedAt;
    }

    private static String aiInvalidText(WorkItemStage stage, long jobId, String attemptKey,
            String executorName, EstimateInspection estimate, OffsetDateTime reportedAt) {
        return "来源=" + AI_AUTO + ";阶段=" + stage.label() + "(" + stage.name()
                + ");aiJobId=" + jobId + ";attempt=" + attemptKey
                + ";执行器=" + (executorName == null ? "" : executorName)
                + ";事件=预估无效;原因=" + estimate.reason()
                + ";上报基础预估=" + numText(estimate.base())
                + ";上报缓冲=" + numText(estimate.buffer())
                + ";回报时间=" + reportedAt;
    }

    private static String aiOverText(WorkItemStage stage, long jobId, String attemptKey,
            String executorName, BigDecimal estimated, BigDecimal actual,
            OffsetDateTime reportedAt) {
        return "来源=" + AI_AUTO + ";阶段=" + stage.label() + "(" + stage.name()
                + ");aiJobId=" + jobId + ";attempt=" + attemptKey
                + ";执行器=" + (executorName == null ? "" : executorName)
                + ";事件=超出预估;总预估=" + numText(estimated)
                + ";实际=" + numText(actual)
                + ";超出=" + numText(actual.subtract(estimated))
                + ";回报时间=" + reportedAt;
    }

    private static String numText(BigDecimal value) {
        return value == null ? "—" : value.stripTrailingZeros().toPlainString();
    }

    private static String plainOrNull(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    // ------------------------------------------------------------------
    // 内部值对象
    // ------------------------------------------------------------------

    private enum EstimateStatus {
        ABSENT,
        VALID,
        INVALID
    }

    private record EstimateInspection(EstimateStatus status, BigDecimal base,
            BigDecimal buffer, BigDecimal estimated, String reason) {
    }

    private record AiAggregate(Long totalSeconds, WorkItemStageAiAttempt latestEstimate) {
    }

    private record Hours(BigDecimal base, BigDecimal buffer, BigDecimal estimated,
            BigDecimal actual) {
    }
}
