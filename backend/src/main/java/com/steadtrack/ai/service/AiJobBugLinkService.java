// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobRequest;
import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobResponse;
import com.steadtrack.ai.dto.AiDtos.LinkBugToJobsRequest;
import com.steadtrack.ai.dto.AiDtos.LinkedAiJobsResponse;
import com.steadtrack.ai.dto.AiDtos.LinkedBugSummary;
import com.steadtrack.ai.dto.AiDtos.SimilarErrorJobItem;
import com.steadtrack.ai.dto.AiDtos.SimilarErrorsResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.BugSubmissionRow;
import com.steadtrack.ai.repository.AiRepository.PoolJobRow;
import com.steadtrack.ai.service.AiErrorFingerprint.TaskTableRow;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.dto.WorkItemCreateRequest;
import com.steadtrack.workitem.dto.WorkItemResponse;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemCommandService;
import com.steadtrack.workitem.service.WorkItemQueryService;
import com.steadtrack.workitem.service.WorkItemQueryService.ItemContext;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 异常任务相似聚类、一键提交 BUG 修复单与双向关联服务（STEADTRACK-73）。
 *
 * <p>首期仅在同一项目内聚类与建单归并，严格校验操作者权限及每一条待关联任务的同项目归属，
 * 并在事务内通过 {@code Idempotency-Key} 防止重复建单。</p>
 */
@Service
public class AiJobBugLinkService {

    private static final Logger log = LoggerFactory.getLogger(AiJobBugLinkService.class);
    private static final int DEFAULT_SIMILAR_LIMIT = 50;
    private static final int MAX_SIMILAR_LIMIT = 100;
    private static final int CANDIDATE_SCAN_LIMIT = 500;
    private static final int MAX_LINK_JOB_IDS = 100;
    private static final int MAX_IDEMPOTENCY_KEY = 128;
    private static final int MAX_TITLE_LENGTH = 200;
    private static final int MAX_DESCRIPTION_LENGTH = 30000;
    private static final String DEFAULT_SEVERITY = "major";
    private static final String DEFAULT_PRIORITY = "P1";
    private static final Set<String> VALID_SEVERITIES =
            Set.of("blocker", "critical", "major", "minor");
    private static final Set<String> VALID_PRIORITIES = Set.of("P0", "P1", "P2", "P3");

    private final AiRepository repository;
    private final AiConfigService configService;
    private final AiJobViewService jobViewService;
    private final AiAuditService auditService;
    private final AiErrorFingerprint errorFingerprint;
    private final AiSanitizer sanitizer;
    private final AiWorkflowOrchestrator orchestrator;
    private final WorkItemCommandService workItemCommandService;
    private final WorkItemQueryService workItemQueryService;
    private final ProjectMapper projectMapper;
    private final WorkItemMapper workItemMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final PermissionService permissionService;

    public AiJobBugLinkService(AiRepository repository, AiConfigService configService,
            AiJobViewService jobViewService, AiAuditService auditService,
            AiErrorFingerprint errorFingerprint, AiSanitizer sanitizer,
            AiWorkflowOrchestrator orchestrator, WorkItemCommandService workItemCommandService,
            WorkItemQueryService workItemQueryService, ProjectMapper projectMapper,
            WorkItemMapper workItemMapper, WorkflowStateMapper workflowStateMapper,
            PermissionService permissionService) {
        this.repository = repository;
        this.configService = configService;
        this.jobViewService = jobViewService;
        this.auditService = auditService;
        this.errorFingerprint = errorFingerprint;
        this.sanitizer = sanitizer;
        this.orchestrator = orchestrator;
        this.workItemCommandService = workItemCommandService;
        this.workItemQueryService = workItemQueryService;
        this.projectMapper = projectMapper;
        this.workItemMapper = workItemMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.permissionService = permissionService;
    }

