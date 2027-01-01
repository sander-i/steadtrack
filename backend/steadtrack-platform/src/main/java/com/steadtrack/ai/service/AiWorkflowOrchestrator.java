// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.dto.JointIterationDtos.CreateJointIterationRequest;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.service.JointIterationService;
import com.steadtrack.release.service.ProjectReleasePolicyService;
import com.steadtrack.release.spi.DeliveryCandidateIngress;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.dto.StageEffortAiWritebackCommand;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.StageEffortService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * AI 阶段状态机与工作流编排（STEADTRACK-31 §7）。
 *
 * <p>本类只负责确定性的状态流转、子任务创建、审计/评论/通知与下一阶段入队；
 * 事务边界与任务行锁由 {@link AiJobService} 提供。所有方法都假定调用方已持有
 * 目标任务行锁（{@code SELECT ... FOR UPDATE}）。</p>
 */
@Service
public class AiWorkflowOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(AiWorkflowOrchestrator.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private final AiJobPromptRenderer promptRenderer;
    static final String LABEL_DEV = "agent:dev";
    static final String LABEL_VERIFY = "agent:verify";
    private static final long MAX_ACTUAL_SECONDS = 35_999_964L;
    private static final int ATTEMPT_KEY_MAX_LENGTH = 128;
    private static final Pattern SHA40_PATTERN = Pattern.compile("^[0-9a-fA-F]{40}$");
    /** 平台内联保存的 HANDOFF.md 内容最大字符数（与执行器 64KiB 上限对齐）。 */
    private static final int HANDOFF_CONTENT_MAX_LENGTH = 65536;
    /** 跨阶段/续接任务不继承的瞬态字段（手动转移、审批、错误等）。 */
    private static final List<String> TRANSIENT_PAYLOAD_FIELDS = List.of(
            "feedback", "mergeApproved", "approvalSha", "humanHandled", "skipPrerequisites",
            "lastErrorCode", "lastErrorMessage", "takenOverBy", "takeoverReason",
            "cancelRequestedBy", "transferredFromJobId", "transferredFromNode",
            "transferReason", "progressSnapshot", "transferredToJobId", "transferTargetNode",
            "transferredAt", "targetNode", "targetNodeName");
    /** HANDOFF 相关字段：仅用于交接续接任务，不得透传到后续阶段或再次交接的载荷。 */
    private static final List<String> HANDOFF_PAYLOAD_FIELDS = List.of(
            "handoffFromJobId", "handoffRef", "handoffCount", "handoffContent",
            "handoffSha256", "handoffSizeBytes", "handoffBranch", "handoffCommitSha",
            "handoffTurns", "handoffInputCount", "handoffOutputCount", "handoffContextCount",
            "handoffModel", "handoffStage", "handoffReady", "handoffMissing",
            "handoffMissingReason", "handoffMissingDetail", "handoffPushed", "handoffChanged",
            "handoffClaudeError", "handoffClaudeErrorMessage", "handoffPushError",
            "handoffNextJobId", "handoffLimitReached", "handoffMaxCount", "handoffNextCount");

    private final AiProperties properties;
    private final AiRepository repository;
    private final AiConfigService configService;
    private final AiAuditService auditService;
    private final AiSanitizer sanitizer;
    private final AiPrecheckFingerprint fingerprint;
    private final ProjectMapper projectMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final WorkItemMapper workItemMapper;
    private final StageEffortService stageEffortService;
    private final DeliveryCandidateIngress deliveryCandidateIngress;
    private final JointIterationService jointIterationService;
    private final ProjectReleasePolicyService projectReleasePolicyService;
    private final JointIterationRepository jointIterationRepository;

    /** 兼容旧单元测试/旧调用方的构造器（不启用联合迭代发布内核联动）。 */
    public AiWorkflowOrchestrator(AiProperties properties, AiRepository repository,
            AiConfigService configService, AiAuditService auditService, AiSanitizer sanitizer,
            AiPrecheckFingerprint fingerprint, ProjectMapper projectMapper,
            WorkflowStateMapper workflowStateMapper, WorkItemMapper workItemMapper,
            StageEffortService stageEffortService) {
        this(properties, repository, configService, auditService, sanitizer, fingerprint,
                projectMapper, workflowStateMapper, workItemMapper, stageEffortService,
                null, null, null, null);
    }

    @Autowired
    public AiWorkflowOrchestrator(AiProperties properties, AiRepository repository,
            AiConfigService configService, AiAuditService auditService, AiSanitizer sanitizer,
            AiPrecheckFingerprint fingerprint, ProjectMapper projectMapper,
            WorkflowStateMapper workflowStateMapper, WorkItemMapper workItemMapper,
            StageEffortService stageEffortService,
            @Nullable DeliveryCandidateIngress deliveryCandidateIngress,
            @Nullable JointIterationService jointIterationService,
            @Nullable ProjectReleasePolicyService projectReleasePolicyService,
            @Nullable JointIterationRepository jointIterationRepository) {
        this.properties = properties;
        this.repository = repository;
        this.promptRenderer = new AiJobPromptRenderer(properties);
        this.configService = configService;
        this.auditService = auditService;
        this.sanitizer = sanitizer;
        this.fingerprint = fingerprint;
        this.projectMapper = projectMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.workItemMapper = workItemMapper;
        this.stageEffortService = stageEffortService;
        this.deliveryCandidateIngress = deliveryCandidateIngress;
        this.jointIterationService = jointIterationService;
        this.projectReleasePolicyService = projectReleasePolicyService;
        this.jointIterationRepository = jointIterationRepository;
    }

    public record CompletionOutcome(JobStatus status, Long nextJobId, boolean waitingHuman) {
    }

    public record FailureOutcome(JobStatus status, int attempt, OffsetDateTime nextAttemptAt) {
    }

    /**
     * 执行器回调携带的可选阶段工时上报数据（STEADTRACK-63）。
     *
     * @param actualSeconds      本 attempt 实际执行秒数（可选；优先于服务端执行区间计算）
     * @param baseEstimatedHours 基础预估工时（小时，可选；与 bufferHours 成对生效）
     * @param bufferHours        修复/返工缓冲工时（小时，可选；需满足 >= base * 20%）
     * @param attemptKey         自定义 attempt 幂等键（可选；为空时按 attempt 序号生成）
     */
    public record EffortReport(
            Long actualSeconds,
            BigDecimal baseEstimatedHours,
            BigDecimal bufferHours,
            String attemptKey) {

        /** 返回全空工时上报对象，兼容未上报工时字段的旧版执行器。 */
        public static EffortReport empty() {
            return new EffortReport(null, null, null, null);
        }
    }

    private record NextDecision(Stage nextStage, boolean auto, String waitingReason,
            String errorCode, String message) {

        static NextDecision auto(Stage stage) {
            return new NextDecision(stage, true, null, null, null);
        }

        static NextDecision wait(Stage candidate, String code, String message) {
            return new NextDecision(candidate, false, code, code, message);
        }

        static NextDecision waitPlain(Stage candidate, String reason, String message) {
            return new NextDecision(candidate, false, reason, null, message);
        }
    }

    // ------------------------------------------------------------------
    // 入队
    // ------------------------------------------------------------------

    /**
     * 创建 QUEUED 任务并写入创建事件、工作项事件、评论与（可选）通知。
     *
     * <p>调用方必须已在事务内校验预检 PASS、幂等键与活动任务唯一性。payload 在落库前
     * 会再次脱敏并补齐白名单基础字段。</p>
     */
    public Job enqueueJob(Project project, WorkItem item, Stage stage, String idempotencyKey,
            Map<String, Object> rawPayload, String triggerType, long actorId,
            String eventMessage, String commentBody, boolean notify) {
        return enqueueJob(project, item, stage, idempotencyKey, rawPayload, triggerType, actorId,
                eventMessage, commentBody, notify, TriggerMode.MANUAL, null, false);
    }

    /** 入队并记录触发方式/配置来源（STEADTRACK-34）；默认不创建节点硬绑定。 */
    public Job enqueueJob(Project project, WorkItem item, Stage stage, String idempotencyKey,
            Map<String, Object> rawPayload, String triggerType, long actorId,
            String eventMessage, String commentBody, boolean notify, TriggerMode triggerMode,
            ProjectConfigMode configSource, boolean scheduledStart) {
        return enqueueJob(project, item, stage, idempotencyKey, rawPayload, triggerType, actorId,
                eventMessage, commentBody, notify, triggerMode, configSource, scheduledStart,
                TargetNodePin.none());
    }

    /** 入队并记录触发方式/配置来源及可选的显式人工硬绑定。 */
    public Job enqueueJob(Project project, WorkItem item, Stage stage, String idempotencyKey,
            Map<String, Object> rawPayload, String triggerType, long actorId,
            String eventMessage, String commentBody, boolean notify, TriggerMode triggerMode,
            ProjectConfigMode configSource, boolean scheduledStart, TargetNodePin explicitPin) {
        TriggerMode mode = triggerMode == null ? TriggerMode.MANUAL : triggerMode;
        ProjectConfigMode source = mode == TriggerMode.SCHEDULED ? configSource : null;
        boolean firstScheduledStart = mode == TriggerMode.SCHEDULED && scheduledStart;
        if (mode == TriggerMode.SCHEDULED && source == null) {
            throw new IllegalStateException("定时任务必须记录配置来源");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        if (rawPayload != null) {
            payload.putAll(rawPayload);
        }
        payload.put("stage", stage.name());
        payload.put("triggerType", triggerType == null ? "START" : triggerType);
        payload.put("attempt", payload.getOrDefault("attempt", 1));
        payload.putIfAbsent("autoRetryCount", 0);
        payload.putIfAbsent("branch", "agent/" + item.getItemKey());
        payload.putIfAbsent("baseBranch", "main");
        payload.put("triggerMode", mode.name());
        payload.put("scheduledStart", firstScheduledStart);
        if (source != null) {
            payload.put("configSource", source.name());
        } else {
            payload.remove("configSource");
        }
        TargetNodePin effectivePin = (explicitPin != null && explicitPin.isExplicitManual())
                ? explicitPin : TargetNodePin.none();
        String targetNodeName = effectivePin.isPresent() ? effectivePin.nodeName() : null;
        if (targetNodeName != null) {
            payload.put("targetNode", targetNodeName);
        } else {
            payload.remove("targetNode");
            payload.remove("assignedBy");
            payload.remove("assignedAt");
            payload.remove("assignReason");
        }
        Map<String, Object> safePayload = sanitizer.maskMap(payload);
        Job job = repository.insertJobWithPin(project.getId(), item.getId(), stage, JobStatus.QUEUED,
                intValue(safePayload.get("attempt"), 1), idempotencyKey, safePayload,
                Map.of(), actorId, mode, source, firstScheduledStart, effectivePin);
        String payloadTargetAgent = string(safePayload.get("targetAgent"));
        if (payloadTargetAgent != null && payloadTargetAgent.isBlank()) {
            payloadTargetAgent = null;
        }
        String payloadThinking = AiExecutorCapabilityParser.normalizeThinkingLevel(
                string(safePayload.get("thinkingLevel")));
        if (payloadTargetAgent != null || payloadThinking != null) {
            repository.updateJobTarget(job.id(), payloadTargetAgent, payloadThinking);
            job = repository.findJob(job.id()).orElse(job);
        }

        String message = eventMessage == null
                ? (mode == TriggerMode.SCHEDULED
                        ? "定时触发任务已入队：" + stage.label() + "（第 1 次尝试）"
                        : "任务已入队：" + stage.label() + "（第 1 次尝试）")
                : eventMessage;
        Map<String, Object> createdData = auditService.eventData(
                "stage", stage.name(),
                "triggerType", safePayload.get("triggerType"),
                "triggerMode", mode.name(),
                "configSource", source == null ? null : source.name(),
                "scheduledStart", firstScheduledStart,
                "attempt", intValue(safePayload.get("attempt"), 1),
                "actorId", actorId,
                "idempotencyKey", idempotencyKey,
                "branch", safePayload.get("branch"));
        if (targetNodeName != null) {
            createdData.put("targetNode", targetNodeName);
        }
        if (safePayload.get("transferredFromJobId") != null) {
            createdData.put("transferredFromJobId", safePayload.get("transferredFromJobId"));
        }
        if (safePayload.get("handoffFromJobId") != null) {
            createdData.put("handoffFromJobId", safePayload.get("handoffFromJobId"));
        }
        if (safePayload.get("handoffCount") != null) {
            createdData.put("handoffCount", safePayload.get("handoffCount"));
        }
        if (safePayload.get("handoffRef") != null) {
            createdData.put("handoffRef", safePayload.get("handoffRef"));
        }
        if (safePayload.get("transferredFromNode") != null) {
            createdData.put("fromNode", safePayload.get("transferredFromNode"));
        }
        if (safePayload.get("transferReason") != null) {
            createdData.put("transferReason", safePayload.get("transferReason"));
        }
        auditService.appendJobEvent(job, "JOB_CREATED", message, createdData);
        auditService.appendWorkItemEvent(item.getId(), "ai_job_created", null,
                "#" + job.id() + " " + stage.name()
                        + (mode == TriggerMode.SCHEDULED ? " 定时触发" : ""), actorId);

        String body = commentBody == null
                ? (mode == TriggerMode.SCHEDULED
                        ? "定时调度已创建 AI " + stage.label() + "任务 #" + job.id() + "（配置来源 "
                                + source.name() + "，分支 " + safePayload.get("branch")
                                + "），等待执行器领取。"
                        : "已创建 AI " + stage.label() + "任务 #" + job.id() + "（分支 "
                                + safePayload.get("branch") + "），等待执行器领取。")
                : commentBody;
        auditService.addComment(item.getId(), actorId, body);
        if (notify) {
            String title = mode == TriggerMode.SCHEDULED
                    ? "定时 AI 任务已创建：" + item.getItemKey() + " " + stage.label()
                    : "AI 任务已创建：" + item.getItemKey() + " " + stage.label();
            String notifyBody = mode == TriggerMode.SCHEDULED
                    ? "定时调度已入队任务 #" + job.id() + "（" + stage.label() + "，配置来源 "
                            + source.name() + "，第 1 次尝试）。"
                    : "任务 #" + job.id() + " 已入队（" + stage.label() + "，第 1 次尝试）。";
            auditService.notifyJobStakeholders(project, item, actorId,
                    AiAuditService.dedupeKey("ai:job", job.id(), "created"), title, notifyBody);
        }
        log.info("ai job enqueued jobId={} itemKey={} stage={} triggerType={} triggerMode={} actorId={}",
                job.id(), item.getItemKey(), stage, safePayload.get("triggerType"), mode, actorId);
        return job;
    }

    // ------------------------------------------------------------------
    // 阶段开始
    // ------------------------------------------------------------------

    /**
     * 执行器领取任务后触发：记录阶段开始事件、推进工作项状态、创建/联动开发与验收子任务状态。
     * 发布审批通过后的重新领取只记录恢复事件，不重复创建子任务或重置状态。
     */
    public void onStageStarted(Job job, Project project, WorkItem item, String executorName) {
        String safeExecutor = sanitizer.maskAndTrim(executorName, 128);
        boolean approvalResume = job.stage() == Stage.RELEASE
                && Boolean.TRUE.equals(boolValue(job.payload().get("mergeApproved")));
        if (approvalResume) {
            ensurePendingReleaseState(project, item, job.createdBy());
            long approvalWaitedSeconds = AiJobTiming.accumulatedApprovalWaitedSeconds(job);
            auditService.appendJobEvent(job, "RELEASE_APPROVAL_RESUMED",
                    "负责人已确认合并，执行器继续执行发布阶段", auditService.eventData(
                            "stage", job.stage().name(),
                            "attempt", job.attempt(),
                            "executor", safeExecutor,
                            "targetNode", job.targetNodeName(),
                            "approvalWaitedSeconds", approvalWaitedSeconds,
                            "resumedAt", job.payloadString(AiJobTiming.KEY_RESUMED_AT)));
            auditService.appendWorkItemEvent(item.getId(), "ai_release_approval_resumed", null,
                    "#" + job.id() + " " + safeExecutor, job.createdBy());
            auditService.addComment(item.getId(), job.createdBy(),
                    stageHeader(job, safeExecutor, 0L)
                            + "\n结果：人工合并确认已通过，继续执行发布合并。");
            return;
        }

        auditService.appendJobEvent(job, "STAGE_STARTED",
                job.stage().label() + "开始执行（执行器：" + safeExecutor + "）",
                auditService.eventData(
                        "stage", job.stage().name(),
                        "attempt", job.attempt(),
                        "executor", safeExecutor,
                        "branch", job.payloadString("branch")));
        if (job.stage() == Stage.CODING) {
            ensureDefaultDoingState(project, item, job.createdBy());
            WorkItem child = ensureChild(project, item, LABEL_DEV,
                    "AI 开发：" + item.getItemKey() + " " + item.getTitle(),
                    "由 AI 自动化任务 #" + job.id() + " 创建的开发子任务。", job.createdBy());
            auditService.appendWorkItemEvent(item.getId(), "ai_subtask_created", null,
                    LABEL_DEV + " " + child.getItemKey(), job.createdBy());
            transitionChildState(project, child, defaultDoingStateId(project.getId()),
                    job.createdBy());
        } else if (job.stage() == Stage.TESTING || job.stage() == Stage.ACCEPTANCE) {
            transitionChildStateByLabel(project, item, LABEL_VERIFY,
                    defaultDoingStateId(project.getId()), job.createdBy());
        } else if (job.stage() == Stage.RELEASE) {
            ensurePendingReleaseState(project, item, job.createdBy());
        }
        auditService.appendWorkItemEvent(item.getId(), "ai_stage_started", null,
                job.stage().name() + " #" + job.id() + " " + safeExecutor, job.createdBy());
        auditService.addComment(item.getId(), job.createdBy(),
                stageHeader(job, safeExecutor, 0L)
                        + "\n结果：阶段开始执行，分支 " + job.payloadString("branch") + "。");
    }

    // ------------------------------------------------------------------
    // 阶段完成
    // ------------------------------------------------------------------

    public CompletionOutcome onStageComplete(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> rawResult, String summary, String logTail) {
        return onStageComplete(job, project, item, executorName, rawResult, summary, logTail,
                EffortReport.empty());
    }

    /**
     * 阶段完成回调：推进阶段状态机，并对 CODING/TESTING/ACCEPTANCE 回写阶段工时。
     *
     * <p>RELEASE 阶段按契约忽略工时回写；隐式失败结果转交 {@link #handleFailure} 处理并
     * 记录本 attempt 实际工时。</p>
     */
    public CompletionOutcome onStageComplete(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> rawResult, String summary, String logTail,
            EffortReport effortReport) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> result = prepareResult(rawResult, summary, logTail, executorName);
        if (job.cancelRequested()) {
            finalizeCancel(job, project, item, job.cancellationReason(), job.createdBy(),
                    Boolean.TRUE.equals(boolValue(job.payload().get("humanHandled"))));
            return new CompletionOutcome(JobStatus.CANCELED, null, false);
        }
        // 自动交接（HANDOFF.md）：CODING 阶段优先于 explicitFailure 识别，
        // 因为执行器 HANDOFF_MISSING 结果含 success=false。不调用 succeedAndAdvance。
        if (job.stage() == Stage.CODING
                && Boolean.TRUE.equals(boolValue(result.get("handoffMissing")))) {
            return handleHandoffMissing(job, project, item, executorName, result);
        }
        if (job.stage() == Stage.CODING
                && Boolean.TRUE.equals(boolValue(result.get("handoffReady")))) {
            return handleHandoffReady(job, project, item, executorName, result);
        }
        EffortReport effectiveEffort = resolveEffortReport(effortReport, rawResult);
        String safeSummary = string(result.get("summary"));
        if (explicitFailure(job.stage(), result)) {
            String rawCode = string(result.get("errorCode"));
            String code = rawCode == null || rawCode.isBlank()
                    ? failureCodeFor(job.stage()) : rawCode.trim();
            String rawMessage = string(result.get("errorMessage"));
            String message = rawMessage != null && !rawMessage.isBlank()
                    ? rawMessage
                    : (safeSummary == null || safeSummary.isBlank()
                            ? "执行器报告阶段失败" : safeSummary);
            FailureOutcome failure = handleFailure(job, project, item, executorName, code, message,
                    result, job.stage() != Stage.ACCEPTANCE, effectiveEffort, now);
            return new CompletionOutcome(failure.status(), null, false);
        }
        long actualSeconds = resolveActualSeconds(job, effectiveEffort.actualSeconds(), now);
        return switch (job.stage()) {
            case CODING -> completeCoding(job, project, item, executorName, result,
                    actualSeconds, effectiveEffort, now);
            case TESTING -> completeTesting(job, project, item, executorName, result,
                    actualSeconds, effectiveEffort, now);
            case ACCEPTANCE -> completeAcceptance(job, project, item, executorName, result,
                    actualSeconds, effectiveEffort, now);
            case RELEASE -> completeRelease(job, project, item, executorName, result);
        };
    }

    private CompletionOutcome completeCoding(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result, long actualSeconds,
            EffortReport effort, OffsetDateTime now) {
        boolean noChanges = isNoChanges(result);
        transitionChildStateByLabel(project, item, LABEL_DEV,
                defaultDoneStateId(project.getId()), job.createdBy());
        WorkItem verifyChild = ensureChild(project, item, LABEL_VERIFY,
                "AI 验收：" + item.getItemKey() + " " + item.getTitle(),
                "由 AI 自动化任务 #" + job.id() + " 创建的验收子任务。", job.createdBy());
        auditService.appendWorkItemEvent(item.getId(), "ai_subtask_created", null,
                LABEL_VERIFY + " " + verifyChild.getItemKey(), job.createdBy());
        Long verifyState = verificationStateId(project.getId());
        if (verifyState != null) {
            transitionItemState(project, item, verifyState, job.createdBy());
        }

        String summary = string(result.get("summary"));
        StringBuilder sb = new StringBuilder(stageHeader(job, executorName, elapsedSeconds(job)));
        if (noChanges) {
            result.put("noChanges", true);
            sb.append("\n结果：无改动（不推送、不部署预览），已创建验收任务 ")
                    .append(verifyChild.getItemKey()).append("，工作项转待验收。");
            auditService.appendWorkItemEvent(item.getId(), "ai_stage_succeeded", null,
                    "CODING #" + job.id() + " 无改动", job.createdBy());
            repository.markSucceeded(job.id(), result);
            auditService.appendJobEvent(job, "NO_CHANGE_DETECTED", "开发阶段无改动，不推送、不部署预览",
                    auditService.eventData("stage", "CODING", "verifyChild", verifyChild.getItemKey()));
            auditService.appendJobEvent(job, "STAGE_SUCCEEDED",
                    "AI 开发完成（无改动），已转待验收", auditService.eventData(
                            "stage", "CODING", "noChanges", true,
                            "verifyChild", verifyChild.getItemKey()));
            auditService.addComment(item.getId(), job.createdBy(), sb.toString());
            auditService.notifyJobStakeholders(project, item, job.createdBy(),
                    AiAuditService.dedupeKey("ai:job", job.id(), "completed"),
                    "AI 开发完成：" + item.getItemKey(),
                    "无改动，不推送、不部署预览；已转待验收并创建验收任务 "
                            + verifyChild.getItemKey() + "。");
            writebackStageEffort(job, project, item, executorName, actualSeconds, effort, now);
            return new CompletionOutcome(JobStatus.SUCCEEDED, null, false);
        }

        sb.append("\n结果：开发完成，已创建验收任务 ").append(verifyChild.getItemKey())
                .append("，工作项转待验收。");
        appendSummaryAndResult(sb, summary, result);
        CompletionOutcome outcome = succeedAndAdvance(job, project, item, executorName, result,
                sb.toString(), actualSeconds, effort, now);
        notifySourceUpdatedIfActive(job, item, result);
        return outcome;
    }

    private CompletionOutcome completeTesting(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result, long actualSeconds,
            EffortReport effort, OffsetDateTime now) {
        String summary = string(result.get("summary"));
        StringBuilder sb = new StringBuilder(stageHeader(job, executorName, elapsedSeconds(job)));
        sb.append("\n结果：自动化测试通过。");
        appendSummaryAndResult(sb, summary, result);
        return succeedAndAdvance(job, project, item, executorName, result, sb.toString(),
                actualSeconds, effort, now);
    }

    private CompletionOutcome completeAcceptance(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result, long actualSeconds,
            EffortReport effort, OffsetDateTime now) {
        String sourceBranch = resolveSourceBranch(job, item, result);
        String resolvedSha = resolveSourceSha(job, result);

        if (deliveryCandidateIngress != null && !isValidSha40(resolvedSha)) {
            writebackStageEffort(job, project, item, executorName, actualSeconds, effort, now);
            String msg = "验收阶段缺少合法的 40 位十六进制提交 SHA（actual="
                    + (resolvedSha == null ? "null" : resolvedSha) + "），无法进入待集成候选池";
            FailureOutcome failure = handleFailure(job, project, item, executorName,
                    "AI_INVALID_OUTPUT", msg, result, false, EffortReport.empty(), now);
            return new CompletionOutcome(failure.status(), null, false);
        }

        String normalizedSha = isValidSha40(resolvedSha)
                ? resolvedSha.trim().toLowerCase(Locale.ROOT) : resolvedSha;
        List<String> changedFiles = extractStringList(result, "changedFiles",
                job.payload().get("changedFiles"));
        List<String> acceptanceTestCommands = extractStringList(result, "acceptanceTestCommands",
                result.get("commands") != null ? result.get("commands")
                        : job.payload().get("acceptanceTestCommands"));
        String acceptanceTestsRef = firstNonBlank(
                string(result.get("acceptanceTestsRef")),
                string(result.get("previewUrl")),
                job.payloadString("acceptanceTestsRef"));
        String requirementSpecRef = firstNonBlank(
                string(result.get("requirementSpecRef")),
                job.payloadString("requirementSpecRef"),
                item.getItemKey());

        result.put("sourceBranch", sourceBranch);
        if (normalizedSha != null && !normalizedSha.isBlank()) {
            result.put("sourceSha", normalizedSha);
            if (!notBlank(string(result.get("commitSha")))) {
                result.put("commitSha", normalizedSha);
            }
        }
        if (!changedFiles.isEmpty()) {
            result.put("changedFiles", changedFiles);
        }
        if (!acceptanceTestCommands.isEmpty()) {
            result.put("acceptanceTestCommands", acceptanceTestCommands);
        }
        if (acceptanceTestsRef != null) {
            result.put("acceptanceTestsRef", acceptanceTestsRef);
        }
        if (requirementSpecRef != null) {
            result.put("requirementSpecRef", requirementSpecRef);
        }

        transitionChildStateByLabel(project, item, LABEL_VERIFY,
                defaultDoneStateId(project.getId()), job.createdBy());
        Long pending = repository.findPendingReleaseStateId(project.getId()).orElse(null);
        if (pending != null) {
            transitionItemState(project, item, pending, job.createdBy());
        } else {
            Long verify = verificationStateId(project.getId());
            if (verify != null) {
                transitionItemState(project, item, verify, job.createdBy());
            }
        }
        writebackStageEffort(job, project, item, executorName, actualSeconds, effort, now);

        String summary = string(result.get("summary"));
        StringBuilder sb = new StringBuilder(stageHeader(job, executorName, elapsedSeconds(job)));
        sb.append("\n结果：验收通过，工作项转待发布审核");

        if (deliveryCandidateIngress != null) {
            DeliveryCandidateIngress.AiCandidateCommand candidateCommand =
                    new DeliveryCandidateIngress.AiCandidateCommand(
                            project.getId(),
                            item.getId(),
                            job.id(),
                            sourceBranch,
                            normalizedSha,
                            changedFiles,
                            acceptanceTestCommands,
                            acceptanceTestsRef,
                            requirementSpecRef,
                            job.createdBy());
            deliveryCandidateIngress.registerFromAiJob(candidateCommand);
            deliveryCandidateIngress.markSourceUpdatedIfActive(
                    item.getId(), sourceBranch, normalizedSha);
            result.put("registeredInCandidatePool", true);
            sb.append("，已注册进入项目待集成候选池（分支 ").append(sourceBranch)
                    .append("，SHA ").append(shortSha(normalizedSha)).append("）。");
        } else {
            sb.append("。");
        }
        appendSummaryAndResult(sb, summary, result);

        repository.markSucceeded(job.id(), result);
        auditService.appendJobEvent(job, "STAGE_SUCCEEDED",
                "AI 验收通过，工作项已就绪待联合发布",
                auditService.eventData(
                        "stage", Stage.ACCEPTANCE.name(),
                        "sourceBranch", sourceBranch,
                        "sourceSha", normalizedSha,
                        "registeredInCandidatePool", deliveryCandidateIngress != null,
                        "summary", summary));
        auditService.appendWorkItemEvent(item.getId(), "ai_stage_succeeded", null,
                "ACCEPTANCE #" + job.id() + " SUCCEEDED", job.createdBy());
        auditService.addComment(item.getId(), job.createdBy(), sb.toString());
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "completed"),
                "AI 验收完成：" + item.getItemKey(),
                "AI 验收已通过"
                        + (deliveryCandidateIngress != null
                                ? "，已入项目待集成候选池，可前往项目「发布」台发起联合迭代发布。"
                                : "，工作项已转待发布审核。"));

        maybeAutoCreateSingleItemJointIteration(job, project, item);
        return new CompletionOutcome(JobStatus.SUCCEEDED, null, false);
    }

    private CompletionOutcome completeRelease(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        FailureOutcome failure = handleFailure(job, project, item, executorName,
                "AI_STAGE_DEPRECATED",
                "单任务 AI 发布（RELEASE）阶段已停用，请前往项目「发布」台通过联合迭代发布",
                result, false, EffortReport.empty(), now);
        return new CompletionOutcome(failure.status(), null, false);
    }

    private void notifySourceUpdatedIfActive(Job job, WorkItem item, Map<String, Object> result) {
        if (deliveryCandidateIngress == null || item == null) {
            return;
        }
        String sha = resolveSourceSha(job, result);
        if (!isValidSha40(sha)) {
            return;
        }
        String branch = resolveSourceBranch(job, item, result);
        deliveryCandidateIngress.markSourceUpdatedIfActive(
                item.getId(), branch, sha.trim().toLowerCase(Locale.ROOT));
    }

    private void maybeAutoCreateSingleItemJointIteration(Job job, Project project, WorkItem item) {
        if (projectReleasePolicyService == null || jointIterationService == null) {
            return;
        }
        try {
            ProjectReleasePolicy policy =
                    projectReleasePolicyService.getEffectivePolicy(project.getId());
            if (!policy.isAutoCreateSingleItemRelease()) {
                return;
            }
            if (jointIterationRepository != null
                    && jointIterationRepository.findActiveMemberByWorkItemId(item.getId())
                            .isPresent()) {
                return;
            }
            String idempotencyKey = "ai-auto-ji-" + job.id();
            SteadTrackPrincipal actor = new SteadTrackPrincipal(
                    job.createdBy(), "ai-orchestrator", true);
            CreateJointIterationRequest req = new CreateJointIterationRequest(
                    "单任务发布：" + item.getItemKey(),
                    "AI 验收通过后按项目发布策略自动创建的单成员联合迭代集",
                    item.getIterationId(),
                    policy.getDefaultBaseRef(),
                    List.of(item.getId()),
                    true,
                    idempotencyKey);
            var outcome = jointIterationService.create(
                    project.getKey(), req, idempotencyKey, actor);
            if (outcome != null && outcome.detail() != null) {
                Map<String, Object> updatedResult = new LinkedHashMap<>(
                        repository.findJob(job.id()).map(Job::result).orElse(job.result()));
                updatedResult.put("jointIterationId", outcome.detail().id());
                updatedResult.put("jointIterationKey", outcome.detail().jointIterationKey());
                repository.updateResult(job.id(), updatedResult);
                auditService.appendJobEvent(job, "JOINT_ITERATION_AUTO_CREATED",
                        "已按项目策略自动创建单成员联合迭代集 "
                                + outcome.detail().jointIterationKey(),
                        auditService.eventData(
                                "jointIterationId", outcome.detail().id(),
                                "jointIterationKey", outcome.detail().jointIterationKey()));
                auditService.addComment(item.getId(), job.createdBy(),
                        "已按项目发布策略自动创建单成员联合迭代集 "
                                + outcome.detail().jointIterationKey()
                                + "，进入统一发布管道。");
            }
        } catch (RuntimeException ex) {
            log.warn("auto create single-item joint iteration skipped jobId={} itemKey={} err={}",
                    job.id(), item.getItemKey(), ex.getMessage());
        }
    }

    private String resolveSourceBranch(Job job, WorkItem item, Map<String, Object> result) {
        AiJobCommitResolver.InheritedMetadata inherited =
                AiJobCommitResolver.resolveInheritedMetadata(job, result, repository);
        return firstNonBlank(
                string(result.get("sourceBranch")),
                string(result.get("branch")),
                inherited.branch(),
                "agent/" + item.getItemKey());
    }

    private String resolveSourceSha(Job job, Map<String, Object> result) {
        String direct = firstNonBlank(
                string(result.get("sourceSha")),
                string(result.get("commitSha")),
                string(result.get("headSha")),
                string(result.get("commit")));
        if (isValidSha40(direct)) {
            return direct.trim();
        }
        Optional<AiJobCommitResolver.CommitResolution> resolved =
                AiJobCommitResolver.resolveCommitSha(job, repository, null, null);
        if (resolved.isPresent() && notBlank(resolved.get().commitSha())) {
            return resolved.get().commitSha().trim();
        }
        return direct;
    }

    private static boolean isValidSha40(String sha) {
        return sha != null && SHA40_PATTERN.matcher(sha.trim()).matches();
    }

    private static String shortSha(String sha) {
        if (sha == null) {
            return "";
        }
        String trimmed = sha.trim();
        return trimmed.length() <= 12 ? trimmed : trimmed.substring(0, 12);
    }

    private static String firstNonBlank(String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    private static List<String> extractStringList(Map<String, Object> result, String key,
            Object fallback) {
        Object raw = result != null && result.get(key) != null ? result.get(key) : fallback;
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        Set<String> items = new LinkedHashSet<>();
        for (Object item : list) {
            if (item != null) {
                String s = String.valueOf(item).trim();
                if (!s.isEmpty()) {
                    items.add(s);
                }
            }
        }
        return new ArrayList<>(items);
    }

    private CompletionOutcome succeedAndAdvance(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result, String completionNarrative,
            long actualSeconds, EffortReport effort, OffsetDateTime now) {
        WorkItem fresh = workItemMapper.findByIdIncludingDeleted(item.getId());
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        NextDecision decision = decideNext(job, fresh == null ? item : fresh, effective);

        // 在完成当前阶段指纹校验之后、构造下一阶段指纹之前回写阶段工时，
        // 既不影响本阶段预检一致性校验，又让下一阶段继承回写后的最新 estimate_hours 指纹。
        writebackStageEffort(job, project, item, executorName, actualSeconds, effort, now);

        if (decision.auto()) {
            Stage next = decision.nextStage();
            result.put("nextStage", next.name());
            repository.markSucceeded(job.id(), result);
            auditService.appendJobEvent(job, "STAGE_SUCCEEDED",
                    job.stage().label() + "成功，自动进入下一阶段 " + next.label(),
                    auditService.eventData("stage", job.stage().name(), "nextStage", next.name(),
                            "summary", result.get("summary")));
            auditService.appendWorkItemEvent(item.getId(), "ai_stage_succeeded", null,
                    job.stage().name() + " #" + job.id() + " -> " + next.name(), job.createdBy());
            auditService.addComment(item.getId(), job.createdBy(), completionNarrative);
            auditService.notifyJobStakeholders(project, item, job.createdBy(),
                    AiAuditService.dedupeKey("ai:job", job.id(), "completed"),
                    "AI 阶段完成：" + item.getItemKey() + " " + job.stage().label(),
                    job.stage().label() + "已成功，自动进入下一阶段 " + next.label() + "。");

            WorkItem refreshedAfterWriteback = workItemMapper.findByIdIncludingDeleted(item.getId());
            WorkItem nextItem = refreshedAfterWriteback != null
                    ? refreshedAfterWriteback : (fresh == null ? item : fresh);
            String lastExecutor = AiTargetNodeResolver.firstNonBlank(
                    executorName, job.leaseOwner());
            Map<String, Object> nextPayload = buildNextPayload(job, result, nextItem, effective,
                    next, lastExecutor);
            String autoKey = "auto-" + job.id() + "-" + next.name();
            TriggerMode nextMode = job.triggerMode() == null
                    ? TriggerMode.MANUAL : job.triggerMode();
            boolean nextScheduled = nextMode == TriggerMode.SCHEDULED;
            StringBuilder nextComment = new StringBuilder();
            if (nextScheduled) {
                nextComment.append("定时触发的上一阶段 ").append(job.stage().label())
                        .append(" 成功，自动创建 ").append(next.label())
                        .append("任务（排队中，配置来源 ")
                        .append(job.configSource() == null ? "UNKNOWN"
                                : job.configSource().name())
                        .append("）。");
            } else {
                nextComment.append("上一阶段 ").append(job.stage().label())
                        .append(" 成功，自动创建 ").append(next.label()).append("任务（排队中）。");
            }
            Job nextJob = enqueueJob(project, nextItem, next, autoKey, nextPayload, "STAGE",
                    job.createdBy(),
                    nextScheduled
                            ? "定时任务自动进入下一阶段：" + next.label()
                            : "自动进入下一阶段：" + next.label(),
                    nextComment.toString(),
                    false, nextMode, job.configSource(), false, TargetNodePin.none());
            auditService.appendJobEvent(job, "NEXT_STAGE_QUEUED",
                    "已自动创建下一阶段任务 #" + nextJob.id() + "（" + next.label() + "）",
                    auditService.eventData("nextJobId", nextJob.id(), "nextStage", next.name(),
                            "lastExecutorName", lastExecutor));
            return new CompletionOutcome(JobStatus.SUCCEEDED, nextJob.id(), false);
        }

        result.put("waitingHuman", true);
        result.put("waitingReason", decision.waitingReason());
        if (decision.nextStage() != null) {
            result.put("nextStageCandidate", decision.nextStage().name());
        }
        repository.markWaitingHuman(job.id(), result, decision.errorCode(), decision.message());
        auditService.appendJobEvent(job, "STAGE_SUCCEEDED",
                job.stage().label() + "成功，等待人工处理", auditService.eventData(
                        "stage", job.stage().name(), "waitingReason", decision.waitingReason(),
                        "summary", result.get("summary")));
        auditService.appendJobEvent(job, "STAGE_WAITING_HUMAN", decision.message(),
                auditService.eventData("stage", job.stage().name(),
                        "waitingReason", decision.waitingReason(),
                        "nextStageCandidate", decision.nextStage() == null
                                ? null : decision.nextStage().name()));
        auditService.appendWorkItemEvent(item.getId(), "ai_stage_succeeded", null,
                job.stage().name() + " #" + job.id() + " waiting human", job.createdBy());
        auditService.addComment(item.getId(), job.createdBy(),
                completionNarrative + "\n等待人工：" + decision.message());
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "waiting-human"),
                "AI 阶段完成等待人工：" + item.getItemKey() + " " + job.stage().label(),
                decision.message());
        return new CompletionOutcome(JobStatus.WAITING_HUMAN, null, true);
    }

    // ------------------------------------------------------------------
    // 自动交接（HANDOFF.md）
    // 执行器达到交接阈值时产出 HANDOFF.md 并上报 HANDOFF_READY；平台父任务成功收尾
    // （不调用 succeedAndAdvance），以软调度方式创建同 stage 续接任务（triggerType=HANDOFF），
    // 任意可领取该 stage 的节点均可领取，不写死 targetNode。
    // ------------------------------------------------------------------

    /**
     * 执行器上报 HANDOFF_READY：先校验内容，再判断是否达到交接次数上限，
     * 未超限时父任务标记成功并创建续接任务；幂等键 {@code handoff-<jobId>-<n>}。
     */
    private CompletionOutcome handleHandoffReady(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result) {
        String content = stringOrEmpty(result.get("handoffContent"));
        int contentBytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (content.isBlank() || contentBytes > HANDOFF_CONTENT_MAX_LENGTH) {
            String reason = content.isBlank() ? "empty_content" : "too_large_content";
            result.put("handoffMissing", true);
            result.put("handoffMissingReason", reason);
            result.put("handoffMissingDetail", "平台校验 HANDOFF.md 内容失败：" + reason
                    + "（UTF-8 字节数=" + contentBytes + "，上限=" + HANDOFF_CONTENT_MAX_LENGTH + "）");
            return handleHandoffMissing(job, project, item, executorName, result);
        }
        String safeContent = sanitizer.mask(content);
        String sha256 = sanitizer.maskAndTrim(stringOrEmpty(result.get("handoffSha256")), 128);
        int sizeBytes = intValue(result.get("handoffSizeBytes"), 0);
        String branch = stringOrEmpty(result.get("branch")).trim();
        if (branch.isEmpty()) {
            branch = stringOrEmpty(job.payloadString("branch")).trim();
        }
        if (branch.isEmpty()) {
            branch = "agent/" + item.getItemKey();
        }
        String commitSha = stringOrEmpty(result.get("commitSha")).trim();
        if (commitSha.isEmpty()) {
            commitSha = stringOrEmpty(result.get("handoffCommitSha")).trim();
        }
        int turns = intValue(result.get("handoffTurns"), 0);
        int inputCount = intValue(result.get("handoffInputCount"), 0);
        int outputCount = intValue(result.get("handoffOutputCount"), 0);
        int contextCount = intValue(result.get("handoffContextCount"), 0);
        String model = sanitizer.maskAndTrim(stringOrEmpty(result.get("handoffModel")), 128);
        boolean pushed = Boolean.TRUE.equals(boolValue(result.get("handoffPushed")));
        boolean changed = Boolean.TRUE.equals(boolValue(result.get("handoffChanged")));

        String ref = "ai-job-" + job.id() + ":HANDOFF.md";
        int previousCount = intValue(job.payload().get("handoffCount"), 0);
        int nextCount = previousCount + 1;
        int maxCount = Math.max(0, properties.getHandoffMaxCount());

        result.put("handoffReady", true);
        result.put("handoffMissing", false);
        result.put("handoffRef", ref);
        result.put("handoffCount", nextCount);
        result.put("handoffStage", job.stage().name());
        result.put("handoffBranch", branch);
        result.put("handoffCommitSha", commitSha);
        result.put("handoffSha256", sha256);
        result.put("handoffSizeBytes", sizeBytes);
        result.put("handoffTurns", turns);
        result.put("handoffInputCount", inputCount);
        result.put("handoffOutputCount", outputCount);
        result.put("handoffContextCount", contextCount);
        result.put("handoffModel", model);
        result.put("handoffPushed", pushed);
        result.put("handoffChanged", changed);
        result.put("handoffContent", safeContent);

        if (nextCount > maxCount) {
            return handleHandoffLimit(job, project, item, executorName, result, nextCount, maxCount);
        }

        String idempotencyKey = "handoff-" + job.id() + "-" + nextCount;
        Optional<Job> existing = repository.findJobByIdempotencyKey(idempotencyKey);
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        Map<String, Object> payload = buildHandoffPayload(job, item, effective, result, safeContent,
                ref, nextCount, branch, commitSha, sha256, sizeBytes, turns, inputCount,
                outputCount, contextCount, model);
        String message = "CODING 自动交接：任务 #" + job.id() + " 已生成 HANDOFF.md（第 "
                + nextCount + " 次交接，分支 " + branch + "），创建续接任务";

        StringBuilder narrative = new StringBuilder(
                stageHeader(job, executorName, elapsedSeconds(job)));
        narrative.append("\n结果：已生成 HANDOFF.md，平台创建续接任务继续执行（第 ")
                .append(nextCount).append("/").append(maxCount).append(" 次交接，交接引用 ")
                .append(ref).append("）。");
        appendSummaryAndResult(narrative, string(result.get("summary")), result);
        appendField(narrative, "交接分支", branch);
        appendField(narrative, "交接提交", commitSha);
        appendField(narrative, "交接轮次", turns);
        appendField(narrative, "交接上下文 tokens", contextCount);
        appendField(narrative, "交接模型", model);
        auditService.addComment(item.getId(), job.createdBy(), narrative.toString());

        // 必须先 markSucceeded 释放活动槽（uk_ai_job_active_item），再插入续接 QUEUED 任务。
        repository.markSucceeded(job.id(), result);
        Job nextJob;
        if (existing.isPresent()) {
            nextJob = existing.get();
        } else {
            TriggerMode nextMode = job.triggerMode() == null
                    ? TriggerMode.MANUAL : job.triggerMode();
            nextJob = enqueueJob(project, item, job.stage(), idempotencyKey, payload,
                    "HANDOFF", job.createdBy(), message,
                    "自动交接：已创建续接任务（来自任务 #" + job.id() + "，第 " + nextCount
                            + " 次交接，分支 " + branch + "），等待执行器领取。",
                    false, nextMode, job.configSource(), false);
        }
        result.put("handoffNextJobId", nextJob.id());
        repository.updateResult(job.id(), result);

        auditService.appendJobEvent(job, "STAGE_SUCCEEDED",
                "CODING 达到交接点，已生成 HANDOFF.md",
                auditService.eventData(
                        "stage", job.stage().name(),
                        "handoffRef", ref,
                        "handoffCount", nextCount,
                        "handoffSha256", sha256,
                        "handoffSizeBytes", sizeBytes,
                        "handoffBranch", branch,
                        "handoffCommitSha", commitSha,
                        "handoffTurns", turns,
                        "handoffContextCount", contextCount,
                        "handoffModel", model,
                        "summary", result.get("summary")));
        auditService.appendJobEvent(job, "HANDOFF_CONTINUATION_QUEUED",
                "已创建交接续接任务 #" + nextJob.id() + "（第 " + nextCount + " 次交接）",
                auditService.eventData(
                        "stage", job.stage().name(),
                        "nextJobId", nextJob.id(),
                        "handoffFromJobId", job.id(),
                        "handoffRef", ref,
                        "handoffCount", nextCount,
                        "handoffBranch", branch,
                        "handoffCommitSha", commitSha));
        auditService.appendWorkItemEvent(item.getId(), "ai_handoff_queued", null,
                job.stage().name() + " #" + job.id() + " -> #" + nextJob.id()
                        + " handoff " + nextCount,
                job.createdBy());
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "handoff", nextCount),
                "AI 自动交接续接：" + item.getItemKey() + " " + job.stage().label(),
                "任务 #" + job.id() + " 已生成 HANDOFF.md（第 " + nextCount + " 次交接），"
                        + "续接任务 #" + nextJob.id() + " 已入队。");
        log.info("ai handoff continuation queued jobId={} nextJobId={} itemKey={} stage={} count={}",
                job.id(), nextJob.id(), item.getItemKey(), job.stage(), nextCount);
        return new CompletionOutcome(JobStatus.SUCCEEDED, nextJob.id(), false);
    }

    /**
     * 执行器达到交接阈值但 HANDOFF.md 未就绪：转 WAITING_HUMAN，不自动重试、不自动续接。
     */
    private CompletionOutcome handleHandoffMissing(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result) {
        String reason = stringOrEmpty(result.get("handoffMissingReason")).trim();
        if (reason.isEmpty()) {
            reason = "missing";
        }
        String detail = sanitizer.maskAndTrim(
                stringOrEmpty(result.get("handoffMissingDetail")), 500);
        int turns = intValue(result.get("handoffTurns"), 0);
        int inputCount = intValue(result.get("handoffInputCount"), 0);
        int outputCount = intValue(result.get("handoffOutputCount"), 0);
        int contextCount = intValue(result.get("handoffContextCount"), 0);
        String model = sanitizer.maskAndTrim(stringOrEmpty(result.get("handoffModel")), 128);
        String branch = stringOrEmpty(result.get("branch")).trim();
        String commitSha = stringOrEmpty(result.get("commitSha")).trim();
        boolean pushed = Boolean.TRUE.equals(boolValue(result.get("handoffPushed")));
        boolean changed = Boolean.TRUE.equals(boolValue(result.get("handoffChanged")));
        String message = "任务 #" + job.id() + " 达到交接阈值但 HANDOFF.md 未就绪（" + reason
                + "），未自动创建续接任务，等待人工处理";

        result.remove("handoffContent");
        result.put("handoffReady", false);
        result.put("handoffMissing", true);
        result.put("handoffMissingReason", reason);
        result.put("handoffMissingDetail", detail);
        result.put("handoffStage", job.stage().name());
        result.put("handoffBranch", branch);
        result.put("handoffCommitSha", commitSha);
        result.put("handoffTurns", turns);
        result.put("handoffInputCount", inputCount);
        result.put("handoffOutputCount", outputCount);
        result.put("handoffContextCount", contextCount);
        result.put("handoffModel", model);
        result.put("handoffPushed", pushed);
        result.put("handoffChanged", changed);
        result.put("waitingHuman", true);
        result.put("waitingReason", "HANDOFF_MISSING");

        repository.markWaitingHuman(job.id(), result, "HANDOFF_MISSING", message);
        auditService.appendJobEvent(job, "HANDOFF_MISSING", message, auditService.eventData(
                "stage", job.stage().name(),
                "handoffMissingReason", reason,
                "handoffMissingDetail", detail,
                "handoffTurns", turns,
                "handoffContextCount", contextCount,
                "handoffModel", model,
                "branch", branch,
                "commitSha", commitSha,
                "waitingReason", "HANDOFF_MISSING"));
        auditService.appendJobEvent(job, "STAGE_WAITING_HUMAN", message, auditService.eventData(
                "stage", job.stage().name(),
                "waitingReason", "HANDOFF_MISSING"));
        auditService.appendWorkItemEvent(item.getId(), "ai_handoff_missing", null,
                job.stage().name() + " #" + job.id() + " HANDOFF_MISSING " + reason,
                job.createdBy());

        StringBuilder narrative = new StringBuilder(
                stageHeader(job, executorName, elapsedSeconds(job)));
        narrative.append("\n结果：").append(message).append("。");
        if (!detail.isBlank()) {
            narrative.append("\n交接诊断：").append(detail);
        }
        appendSummaryAndResult(narrative, string(result.get("summary")), result);
        auditService.addComment(item.getId(), job.createdBy(), narrative.toString());
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "handoff-missing"),
                "AI 交接未就绪等待人工：" + item.getItemKey() + " " + job.stage().label(),
                message + "。");
        log.info("ai handoff missing jobId={} itemKey={} stage={} reason={}",
                job.id(), item.getItemKey(), job.stage(), reason);
        return new CompletionOutcome(JobStatus.WAITING_HUMAN, null, true);
    }

    /**
     * 交接次数超过 {@code steadtrack.ai.handoff-max-count}：不再创建续接任务，转 WAITING_HUMAN。
     */
    private CompletionOutcome handleHandoffLimit(Job job, Project project, WorkItem item,
            String executorName, Map<String, Object> result, int nextCount, int maxCount) {
        String message = "任务 #" + job.id() + " 自动交接次数已达上限（" + maxCount
                + "，本次为第 " + nextCount + " 次），不再创建续接任务，等待人工处理";
        result.put("handoffLimitReached", true);
        result.put("handoffNextCount", nextCount);
        result.put("handoffMaxCount", maxCount);
        result.put("waitingHuman", true);
        result.put("waitingReason", "HANDOFF_LIMIT_REACHED");

        repository.markWaitingHuman(job.id(), result, "HANDOFF_LIMIT_REACHED", message);
        auditService.appendJobEvent(job, "HANDOFF_LIMIT_REACHED", message, auditService.eventData(
                "stage", job.stage().name(),
                "handoffCount", intValue(result.get("handoffCount"), 0),
                "handoffNextCount", nextCount,
                "handoffMaxCount", maxCount,
                "handoffRef", result.get("handoffRef"),
                "handoffBranch", result.get("handoffBranch"),
                "handoffCommitSha", result.get("handoffCommitSha"),
                "waitingReason", "HANDOFF_LIMIT_REACHED"));
        auditService.appendJobEvent(job, "STAGE_WAITING_HUMAN", message, auditService.eventData(
                "stage", job.stage().name(),
                "waitingReason", "HANDOFF_LIMIT_REACHED"));
        auditService.appendWorkItemEvent(item.getId(), "ai_handoff_limit_reached", null,
                job.stage().name() + " #" + job.id() + " handoff " + nextCount + "/" + maxCount,
                job.createdBy());

        StringBuilder narrative = new StringBuilder(
                stageHeader(job, executorName, elapsedSeconds(job)));
        narrative.append("\n结果：").append(message).append("。");
        appendSummaryAndResult(narrative, string(result.get("summary")), result);
        auditService.addComment(item.getId(), job.createdBy(), narrative.toString());
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "handoff-limit"),
                "AI 自动交接达上限等待人工：" + item.getItemKey() + " " + job.stage().label(),
                message + "。");
        log.info("ai handoff limit reached jobId={} itemKey={} nextCount={} maxCount={}",
                job.id(), item.getItemKey(), nextCount, maxCount);
        return new CompletionOutcome(JobStatus.WAITING_HUMAN, null, true);
    }

    /**
     * 构造交接续接任务载荷：清理瞬态/旧交接字段，不写死 targetNode，携带 HANDOFF 内容与引用。
     */
    private Map<String, Object> buildHandoffPayload(Job job, WorkItem item,
            EffectiveConfig effective, Map<String, Object> result, String content, String ref,
            int nextCount, String branch, String commitSha, String sha256, int sizeBytes,
            int turns, int inputCount, int outputCount, int contextCount, String model) {
        Map<String, Object> payload = new LinkedHashMap<>(job.payload());
        stripTransientPayloadFields(payload);
        stripHandoffPayloadFields(payload);
        payload.put("stage", job.stage().name());
        payload.put("triggerType", "HANDOFF");
        payload.put("triggerMode", job.triggerMode() == null
                ? TriggerMode.MANUAL.name() : job.triggerMode().name());
        payload.put("scheduledStart", false);
        if (job.configSource() != null) {
            payload.put("configSource", job.configSource().name());
        } else {
            payload.remove("configSource");
        }
        payload.put("attempt", 1);
        payload.put("autoRetryCount", 0);
        payload.put("previousJobId", job.id());
        payload.put("itemFingerprint", fingerprint.itemFingerprint(item));
        payload.put("branch", branch);
        String originalBaseBranch = stringOrEmpty(job.payloadString("baseBranch")).trim();
        payload.put("baseBranch", originalBaseBranch.isEmpty()
                ? configService.projectBaseBranch(job.projectId(), "main")
                : originalBaseBranch);
        String workspacePath = configService.projectWorkspacePath(job.projectId());
        if (workspacePath != null) {
            payload.put("workspacePath", workspacePath);
        } else {
            payload.remove("workspacePath");
        }
        PrecheckRules rules = effective == null || effective.precheckRules() == null
                ? PrecheckRules.defaults() : effective.precheckRules();
        payload.put("repositoryUrl", rules.repositoryUrl());
        payload.put("gitlabProjectId", rules.gitlabProjectId());
        payload.put("previewUrlTemplate", rules.previewUrlTemplate());
        payload.put("releaseRequireApproval",
                effective != null && effective.releaseRequireApproval());
        payload.put("autoMerge", false);
        payload.put("handoffFromJobId", job.id());
        payload.put("handoffRef", ref);
        payload.put("handoffCount", nextCount);
        payload.put("handoffContent", content);
        payload.put("handoffSha256", sha256);
        payload.put("handoffSizeBytes", sizeBytes);
        payload.put("handoffBranch", branch);
        payload.put("handoffCommitSha", commitSha);
        payload.put("handoffTurns", turns);
        payload.put("handoffInputCount", inputCount);
        payload.put("handoffOutputCount", outputCount);
        payload.put("handoffContextCount", contextCount);
        payload.put("handoffModel", model);
        payload.put("handoffStage", job.stage().name());
        payload.put("handoffPushed", Boolean.TRUE.equals(boolValue(result.get("handoffPushed"))));
        payload.put("handoffChanged", Boolean.TRUE.equals(boolValue(result.get("handoffChanged"))));
        return payload;
    }

    private void stripTransientPayloadFields(Map<String, Object> payload) {
        for (String field : TRANSIENT_PAYLOAD_FIELDS) {
            payload.remove(field);
        }
        AiJobTiming.clearApprovalTimingFields(payload);
    }

    private void stripHandoffPayloadFields(Map<String, Object> payload) {
        for (String field : HANDOFF_PAYLOAD_FIELDS) {
            payload.remove(field);
        }
    }

    // ------------------------------------------------------------------
    // 失败、重试、超时
    // ------------------------------------------------------------------

    public FailureOutcome onStageFail(Job job, Project project, WorkItem item, String executorName,
            String errorCode, String errorMessage, Map<String, Object> rawResult, String logTail,
            boolean retryable) {
        return onStageFail(job, project, item, executorName, errorCode, errorMessage, rawResult,
                logTail, retryable, EffortReport.empty());
    }

    /**
     * 阶段失败回调：根据重试策略安排自动重试或标记失败，并对 CODING/TESTING/ACCEPTANCE
     * 回写当前 attempt 阶段工时。
     */
    public FailureOutcome onStageFail(Job job, Project project, WorkItem item, String executorName,
            String errorCode, String errorMessage, Map<String, Object> rawResult, String logTail,
            boolean retryable, EffortReport effortReport) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> result = prepareResult(rawResult, null, logTail, executorName);
        if (job.cancelRequested()) {
            finalizeCancel(job, project, item, job.cancellationReason(), job.createdBy(),
                    Boolean.TRUE.equals(boolValue(job.payload().get("humanHandled"))));
            return new FailureOutcome(JobStatus.CANCELED, job.attempt(), null);
        }
        EffortReport effectiveEffort = resolveEffortReport(effortReport, rawResult);
        return handleFailure(job, project, item, executorName, errorCode, errorMessage, result,
                retryable, effectiveEffort, now);
    }

    private FailureOutcome handleFailure(Job job, Project project, WorkItem item,
            String executorName, String errorCode, String errorMessage,
            Map<String, Object> preparedResult, boolean retryable,
            EffortReport effortReport, OffsetDateTime now) {
        long actualSeconds = resolveActualSeconds(job,
                effortReport == null ? null : effortReport.actualSeconds(), now);
        boolean regentJob = isRegentJob(job);
        String rawUpper = sanitizeRawErrorCode(errorCode);
        String code;
        String codeNormalized;
        if (regentJob) {
            // REGENT：错误码原文存储（不强枚举、不截断到 32，仅 DB 列宽 64）
            code = errorCode == null || errorCode.isBlank()
                    ? "AI_STAGE_FAILED" : errorCode.trim();
            codeNormalized = normalizeErrorCode(errorCode);
        } else {
            code = normalizeErrorCode(errorCode);
            codeNormalized = code;
        }
        String columnCode = code.length() > 64 ? code.substring(0, 64) : code;
        boolean legacyAlias = !regentJob && rawUpper != null && !rawUpper.equals(code);
        String message = sanitizer.maskAndTrim(
                errorMessage == null || errorMessage.isBlank()
                        ? "AI 阶段执行失败" : errorMessage, 2000);
        Map<String, Object> result = new LinkedHashMap<>(preparedResult);
        result.put("errorCode", code);
        if (regentJob) {
            result.put("errorCodeNormalized", codeNormalized);
        }
        if (legacyAlias) {
            result.put("rawErrorCode", rawUpper);
            result.put("legacyErrorCodeAlias", true);
            log.info("ai legacy conflict error code normalized jobId={} rawCode={} canonical={}",
                    job.id(), rawUpper, code);
        }
        result.put("errorMessage", message);
        result.put("retryable", retryable);
        result.put("stage", job.stage().name());

        // REGENT CANCELED：取消终态（非 FAILED），不重试
        if (regentJob && code.toUpperCase(java.util.Locale.ROOT).startsWith("CANCELED")
                || (regentJob && code.toUpperCase(java.util.Locale.ROOT).startsWith("CANCELLED"))) {
            result.put("executorCancelAcked", true);
            repository.markCanceled(job.id(), result, message);
            auditService.appendJobEvent(job, "STAGE_CANCELED",
                    job.stage().label() + "已取消（" + code + "）：" + message,
                    auditService.eventData("stage", job.stage().name(), "errorCode", code,
                            "attempt", job.attempt()));
            auditService.appendWorkItemEvent(item.getId(), "ai_stage_canceled", null,
                    job.stage().name() + " #" + job.id() + " " + code, job.createdBy());
            auditService.addComment(item.getId(), job.createdBy(),
                    stageHeader(job, executorName, elapsedSeconds(job))
                            + "\n结果：执行器已取消任务（" + code + "）。");
            writebackStageEffort(job, project, item, executorName, actualSeconds, effortReport,
                    now);
            return new FailureOutcome(JobStatus.CANCELED, job.attempt(), null);
        }

        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        int autoCount = job.autoRetryCount();
        int maxRetries = Math.max(0, effective.maxRetries());
        boolean humanHandled = Boolean.TRUE.equals(boolValue(job.payload().get("humanHandled")));
        boolean canceledCode = code.toUpperCase(java.util.Locale.ROOT).startsWith("CANCELED")
                || code.toUpperCase(java.util.Locale.ROOT).startsWith("CANCELLED");
        boolean canAutoRetry = regentJob
                ? retryable && !canceledCode && !humanHandled && autoCount < maxRetries
                : retryable && !isNonRetryable(code) && !humanHandled && autoCount < maxRetries;

        if (canAutoRetry) {
            int nextAuto = autoCount + 1;
            int newAttempt = job.attempt() + 1;
            long backoffSeconds = regentJob ? regentBackoffSeconds(autoCount)
                    : backoffSeconds(autoCount);
            OffsetDateTime nextAttemptAt = OffsetDateTime.now(SHANGHAI)
                    .plusSeconds(backoffSeconds);
            Map<String, Object> payload = new LinkedHashMap<>(job.payload());
            payload.put("attempt", newAttempt);
            payload.put("autoRetryCount", nextAuto);
            payload.put("lastErrorCode", code);
            payload.put("lastErrorMessage", message);
            AiJobCommitResolver.InheritedMetadata inherited =
                    AiJobCommitResolver.resolveInheritedMetadata(job, result, repository);
            if (inherited.commitSha() != null
                    && AiJobCommitResolver.extractCommitShaFromMap(payload) == null) {
                payload.put("commitSha", inherited.commitSha());
            }
            if (inherited.baseSha() != null
                    && AiJobCommitResolver.extractBaseShaFromMap(payload) == null) {
                payload.put("baseSha", inherited.baseSha());
            }
            // 新 attempt 重新计时，清理上一 attempt 的审批等待/恢复字段；仅保留仍然有效的显式人工硬绑定。
            AiJobTiming.clearApprovalTimingFields(payload);
            TargetNodePin retainedPin = resolveRetainedPinForRequeue(job, payload, now);
            // 若回写前工作项指纹与任务记录一致，则在回写阶段工时后同步刷新指纹，
            // 避免因本次失败回调更新 estimate_hours 导致下次重试完成时误触发 AI_RECHECK_REQUIRED；
            // 若回写前指纹已漂移（如人工修改了需求内容），则保留旧指纹不掩盖变更。
            WorkItem beforeWriteback = workItemMapper.findByIdIncludingDeleted(item.getId());
            boolean fingerprintValidBeforeWriteback = isFingerprintValid(job,
                    beforeWriteback == null ? item : beforeWriteback);
            writebackStageEffort(job, project, item, executorName, actualSeconds, effortReport, now);
            if (fingerprintValidBeforeWriteback) {
                WorkItem afterWriteback = workItemMapper.findByIdIncludingDeleted(item.getId());
                if (afterWriteback != null) {
                    payload.put("itemFingerprint", fingerprint.itemFingerprint(afterWriteback));
                }
            }
            repository.updateResult(job.id(), result);
            repository.markQueuedForRetryWithPin(job.id(), sanitizer.maskMap(payload), newAttempt,
                    nextAttemptAt, retainedPin);
            if (regentJob) {
                // T-23 重试亲和：优先原节点；无 workspace 且 >=3 次后放开；有 workspace 永不放开
                repository.updateRetryAffinity(job.id(), job.leaseOwner(), nextAuto, true);
                Map<String, Object> retryPayload = new LinkedHashMap<>(payload);
                retryPayload.put("inputs", buildPromptInputs(retryPayload));
                retryPayload.put("prompt", renderPrompt(job.stage(), retryPayload, result,
                        Boolean.TRUE.equals(boolValue(job.payload().get("includeAbsoluteDocPaths")))));
                repository.updatePayload(job.id(), sanitizer.maskMap(retryPayload));
            }
            auditService.appendJobEvent(job, "RETRY_SCHEDULED",
                    "阶段失败（" + code + "）：" + message + "；安排自动重试 " + nextAuto + "/"
                            + maxRetries + "，退避 " + backoffSeconds + " 秒",
                    auditService.eventData(
                            "stage", job.stage().name(),
                            "errorCode", code,
                            "errorMessage", message,
                            "autoRetryCount", nextAuto,
                            "maxRetries", maxRetries,
                            "attempt", newAttempt,
                            "backoffSeconds", backoffSeconds,
                            "nextAttemptAt", nextAttemptAt.toString()));
            auditService.appendWorkItemEvent(item.getId(), "ai_stage_retry", null,
                    job.stage().name() + " #" + job.id() + " retry " + nextAuto + "/" + maxRetries,
                    job.createdBy());
            recordChildRetry(project, item, job, code, nextAuto, maxRetries, job.createdBy());
            StringBuilder sb = new StringBuilder(stageHeader(job, executorName,
                    elapsedSeconds(job)));
            sb.append("\n结果：执行失败（").append(code).append("）：").append(message);
            sb.append("\n已安排自动重试 ").append(nextAuto).append("/").append(maxRetries)
                    .append("，第 ").append(newAttempt).append(" 次尝试，退避 ")
                    .append(backoffSeconds).append(" 秒（计划 ")
                    .append(nextAttemptAt).append("）。");
            auditService.addComment(item.getId(), job.createdBy(), sb.toString());
            auditService.notifyJobStakeholders(project, item, job.createdBy(),
                    AiAuditService.dedupeKey("ai:job", job.id(), "retry", newAttempt),
                    "AI 阶段失败，将自动重试：" + item.getItemKey() + " " + job.stage().label(),
                    "错误：" + message + "；自动重试 " + nextAuto + "/" + maxRetries + "。");
            return new FailureOutcome(JobStatus.QUEUED, newAttempt, nextAttemptAt);
        }

        repository.markFailed(job.id(), result, columnCode, message);
        auditService.appendJobEvent(job, "STAGE_FAILED",
                job.stage().label() + "失败（" + code + "）：" + message,
                auditService.eventData(
                        "stage", job.stage().name(),
                        "errorCode", code,
                        "errorMessage", message,
                        "attempt", job.attempt(),
                        "autoRetryCount", autoCount,
                        "retryable", retryable));
        auditService.appendWorkItemEvent(item.getId(), "ai_stage_failed", null,
                job.stage().name() + " #" + job.id() + " " + code, job.createdBy());
        fallbackToDoingOnFailure(project, item, job, executorName);
        recordChildFailure(project, item, job, code, message, "ai_stage_failed", job.createdBy());
        StringBuilder sb = new StringBuilder(stageHeader(job, executorName, elapsedSeconds(job)));
        sb.append("\n结果：执行失败（").append(code).append("）：").append(message);
        if (autoCount > 0) {
            sb.append("\n已自动重试 ").append(autoCount).append(" 次，仍未成功。");
        }
        sb.append("\n请人工重试或人工接管。");
        auditService.addComment(item.getId(), job.createdBy(), sb.toString());
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "failed", job.attempt()),
                "AI 阶段失败：" + item.getItemKey() + " " + job.stage().label(),
                "任务 #" + job.id() + " 执行失败（" + code + "）：" + message);
        log.info("ai job failed jobId={} itemKey={} stage={} code={}", job.id(),
                item.getItemKey(), job.stage(), code);
        writebackStageEffort(job, project, item, executorName, actualSeconds, effortReport, now);
        return new FailureOutcome(JobStatus.FAILED, job.attempt(), null);
    }

    /** 租约过期回收：未超 attempt 上限立即重新入队，否则标记失败。 */
    public FailureOutcome onLeaseExpired(Job job, Project project, WorkItem item) {
        if (job.cancelRequested()) {
            finalizeCancel(job, project, item, job.cancellationReason(), job.createdBy(),
                    Boolean.TRUE.equals(boolValue(job.payload().get("humanHandled"))));
            return new FailureOutcome(JobStatus.CANCELED, job.attempt(), null);
        }
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        int maxRetries = Math.max(0, effective.maxRetries());
        String message = "执行器租约过期（未收到心跳），任务被回收";
        if (job.attempt() <= maxRetries) {
            int newAttempt = job.attempt() + 1;
            OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
            Map<String, Object> payload = new LinkedHashMap<>(job.payload());
            payload.put("attempt", newAttempt);
            payload.put("lastErrorCode", "AI_LEASE_EXPIRED");
            payload.put("lastErrorMessage", message);
            // 租约回收同样开启新 attempt，清理旧审批计时字段；仅保留仍然有效的显式人工硬绑定。
            AiJobTiming.clearApprovalTimingFields(payload);
            TargetNodePin retainedPin = resolveRetainedPinForRequeue(job, payload, now);
            Map<String, Object> result = new LinkedHashMap<>(job.result());
            result.put("errorCode", "AI_LEASE_EXPIRED");
            result.put("errorMessage", message);
            result.put("leaseExpired", true);
            repository.updateResult(job.id(), result);
            repository.markQueuedForRetryWithPin(job.id(), sanitizer.maskMap(payload), newAttempt,
                    now, retainedPin);
            auditService.appendJobEvent(job, "LEASE_EXPIRED",
                    "执行器租约过期，任务重新入队（第 " + newAttempt + " 次尝试）",
                    auditService.eventData("stage", job.stage().name(), "attempt", newAttempt,
                            "leaseOwner", job.leaseOwner()));
            auditService.appendWorkItemEvent(item.getId(), "ai_job_lease_expired", null,
                    "#" + job.id() + " attempt " + newAttempt, job.createdBy());
            auditService.addComment(item.getId(), job.createdBy(),
                    stageHeader(job, job.leaseOwner() == null ? "未知执行器" : job.leaseOwner(),
                            elapsedSeconds(job))
                            + "\n结果：执行器租约过期，回收任务并重新入队（第 " + newAttempt
                            + " 次尝试），不重复创建分支/MR。");
            auditService.notifyJobStakeholders(project, item, job.createdBy(),
                    AiAuditService.dedupeKey("ai:job", job.id(), "lease-expired", newAttempt),
                    "AI 任务租约过期回收：" + item.getItemKey(),
                    "任务 #" + job.id() + " 将重新入队（第 " + newAttempt + " 次尝试）。");
            return new FailureOutcome(JobStatus.QUEUED, newAttempt, now);
        }
        Map<String, Object> result = new LinkedHashMap<>(job.result());
        result.put("errorCode", "AI_LEASE_EXPIRED");
        result.put("errorMessage", message + "，且已超过重试上限");
        result.put("leaseExpired", true);
        repository.markFailed(job.id(), result, "AI_LEASE_EXPIRED",
                message + "，且已超过重试上限");
        auditService.appendJobEvent(job, "LEASE_EXPIRED",
                "执行器租约过期且超过重试上限，标记失败",
                auditService.eventData("stage", job.stage().name(), "attempt", job.attempt(),
                        "leaseOwner", job.leaseOwner()));
        auditService.appendJobEvent(job, "STAGE_FAILED",
                job.stage().label() + "失败（AI_LEASE_EXPIRED）", auditService.eventData(
                        "stage", job.stage().name(), "errorCode", "AI_LEASE_EXPIRED"));
        auditService.appendWorkItemEvent(item.getId(), "ai_stage_failed", null,
                job.stage().name() + " #" + job.id() + " AI_LEASE_EXPIRED", job.createdBy());
        fallbackToDoingOnFailure(project, item, job,
                job.leaseOwner() == null ? "未知执行器" : job.leaseOwner());
        recordChildFailure(project, item, job, "AI_LEASE_EXPIRED",
                message + "，且已超过重试上限", "ai_stage_failed", job.createdBy());
        auditService.addComment(item.getId(), job.createdBy(),
                stageHeader(job, job.leaseOwner() == null ? "未知执行器" : job.leaseOwner(),
                        elapsedSeconds(job))
                        + "\n结果：执行器租约过期且超过重试上限，任务失败，请人工重试或接管。");
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "failed", job.attempt()),
                "AI 阶段失败：" + item.getItemKey() + " " + job.stage().label(),
                "任务 #" + job.id() + " 租约过期且超过重试上限。");
        return new FailureOutcome(JobStatus.FAILED, job.attempt(), null);
    }

    /** 阶段超时：标记失败并通知，不再自动重试，同时回写本 attempt 实际耗时。 */
    public FailureOutcome onStageTimeout(Job job, Project project, WorkItem item,
            int timeoutSeconds) {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        long actualSeconds = resolveActualSeconds(job, null, now);
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        int effectiveTimeout = timeoutSeconds > 0
                ? timeoutSeconds : effective.stageTimeoutSeconds();
        String message = "阶段执行超时（超过 " + effectiveTimeout + " 秒）";
        Map<String, Object> result = new LinkedHashMap<>(job.result());
        result.put("errorCode", "AI_TIMEOUT");
        result.put("errorMessage", message);
        result.put("timeoutSeconds", effectiveTimeout);
        result.put("stage", job.stage().name());
        repository.markFailed(job.id(), result, "AI_TIMEOUT", message);
        auditService.appendJobEvent(job, "STAGE_TIMEOUT", message, auditService.eventData(
                "stage", job.stage().name(), "timeoutSeconds", effectiveTimeout,
                "attempt", job.attempt()));
        auditService.appendJobEvent(job, "STAGE_FAILED",
                job.stage().label() + "失败（AI_TIMEOUT）：" + message,
                auditService.eventData("stage", job.stage().name(), "errorCode", "AI_TIMEOUT"));
        auditService.appendWorkItemEvent(item.getId(), "ai_stage_timeout", null,
                job.stage().name() + " #" + job.id() + " timeout", job.createdBy());
        fallbackToDoingOnFailure(project, item, job,
                job.leaseOwner() == null ? "未知执行器" : job.leaseOwner());
        recordChildFailure(project, item, job, "AI_TIMEOUT", message, "ai_stage_timeout",
                job.createdBy());
        auditService.addComment(item.getId(), job.createdBy(),
                stageHeader(job, job.leaseOwner() == null ? "未知执行器" : job.leaseOwner(),
                        elapsedSeconds(job))
                        + "\n结果：阶段执行超时（" + effectiveTimeout
                        + " 秒），任务失败，请人工重试或接管。");
        auditService.notifyJobStakeholders(project, item, job.createdBy(),
                AiAuditService.dedupeKey("ai:job", job.id(), "failed", job.attempt()),
                "AI 阶段超时失败：" + item.getItemKey() + " " + job.stage().label(),
                "任务 #" + job.id() + "：" + message + "。");
        writebackStageEffort(job, project, item, job.leaseOwner(), actualSeconds,
                EffortReport.empty(), now);
        return new FailureOutcome(JobStatus.FAILED, job.attempt(), null);
    }

    // ------------------------------------------------------------------
    // 取消与人工接管
    // ------------------------------------------------------------------

    /** 立即取消（QUEUED/WAITING_APPROVAL）或执行器安全点取消后的最终收敛。 */
    public void finalizeCancel(Job job, Project project, WorkItem item, String reason,
            long actorId, boolean humanHandled) {
        String safeReason = sanitizer.maskAndTrim(
                reason == null || reason.isBlank()
                        ? (humanHandled ? "人工接管" : "用户取消任务") : reason, 500);
        Map<String, Object> result = new LinkedHashMap<>(job.result());
        if (humanHandled) {
            result.put("humanHandled", true);
            result.put("takenOverBy", actorId);
        } else {
            result.put("canceled", true);
        }
        repository.markCanceled(job.id(), result, safeReason);
        String message = humanHandled
                ? "任务已人工接管并取消：" + safeReason
                : "任务已取消：" + safeReason;
        auditService.appendJobEvent(job, "JOB_CANCELED", message, auditService.eventData(
                "stage", job.stage().name(),
                "reason", safeReason,
                "humanHandled", humanHandled,
                "actorId", actorId,
                "previousStatus", job.status().name()));
        auditService.appendWorkItemEvent(item.getId(), "ai_job_canceled", null,
                job.stage().name() + " #" + job.id() + (humanHandled ? " human takeover" : " canceled"),
                actorId);
        recordChildCancellation(project, item, job, safeReason, actorId, humanHandled);
        auditService.addComment(item.getId(), actorId,
                stageHeader(job, job.leaseOwner() == null ? "人工处理" : job.leaseOwner(),
                        elapsedSeconds(job))
                        + "\n结果：" + (humanHandled ? "已人工接管，当前任务取消" : "任务已取消")
                        + "（原因：" + safeReason + "），不再自动推进后续阶段。");
        auditService.notifyJobStakeholders(project, item, actorId,
                AiAuditService.dedupeKey("ai:job", job.id(), "canceled"),
                (humanHandled ? "AI 任务已人工接管：" : "AI 任务已取消：") + item.getItemKey(),
                "任务 #" + job.id() + "：" + safeReason);
    }

    /** FAILED 任务人工接管：转为 WAITING_HUMAN 并标记人工处理，不再自动推进。 */
    public JobStatus finalizeTakeover(Job job, Project project, WorkItem item, long actorId,
            String reason) {
        if (job.status() == JobStatus.FAILED) {
            String safeReason = sanitizer.maskAndTrim(
                    reason == null || reason.isBlank() ? "人工接管" : reason, 500);
            Map<String, Object> result = new LinkedHashMap<>(job.result());
            result.put("humanHandled", true);
            result.put("takenOverBy", actorId);
            result.put("takeoverReason", safeReason);
            repository.markWaitingHuman(job.id(), result, job.errorCode(), job.errorMessage());
            auditService.appendJobEvent(job, "HUMAN_TAKEOVER",
                    "人工接管失败任务，后续不再自动推进：" + safeReason,
                    auditService.eventData("stage", job.stage().name(), "actorId", actorId,
                            "reason", safeReason, "previousStatus", "FAILED"));
            auditService.appendWorkItemEvent(item.getId(), "ai_human_takeover", null,
                    job.stage().name() + " #" + job.id() + " " + safeReason, actorId);
            auditService.addComment(item.getId(), actorId,
                    stageHeader(job, "人工接管", elapsedSeconds(job))
                            + "\n结果：人工接管（" + safeReason + "），不再自动推进后续阶段。");
            auditService.notifyJobStakeholders(project, item, actorId,
                    AiAuditService.dedupeKey("ai:job", job.id(), "takeover"),
                    "AI 任务已人工接管：" + item.getItemKey(),
                    "任务 #" + job.id() + " 已人工接管：" + safeReason);
            return JobStatus.WAITING_HUMAN;
        }
        if (job.status() == JobStatus.QUEUED || job.status() == JobStatus.WAITING_APPROVAL) {
            finalizeCancel(job, project, item, reason, actorId, true);
            return JobStatus.CANCELED;
        }
        return job.status();
    }

    // ------------------------------------------------------------------
    // 下一阶段决策与 payload 白名单
    // ------------------------------------------------------------------

    private NextDecision decideNext(Job job, WorkItem freshItem, EffectiveConfig effective) {
        if (freshItem.getDeletedAt() != null) {
            return NextDecision.wait(null, "AI_RECHECK_REQUIRED", "工作项已删除，停止自动推进");
        }
        WorkflowState currentState = freshItem.getStateId() == null ? null
                : workflowStateMapper.findById(freshItem.getStateId(), freshItem.getProjectId());
        String category = currentState == null ? null : currentState.getCategory();
        if (isTerminalCategory(category)) {
            return NextDecision.wait(null, "AI_RECHECK_REQUIRED", "工作项已处于终态，停止自动推进");
        }
        if (!effective.enabled()) {
            return NextDecision.wait(null, "AI_PROJECT_DISABLED", "项目 AI 自动化已关闭，等待人工处理");
        }
        Stage next = null;
        for (Stage candidate : Stage.ORDER) {
            if (candidate.ordinal() > job.stage().ordinal()
                    && effective.stageEnabled(candidate)) {
                next = candidate;
                break;
            }
        }
        if (next == null) {
            return NextDecision.waitPlain(null, "NO_NEXT_STAGE", "无后续已启用阶段，等待人工处理");
        }
        if (!effective.autoAdvance()) {
            return NextDecision.waitPlain(next, "AUTO_ADVANCE_DISABLED",
                    "等待人工确认后触发下一阶段：" + next.label());
        }
        String expected = job.payloadString("itemFingerprint");
        String actual = fingerprint.itemFingerprint(freshItem);
        if (expected == null || expected.isBlank() || !expected.equals(actual)) {
            return NextDecision.wait(next, "AI_RECHECK_REQUIRED",
                    "工作项内容已变更，预检已失效，请重新预检后手动触发下一阶段");
        }
        return NextDecision.auto(next);
    }

    private Map<String, Object> buildNextPayload(Job job, Map<String, Object> stageResult,
            WorkItem item, EffectiveConfig effective, Stage next, String lastExecutorName) {
        AiJobCommitResolver.InheritedMetadata inherited =
                AiJobCommitResolver.resolveInheritedMetadata(job, stageResult, repository);
        Map<String, Object> payload = new LinkedHashMap<>(job.payload());
        stripTransientPayloadFields(payload);
        stripHandoffPayloadFields(payload);
        payload.put("stage", next.name());
        payload.put("triggerType", "STAGE");
        payload.put("triggerMode", job.triggerMode() == null
                ? TriggerMode.MANUAL.name() : job.triggerMode().name());
        payload.put("scheduledStart", false);
        if (job.configSource() != null) {
            payload.put("configSource", job.configSource().name());
        } else {
            payload.remove("configSource");
        }
        payload.put("attempt", 1);
        payload.put("autoRetryCount", 0);
        payload.put("previousJobId", job.id());
        if (lastExecutorName != null && !lastExecutorName.isBlank()) {
            payload.put("lastExecutorName", lastExecutorName.trim());
        }
        payload.put("itemFingerprint", fingerprint.itemFingerprint(item));
        String inheritedBranch = inherited.branch();
        payload.put("branch", inheritedBranch != null ? inheritedBranch : "agent/" + item.getItemKey());
        payload.put("baseBranch", configService.projectBaseBranch(job.projectId(), "main"));
        if (inherited.commitSha() != null) {
            payload.put("commitSha", inherited.commitSha());
        }
        if (inherited.baseSha() != null) {
            payload.put("baseSha", inherited.baseSha());
        }
        String workspacePath = configService.projectWorkspacePath(job.projectId());
        if (workspacePath != null && !workspacePath.isBlank()) {
            payload.put("workspacePath", workspacePath);
            payload.put("workspace", workspacePath);
            payload.put("workspaceHint", workspacePath);
        } else {
            payload.remove("workspacePath");
            payload.remove("workspace");
            payload.remove("workspaceHint");
        }
        payload.remove("agentId");
        payload.remove("feedback");
        payload.remove("mergeApproved");
        payload.remove("approvalSha");
        payload.remove("humanHandled");
        payload.remove("skipPrerequisites");
        payload.remove("lastErrorCode");
        payload.remove("lastErrorMessage");
        payload.remove("takenOverBy");
        payload.remove("takeoverReason");
        payload.remove("cancelRequestedBy");
        payload.remove("transferredFromJobId");
        payload.remove("transferredFromNode");
        payload.remove("transferReason");
        payload.remove("progressSnapshot");
        payload.remove("transferredToJobId");
        payload.remove("transferTargetNode");
        payload.remove("transferredAt");
        // 自动阶段推进严禁继承上一阶段的节点硬绑定或指派字段。
        payload.remove("targetNode");
        payload.remove("assignedBy");
        payload.remove("assignedAt");
        payload.remove("assignReason");
        payload.remove(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON);
        AiJobTiming.clearApprovalTimingFields(payload);
        PrecheckRules rules = effective.precheckRules() == null
                ? PrecheckRules.defaults() : effective.precheckRules();
        payload.put("repositoryUrl", rules.repositoryUrl());
        payload.put("gitlabProjectId", rules.gitlabProjectId());
        payload.put("previewUrlTemplate", rules.previewUrlTemplate());
        payload.put("releaseRequireApproval", effective.releaseRequireApproval());
        payload.put("autoMerge", false);
        if (stageResult != null) {
            if (stageResult.get("changedFiles") instanceof List<?> files && !files.isEmpty()) {
                payload.put("changedFiles", files);
            }
            Object cmds = stageResult.get("acceptanceTestCommands") != null
                    ? stageResult.get("acceptanceTestCommands") : stageResult.get("commands");
            if (cmds instanceof List<?> list && !list.isEmpty()) {
                payload.put("acceptanceTestCommands", list);
            }
            if (stageResult.get("acceptanceTestsRef") != null) {
                payload.put("acceptanceTestsRef", stageResult.get("acceptanceTestsRef"));
            }
            if (stageResult.get("requirementSpecRef") != null) {
                payload.put("requirementSpecRef", stageResult.get("requirementSpecRef"));
            }
            if (stageResult.get("summary") != null) {
                payload.put("previousSummary", string(stageResult.get("summary")));
            }
            if (stageResult.get("artifacts") != null) {
                payload.put("previousArtifacts", stageResult.get("artifacts"));
            }
        }
        payload.put("inputs", buildPromptInputs(payload));
        payload.put("prompt", renderPrompt(next, payload, stageResult, false));
        return payload;
    }

    /** 构建 prompt/inputs 所需的输入摘要（REGENT payload.inputs 保留键）。 */
    private Map<String, Object> buildPromptInputs(Map<String, Object> payload) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("projectKey", payload.get("projectKey"));
        inputs.put("itemKey", payload.get("itemKey"));
        inputs.put("itemType", payload.get("itemType"));
        inputs.put("title", payload.get("itemTitle"));
        inputs.put("description", payload.get("itemDescription"));
        inputs.put("stage", payload.get("stage"));
        inputs.put("attempt", payload.get("attempt"));
        inputs.put("branch", payload.get("branch"));
        inputs.put("baseBranch", payload.get("baseBranch"));
        if (payload.get("acceptanceCriteria") != null) {
            inputs.put("acceptanceCriteria", payload.get("acceptanceCriteria"));
        }
        if (payload.get("previousSummary") != null) {
            inputs.put("previousSummary", payload.get("previousSummary"));
        }
        if (payload.get("previousArtifacts") != null) {
            inputs.put("previousArtifacts", payload.get("previousArtifacts"));
        }
        return inputs;
    }

    @SuppressWarnings("unchecked")
    private String renderPrompt(Stage stage, Map<String, Object> payload,
            Map<String, Object> previousResult, boolean includeAbsoluteDocPaths) {
        String description = string(payload.get("itemDescription"));
        if (description == null) {
            description = "";
        }
        String prevSummary = string(payload.get("previousSummary"));
        if ((prevSummary == null || prevSummary.isBlank()) && previousResult != null) {
            prevSummary = string(previousResult.get("summary"));
        }
        if (prevSummary == null) {
            prevSummary = "";
        }
        List<String> missing = AiJobPromptRenderer.detectMissingDocs(previousResult);
        List<String> criteria = new ArrayList<>();
        if (payload.get("acceptanceCriteria") instanceof List<?> list) {
            for (Object c : list) {
                if (c != null && !String.valueOf(c).isBlank()) {
                    criteria.add(String.valueOf(c));
                }
            }
        }
        Map<String, Object> prevArtifacts = null;
        if (payload.get("previousArtifacts") instanceof Map<?, ?> m) {
            prevArtifacts = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                prevArtifacts.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        String workspace = string(payload.get("workspace"));
        if (workspace == null || workspace.isBlank()) {
            workspace = string(payload.get("workspacePath"));
        }
        AiJobPromptRenderer.PromptInput input = new AiJobPromptRenderer.PromptInput(
                stage,
                string(payload.get("projectKey")),
                string(payload.get("itemKey")),
                string(payload.get("itemTitle")),
                description,
                string(payload.get("branch")),
                string(payload.get("baseBranch")),
                criteria,
                workspace == null ? "" : workspace,
                prevSummary,
                prevArtifacts,
                string(payload.get("transferContext")),
                missing,
                includeAbsoluteDocPaths);
        return promptRenderer.render(input);
    }

    /** 当前任务租约节点是否为 REGENT 方言节点。 */
    private boolean isRegentJob(Job job) {
        if (job == null || job.leaseOwner() == null || job.leaseOwner().isBlank()) {
            return false;
        }
        return repository.findNodeByName(job.leaseOwner())
                .map(node -> "REGENT".equalsIgnoreCase(node.apiProtocol()))
                .orElse(false);
    }

    /** 重试/租约回收重新入队时，仅保留仍然有效的显式人工硬绑定，否则彻底清除行与 payload 绑定。 */
    private TargetNodePin resolveRetainedPinForRequeue(Job job, Map<String, Object> payload,
            OffsetDateTime now) {
        AiTargetNodeResolver.Resolution resolution = AiTargetNodeResolver.resolvePin(
                repository, properties, job, now);
        if (resolution.retained() && job.hasExplicitManualPin()) {
            TargetNodePin existing = job.toTargetNodePin();
            payload.put("targetNode", existing.nodeName());
            if (resolution.notice() != null) {
                payload.put(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON, resolution.notice());
            } else {
                payload.remove(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON);
            }
            return existing;
        }
        payload.remove("targetNode");
        payload.remove("assignedBy");
        payload.remove("assignedAt");
        payload.remove("assignReason");
        if (resolution.fallbackToAny() && resolution.notice() != null) {
            payload.put(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON, resolution.notice());
        }
        return TargetNodePin.none();
    }

    // ------------------------------------------------------------------
    // 结果/评论格式化
    // ------------------------------------------------------------------

    private Map<String, Object> prepareResult(Map<String, Object> rawResult, String summary,
            String logTail, String executorName) {
        Map<String, Object> result = rawResult == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(sanitizer.maskMap(rawResult));
        String safeSummary = sanitizer.maskAndTrim(
                summary != null ? summary : string(result.get("summary")), 4000);
        String safeLog = sanitizer.maskAndTrim(
                logTail != null ? logTail : string(result.get("logTail")), 8000);
        if (safeSummary != null) {
            result.put("summary", safeSummary);
        }
        if (safeLog != null) {
            result.put("logTail", safeLog);
        }
        if (executorName != null && !executorName.isBlank()) {
            result.put("executor", sanitizer.maskAndTrim(executorName, 128));
        }
        result.put("finishedAt", OffsetDateTime.now(SHANGHAI).toString());
        return result;
    }

    private String stageHeader(Job job, String executorName, Long elapsedSeconds) {
        StringBuilder sb = new StringBuilder();
        sb.append("阶段：").append(job.stage().label()).append("（")
                .append(job.stage().name()).append("）");
        sb.append("\n任务：#").append(job.id()).append("（第 ").append(job.attempt())
                .append(" 次尝试）");
        if (executorName != null && !executorName.isBlank()) {
            sb.append("\n执行器：").append(sanitizer.maskAndTrim(executorName, 128));
        }
        if (elapsedSeconds != null) {
            sb.append("\n耗时：").append(elapsedSeconds).append(" 秒");
        }
        return sb.toString();
    }

    private void appendSummaryAndResult(StringBuilder sb, String summary,
            Map<String, Object> result) {
        if (summary != null && !summary.isBlank()) {
            sb.append("\n摘要：").append(truncate(summary, 2000));
        }
        appendField(sb, "测试通过数", result.get("passedCount"));
        appendField(sb, "测试失败数", result.get("failedCount"));
        appendField(sb, "测试跳过数", result.get("skippedCount"));
        appendField(sb, "测试命令", result.get("commands"));
        appendField(sb, "验收结论明细", result.get("criteria"));
        appendField(sb, "分支", result.get("branch"));
        appendField(sb, "提交", result.get("commit"));
        appendField(sb, "预览地址", result.get("previewUrl"));
        appendField(sb, "MR", result.get("mrUrl"));
        appendField(sb, "合并提交", result.get("mergeCommit"));
        appendField(sb, "流水线状态", result.get("pipelineStatus"));
        appendField(sb, "流水线链接", result.get("pipelineUrl"));
        appendField(sb, "main 流水线状态", result.get("mainPipelineStatus"));
        appendField(sb, "main 流水线链接", result.get("mainPipelineUrl"));
        appendField(sb, "部署状态", result.get("deployStatus"));
        appendField(sb, "部署链接", result.get("deployUrl"));
        Object logTail = result.get("logTail");
        if (logTail != null && !String.valueOf(logTail).isBlank()) {
            sb.append("\n日志摘要：\n").append(truncate(String.valueOf(logTail), 1500));
        }
    }

    private void appendField(StringBuilder sb, String label, Object value) {
        if (value == null) {
            return;
        }
        String text;
        if (value instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object entry : list) {
                if (entry != null) {
                    parts.add(String.valueOf(entry));
                }
            }
            text = String.join("；", parts);
        } else {
            text = String.valueOf(value);
        }
        if (!text.isBlank()) {
            sb.append("\n").append(label).append("：").append(truncate(text, 1500));
        }
    }

    private boolean explicitFailure(Stage stage, Map<String, Object> result) {
        Boolean success = boolValue(result.get("success"));
        if (Boolean.FALSE.equals(success)) {
            return true;
        }
        Boolean passed = boolValue(result.get("passed"));
        if (Boolean.FALSE.equals(passed)) {
            return true;
        }
        Boolean accepted = boolValue(result.get("accepted"));
        return Boolean.FALSE.equals(accepted);
    }

    private boolean isNoChanges(Map<String, Object> result) {
        if (Boolean.TRUE.equals(boolValue(result.get("noChanges")))) {
            return true;
        }
        return Boolean.FALSE.equals(boolValue(result.get("changed")));
    }

    private String failureCodeFor(Stage stage) {
        return switch (stage) {
            case CODING -> "AI_CODING_FAILED";
            case TESTING -> "AI_TEST_FAILED";
            case ACCEPTANCE -> "AI_ACCEPTANCE_REJECTED";
            case RELEASE -> "AI_RELEASE_FAILED";
        };
    }

    private boolean isNonRetryable(String code) {
        return "AI_ACCEPTANCE_REJECTED".equals(code)
                || "AI_APPROVAL_STALE".equals(code)
                || "AI_CANCELLED".equals(code)
                || "AI_CANCELED".equals(code)
                || "AI_INVALID_INPUT".equals(code)
                || "AI_PERMISSION_DENIED".equals(code)
                || "AI_PRECHECK_BLOCKED".equals(code)
                || "AI_RELEASE_CONFLICT".equals(code)
                || "AI_TIMEOUT".equals(code);
    }

    private String sanitizeRawErrorCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(java.util.Locale.ROOT)
                .replaceAll("[^A-Z0-9_]", "_");
        return upper.isBlank() ? null : upper;
    }

    private String normalizeErrorCode(String raw) {
        String upper = sanitizeRawErrorCode(raw);
        if (upper == null) {
            return "AI_STAGE_FAILED";
        }
        // 兼容历史执行器上报的 AI_RELEASE_MERGE_CONFLICT，统一归一化到规范冲突码。
        if ("AI_RELEASE_MERGE_CONFLICT".equals(upper)) {
            return "AI_RELEASE_CONFLICT";
        }
        if (upper.length() > 32) {
            upper = upper.substring(0, 32);
        }
        return upper.isBlank() ? "AI_STAGE_FAILED" : upper;
    }

    private long backoffSeconds(int autoRetryCount) {
        long base = Math.max(0, properties.getRetryBackoffSeconds());
        int shift = Math.min(Math.max(0, autoRetryCount), 12);
        return Math.min(86400L, base * (1L << shift));
    }

    /** REGENT 退避表：30/120/600（可配），越界取末值。 */
    private long regentBackoffSeconds(int autoRetryCount) {
        java.util.List<Long> schedule = properties.retryBackoffSchedule();
        if (schedule == null || schedule.isEmpty()) {
            return backoffSeconds(autoRetryCount);
        }
        int idx = Math.min(Math.max(0, autoRetryCount), schedule.size() - 1);
        return schedule.get(idx);
    }

    /** 计算剔除人工审批等待时长后的阶段有效执行耗时（秒）。 */
    Long elapsedSeconds(Job job) {
        return AiJobTiming.elapsedSeconds(job);
    }

    // ------------------------------------------------------------------
    // 阶段工时回写（STEADTRACK-63）
    // ------------------------------------------------------------------

    /**
     * 回写 AI 阶段实际工时与可选预估工时到阶段工时统计。
     *
     * <p>仅处理未删除的 REQUIREMENT 在未归档项目下的 CODING/TESTING/ACCEPTANCE 阶段；
     * RELEASE 阶段按契约忽略；非 REQUIREMENT（如 BUG）静默跳过，避免阻断 AI 状态机。</p>
     */
    private void writebackStageEffort(Job job, Project project, WorkItem item, String executorName,
            long actualSeconds, EffortReport effort, OffsetDateTime reportedAt) {
        if (stageEffortService == null || job == null || job.stage() == null
                || job.stage() == Stage.RELEASE) {
            return;
        }
        if (item == null || !"REQUIREMENT".equalsIgnoreCase(item.getType())) {
            return;
        }
        if (item.getDeletedAt() != null) {
            return;
        }
        WorkItem fresh = workItemMapper.findByIdIncludingDeleted(item.getId());
        if (fresh != null && fresh.getDeletedAt() != null) {
            return;
        }
        if (project == null || project.isArchived()
                || "ARCHIVED".equalsIgnoreCase(project.getStatus())) {
            return;
        }
        EffortReport report = effort == null ? EffortReport.empty() : effort;
        String attemptKey = resolveAttemptKey(job, report.attemptKey());
        String safeExecutor = resolveExecutorName(job, executorName);
        OffsetDateTime effectiveReportedAt =
                reportedAt == null ? OffsetDateTime.now(SHANGHAI) : reportedAt;
        StageEffortAiWritebackCommand command = new StageEffortAiWritebackCommand(
                item.getId(),
                item.getItemKey(),
                job.id(),
                attemptKey,
                job.stage().name(),
                null,
                report.baseEstimatedHours(),
                report.bufferHours(),
                clampActualSeconds(actualSeconds),
                null,
                safeExecutor,
                effectiveReportedAt);
        stageEffortService.writebackAi(command);
    }

    /**
     * 计算当前 attempt 的实际执行耗时（秒）。
     *
     * <p>优先使用执行器显式上报的非负 {@code actualSeconds}；否则按任务事件日志累加当前
     * attempt 的运行片段（自动排除 {@code WAITING_APPROVAL} / {@code RELEASE_WAITING_APPROVAL}
     * 等待时长以及自动重试退避等待时长）；若无匹配事件则回退至 {@code attemptStartedAt} /
     * {@code job.startedAt()} 到当前时间并扣除 payload 中的 {@code waitingApprovalSeconds}。</p>
     */
    long resolveActualSeconds(Job job, Long reportedActualSeconds, OffsetDateTime now) {
        if (reportedActualSeconds != null && reportedActualSeconds >= 0L) {
            return clampActualSeconds(reportedActualSeconds);
        }
        OffsetDateTime end = now == null ? OffsetDateTime.now(SHANGHAI) : now;
        List<JobEvent> events = repository.listEventsByJob(job.id(), 500);
        if (events != null && !events.isEmpty()) {
            Long fromEvents = calculateActiveSecondsFromEvents(events, job.attempt(), end);
            if (fromEvents != null) {
                return clampActualSeconds(fromEvents);
            }
        }
        OffsetDateTime start = parseOffsetDateTime(job.payload().get("attemptStartedAt"));
        if (start == null) {
            start = job.startedAt();
        }
        if (start == null) {
            return 0L;
        }
        long raw = Math.max(0L, Duration.between(start, end).getSeconds());
        long waitingSeconds = Math.max(0L,
                longValue(job.payload().get("waitingApprovalSeconds"), 0L));
        return clampActualSeconds(Math.max(0L, raw - waitingSeconds));
    }

    private static Long calculateActiveSecondsFromEvents(List<JobEvent> events, int targetAttempt,
            OffsetDateTime now) {
        boolean matchedStart = false;
        Integer activeAttempt = null;
        OffsetDateTime runningSince = null;
        long totalSeconds = 0L;
        for (JobEvent event : events) {
            if (event == null || event.eventType() == null || event.createdAt() == null) {
                continue;
            }
            String type = event.eventType();
            Integer eventAttempt = nullableIntValue(
                    event.data() == null ? null : event.data().get("attempt"));
            if ("STAGE_STARTED".equals(type)) {
                int resolvedAttempt = eventAttempt != null
                        ? eventAttempt : (activeAttempt == null ? 1 : activeAttempt + 1);
                activeAttempt = resolvedAttempt;
                if (resolvedAttempt != targetAttempt) {
                    if (runningSince != null) {
                        totalSeconds += Math.max(0L,
                                Duration.between(runningSince, event.createdAt()).getSeconds());
                        runningSince = null;
                    }
                    continue;
                }
                matchedStart = true;
                if (runningSince == null) {
                    runningSince = event.createdAt();
                }
            } else if ("RELEASE_APPROVAL_RESUMED".equals(type)
                    || "APPROVAL_RESUMED".equals(type)) {
                boolean belongsToTarget = eventAttempt != null
                        ? eventAttempt == targetAttempt
                        : (activeAttempt == null ? targetAttempt == 1
                                : activeAttempt == targetAttempt);
                if (!belongsToTarget) {
                    continue;
                }
                matchedStart = true;
                if (runningSince == null) {
                    runningSince = event.createdAt();
                }
            } else if ("WAITING_APPROVAL".equals(type)
                    || "RELEASE_WAITING_APPROVAL".equals(type)
                    || "RETRY_SCHEDULED".equals(type)
                    || "LEASE_EXPIRED".equals(type)
                    || "STAGE_FAILED".equals(type)
                    || "STAGE_SUCCEEDED".equals(type)
                    || "STAGE_TIMEOUT".equals(type)
                    || "JOB_CANCELED".equals(type)) {
                if (runningSince != null) {
                    totalSeconds += Math.max(0L,
                            Duration.between(runningSince, event.createdAt()).getSeconds());
                    runningSince = null;
                }
            }
        }
        if (!matchedStart) {
            return null;
        }
        if (runningSince != null) {
            totalSeconds += Math.max(0L, Duration.between(runningSince, now).getSeconds());
        }
        return totalSeconds;
    }

    private static EffortReport resolveEffortReport(EffortReport report,
            Map<String, Object> rawResult) {
        EffortReport base = report == null ? EffortReport.empty() : report;
        if (rawResult == null || rawResult.isEmpty()) {
            return base;
        }
        Long actualSeconds = base.actualSeconds() != null
                ? base.actualSeconds() : nullableLongValue(rawResult.get("actualSeconds"));
        BigDecimal baseEstimated = base.baseEstimatedHours() != null
                ? base.baseEstimatedHours()
                : nullableDecimalValue(rawResult.get("baseEstimatedHours"));
        BigDecimal bufferHours = base.bufferHours() != null
                ? base.bufferHours() : nullableDecimalValue(rawResult.get("bufferHours"));
        String attemptKey = notBlank(base.attemptKey())
                ? base.attemptKey() : string(rawResult.get("attemptKey"));
        return new EffortReport(actualSeconds, baseEstimated, bufferHours, attemptKey);
    }

    private static String resolveAttemptKey(Job job, String rawAttemptKey) {
        if (rawAttemptKey != null && !rawAttemptKey.isBlank()) {
            String trimmed = rawAttemptKey.trim();
            return trimmed.length() > ATTEMPT_KEY_MAX_LENGTH
                    ? trimmed.substring(0, ATTEMPT_KEY_MAX_LENGTH) : trimmed;
        }
        return "attempt-" + Math.max(1, job.attempt());
    }

    /** 校验任务记录的工作项指纹与当前工作项内容是否一致。 */
    private boolean isFingerprintValid(Job job, WorkItem currentItem) {
        if (job == null || currentItem == null) {
            return false;
        }
        String expected = job.payloadString("itemFingerprint");
        if (expected == null || expected.isBlank()) {
            return false;
        }
        return expected.equals(fingerprint.itemFingerprint(currentItem));
    }

    private String resolveExecutorName(Job job, String executorName) {
        String candidate = notBlank(executorName) ? executorName : job.leaseOwner();
        return notBlank(candidate) ? sanitizer.maskAndTrim(candidate, 128) : null;
    }

    private static long clampActualSeconds(long seconds) {
        if (seconds < 0L) {
            return 0L;
        }
        return Math.min(seconds, MAX_ACTUAL_SECONDS);
    }

    private static OffsetDateTime parseOffsetDateTime(Object value) {
        if (value instanceof OffsetDateTime dt) {
            return dt;
        }
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static Integer nullableIntValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Long nullableLongValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static long longValue(Object value, long fallback) {
        Long parsed = nullableLongValue(value);
        return parsed == null ? fallback : parsed;
    }

    private static BigDecimal nullableDecimalValue(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        if (value != null) {
            String text = String.valueOf(value).trim();
            if (!text.isEmpty()) {
                try {
                    return new BigDecimal(text);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 工作项状态与子任务
    // ------------------------------------------------------------------

    private Long verificationStateId(long projectId) {
        WorkflowState state = workflowStateMapper.findVerificationState(projectId);
        return state == null ? null : state.getId();
    }

    private Long defaultDoingStateId(long projectId) {
        Long verificationId = verificationStateId(projectId);
        WorkflowState state = workflowStateMapper.findDefaultDoingState(projectId, verificationId);
        if (state == null && verificationId != null) {
            state = workflowStateMapper.findDefaultDoingState(projectId, null);
        }
        return state == null ? null : state.getId();
    }

    private void ensureDefaultDoingState(Project project, WorkItem item, long actorId) {
        Long target = defaultDoingStateId(project.getId());
        if (target != null) {
            transitionItemState(project, item, target, actorId);
        }
    }

    private void ensurePendingReleaseState(Project project, WorkItem item, long actorId) {
        Long target = repository.findPendingReleaseStateId(project.getId()).orElse(null);
        if (target != null) {
            transitionItemState(project, item, target, actorId);
        }
    }

    private Long defaultDoneStateId(long projectId) {
        WorkflowState state = workflowStateMapper.findDefaultDoneState(projectId);
        return state == null ? null : state.getId();
    }

    private void ensureDoneState(Project project, WorkItem item, long actorId) {
        Long target = defaultDoneStateId(project.getId());
        if (target != null) {
            transitionItemState(project, item, target, actorId);
        }
    }

    private void fallbackToDoingOnFailure(Project project, WorkItem item, Job job,
            String executorName) {
        if (job.stage() == Stage.RELEASE) {
            return;
        }
        Long target = defaultDoingStateId(project.getId());
        if (target != null) {
            transitionItemState(project, item, target, job.createdBy());
        }
    }

    /**
     * 按阶段获取对应的 AI 自动子任务标签；无专属子任务的阶段（如 RELEASE）返回 {@code null}。
     */
    private static String childLabelForStage(Stage stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage) {
            case CODING -> LABEL_DEV;
            case TESTING, ACCEPTANCE -> LABEL_VERIFY;
            case RELEASE -> null;
        };
    }

    /**
     * 判断工作流状态类别是否属于终态（{@code done} / {@code canceled} / {@code cancelled}）。
     */
    private static boolean isTerminalCategory(String category) {
        return "done".equalsIgnoreCase(category)
                || "canceled".equalsIgnoreCase(category)
                || "cancelled".equalsIgnoreCase(category);
    }

    /**
     * 判断工作项当前状态是否处于终态；状态不存在时返回 {@code false}。
     */
    private boolean isTerminalState(long projectId, Long stateId) {
        if (stateId == null) {
            return false;
        }
        WorkflowState state = workflowStateMapper.findById(stateId, projectId);
        return isTerminalCategory(state == null ? null : state.getCategory());
    }

    /**
     * 按标签查找父工作项下最新一条未删除且未处于终态的子任务；无匹配、已删除或已终态时返回 {@code null}。
     */
    private WorkItem findOpenNonTerminalChild(Project project, WorkItem parent, String label) {
        if (project == null || parent == null || parent.getId() == null
                || label == null || label.isBlank()) {
            return null;
        }
        Long childId = repository.findOpenChildByLabel(parent.getId(), label).orElse(null);
        if (childId == null) {
            return null;
        }
        WorkItem child = workItemMapper.findByIdIncludingDeleted(childId);
        if (child == null || child.getDeletedAt() != null) {
            return null;
        }
        if (isTerminalState(project.getId(), child.getStateId())) {
            return null;
        }
        return child;
    }

    /**
     * 按标签查找关联子任务并安全流转至目标状态（复用乐观锁重试与 {@code state_id} 审计事件）。
     *
     * <p>目标状态不存在、子任务缺失/已删除或子任务已处终态时安全跳过，不抛异常、不覆盖终态。</p>
     */
    private void transitionChildStateByLabel(Project project, WorkItem parent, String label,
            Long targetStateId, long actorId) {
        if (targetStateId == null || targetStateId <= 0) {
            return;
        }
        WorkItem child = findOpenNonTerminalChild(project, parent, label);
        if (child == null) {
            return;
        }
        transitionChildState(project, child, targetStateId, actorId);
    }

    /**
     * 将指定子任务安全流转至目标状态，跳过已删除或已处于终态的子任务。
     */
    private void transitionChildState(Project project, WorkItem child, Long targetStateId,
            long actorId) {
        if (project == null || child == null || child.getId() == null
                || targetStateId == null || targetStateId <= 0) {
            return;
        }
        transitionItemState(project, child, targetStateId, actorId, true);
    }

    /**
     * 阶段失败并安排自动重试时在关联子任务上记录重试事件，不改变子任务状态。
     */
    private void recordChildRetry(Project project, WorkItem parent, Job job, String errorCode,
            int nextAuto, int maxRetries, long actorId) {
        WorkItem child = findOpenNonTerminalChild(project, parent, childLabelForStage(job.stage()));
        if (child == null) {
            return;
        }
        auditService.appendWorkItemEvent(child.getId(), "ai_stage_retry", null,
                job.stage().name() + " #" + job.id() + " " + errorCode
                        + " retry " + nextAuto + "/" + maxRetries, actorId);
    }

    /**
     * 阶段最终失败（执行失败、租约过期超限、超时）时在关联子任务上留痕：
     * 仅记录工作项事件与备注，不流转子任务为已完成；子任务缺失、已删除或已终态时安全跳过。
     */
    private void recordChildFailure(Project project, WorkItem parent, Job job, String errorCode,
            String errorMessage, String eventField, long actorId) {
        WorkItem child = findOpenNonTerminalChild(project, parent, childLabelForStage(job.stage()));
        if (child == null) {
            return;
        }
        auditService.appendWorkItemEvent(child.getId(), eventField, null,
                job.stage().name() + " #" + job.id() + " " + errorCode, actorId);
        auditService.addComment(child.getId(), actorId,
                "关联的 AI " + job.stage().label() + "任务 #" + job.id() + " 执行失败（"
                        + errorCode + "）：" + errorMessage
                        + "；子任务未标记为已完成，请人工重试或接管。");
    }

    /**
     * 阶段取消或人工接管取消时在关联子任务上留痕：
     * 仅记录工作项事件与备注，不流转子任务为已完成；子任务缺失、已删除或已终态时安全跳过。
     */
    private void recordChildCancellation(Project project, WorkItem parent, Job job, String reason,
            long actorId, boolean humanHandled) {
        WorkItem child = findOpenNonTerminalChild(project, parent, childLabelForStage(job.stage()));
        if (child == null) {
            return;
        }
        auditService.appendWorkItemEvent(child.getId(), "ai_job_canceled", null,
                job.stage().name() + " #" + job.id()
                        + (humanHandled ? " human takeover" : " canceled"), actorId);
        auditService.addComment(child.getId(), actorId,
                "关联的 AI " + job.stage().label() + "任务 #" + job.id()
                        + (humanHandled ? " 已人工接管并取消" : " 已取消")
                        + "（原因：" + reason + "）；子任务未标记为已完成。");
    }

    /** 乐观锁切换工作项状态并写 state_id 事件；冲突时重读最新版本重试。 */
    private void transitionItemState(Project project, WorkItem item, long targetStateId,
            long actorId) {
        transitionItemState(project, item, targetStateId, actorId, false);
    }

    /**
     * 乐观锁切换工作项状态并写 {@code state_id} 审计事件；冲突时重读最新版本重试。
     *
     * @param skipTerminal 为 {@code true} 时，若目标工作项当前已处于终态则直接跳过，不覆盖终态
     */
    private void transitionItemState(Project project, WorkItem item, long targetStateId,
            long actorId, boolean skipTerminal) {
        if (targetStateId <= 0) {
            return;
        }
        WorkflowState targetState = workflowStateMapper.findById(targetStateId, project.getId());
        if (targetState == null) {
            return;
        }
        boolean newDone = "done".equalsIgnoreCase(targetState.getCategory());
        for (int attempt = 0; attempt < 3; attempt++) {
            WorkItem fresh = workItemMapper.findByIdIncludingDeleted(item.getId());
            if (fresh == null || fresh.getDeletedAt() != null) {
                return;
            }
            if (fresh.getStateId() != null && fresh.getStateId() == targetStateId) {
                item.setStateId(targetStateId);
                item.setVersion(fresh.getVersion());
                return;
            }
            if (skipTerminal && isTerminalState(project.getId(), fresh.getStateId())) {
                item.setStateId(fresh.getStateId());
                item.setVersion(fresh.getVersion());
                return;
            }
            long expectedVersion = fresh.getVersion() == null ? 0L : fresh.getVersion();
            int updated = workItemMapper.updateStateWithVersion(item.getId(), expectedVersion,
                    targetStateId, newDone);
            if (updated > 0) {
                // work_item_event.field='state_id' 必须与全系统约定一致存数字 stateId，避免击穿统计重建 ::bigint
                String oldStateValue = fresh.getStateId() == null
                        ? null : String.valueOf(fresh.getStateId());
                String newStateValue = String.valueOf(targetStateId);
                auditService.appendWorkItemEvent(item.getId(), "state_id", oldStateValue,
                        newStateValue, actorId);
                item.setStateId(targetStateId);
                item.setVersion(expectedVersion + 1);
                return;
            }
        }
        log.warn("ai state transition skipped after version conflicts itemId={} targetStateId={}",
                item.getId(), targetStateId);
    }

    private WorkItem ensureChild(Project project, WorkItem parent, String label, String title,
            String description, long actorId) {
        Long existingId = repository.findOpenChildByLabel(parent.getId(), label).orElse(null);
        if (existingId != null) {
            WorkItem existing = workItemMapper.findByIdIncludingDeleted(existingId);
            if (existing != null) {
                return existing;
            }
        }
        WorkflowState todo = workflowStateMapper.findDefaultTodoState(project.getId());
        if (todo == null) {
            throw new BusinessException(ErrorCode.STATE_CATEGORY_INVALID, "项目缺少可用的待办状态",
                    null, 409);
        }
        Long seq = projectMapper.nextSeq(project.getId());
        if (seq == null) {
            throw new BusinessException(ErrorCode.PROJECT_NOT_FOUND, "项目取号失败", null, 409);
        }
        WorkItem child = new WorkItem();
        child.setProjectId(project.getId());
        child.setSeq(seq);
        child.setItemKey(project.getKey() + "-" + seq);
        child.setType("TASK");
        child.setParentId(parent.getId());
        child.setTitle(truncate(title, 256));
        child.setDescription(truncate(description, 4000));
        child.setStateId(todo.getId());
        child.setPriority(parent.getPriority() == null ? "P2" : parent.getPriority());
        child.setReporterId(actorId);
        child.setLabels(new String[] {label});
        child.setVersion(0L);
        workItemMapper.insert(child);
        auditService.appendWorkItemEvent(child.getId(), "created", null, child.getItemKey(),
                actorId);
        auditService.appendWorkItemEvent(child.getId(), "state_id", null,
                String.valueOf(todo.getId()), actorId);
        log.info("ai child task created parentKey={} childKey={} label={}", parent.getItemKey(),
                child.getItemKey(), label);
        return child;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static Boolean boolValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        String text = String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text) || "1".equals(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text) || "0".equals(text)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String stringOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        if (value.length() <= max) {
            return value;
        }
        return value.substring(0, Math.max(0, max));
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static int intValue(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}