    /**
     * 查询当前异常单的归一化指纹、预填建议与同项目相似异常单列表。
     */
    @Transactional(readOnly = true)
    public SimilarErrorsResponse findSimilarErrors(long jobId, Integer limit,
            SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        Job sourceJob = requireJob(jobId);
        JobContext sourceContext = loadContext(sourceJob);
        Project project = sourceContext.project();
        WorkItem sourceItem = sourceContext.item();
        requireView(project);
        requireAbnormalStatus(sourceJob);

        int safeLimit = normalizeLimit(limit);
        String sourceRawError = errorFingerprint.extractRawErrorText(sourceJob);
        String fp = errorFingerprint.fingerprint(sourceJob);

        List<PoolJobRow> candidates = repository.findSimilarErrorCandidates(
                sourceJob.projectId(), sourceJob.stage(), sourceJob.errorCode(),
                CANDIDATE_SCAN_LIMIT);

        List<PoolJobRow> matched = new ArrayList<>();
        PoolJobRow sourceRow = new PoolJobRow(
                sourceJob,
                project.getKey(),
                project.getName(),
                sourceItem.getItemKey(),
                sourceItem.getType(),
                sourceItem.getTitle());
        matched.add(sourceRow);
        for (PoolJobRow candidate : candidates) {
            if (candidate.job().id() == sourceJob.id()) {
                continue;
            }
            if (matched.size() >= safeLimit) {
                break;
            }
            if (fp.equals(errorFingerprint.fingerprint(candidate.job()))) {
                matched.add(candidate);
            }
        }

        List<Long> matchedIds = matched.stream().map(row -> row.job().id()).toList();
        Map<Long, List<LinkedBugSummary>> bugsByJob = jobViewService.loadLinkedBugs(matchedIds);

        List<SimilarErrorJobItem> similarItems = new ArrayList<>(matched.size());
        List<TaskTableRow> defaultSelectedRows = new ArrayList<>();
        List<LinkedBugSummary> sourceOpenBugs = List.of();

        for (PoolJobRow row : matched) {
            Job candidateJob = row.job();
            boolean current = candidateJob.id() == sourceJob.id();
            List<LinkedBugSummary> linkedBugs = bugsByJob.getOrDefault(
                    candidateJob.id(), List.of());
            List<LinkedBugSummary> openBugs = linkedBugs.stream()
                    .filter(bug -> !bug.closed())
                    .toList();
            boolean hasOpenBug = !openBugs.isEmpty();
            if (current) {
                sourceOpenBugs = openBugs;
            }
            boolean defaultSelected = current || !hasOpenBug;
            OffsetDateTime occurredAt = occurredAtOf(candidateJob);
            String stageName = candidateJob.stage() == null ? null : candidateJob.stage().name();
            String stageLabel = candidateJob.stage() == null ? "未知阶段" : candidateJob.stage().label();
            similarItems.add(new SimilarErrorJobItem(
                    candidateJob.id(),
                    candidateJob.projectId(),
                    row.projectKey(),
                    row.projectName(),
                    candidateJob.itemId(),
                    row.itemKey(),
                    row.itemTitle(),
                    row.itemType(),
                    stageName,
                    stageLabel,
                    candidateJob.status().name(),
                    candidateJob.errorCode(),
                    errorFingerprint.sanitizeSummary(
                            errorFingerprint.extractRawErrorText(candidateJob)),
                    candidateJob.leaseOwner(),
                    occurredAt,
                    candidateJob.createdAt(),
                    current,
                    defaultSelected,
                    hasOpenBug,
                    linkedBugs));
            if (defaultSelected) {
                defaultSelectedRows.add(new TaskTableRow(
                        candidateJob.id(),
                        row.itemKey(),
                        row.itemTitle(),
                        stageLabel,
                        candidateJob.leaseOwner(),
                        occurredAt,
                        candidateJob.status()));
            }
        }

        String normalizedSummary = errorFingerprint.buildCoreSummary(sourceRawError);
        String suggestedTitle = errorFingerprint.buildSuggestedTitle(
                sourceJob.stage(), sourceJob.errorCode(), sourceRawError);
        String suggestedDescription = errorFingerprint.buildSuggestedDescription(
                sourceJob, sourceItem.getItemKey(), sourceItem.getTitle(), fp,
                defaultSelectedRows);

        boolean canCreateBug = !project.isArchived()
                && permissionService.has(project.getKey(), ProjectPermission.CREATE_ITEM);
        boolean canTakeover = !project.isArchived() && configService.canManage(project);

        return new SimilarErrorsResponse(
                sourceJob.id(),
                project.getId(),
                project.getKey(),
                project.getName(),
                sourceJob.stage().name(),
                sourceJob.stage().label(),
                AiErrorFingerprint.normalizeErrorCode(sourceJob.errorCode()),
                fp,
                normalizedSummary,
                suggestedTitle,
                suggestedDescription,
                DEFAULT_SEVERITY,
                DEFAULT_PRIORITY,
                canCreateBug,
                canTakeover,
                !sourceOpenBugs.isEmpty(),
                sourceOpenBugs,
                similarItems);
    }

    /**
     * 在当前异常单所属项目内创建 BUG 修复单，并将所有勾选的同项目异常单归并关联。
     *
     * <p>支持 {@code Idempotency-Key} 幂等防重；所有校验、建单、关联、事件与可选人工接管均在同一事务内执行。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public CreateBugFromJobResponse createBugFromJob(long jobId, CreateBugFromJobRequest request,
            String headerIdempotencyKey, SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录，无法提交 BUG 修复单");
        }
        if (request == null) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "请求体不能为空");
        }

        Job sourceJob = requireJob(jobId);
        JobContext sourceContext = loadContext(sourceJob);
        Project project = sourceContext.project();
        requireAbnormalStatus(sourceJob);
        workItemQueryService.requireMember(project);
        workItemQueryService.requirePermission(project, ProjectPermission.CREATE_ITEM);
        workItemQueryService.requireActive(project);

        boolean takeoverLinked = Boolean.TRUE.equals(request.takeoverLinked());
        if (takeoverLinked) {
            configService.requireCanManage(project);
        }

        String idempotencyKey = resolveIdempotencyKey(request.idempotencyKey(),
                headerIdempotencyKey);
        if (idempotencyKey != null) {
            repository.lockBugIdempotencyKey(idempotencyKey);
            Optional<BugSubmissionRow> replay =
                    repository.findBugSubmissionByIdempotencyKey(idempotencyKey);
            if (replay.isPresent()) {
                return handleIdempotentReplay(replay.get(), project, sourceJob);
            }
        }

        List<Long> targetJobIds = normalizeLinkJobIds(jobId, request.linkJobIds());
        List<PoolJobRow> targetRows = loadAndValidateTargetJobs(project, targetJobIds);

        String title = normalizeTitle(request.title());
        String severity = normalizeSeverity(request.severity());
        String priority = normalizePriority(request.priority());
        String description = normalizeDescription(request.description());

        WorkItemCreateRequest createReq = new WorkItemCreateRequest();
        createReq.setType("BUG");
        createReq.setTitle(title);
        createReq.setDescription(description);
        createReq.setSeverity(severity);
        createReq.setPriority(priority);
        WorkItemResponse createdBug = workItemCommandService.create(
                project.getKey(), createReq, principal);

        long bugItemId = createdBug.id();
        String sourceFingerprint = errorFingerprint.fingerprint(sourceJob);
        long actorId = principal.userId();

        List<Long> linkedIds = linkJobsAndRecordAudit(
                project, targetRows, bugItemId, createdBug.itemKey(), createdBug.title(),
                actorId, true);

        if (idempotencyKey != null) {
            repository.insertBugSubmission(idempotencyKey, project.getId(), sourceJob.id(),
                    bugItemId, sourceFingerprint, actorId);
        }

        List<Long> takenOverJobIds = takeoverLinked
                ? takeoverFailedJobs(project, targetRows, createdBug.itemKey(), actorId)
                : List.of();

        LinkedBugSummary bugSummary = new LinkedBugSummary(
                createdBug.id(),
                createdBug.itemKey(),
                createdBug.projectKey(),
                createdBug.title(),
                createdBug.stateName(),
                createdBug.stateCategory(),
                AiJobViewService.isClosedStateCategory(createdBug.stateCategory()));

        log.info("ai job bug created jobId={} bugKey={} linkedCount={} takenOverCount={} actorId={}",
                jobId, createdBug.itemKey(), linkedIds.size(), takenOverJobIds.size(), actorId);
        return new CreateBugFromJobResponse(
                bugSummary, linkedIds, takenOverJobIds, sourceFingerprint, false);
    }

    /**
     * 将选中的同项目异常任务追加关联至该项目内已有的 BUG 修复单，避免重复建单。
     */
    @Transactional(rollbackFor = Exception.class)
    public CreateBugFromJobResponse linkExistingBug(long jobId, LinkBugToJobsRequest request,
            SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录，无法关联 BUG 修复单");
        }
        if (request == null || request.bugItemKey() == null || request.bugItemKey().isBlank()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "bugItemKey 不能为空");
        }

        Job sourceJob = requireJob(jobId);
        JobContext sourceContext = loadContext(sourceJob);
        Project project = sourceContext.project();
        requireAbnormalStatus(sourceJob);
        workItemQueryService.requireMember(project);
        workItemQueryService.requirePermission(project, ProjectPermission.CREATE_ITEM);
        workItemQueryService.requireActive(project);

        boolean takeoverLinked = Boolean.TRUE.equals(request.takeoverLinked());
        if (takeoverLinked) {
            configService.requireCanManage(project);
        }

        ItemContext bugContext = workItemQueryService.requireContext(request.bugItemKey().trim());
        WorkItem bugItem = bugContext.item();
        if (bugItem.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        if (!project.getId().equals(bugItem.getProjectId())) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "禁止跨项目关联 BUG 修复单");
        }
        if (!"BUG".equalsIgnoreCase(bugItem.getType())) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "仅允许关联 BUG 类型的工作项");
        }

        List<Long> targetJobIds = normalizeLinkJobIds(jobId, request.linkJobIds());
        List<PoolJobRow> targetRows = loadAndValidateTargetJobs(project, targetJobIds);

        long actorId = principal.userId();
        List<Long> linkedIds = linkJobsAndRecordAudit(
                project, targetRows, bugItem.getId(), bugItem.getItemKey(), bugItem.getTitle(),
                actorId, false);
        List<Long> takenOverJobIds = takeoverLinked
                ? takeoverFailedJobs(project, targetRows, bugItem.getItemKey(), actorId)
                : List.of();

        LinkedBugSummary bugSummary = toBugSummary(project, bugItem);
        String sourceFingerprint = errorFingerprint.fingerprint(sourceJob);
        log.info("ai jobs linked to existing bug jobId={} bugKey={} linkedCount={} actorId={}",
                jobId, bugItem.getItemKey(), linkedIds.size(), actorId);
        return new CreateBugFromJobResponse(
                bugSummary, linkedIds, takenOverJobIds, sourceFingerprint, false);
    }

    /**
     * 查询 BUG 修复单关联的所有 AI 异常任务，供详情页展示及 BUG 完成后一键重试。
     */
    @Transactional(readOnly = true)
    public LinkedAiJobsResponse listLinkedAiJobs(String itemKey, SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        ItemContext context = workItemQueryService.requireContext(itemKey);
        Project project = context.project();
        WorkItem item = context.item();
        if (item.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        requireView(project);

        List<PoolJobRow> rows = repository.findLinkedJobsByBugItemId(item.getId());
        List<AiJobResponse> rawJobs = jobViewService.toPoolResponses(rows);

        Set<Long> sourceItemIds = rows.stream()
                .map(row -> row.job().itemId())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<Long> activeItemIds = repository.findItemIdsWithActiveJob(sourceItemIds);

        // 结合来源工作项活动任务态收敛每条任务的真实可重试标记：
        // 1) 来源工作项已有活动任务时不可重复重试；
        // 2) 同一工作项多条历史失败任务归并至同一 BUG 时，仅最新一条可立即重试，防止批量重试自相冲突。
        Set<Long> seenRetryableItemIds = new LinkedHashSet<>();
        List<AiJobResponse> jobs = new ArrayList<>(rawJobs.size());
        int retryableCount = 0;
        for (AiJobResponse job : rawJobs) {
            boolean effectiveCanRetry = job.canRetry()
                    && !activeItemIds.contains(job.itemId())
                    && seenRetryableItemIds.add(job.itemId());
            if (effectiveCanRetry) {
                retryableCount++;
            }
            jobs.add(AiJobViewService.withCanRetry(job, effectiveCanRetry));
        }

        WorkflowState state = item.getStateId() == null
                ? null : workflowStateMapper.findById(item.getStateId(), project.getId());
        String stateName = state == null ? "" : state.getName();
        String stateCategory = state == null ? "" : state.getCategory();
        boolean bugCompleted = "done".equalsIgnoreCase(stateCategory);
        boolean canManageAi = !project.isArchived() && configService.canManage(project);

        return new LinkedAiJobsResponse(
                item.getItemKey(),
                stateName,
                stateCategory,
                bugCompleted,
                canManageAi,
                retryableCount,
                jobs);
    }

    // ------------------------------------------------------------------
    // 内部辅助
    // ------------------------------------------------------------------

    private CreateBugFromJobResponse handleIdempotentReplay(BugSubmissionRow existing,
            Project project, Job sourceJob) {
        if (existing.projectId() != project.getId() || existing.sourceJobId() != sourceJob.id()) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "幂等键已被其他任务使用，请更换 Idempotency-Key");
        }
        WorkItem bugItem = workItemMapper.findByIdIncludingDeleted(existing.bugItemId());
        if (bugItem == null || bugItem.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    "幂等键关联的 BUG 工作项已不存在或已删除");
        }
        List<Long> linkedJobIds = repository.findLinkedJobIdsByBugItemId(bugItem.getId());
        return new CreateBugFromJobResponse(
                toBugSummary(project, bugItem),
                linkedJobIds,
                List.of(),
                existing.errorFingerprint(),
                true);
    }

    private List<Long> linkJobsAndRecordAudit(Project project, List<PoolJobRow> targetRows,
            long bugItemId, String bugItemKey, String bugTitle, long actorId,
            boolean newlyCreated) {
        List<Long> linkedIds = new ArrayList<>(targetRows.size());
        List<Long> newlyLinkedIds = new ArrayList<>();
        Set<Long> auditedSourceItems = new LinkedHashSet<>();

        for (PoolJobRow row : targetRows) {
            Job targetJob = row.job();
            String fp = errorFingerprint.fingerprint(targetJob);
            boolean inserted = repository.insertJobBugLink(targetJob.id(), bugItemId, fp, actorId);
            linkedIds.add(targetJob.id());
            if (inserted) {
                newlyLinkedIds.add(targetJob.id());
                auditService.appendJobEvent(
                        targetJob,
                        "BUG_LINKED",
                        "已关联 BUG 修复单 " + bugItemKey + "：" + bugTitle,
                        auditService.eventData(
                                "bugItemId", bugItemId,
                                "bugItemKey", bugItemKey,
                                "bugTitle", bugTitle,
                                "errorFingerprint", fp,
                                "actorId", actorId));
                if (auditedSourceItems.add(targetJob.itemId())) {
                    auditService.appendWorkItemEvent(
                            targetJob.itemId(),
                            "ai_job_bug_linked",
                            null,
                            "任务 #" + targetJob.id() + " 关联 BUG " + bugItemKey,
                            actorId);
                }
            }
        }

        if (!newlyLinkedIds.isEmpty()) {
            String jobSummary = newlyLinkedIds.stream()
                    .map(id -> "#" + id)
                    .collect(Collectors.joining("、"));
            String prefix = newlyCreated ? "关联 " : "追加关联 ";
            auditService.appendWorkItemEvent(
                    bugItemId,
                    "ai_bug_linked",
                    null,
                    prefix + newlyLinkedIds.size() + " 条 AI 异常任务：" + jobSummary,
                    actorId);
        }
        return linkedIds;
    }

    private List<Long> takeoverFailedJobs(Project project, List<PoolJobRow> targetRows,
            String bugItemKey, long actorId) {
        List<Long> takenOver = new ArrayList<>();
        String reason = "已提交 BUG 修复单 " + bugItemKey + "，转为人工接管";
        for (PoolJobRow row : targetRows) {
            Job locked = repository.lockJob(row.job().id());
            if (locked == null || locked.status() != JobStatus.FAILED) {
                continue;
            }
            WorkItem sourceItem = workItemMapper.findByIdIncludingDeleted(locked.itemId());
            if (sourceItem == null) {
                continue;
            }
            orchestrator.finalizeTakeover(locked, project, sourceItem, actorId, reason);
            takenOver.add(locked.id());
        }
        return takenOver;
    }

    private List<PoolJobRow> loadAndValidateTargetJobs(Project project, List<Long> targetJobIds) {
        List<PoolJobRow> rows = repository.findPoolJobsByIds(targetJobIds);
        Map<Long, PoolJobRow> rowById = new LinkedHashMap<>();
        for (PoolJobRow row : rows) {
            rowById.put(row.job().id(), row);
        }
        List<PoolJobRow> ordered = new ArrayList<>(targetJobIds.size());
        for (Long id : targetJobIds) {
            PoolJobRow found = rowById.get(id);
            if (found == null) {
                throw new NotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "AI 任务不存在：" + id);
            }
            if (found.job().projectId() != project.getId()) {
                throw new ForbiddenException(ErrorCode.FORBIDDEN,
                        "禁止跨项目关联异常任务：#" + id);
            }
            requireAbnormalStatus(found.job());
            ordered.add(found);
        }
        return ordered;
    }

    private LinkedBugSummary toBugSummary(Project project, WorkItem bugItem) {
        WorkflowState state = bugItem.getStateId() == null
                ? null : workflowStateMapper.findById(bugItem.getStateId(), project.getId());
        String stateName = state == null ? "" : state.getName();
        String stateCategory = state == null ? "" : state.getCategory();
        return new LinkedBugSummary(
                bugItem.getId(),
                bugItem.getItemKey(),
                project.getKey(),
                bugItem.getTitle(),
                stateName,
                stateCategory,
                AiJobViewService.isClosedStateCategory(stateCategory));
    }

    private void requireView(Project project) {
        workItemQueryService.requireMember(project);
        workItemQueryService.requirePermission(project, ProjectPermission.VIEW);
    }

    private Job requireJob(long jobId) {
        return repository.findJob(jobId)
                .orElseThrow(() -> new NotFoundException(
                        ErrorCode.RESOURCE_NOT_FOUND, "AI 任务不存在：" + jobId));
    }

    private JobContext loadContext(Job job) {
        Project project = projectMapper.findByIdActive(job.projectId());
        WorkItem item = workItemMapper.findByIdIncludingDeleted(job.itemId());
        if (project == null || item == null) {
            throw new NotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "AI 任务不存在：" + job.id());
        }
        return new JobContext(project, item);
    }

    private static void requireAbnormalStatus(Job job) {
        if (job.status() != JobStatus.FAILED && job.status() != JobStatus.WAITING_HUMAN) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "仅 FAILED 或 WAITING_HUMAN 状态的异常单支持提交或关联 BUG 修复单，当前状态为 "
                            + job.status());
        }
        if (job.stage() == null) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "任务缺少阶段信息");
        }
    }

    private static int normalizeLimit(Integer raw) {
        if (raw == null) {
            return DEFAULT_SIMILAR_LIMIT;
        }
        if (raw < 1 || raw > MAX_SIMILAR_LIMIT) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "limit 取值范围为 1.." + MAX_SIMILAR_LIMIT);
        }
        return raw;
    }

    private static List<Long> normalizeLinkJobIds(long sourceJobId, List<Long> raw) {
        LinkedHashSet<Long> set = new LinkedHashSet<>();
        if (raw == null || raw.isEmpty()) {
            set.add(sourceJobId);
        } else {
            for (Long id : raw) {
                if (id == null || id <= 0) {
                    throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "linkJobIds 包含非法任务 ID");
                }
                set.add(id);
            }
        }
        if (set.isEmpty()) {
            set.add(sourceJobId);
        }
        if (set.size() > MAX_LINK_JOB_IDS) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "单次最多关联 " + MAX_LINK_JOB_IDS + " 条异常任务");
        }
        return new ArrayList<>(set);
    }

    private String resolveIdempotencyKey(String bodyKey, String headerKey) {
        String raw = (bodyKey != null && !bodyKey.isBlank()) ? bodyKey : headerKey;
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "Idempotency-Key 不能超过 " + MAX_IDEMPOTENCY_KEY + " 字符");
        }
        return trimmed;
    }

    private String normalizeTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "BUG 标题不能为空");
        }
        String masked = sanitizer.mask(raw).trim();
        if (masked.isEmpty()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "BUG 标题不能为空");
        }
        if (masked.length() > MAX_TITLE_LENGTH) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "BUG 标题不能超过 " + MAX_TITLE_LENGTH + " 字符");
        }
        return masked;
    }

    private String normalizeDescription(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return sanitizer.maskAndTrim(raw.trim(), MAX_DESCRIPTION_LENGTH);
    }

    private static String normalizeSeverity(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_SEVERITY;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_SEVERITIES.contains(value)) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "严重程度非法：" + raw + "，允许值：blocker/critical/major/minor");
        }
        return value;
    }

    private static String normalizePriority(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PRIORITY;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_PRIORITIES.contains(value)) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "优先级非法：" + raw + "，允许值：P0/P1/P2/P3");
        }
        return value;
    }

    private static OffsetDateTime occurredAtOf(Job job) {
        if (job.finishedAt() != null) {
            return job.finishedAt();
        }
        return job.updatedAt() != null ? job.updatedAt() : job.createdAt();
    }

    private record JobContext(Project project, WorkItem item) {
    }
}
