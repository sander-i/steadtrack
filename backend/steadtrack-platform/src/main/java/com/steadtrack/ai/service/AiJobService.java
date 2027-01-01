// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckOutcome;
import com.steadtrack.ai.domain.AiModels.PrecheckResult;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TargetNodePin;
import com.steadtrack.ai.domain.AiModels.TargetNodePinSource;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.AiJobPoolSummaryResponse;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.ApproveReleaseRequest;
import com.steadtrack.ai.dto.AiDtos.ArchiveRequest;
import com.steadtrack.ai.dto.AiDtos.AssignNodeRequest;
import com.steadtrack.ai.dto.AiDtos.CancelRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEventRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEventResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorJobResponse;
import com.steadtrack.ai.dto.AiDtos.PrecheckRequest;
import com.steadtrack.ai.dto.AiDtos.RetryRequest;
import com.steadtrack.ai.dto.AiDtos.TakeoverRequest;
import com.steadtrack.ai.dto.AiDtos.TransferRequest;
import com.steadtrack.ai.dto.AiDtos.TriggerRequest;
import com.steadtrack.ai.dto.RegentDtos;
import com.steadtrack.ai.domain.AiModels.AgentCapability;
import com.steadtrack.ai.domain.AiModels.ExecutorNodeAgent;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.protocol.RegentErrorCode;
import com.steadtrack.ai.protocol.RegentException;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.ClaimCriteria;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.service.AiPrecheckService;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.CompletionOutcome;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.EffortReport;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.FailureOutcome;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.common.web.Paging;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ReleaseModels.DeliveryCandidate;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ReleaseSnapshot;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemQueryService;
import com.steadtrack.workitem.service.WorkItemQueryService.ItemContext;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 任务业务服务（STEADTRACK-31 §7/§8）：触发、幂等、预检复验、取消/重试/接管/发布审批
 * 以及内部执行器回调与队列领取。
 *
 * <p>所有状态变更都在数据库事务内通过行锁完成；同一工作项的触发使用事务级 advisory
 * lock 串行化，配合部分唯一索引保证「同一工作项同时仅一个活动任务」。</p>
 */
@Service
public class AiJobService {

    private static final Logger log = LoggerFactory.getLogger(AiJobService.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private static final int MAX_IDEMPOTENCY_KEY = 128;
    private static final int MAX_SNAPSHOT_EVENTS = 20;
    private static final int MAX_SNAPSHOT_STEPS = 20;

    private final AiProperties properties;
    private final AiRepository repository;
    private final AiConfigService configService;
    private final AiPrecheckService precheckService;
    private final AiPrecheckFingerprint fingerprint;
    private final AiWorkflowOrchestrator orchestrator;
    private final AiJobViewService jobViewService;
    private final AiAuditService auditService;
    private final AiSanitizer sanitizer;
    private final WorkItemQueryService workItemQueryService;
    private final ProjectMapper projectMapper;
    private final WorkItemMapper workItemMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final AiRuntimeSettings runtimeSettings;
    private final AiExecutorRegistry executorRegistry;
    private final JointIterationRepository jointIterationRepository;
    private final AiJobPromptRenderer promptRenderer;
    private final RegentResultNormalizer resultNormalizer;
    private final AiExecutorCapabilityParser capabilityParser = new AiExecutorCapabilityParser();
    private ReleaseGitLabGateway releaseGitLabGateway;

    private static final Set<String> REGENT_EVENT_TYPES = Set.of(
            "STAGE_STARTED", "TOOL_USE", "TOOL_RESULT", "STAGE_FAILED", "PROGRESS", "LOG");

    /** 可选注入发布域 GitLab 网关，用于校验回滚后分支 HEAD 与最新基线 SHA。 */
    @Autowired(required = false)
    public void setReleaseGitLabGateway(ReleaseGitLabGateway releaseGitLabGateway) {
        this.releaseGitLabGateway = releaseGitLabGateway;
    }

    @Autowired
    public AiJobService(AiProperties properties, AiRepository repository,
            AiConfigService configService, AiPrecheckService precheckService,
            AiPrecheckFingerprint fingerprint, AiWorkflowOrchestrator orchestrator,
            AiJobViewService jobViewService, AiAuditService auditService, AiSanitizer sanitizer,
            WorkItemQueryService workItemQueryService, ProjectMapper projectMapper,
            WorkItemMapper workItemMapper, WorkflowStateMapper workflowStateMapper,
            AiRuntimeSettings runtimeSettings, AiExecutorRegistry executorRegistry,
            @Nullable JointIterationRepository jointIterationRepository) {
        this.properties = properties;
        this.repository = repository;
        this.configService = configService;
        this.precheckService = precheckService;
        this.fingerprint = fingerprint;
        this.orchestrator = orchestrator;
        this.jobViewService = jobViewService;
        this.auditService = auditService;
        this.sanitizer = sanitizer;
        this.workItemQueryService = workItemQueryService;
        this.projectMapper = projectMapper;
        this.workItemMapper = workItemMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.runtimeSettings = runtimeSettings;
        this.executorRegistry = executorRegistry;
        this.jointIterationRepository = jointIterationRepository;
        this.promptRenderer = new AiJobPromptRenderer(properties);
        this.resultNormalizer = new RegentResultNormalizer(repository);
    }

    /** 兼容旧测试构造（无联合迭代仓储时退化为无保护期校验）。 */
    public AiJobService(AiProperties properties, AiRepository repository,
            AiConfigService configService, AiPrecheckService precheckService,
            AiPrecheckFingerprint fingerprint, AiWorkflowOrchestrator orchestrator,
            AiJobViewService jobViewService, AiAuditService auditService, AiSanitizer sanitizer,
            WorkItemQueryService workItemQueryService, ProjectMapper projectMapper,
            WorkItemMapper workItemMapper, WorkflowStateMapper workflowStateMapper,
            AiRuntimeSettings runtimeSettings, AiExecutorRegistry executorRegistry) {
        this(properties, repository, configService, precheckService, fingerprint, orchestrator,
                jobViewService, auditService, sanitizer, workItemQueryService, projectMapper,
                workItemMapper, workflowStateMapper, runtimeSettings, executorRegistry, null);
    }

    /** 兼容旧单测构造（自动装配默认执行器注册表实例）。 */
    public AiJobService(AiProperties properties, AiRepository repository,
            AiConfigService configService, AiPrecheckService precheckService,
            AiPrecheckFingerprint fingerprint, AiWorkflowOrchestrator orchestrator,
            AiJobViewService jobViewService, AiAuditService auditService, AiSanitizer sanitizer,
            WorkItemQueryService workItemQueryService, ProjectMapper projectMapper,
            WorkItemMapper workItemMapper, WorkflowStateMapper workflowStateMapper,
            AiRuntimeSettings runtimeSettings) {
        this(properties, repository, configService, precheckService, fingerprint, orchestrator,
                jobViewService, auditService, sanitizer, workItemQueryService, projectMapper,
                workItemMapper, workflowStateMapper, runtimeSettings,
                new AiExecutorRegistry(properties, repository, runtimeSettings));
    }

    // ------------------------------------------------------------------
    // 触发
    // ------------------------------------------------------------------

    /**
     * 触发 AI 任务：后端重新预检 → 幂等键/活动任务校验 → 前置阶段校验 → 入队。
     *
     * <p>相同幂等键且属于同一工作项时返回已有任务；已有活动任务返回 7004；
     * 预检阻断返回 7002（payload 携带明细）；前置阶段未成功返回 7003。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse trigger(String itemKey, TriggerRequest request, long actorId) {
        configService.requireFeatureEnabled();
        ItemContext context = workItemQueryService.requireContext(itemKey);
        Project project = context.project();
        WorkItem item = context.item();
        configService.requireCanManage(project);

        TriggerRequest req = request == null
                ? new TriggerRequest(null, null, null, null, null) : request;
        String idempotencyKey = normalizeIdempotencyKey(req.idempotencyKey());
        repository.lockItem(item.getId());

        if (idempotencyKey != null) {
            Optional<Job> existing = repository.findJobByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                Job replay = existing.get();
                if (replay.itemId() != item.getId()) {
                    throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                            "幂等键已被其他工作项使用，请更换 Idempotency-Key");
                }
                return jobViewService.toResponse(replay, project, item, true);
            }
        }
        Optional<Job> active = repository.findActiveJobForItem(item.getId());
        if (active.isPresent()) {
            throw new BusinessException(ErrorCode.AI_JOB_ACTIVE,
                    "当前需求已有进行中的 AI 任务 #" + active.get().id() + "（"
                            + active.get().status() + "）");
        }
        requireNotInProtectedJointIteration(item.getId());
        requireReplayedAfterRollback(project, item, "agent/" + item.getItemKey(), null);

        PrecheckOutcome outcome = precheckService.evaluateForTrigger(itemKey,
                new PrecheckRequest(req.stage(), req.changeCategory(), req.bugSafeConfirmed()),
                actorId);
        if (outcome.result() != PrecheckResult.PASS) {
            String summary = outcome.blocks().stream().map(c -> c.message())
                    .reduce((a, b) -> a + "；" + b).orElse("前置安全预检未通过");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("precheckId", outcome.id());
            payload.put("result", outcome.result().name());
            payload.put("checks", outcome.checks());
            payload.put("ruleVersion", outcome.ruleVersion());
            payload.put("stage", outcome.stage());
            payload.put("changeCategory", outcome.changeCategory());
            throw new BusinessException(ErrorCode.AI_PRECHECK_BLOCKED,
                    "前置安全检查未通过：" + summary, payload);
        }

        Stage stage = Stage.parse(outcome.stage());
        if (stage == null) {
            throw new BusinessException(ErrorCode.AI_STAGE_DISABLED, "阶段未启用或参数非法");
        }
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        if (!effective.stageEnabled(stage)) {
            throw new BusinessException(ErrorCode.AI_STAGE_DISABLED,
                    "阶段未启用：" + stage.label());
        }
        if (!Boolean.TRUE.equals(req.skipPrerequisites())) {
            verifyPrerequisites(item.getId(), stage, effective);
        }
        if (repository.findActiveJobForItem(item.getId()).isPresent()) {
            throw new BusinessException(ErrorCode.AI_JOB_ACTIVE, "当前需求已有进行中的 AI 任务");
        }

        String targetNode = normalizeTargetNode(req.targetNode());
        if (targetNode != null) {
            var target = repository.findNodeByName(targetNode)
                    .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_FAILED,
                            "指定的执行节点不存在：" + targetNode));
            if ("DISABLED".equalsIgnoreCase(target.status())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "指定的执行节点已禁用：" + targetNode);
            }
        }
        String targetAgent = normalizeTargetAgent(req.targetAgent());
        String thinkingLevel = normalizeThinkingLevelInput(req.thinkingLevel());
        if (targetAgent != null) {
            if (!agentRegistered(targetAgent)) {
                throw new BadRequestException("目标 agent 不存在或未注册：" + targetAgent);
            }
            if (targetNode != null && !nodeSupportsAgent(targetNode, targetAgent)) {
                throw new BadRequestException(
                        "指定节点 " + targetNode + " 未上报目标 agent：" + targetAgent);
            }
        }
        Map<String, Object> payload = buildStartPayload(project, item, stage, req, outcome,
                effective);
        if (targetNode != null) {
            payload.put("targetNode", targetNode);
        }
        if (targetAgent != null) {
            payload.put("targetAgent", targetAgent);
        }
        if (thinkingLevel != null) {
            payload.put("thinkingLevel", thinkingLevel);
        }
        if (targetAgent != null || thinkingLevel != null) {
            payload.put("prompt", renderPrompt(stage, payload, null, false));
        }
        if (idempotencyKey == null) {
            idempotencyKey = "start-" + item.getId() + "-" + UUID.randomUUID();
        }
        String changeCategory = outcome.changeCategory() == null
                ? "" : outcome.changeCategory();
        StringBuilder comment = new StringBuilder();
        comment.append("已创建 AI ").append(stage.label()).append("任务（预检 #")
                .append(outcome.id()).append("，规则 ").append(outcome.ruleVersion()).append("）");
        if (!changeCategory.isBlank()) {
            comment.append("；改动类别：").append(changeCategory);
        }
        if (Boolean.TRUE.equals(outcome.bugSafeConfirmed())) {
            comment.append("；已确认修复不影响正常业务");
        }
        if (targetNode != null) {
            comment.append("；指定节点：").append(targetNode);
        }
        comment.append("；分支 agent/").append(item.getItemKey())
                .append("，等待执行器领取。");
        TargetNodePin startPin = targetNode == null
                ? TargetNodePin.none()
                : buildManualPin(targetNode, TargetNodePinSource.MANUAL_START, actorId,
                        "创建任务时手动指定节点");
        Job job = orchestrator.enqueueJob(project, item, stage, idempotencyKey, payload, "START",
                actorId, "已创建 AI 任务：" + stage.label(), comment.toString(), true,
                TriggerMode.MANUAL, null, false, startPin);
        if (targetAgent != null || thinkingLevel != null) {
            repository.updateJobTarget(job.id(), targetAgent, thinkingLevel);
            job = repository.findJob(job.id()).orElse(job);
        }
        log.info("ai job triggered jobId={} itemKey={} stage={} actorId={}",
                job.id(), item.getItemKey(), stage, actorId);
        return jobViewService.toResponse(job, project, item, true);
    }

    private Map<String, Object> buildStartPayload(Project project, WorkItem item, Stage stage,
            TriggerRequest req, PrecheckOutcome outcome, EffectiveConfig effective) {
        return buildStartPayload(project, item, stage, req.bugSafeConfirmed(), outcome, effective);
    }

    private Map<String, Object> buildStartPayload(Project project, WorkItem item, Stage stage,
            Boolean bugSafeConfirmed, PrecheckOutcome outcome, EffectiveConfig effective) {
        PrecheckRules rules = effective.precheckRules() == null
                ? PrecheckRules.defaults() : effective.precheckRules();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectId", project.getId());
        payload.put("projectKey", project.getKey());
        payload.put("itemId", item.getId());
        payload.put("itemKey", item.getItemKey());
        payload.put("itemType", item.getType());
        payload.put("itemTitle", sanitizer.maskAndTrim(item.getTitle(), 256));
        payload.put("itemDescription", sanitizer.maskAndTrim(item.getDescription(), 20000));
        payload.put("stage", stage.name());
        payload.put("triggerType", "START");
        payload.put("attempt", 1);
        payload.put("autoRetryCount", 0);
        payload.put("changeCategory", outcome.changeCategory());
        payload.put("bugSafeConfirmed", bugSafeConfirmed);
        payload.put("precheckId", outcome.id());
        payload.put("precheckRuleVersion", outcome.ruleVersion());
        payload.put("itemFingerprint", fingerprint.itemFingerprint(item));
        payload.put("branch", "agent/" + item.getItemKey());
        payload.put("baseBranch", configService.projectBaseBranch(project.getId(), "main"));
        String workspacePath = configService.projectWorkspacePath(project.getId());
        if (workspacePath != null) {
            payload.put("workspacePath", workspacePath);
        } else {
            payload.remove("workspacePath");
        }
        payload.put("repositoryUrl", rules.repositoryUrl());
        payload.put("gitlabProjectId", rules.gitlabProjectId());
        payload.put("previewUrlTemplate", rules.previewUrlTemplate());
        payload.put("releaseRequireApproval", effective.releaseRequireApproval());
        payload.put("autoMerge", false);
        // T-14 REGENT payload 保留键（camelCase；旧键保留给 LEGACY）
        payload.put("inputs", buildRegentInputs(payload));
        if (workspacePath != null && !workspacePath.isBlank()) {
            payload.put("workspace", workspacePath);
            payload.put("workspaceHint", workspacePath);
        }
        payload.put("prompt", renderPrompt(stage, payload, null, false));
        String inputsJson = repository.toJson(payload.get("inputs"));
        int inputBytes = inputsJson == null ? 0
                : inputsJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (inputBytes > properties.getExecutor().getPayloadMaxBytes()) {
            throw new BadRequestException("任务输入过大（inputs " + inputBytes
                    + " 字节超过上限 " + properties.getExecutor().getPayloadMaxBytes() + "）");
        }
        return payload;
    }

    // ------------------------------------------------------------------
    // REGENT payload / prompt 辅助（T-14 / T-15）
    // ------------------------------------------------------------------

    private String normalizeTargetAgent(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64) {
            throw new BadRequestException("targetAgent 不能超过 64 字符");
        }
        return trimmed;
    }

    private String normalizeThinkingLevelInput(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = AiExecutorCapabilityParser.normalizeThinkingLevel(raw);
        if (normalized == null) {
            throw new BadRequestException("thinkingLevel 仅支持 off/low/medium/high：" + raw);
        }
        return normalized;
    }

    private boolean agentRegistered(String agentId) {
        for (ExecutorNodeAgent agent : repository.listNodeAgents(null)) {
            if ("ACTIVE".equalsIgnoreCase(agent.status())
                    && agentId.equals(agent.agentId())) {
                return true;
            }
        }
        return false;
    }

    private boolean nodeSupportsAgent(String nodeName, String agentId) {
        Optional<ExecutorNode> nodeOpt = repository.findNodeByName(nodeName);
        if (nodeOpt.isEmpty()) {
            return false;
        }
        ExecutorNode node = nodeOpt.get();
        for (ExecutorNodeAgent agent : repository.listNodeAgents(node.id())) {
            if ("ACTIVE".equalsIgnoreCase(agent.status())
                    && agentId.equals(agent.agentId())) {
                return true;
            }
        }
        String perAgent = perAgentIdOf(node);
        return agentId.equals(perAgent);
    }

    /** per-agent 节点 agentId：capabilities.agentId 优先，节点名末段回退（仅缺省）。 */
    private static String perAgentIdOf(ExecutorNode node) {
        if (node == null) {
            return null;
        }
        Map<String, Object> caps = node.capabilities() == null ? Map.of() : node.capabilities();
        if (caps.get("agents") instanceof List<?> l && !l.isEmpty()) {
            return null;
        }
        Object top = caps.get("agentId");
        if (top != null && !String.valueOf(top).isBlank()) {
            return String.valueOf(top).trim();
        }
        return AiExecutorCapabilityParser.fallbackAgentIdFromNodeName(node.name());
    }

    /** 构建 T-14 结构化 inputs（≤256KB 由调用方校验）。 */
    Map<String, Object> buildRegentInputs(Map<String, Object> payload) {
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
        Object criteria = payload.get("acceptanceCriteria");
        if (criteria != null) {
            inputs.put("acceptanceCriteria", criteria);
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
    String renderPrompt(Stage stage, Map<String, Object> payload, Map<String, Object> previousResult,
            boolean includeAbsoluteDocPaths) {
        String description = str(payload.get("itemDescription"));
        String prevSummary = str(payload.get("previousSummary"));
        if (prevSummary.isBlank() && previousResult != null) {
            prevSummary = str(previousResult.get("summary"));
        }
        List<String> docRefs = AiJobPromptRenderer.extractDocRefs(description, prevSummary);
        List<String> missing = AiJobPromptRenderer.detectMissingDocs(previousResult);
        List<String> criteria = new ArrayList<>();
        Object rawCriteria = payload.get("acceptanceCriteria");
        if (rawCriteria instanceof List<?> list) {
            for (Object c : list) {
                if (c != null && !String.valueOf(c).isBlank()) {
                    criteria.add(String.valueOf(c));
                }
            }
        }
        Map<String, Object> prevArtifacts = null;
        Object pa = payload.get("previousArtifacts");
        if (pa instanceof Map<?, ?> m) {
            prevArtifacts = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                prevArtifacts.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        String workspace = firstNonEmptyStr(payload.get("workspace"), payload.get("workspacePath"));
        AiJobPromptRenderer.PromptInput input = new AiJobPromptRenderer.PromptInput(
                stage,
                str(payload.get("projectKey")),
                str(payload.get("itemKey")),
                str(payload.get("itemTitle")),
                description,
                str(payload.get("branch")),
                str(payload.get("baseBranch")),
                criteria,
                workspace,
                prevSummary,
                prevArtifacts,
                str(payload.get("transferContext")),
                missing.isEmpty() ? docRefs.subList(0, 0) : missing,
                includeAbsoluteDocPaths);
        return promptRenderer.render(input);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String firstNonEmptyStr(Object a, Object b) {
        String sa = a == null ? "" : String.valueOf(a).trim();
        if (!sa.isEmpty()) {
            return sa;
        }
        return b == null ? "" : String.valueOf(b).trim();
    }

    // ------------------------------------------------------------------
    // 定时自动触发（由 AiScheduleService 逐工作项调用）
    // ------------------------------------------------------------------

    /**
     * 定时调度为单个工作项自动创建首阶段任务；独立事务，失败仅影响当前工作项。
     *
     * <p>扫描条件在行锁后再次复验；任何历史 AI 任务（手工或自动）均跳过。定时任务操作者
     * 固定为项目负责人，预检通过内部通道执行并保留审计记录。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public ScheduledTriggerResult triggerScheduled(long projectId, long itemId, Instant slot,
            String cronExpression, Long scheduleRunId) {
        configService.requireFeatureEnabled();
        Project project = projectMapper.findByIdActive(projectId);
        if (project == null) {
            return ScheduledTriggerResult.skipped("项目不存在或已删除");
        }
        if (project.isArchived()) {
            return ScheduledTriggerResult.skipped("项目已归档");
        }
        Long ownerId = project.getOwnerId();
        if (ownerId == null) {
            return ScheduledTriggerResult.skipped("项目缺少负责人，无法确定定时任务操作者");
        }

        repository.lockItem(itemId);
        if (isInProtectedJointIteration(itemId).isPresent()) {
            return ScheduledTriggerResult.skipped("工作项处于联合迭代发布保护期（FROZEN/QUEUED/PUBLISHING）");
        }
        WorkItem item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null || item.getDeletedAt() != null || item.getProjectId() == null
                || item.getProjectId() != projectId) {
            return ScheduledTriggerResult.skipped("工作项不存在或已删除");
        }
        if (!"REQUIREMENT".equalsIgnoreCase(item.getType())
                && !"BUG".equalsIgnoreCase(item.getType())) {
            return ScheduledTriggerResult.skipped("仅 REQUIREMENT/BUG 支持定时触发");
        }
        if (repository.countJobsByItem(itemId) > 0) {
            return ScheduledTriggerResult.skipped("工作项已有历史 AI 任务，不再自动启动");
        }
        Optional<Job> active = repository.findActiveJobForItem(itemId);
        if (active.isPresent()) {
            return ScheduledTriggerResult.skipped("工作项已有活动 AI 任务 #" + active.get().id());
        }

        EffectiveConfig effective = configService.effective(projectId, itemId);
        if (!effective.enabled()) {
            return ScheduledTriggerResult.skipped("项目或工作项未启用 AI 自动化");
        }
        boolean bug = "BUG".equalsIgnoreCase(item.getType());
        if (bug) {
            var override = effective.itemOverride();
            if (override == null || !override.bugSafeConfirmed()) {
                return ScheduledTriggerResult.skipped("BUG 未人工确认修复不影响正常业务");
            }
        }
        ProjectConfigMode configSource = effective.configMode() == null
                ? ProjectConfigMode.CUSTOM : effective.configMode();
        Stage defaultStage = effective.defaultStage() != null
                ? effective.defaultStage() : firstEnabledStage(effective);
        String stageRaw = defaultStage == null ? null : defaultStage.name();
        PrecheckRequest precheckRequest = bug
                ? new PrecheckRequest(stageRaw, null, true)
                : new PrecheckRequest(stageRaw, effective.defaultChangeCategory(), false);
        long actorId = ownerId;
        PrecheckOutcome outcome = precheckService.evaluateForScheduled(item.getItemKey(),
                precheckRequest, actorId);
        if (outcome.result() != PrecheckResult.PASS) {
            String summary = outcome.blocks().stream().map(c -> c.message())
                    .reduce((a, b) -> a + "；" + b).orElse("前置安全预检未通过");
            return ScheduledTriggerResult.skipped("预检阻断：" + summary);
        }
        Stage stage = Stage.parse(outcome.stage());
        if (stage == null || !effective.stageEnabled(stage)) {
            return ScheduledTriggerResult.skipped("默认启动阶段未启用");
        }

        String idempotencyKey = "scheduled-start-" + itemId;
        if (repository.findJobByIdempotencyKey(idempotencyKey).isPresent()) {
            return ScheduledTriggerResult.skipped("定时启动幂等键已存在");
        }
        OffsetDateTime slotAt = OffsetDateTime.ofInstant(slot, SHANGHAI);
        String slotText = slotAt.toString();
        Map<String, Object> payload = buildStartPayload(project, item, stage,
                outcome.bugSafeConfirmed(), outcome, effective);
        payload.put("scheduledSlot", slotText);
        payload.put("cronExpression", cronExpression);
        if (scheduleRunId != null) {
            payload.put("scheduleRunId", scheduleRunId);
        }

        StringBuilder comment = new StringBuilder();
        comment.append("定时调度（Asia/Shanghai ").append(slotText).append("，配置来源 ")
                .append(configSource.name()).append("）已创建 AI ").append(stage.label())
                .append("任务（预检 #").append(outcome.id()).append("，规则 ")
                .append(outcome.ruleVersion()).append("）");
        if (outcome.changeCategory() != null && !outcome.changeCategory().isBlank()) {
            comment.append("；改动类别：").append(outcome.changeCategory());
        }
        if (bug) {
            comment.append("；已确认修复不影响正常业务");
        }
        comment.append("；分支 agent/").append(item.getItemKey())
                .append("，等待执行器领取。");
        Job job = orchestrator.enqueueJob(project, item, stage, idempotencyKey, payload, "START",
                actorId, "定时调度触发：" + stage.label() + "（" + slotText + "）",
                comment.toString(), true, TriggerMode.SCHEDULED, configSource, true);
        log.info("ai scheduled job triggered jobId={} itemKey={} stage={} source={} actorId={} slot={}",
                job.id(), item.getItemKey(), stage, configSource, actorId, slotText);
        return ScheduledTriggerResult.triggered(job.id());
    }

    private static Stage firstEnabledStage(EffectiveConfig effective) {
        for (Stage candidate : Stage.ORDER) {
            if (effective.stageEnabled(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** 定时触发单工作项结果：跳过是正常业务结果，异常由调用方捕获计为失败。 */
    public record ScheduledTriggerResult(boolean triggered, Long jobId, String message) {

        public static ScheduledTriggerResult triggered(long jobId) {
            return new ScheduledTriggerResult(true, jobId, null);
        }

        public static ScheduledTriggerResult skipped(String message) {
            return new ScheduledTriggerResult(false, null, message);
        }
    }

    private void verifyPrerequisites(long itemId, Stage target, EffectiveConfig effective) {
        Map<Stage, Job> latestByStage = repository.findLatestJobByStage(itemId);
        for (Stage candidate : Stage.ORDER) {
            if (candidate.ordinal() >= target.ordinal()) {
                break;
            }
            if (!effective.stageEnabled(candidate)) {
                continue;
            }
            Job latest = latestByStage.get(candidate);
            if (latest == null) {
                throw new BusinessException(ErrorCode.AI_TRIGGER_NOT_ALLOWED,
                        "前置阶段「" + candidate.label() + "」尚未执行成功，无法触发「"
                                + target.label() + "」；如确认跳过请显式传入 skipPrerequisites=true",
                        Map.of("missingStage", candidate.name(), "targetStage", target.name()));
            }
            if (latest.status() != JobStatus.SUCCEEDED
                    && latest.status() != JobStatus.WAITING_HUMAN) {
                throw new BusinessException(ErrorCode.AI_TRIGGER_NOT_ALLOWED,
                        "前置阶段「" + candidate.label() + "」当前状态为 " + latest.status()
                                + "，无法触发「" + target.label() + "」；如确认跳过请显式传入 "
                                + "skipPrerequisites=true",
                        Map.of("missingStage", candidate.name(), "targetStage", target.name(),
                                "status", latest.status().name(), "jobId", latest.id()));
            }
        }
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResult<AiJobResponse> listJobs(String itemKey, int page, int size) {
        configService.requireFeatureEnabled();
        ItemContext context = workItemQueryService.requireContext(itemKey);
        Project project = context.project();
        requireView(project);
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size);
        long offsetLong = (long) (safePage - 1) * safeSize;
        if (offsetLong > Integer.MAX_VALUE) {
            throw new BadRequestException("page 过大");
        }
        long total = repository.countJobsByItem(context.item().getId());
        List<Job> pageJobs = repository.listJobsByItem(
                context.item().getId(), safeSize, (int) offsetLong);
        List<AiJobResponse> list = jobViewService.toItemResponses(pageJobs, project, context.item());
        return new PageResult<>(list, total, safePage, safeSize);
    }

    @Transactional(readOnly = true)
    public AiJobResponse getJob(long jobId) {
        configService.requireFeatureEnabled();
        Job job = requireJobEntity(jobId);
        JobContext context = loadContext(job);
        requireView(context.project());
        return jobViewService.toResponse(job, context.project(), context.item(), true);
    }

    /**
     * 跨项目任务池：管理员可见全部未删除项目，普通用户仅所属项目；支持视图/筛选/分页。
     *
     * <p>视图映射：当前活跃（ACTIVE）= 待处理 + 正在处理（PRECHECKING、QUEUED、RUNNING、
     * WAITING_APPROVAL、WAITING_HUMAN）；待处理（PENDING）= PRECHECKING、QUEUED；
     * 正在处理（PROCESSING）= RUNNING、WAITING_APPROVAL、WAITING_HUMAN；处理完成/历史归档（COMPLETED）
     * = SUCCEEDED、CANCELED；异常/失败（EXCEPTION）= FAILED。显式状态与视图同时存在时取交集。
     * 任务池列表与汇总均过滤已归档任务及已被同工作项同阶段更新任务取代的历史失败。</p>
     */
    @Transactional(readOnly = true)
    public PageResult<AiJobResponse> listPoolJobs(String view, String projectKey, String itemType,
            String stage, String status, String keyword, int page, int size,
            SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        List<JobStatus> viewStatuses = parsePoolView(view);
        List<JobStatus> explicitStatuses = parsePoolStatuses(status);
        List<JobStatus> effectiveStatuses = intersectStatuses(viewStatuses, explicitStatuses);
        String projectFilter = normalizePoolText(projectKey);
        String itemTypeFilter = normalizePoolItemType(itemType);
        Stage stageFilter = parsePoolStage(stage);
        String keywordFilter = keyword == null || keyword.isBlank() ? null : keyword.trim();
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size);
        long offsetLong = (long) (safePage - 1) * safeSize;
        if (offsetLong > Integer.MAX_VALUE) {
            throw new BadRequestException("page 过大");
        }
        boolean admin = principal != null && principal.systemAdmin();
        long userId = principal == null ? -1L : principal.userId();
        if (effectiveStatuses != null && effectiveStatuses.isEmpty()) {
            return PageResult.empty(safePage, safeSize);
        }
        long total = repository.countPoolJobs(admin, userId, effectiveStatuses, projectFilter,
                itemTypeFilter, stageFilter, keywordFilter);
        if (total == 0) {
            return PageResult.empty(safePage, safeSize);
        }
        List<AiRepository.PoolJobRow> rows = repository.listPoolJobs(admin, userId,
                effectiveStatuses, projectFilter, itemTypeFilter, stageFilter, keywordFilter,
                safeSize, (int) offsetLong);
        List<AiJobResponse> list = jobViewService.toPoolResponses(rows);
        return new PageResult<>(list, total, safePage, safeSize);
    }

    /** 任务池各视图数量概览（遵守项目可见权限与项目/类型/阶段/关键字筛选）。 */
    @Transactional(readOnly = true)
    public AiJobPoolSummaryResponse summarizePoolJobs(String projectKey, String itemType,
            String stage, String keyword, SteadTrackPrincipal principal) {
        configService.requireFeatureEnabled();
        boolean admin = principal != null && principal.systemAdmin();
        long userId = principal == null ? -1L : principal.userId();
        AiRepository.PoolSummary summary = repository.summarizePoolJobs(admin, userId,
                normalizePoolText(projectKey), normalizePoolItemType(itemType),
                parsePoolStage(stage),
                keyword == null || keyword.isBlank() ? null : keyword.trim());
        return new AiJobPoolSummaryResponse(summary.pending(), summary.processing(),
                summary.completed(), summary.exception(), summary.total(),
                summary.active(), summary.waitingApproval());
    }

    /**
     * 解析任务池视图对应的状态集合；{@code ALL} 或空返回 {@code null} 表示不限状态。
     */
    static List<JobStatus> parsePoolView(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "ALL" -> null;
            case "ACTIVE" -> List.of(
                    JobStatus.PRECHECKING,
                    JobStatus.QUEUED,
                    JobStatus.RUNNING,
                    JobStatus.WAITING_APPROVAL,
                    JobStatus.WAITING_HUMAN);
            case "PENDING" -> List.of(JobStatus.PRECHECKING, JobStatus.QUEUED);
            case "PROCESSING" -> List.of(JobStatus.RUNNING, JobStatus.WAITING_APPROVAL,
                    JobStatus.WAITING_HUMAN);
            case "COMPLETED" -> List.of(JobStatus.SUCCEEDED, JobStatus.CANCELED);
            case "EXCEPTION" -> List.of(JobStatus.FAILED);
            default -> throw new BadRequestException("任务池视图非法：" + raw);
        };
    }

    private static List<JobStatus> parsePoolStatuses(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if ("ALL".equalsIgnoreCase(value)) {
            return null;
        }
        Set<JobStatus> result = new LinkedHashSet<>();
        for (String part : value.split(",")) {
            String token = part.trim();
            if (token.isEmpty() || "ALL".equalsIgnoreCase(token)) {
                continue;
            }
            try {
                result.add(JobStatus.valueOf(token.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                throw new BadRequestException("任务状态非法：" + token);
            }
        }
        return result.isEmpty() ? null : List.copyOf(result);
    }

    private static List<JobStatus> intersectStatuses(List<JobStatus> first, List<JobStatus> second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        Set<JobStatus> allowed = new LinkedHashSet<>(second);
        return first.stream().filter(allowed::contains).toList();
    }

    private static String normalizePoolText(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        return "ALL".equalsIgnoreCase(value) ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String normalizePoolItemType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if ("ALL".equals(value)) {
            return null;
        }
        if (!"REQUIREMENT".equals(value) && !"BUG".equals(value) && !"TASK".equals(value)) {
            throw new BadRequestException("工作项类型非法：" + raw);
        }
        return value;
    }

    private static Stage parsePoolStage(String raw) {
        if (raw == null || raw.isBlank() || "ALL".equalsIgnoreCase(raw.trim())) {
            return null;
        }
        Stage stage = Stage.parse(raw);
        if (stage == null) {
            throw new BadRequestException("阶段非法：" + raw);
        }
        return stage;
    }

    // ------------------------------------------------------------------
    // 取消 / 重试 / 人工接管 / 发布确认
    // ------------------------------------------------------------------

    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse cancel(long jobId, CancelRequest request, long actorId) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext context = loadContext(initial);
        configService.requireCanManage(context.project());
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        String reason = sanitizer.maskAndTrim(
                request == null || request.reason() == null || request.reason().isBlank()
                        ? "用户取消任务" : request.reason(), 500);
        if (job.status() == JobStatus.QUEUED || job.status() == JobStatus.WAITING_APPROVAL) {
            orchestrator.finalizeCancel(job, context.project(), context.item(), reason, actorId,
                    false);
        } else if (job.status() == JobStatus.RUNNING) {
            if (!job.cancelRequested()) {
                repository.setCancelRequested(job.id(), reason);
                repository.clearJobLeaseExpires(job.id());
                auditService.appendJobEvent(job, "CANCEL_REQUESTED",
                        "已请求取消任务，等待执行器在安全点终止：" + reason,
                        auditService.eventData("stage", stageName(job), "reason", reason,
                                "actorId", actorId, "executor", job.leaseOwner()));
                auditService.appendWorkItemEvent(context.item().getId(),
                        "ai_job_cancel_requested", null,
                        stageName(job) + " #" + job.id() + " " + reason, actorId);
                auditService.addComment(context.item().getId(), actorId,
                        "已请求取消 AI " + stageLabel(job) + "任务 #" + job.id() + "（原因："
                                + reason + "），等待执行器在下一个安全点终止；不影响已合并提交。");
                auditService.notifyJobStakeholders(context.project(), context.item(), actorId,
                        AiAuditService.dedupeKey("ai:job", job.id(), "cancel-requested"),
                        "AI 任务取消请求已发送：" + context.item().getItemKey(),
                        "任务 #" + job.id() + "（" + stageLabel(job) + "）已请求取消：" + reason);
            }
        } else if (job.status() == JobStatus.CANCELED) {
            // 重复取消幂等返回当前状态。
        } else {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "任务当前状态为 " + job.status() + "，无法取消");
        }
        Job refreshed = repository.findJob(jobId).orElse(job);
        return jobViewService.toResponse(refreshed, context.project(), context.item(), true);
    }

    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse archive(long jobId, ArchiveRequest request, long actorId) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext context = loadContext(initial);
        configService.requireCanManage(context.project());
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        if (job.status() != JobStatus.FAILED && job.status() != JobStatus.CANCELED) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "仅 FAILED/CANCELED 任务可归档，当前状态为 " + job.status());
        }
        String reason = sanitizer.maskAndTrim(
                request == null || request.reason() == null || request.reason().isBlank()
                        ? "历史异常归档" : request.reason(), 500);
        repository.archiveJob(jobId, actorId, reason);
        auditService.appendJobEvent(job, "JOB_ARCHIVED",
                "已归档历史异常任务，不改变任务状态：" + reason,
                auditService.eventData("reason", reason, "actorId", actorId));
        return jobViewService.toResponse(job, context.project(), context.item(), true);
    }

    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse unarchive(long jobId, long actorId) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext context = loadContext(initial);
        configService.requireCanManage(context.project());
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        int removed = repository.unarchiveJob(jobId);
        if (removed > 0) {
            auditService.appendJobEvent(job, "JOB_UNARCHIVED",
                    "已取消归档历史异常任务，恢复任务池展示",
                    auditService.eventData("actorId", actorId));
        }
        return jobViewService.toResponse(job, context.project(), context.item(), true);
    }

    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse retry(long jobId, RetryRequest request, long actorId) {
        return retryInternal(jobId, request, actorId, false);
    }

    /**
     * 人工重试并更换分支（重试改分支）：为非 RELEASE 阶段分配新任务分支后重新入队。
     *
     * <p>处于活动合并集的 TASK 返回 409 {@code AI_JOB_IN_MERGE_SET}；RELEASE 阶段禁止改分支。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse retryBranch(long jobId, RetryRequest request, long actorId) {
        return retryInternal(jobId, request, actorId, true);
    }

    private AiJobResponse retryInternal(long jobId, RetryRequest request, long actorId,
            boolean changeBranch) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext initialContext = loadContext(initial);
        configService.requireCanManage(initialContext.project());
        RetryRequest req = request == null ? new RetryRequest(null, null) : request;
        String requestedKey = normalizeIdempotencyKey(req.idempotencyKey());

        repository.lockItem(initial.itemId());
        if (requestedKey != null) {
            Optional<Job> replay = repository.findJobByIdempotencyKey(requestedKey);
            if (replay.isPresent()) {
                Job existing = replay.get();
                if (existing.itemId() != initial.itemId()) {
                    throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                            "幂等键已被其他工作项使用，请更换 Idempotency-Key");
                }
                return jobViewService.toResponse(existing, initialContext.project(),
                        initialContext.item(), true);
            }
        }
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        requireNotInProtectedJointIteration(job.itemId());
        if (job.status() != JobStatus.FAILED) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "仅 FAILED 任务可人工重试，当前状态为 " + job.status());
        }
        if (job.stage() == null) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "任务缺少阶段信息");
        }
        if (job.stage() == Stage.RELEASE) {
            throw new BusinessException(ErrorCode.AI_STAGE_DISABLED,
                    "单任务 AI 发布（RELEASE）阶段已停用，请前往项目「发布」台通过联合迭代发布",
                    null, 410);
        }

        Project project = projectMapper.findByIdActive(job.projectId());
        WorkItem item = workItemMapper.findByIdIncludingDeleted(job.itemId());
        if (project == null || item == null) {
            throw jobNotFound(jobId);
        }
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        if (!effective.stageEnabled(job.stage())) {
            throw new BusinessException(ErrorCode.AI_STAGE_DISABLED,
                    "阶段未启用：" + job.stage().label());
        }
        Optional<Job> active = repository.findActiveJobForItem(item.getId());
        if (active.isPresent()) {
            throw new BusinessException(ErrorCode.AI_JOB_ACTIVE,
                    "当前需求已有进行中的 AI 任务 #" + active.get().id() + "（"
                            + active.get().status() + "）");
        }
        requireNotInProtectedJointIteration(item.getId());

        int newAttempt = job.attempt() + 1;
        AiJobCommitResolver.InheritedMetadata inherited = changeBranch
                ? null : AiJobCommitResolver.resolveInheritedMetadata(job, null, repository);
        String branch = job.payloadString("branch");
        if ((branch == null || branch.isBlank()) && inherited != null && inherited.branch() != null) {
            branch = inherited.branch();
        }
        if (branch == null || branch.isBlank()) {
            branch = "agent/" + item.getItemKey();
        }
        if (changeBranch) {
            String previousBranch = branch;
            String newBranch = "agent/" + item.getItemKey() + "-r" + newAttempt;
            if (newBranch.equals(previousBranch)) {
                newBranch = newBranch + "-" + job.id();
            }
            branch = newBranch;
        }
        if (!changeBranch || job.stage() != Stage.CODING) {
            requireReplayedAfterRollback(project, item, branch, job);
        }

        String changeCategory = job.payloadString("changeCategory");
        Boolean bugSafeConfirmed = boolValue(job.payload().get("bugSafeConfirmed"));
        PrecheckOutcome outcome = precheckService.evaluateForTrigger(item.getItemKey(),
                new PrecheckRequest(job.stage().name(), changeCategory, bugSafeConfirmed),
                actorId);
        if (outcome.result() != PrecheckResult.PASS) {
            String summary = outcome.blocks().stream().map(c -> c.message())
                    .reduce((a, b) -> a + "；" + b).orElse("前置安全预检未通过");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("precheckId", outcome.id());
            payload.put("result", outcome.result().name());
            payload.put("checks", outcome.checks());
            payload.put("ruleVersion", outcome.ruleVersion());
            payload.put("stage", outcome.stage());
            throw new BusinessException(ErrorCode.AI_PRECHECK_BLOCKED,
                    "人工重试前置安全检查未通过：" + summary, payload);
        }
        Stage stage = Stage.parse(outcome.stage());
        if (stage == null) {
            throw new BusinessException(ErrorCode.AI_STAGE_DISABLED, "阶段未启用或参数非法");
        }
        if (changeBranch && stage != Stage.CODING && job.stage() == Stage.CODING) {
            requireReplayedAfterRollback(project, item, branch, job);
        }

        PrecheckRules rules = effective.precheckRules() == null
                ? PrecheckRules.defaults() : effective.precheckRules();
        String existingBaseBranch = job.payloadString("baseBranch");
        String baseBranchFallback = existingBaseBranch == null || existingBaseBranch.isBlank()
                ? "main" : existingBaseBranch;
        String baseBranch = configService.projectBaseBranch(project.getId(), baseBranchFallback);
        Map<String, Object> payload = new LinkedHashMap<>(job.payload());
        payload.put("projectId", project.getId());
        payload.put("projectKey", project.getKey());
        payload.put("itemId", item.getId());
        payload.put("itemKey", item.getItemKey());
        payload.put("itemType", item.getType());
        payload.put("itemTitle", sanitizer.maskAndTrim(item.getTitle(), 256));
        payload.put("itemDescription", sanitizer.maskAndTrim(item.getDescription(), 20000));
        payload.put("stage", stage.name());
        payload.put("triggerType", "RETRY");
        payload.put("attempt", newAttempt);
        payload.put("autoRetryCount", 0);
        payload.put("retryOfJobId", job.id());
        payload.put("changeCategory", outcome.changeCategory());
        payload.put("bugSafeConfirmed", bugSafeConfirmed);
        payload.put("precheckId", outcome.id());
        payload.put("precheckRuleVersion", outcome.ruleVersion());
        payload.put("itemFingerprint", fingerprint.itemFingerprint(item));
        payload.put("branch", branch);
        payload.put("baseBranch", baseBranch);
        if (changeBranch) {
            payload.remove("commitSha");
            payload.remove("headSha");
            payload.remove("commit");
            payload.remove("sourceSha");
            payload.remove("sourceHeadSha");
            enrichPayloadForRollbackReplay(project, item, payload);
        } else if (inherited != null) {
            if (inherited.commitSha() != null) {
                payload.put("commitSha", inherited.commitSha());
            }
            if (inherited.baseSha() != null
                    && AiJobCommitResolver.extractBaseShaFromMap(payload) == null) {
                payload.put("baseSha", inherited.baseSha());
            }
        }
        String workspacePath = configService.projectWorkspacePath(project.getId());
        if (workspacePath != null && !workspacePath.isBlank()) {
            payload.put("workspacePath", workspacePath);
            payload.put("workspace", workspacePath);
            payload.put("workspaceHint", workspacePath);
        } else {
            payload.remove("workspacePath");
            payload.remove("workspace");
            payload.remove("workspaceHint");
        }
        payload.put("repositoryUrl", rules.repositoryUrl());
        payload.put("gitlabProjectId", rules.gitlabProjectId());
        payload.put("previewUrlTemplate", rules.previewUrlTemplate());
        payload.put("releaseRequireApproval", effective.releaseRequireApproval());
        payload.put("autoMerge", false);
        payload.remove("agentId");
        Object prevSummary = job.result().get("summary");
        if (prevSummary != null && !String.valueOf(prevSummary).isBlank()) {
            payload.put("previousSummary", String.valueOf(prevSummary));
        }
        if (job.result().get("artifacts") != null) {
            payload.put("previousArtifacts", job.result().get("artifacts"));
        }
        boolean includeAbsoluteDocPaths = Boolean.TRUE.equals(req.includeAbsoluteDocPaths())
                || Boolean.TRUE.equals(boolValue(payload.get("includeAbsoluteDocPaths")));
        if (Boolean.TRUE.equals(req.includeAbsoluteDocPaths())) {
            payload.put("includeAbsoluteDocPaths", true);
        } else {
            payload.remove("includeAbsoluteDocPaths");
        }
        payload.put("inputs", buildRegentInputs(payload));
        payload.put("prompt", renderPrompt(stage, payload, job.result(), includeAbsoluteDocPaths));
        payload.remove("mergeApproved");
        payload.remove("humanHandled");
        payload.remove("takenOverBy");
        payload.remove("takeoverReason");
        payload.remove("cancelRequestedBy");
        payload.remove("lastErrorCode");
        payload.remove("lastErrorMessage");
        payload.remove("transferredToJobId");
        payload.remove("transferTargetNode");
        payload.remove("transferredAt");
        payload.remove("scheduledSlot");
        payload.remove("cronExpression");
        payload.remove("scheduleRunId");
        payload.remove("scheduledStart");
        payload.remove("configSource");
        payload.remove("approvalSha");
        AiJobTiming.clearApprovalTimingFields(payload);
        // 人工重试不继承历史执行器、审批来源节点或原绑定；如需定向节点请显式调用 assign。
        String previousPinnedNode = normalizeTargetNode(job.targetNodeName());
        payload.remove("targetNode");
        payload.remove("assignedBy");
        payload.remove("assignedAt");
        payload.remove("assignReason");
        payload.remove(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON);
        String feedback = req.feedback() != null && !req.feedback().isBlank()
                ? sanitizer.maskAndTrim(req.feedback(), 2000)
                : sanitizer.maskAndTrim(job.payloadString("feedback"), 2000);
        if (feedback != null && !feedback.isBlank()) {
            payload.put("feedback", feedback);
        } else {
            payload.remove("feedback");
        }

        String idempotencyKey = requestedKey == null
                ? (changeBranch ? "retry-branch-" : "retry-") + job.id() + "-" + newAttempt
                        + "-" + UUID.randomUUID()
                : requestedKey;
        StringBuilder comment = new StringBuilder();
        comment.append("已人工重试 AI ").append(stage.label()).append("（原任务 #")
                .append(job.id()).append("，第 ").append(newAttempt).append(" 次尝试，")
                .append(changeBranch ? "更换新分支 " : "复用分支 ")
                .append(branch).append("，预检 #").append(outcome.id()).append("）");
        if (previousPinnedNode != null) {
            comment.append("；未继承原节点绑定 ").append(previousPinnedNode)
                    .append("（由任意在线节点领取，如需指定节点请手动指派）");
        }
        if (feedback != null && !feedback.isBlank()) {
            comment.append("；反馈：").append(feedback);
        }
        Job newJob = orchestrator.enqueueJob(project, item, stage, idempotencyKey, payload, "RETRY",
                actorId, (changeBranch ? "人工重试改分支：" : "人工重试：") + stage.label()
                        + "（第 " + newAttempt + " 次尝试"
                        + (changeBranch ? "，新分支 " + branch : "") + "）",
                comment.toString(), true, TriggerMode.MANUAL, null, false, TargetNodePin.none());
        log.info("ai job manual {} created oldJobId={} newJobId={} attempt={} branch={} actorId={}",
                changeBranch ? "retry-branch" : "retry", job.id(), newJob.id(), newAttempt,
                branch, actorId);
        return jobViewService.toResponse(newJob, project, item, true);
    }

    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse takeover(long jobId, TakeoverRequest request, long actorId) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext context = loadContext(initial);
        configService.requireCanManage(context.project());
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        String reason = sanitizer.maskAndTrim(
                request == null || request.reason() == null || request.reason().isBlank()
                        ? "人工接管" : request.reason(), 500);
        switch (job.status()) {
            case FAILED, QUEUED, WAITING_APPROVAL -> orchestrator.finalizeTakeover(job,
                    context.project(), context.item(), actorId, reason);
            case RUNNING -> {
                Map<String, Object> payload = new LinkedHashMap<>(job.payload());
                payload.put("humanHandled", true);
                payload.put("takenOverBy", actorId);
                payload.put("takeoverReason", reason);
                repository.updatePayload(job.id(), sanitizer.maskMap(payload));
                repository.setCancelRequested(job.id(), reason);
                auditService.appendJobEvent(job, "HUMAN_TAKEOVER",
                        "人工接管执行中任务，已发送取消信号，不再自动推进：" + reason,
                        auditService.eventData("stage", stageName(job), "actorId", actorId,
                                "reason", reason, "executor", job.leaseOwner(),
                                "previousStatus", job.status().name()));
                auditService.appendWorkItemEvent(context.item().getId(), "ai_human_takeover",
                        null, stageName(job) + " #" + job.id() + " " + reason, actorId);
                auditService.addComment(context.item().getId(), actorId,
                        "已人工接管 AI " + stageLabel(job) + "任务 #" + job.id() + "（" + reason
                                + "）：已向执行器发送取消信号，后续不再自动推进。");
                auditService.notifyJobStakeholders(context.project(), context.item(), actorId,
                        AiAuditService.dedupeKey("ai:job", job.id(), "takeover"),
                        "AI 任务已人工接管：" + context.item().getItemKey(),
                        "任务 #" + job.id() + " 已人工接管：" + reason);
            }
            case WAITING_HUMAN -> {
                if (Boolean.TRUE.equals(boolValue(job.result().get("humanHandled")))) {
                    return jobViewService.toResponse(job, context.project(), context.item(), true);
                }
                throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                        "任务当前处于等待人工状态，无需重复接管");
            }
            default -> throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "任务当前状态为 " + job.status() + "，无法人工接管");
        }
        Job refreshed = repository.findJob(jobId).orElse(job);
        return jobViewService.toResponse(refreshed, context.project(), context.item(), true);
    }

    /**
     * 已停用：单任务 AI 发布审批通道已由项目「发布」台（联合迭代发布）替代。
     */
    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse approveRelease(long jobId, ApproveReleaseRequest request, long actorId) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext context = loadContext(initial);
        configService.requireCanManage(context.project());
        String releasesPath = "/projects/" + context.project().getKey() + "/releases";
        throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                "单任务 AI 发布审批通道已停用，请前往项目「发布」台（" + releasesPath
                        + "）通过联合迭代完成冻结与发布",
                Map.of("redirectPath", releasesPath, "deprecated", true),
                410);
    }

    /**
     * 人工指派 Agent 执行节点（对齐 STEADTRACK-44）。
     *
     * <p>允许状态：非处理中（排除 RUNNING、WAITING_APPROVAL）且非完成（排除 SUCCEEDED）。
     * QUEUED / PRECHECKING 原地更新 target_node_name 与 payload.targetNode 并记录审计事件；
     * FAILED / CANCELED / WAITING_HUMAN 以指定 targetNode 创建新的 QUEUED 重试任务并记录审计事件。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse assignNode(long jobId, AssignNodeRequest request, long actorId) {
        configService.requireFeatureEnabled();
        AssignNodeRequest req = request == null
                ? new AssignNodeRequest(null, null, null) : request;
        String targetNode = normalizeTargetNode(req.targetNode());
        if (targetNode == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "请指定目标 Agent 节点");
        }
        String requestedKey = normalizeIdempotencyKey(req.idempotencyKey());

        Job initial = requireJobEntity(jobId);
        JobContext initialContext = loadContext(initial);
        configService.requireCanManage(initialContext.project());

        var target = repository.findNodeByName(targetNode)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "指定的执行节点不存在：" + targetNode));
        if ("DISABLED".equalsIgnoreCase(target.status())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "指定的执行节点已禁用：" + targetNode);
        }
        validateTargetNodePolicyForJob(target, initial, initialContext.project());

        repository.lockItem(initial.itemId());
        if (requestedKey != null) {
            Optional<Job> replay = repository.findJobByIdempotencyKey(requestedKey);
            if (replay.isPresent()) {
                Job existing = replay.get();
                if (existing.itemId() != initial.itemId()) {
                    throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                            "幂等键已被其他工作项使用，请更换 Idempotency-Key");
                }
                return jobViewService.toResponse(existing, initialContext.project(),
                        initialContext.item(), true);
            }
        }

        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        requireNotInProtectedJointIteration(job.itemId());
        if (job.status() == null || !job.status().isAssignable()) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "任务当前状态为 " + job.status() + "，不支持人工指派执行节点");
        }
        Project project = projectMapper.findByIdActive(job.projectId());
        WorkItem item = workItemMapper.findByIdIncludingDeleted(job.itemId());
        if (project == null || item == null) {
            throw jobNotFound(jobId);
        }
        if (project.isArchived()) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "项目已归档，无法人工指派任务");
        }
        if (item.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "工作项已删除，无法人工指派任务");
        }
        String reason = sanitizer.maskAndTrim(req.reason(), 500);
        String assignedAt = OffsetDateTime.now(SHANGHAI).toString();

        if (job.status() == JobStatus.QUEUED || job.status() == JobStatus.PRECHECKING) {
            String previousTargetNode = job.targetNodeName();
            Map<String, Object> payload = new LinkedHashMap<>(job.payload());
            payload.put("targetNode", targetNode);
            payload.put("assignedBy", actorId);
            payload.put("assignedAt", assignedAt);
            if (reason != null && !reason.isBlank()) {
                payload.put("assignReason", reason);
            } else {
                payload.remove("assignReason");
            }
            TargetNodePin assignPin = buildManualPin(targetNode,
                    TargetNodePinSource.MANUAL_ASSIGN, actorId, reason);
            repository.updateTargetNodePin(job.id(), assignPin, sanitizer.maskMap(payload));

            StringBuilder message = new StringBuilder();
            message.append("已人工指派执行节点：").append(targetNode);
            if (previousTargetNode != null && !previousTargetNode.isBlank()
                    && !previousTargetNode.equals(targetNode)) {
                message.append("（原节点：").append(previousTargetNode).append("）");
            }
            if (reason != null && !reason.isBlank()) {
                message.append("；原因：").append(reason);
            }
            auditService.appendJobEvent(job, "NODE_ASSIGNED", message.toString(),
                    auditService.eventData(
                            "stage", stageName(job),
                            "jobId", job.id(),
                            "targetNode", targetNode,
                            "previousTargetNode", previousTargetNode,
                            "previousStatus", job.status().name(),
                            "actorId", actorId,
                            "reason", reason,
                            "mode", "REASSIGN"));
            auditService.appendWorkItemEvent(item.getId(), "ai_job_node_assigned",
                    previousTargetNode, stageName(job) + " #" + job.id() + " -> " + targetNode,
                    actorId);
            auditService.addComment(item.getId(), actorId,
                    "已人工指派 AI " + stageLabel(job) + "任务 #" + job.id() + " 到执行节点 "
                            + targetNode
                            + (reason == null || reason.isBlank() ? "" : "（原因：" + reason + "）")
                            + "，仅目标节点可领取。");
            log.info("ai job reassigned jobId={} itemKey={} targetNode={} previousTarget={} actorId={}",
                    job.id(), item.getItemKey(), targetNode, previousTargetNode, actorId);
            Job refreshed = repository.findJob(jobId).orElse(job);
            return jobViewService.toResponse(refreshed, project, item, true);
        }

        if (job.stage() == null) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "任务缺少阶段信息");
        }
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        if (!effective.stageEnabled(job.stage())) {
            throw new BusinessException(ErrorCode.AI_STAGE_DISABLED,
                    "阶段未启用：" + job.stage().label());
        }
        Optional<Job> active = repository.findActiveJobForItem(item.getId());
        if (active.isPresent()) {
            throw new BusinessException(ErrorCode.AI_JOB_ACTIVE,
                    "当前需求已有进行中的 AI 任务 #" + active.get().id() + "（"
                            + active.get().status() + "）");
        }
        requireNotInProtectedJointIteration(item.getId());
        requireReplayedAfterRollback(project, item, resolveJobBranch(job, item), job);

        Stage stage = job.stage();
        int newAttempt = job.attempt() + 1;
        Map<String, Object> payload = buildRequeuePayload(job, project, item, effective, stage,
                newAttempt, targetNode, "ASSIGN", actorId, assignedAt, reason);

        String idempotencyKey = requestedKey == null
                ? "assign-" + job.id() + "-" + newAttempt + "-" + UUID.randomUUID()
                : requestedKey;
        StringBuilder comment = new StringBuilder();
        comment.append("已人工指派 AI ").append(stage.label()).append("到节点 ").append(targetNode)
                .append(" 并重新入队（原任务 #").append(job.id()).append("，原状态 ")
                .append(job.status().name()).append("，第 ").append(newAttempt)
                .append(" 次尝试，复用分支 ").append(payload.get("branch")).append("）");
        if (reason != null && !reason.isBlank()) {
            comment.append("；原因：").append(reason);
        }
        String eventMessage = "人工指派节点 " + targetNode + " 并重新入队：" + stage.label()
                + "（第 " + newAttempt + " 次尝试）";
        TargetNodePin assignPin = buildManualPin(targetNode, TargetNodePinSource.MANUAL_ASSIGN,
                actorId, reason);
        Job newJob = orchestrator.enqueueJob(project, item, stage, idempotencyKey, payload,
                "ASSIGN", actorId, eventMessage, comment.toString(), true,
                TriggerMode.MANUAL, null, false, assignPin);

        String assignDetail = "已人工指派执行节点：" + targetNode
                + (reason == null || reason.isBlank() ? "" : "；原因：" + reason);
        auditService.appendJobEvent(newJob, "NODE_ASSIGNED",
                assignDetail + "（来源任务 #" + job.id() + "）",
                auditService.eventData(
                        "stage", stage.name(),
                        "jobId", newJob.id(),
                        "sourceJobId", job.id(),
                        "previousStatus", job.status().name(),
                        "targetNode", targetNode,
                        "actorId", actorId,
                        "reason", reason,
                        "mode", "REQUEUE"));
        auditService.appendJobEvent(job, "NODE_ASSIGNED",
                "已人工指派执行节点 " + targetNode + "，创建新任务 #" + newJob.id()
                        + (reason == null || reason.isBlank() ? "" : "；原因：" + reason),
                auditService.eventData(
                        "stage", stage.name(),
                        "jobId", job.id(),
                        "newJobId", newJob.id(),
                        "previousStatus", job.status().name(),
                        "targetNode", targetNode,
                        "actorId", actorId,
                        "reason", reason,
                        "mode", "REQUEUE"));
        auditService.appendWorkItemEvent(item.getId(), "ai_job_node_assigned",
                job.targetNodeName(),
                stage.name() + " #" + job.id() + " -> #" + newJob.id() + " @" + targetNode,
                actorId);
        log.info("ai job assigned and requeued oldJobId={} newJobId={} status={} targetNode={} actorId={}",
                job.id(), newJob.id(), job.status(), targetNode, actorId);
        return jobViewService.toResponse(newJob, project, item, true);
    }

    /**
     * 取消待派发任务的执行节点指派（清空 targetNode 绑定，STEADTRACK-82）。
     *
     * <p>仅允许未开始执行的 QUEUED / PRECHECKING 任务解除节点绑定，恢复由任意在线执行器自动调度领取；
     * 若当前本就未绑定节点则幂等返回。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse unassignNode(long jobId, String rawReason, long actorId) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext initialContext = loadContext(initial);
        configService.requireCanManage(initialContext.project());

        repository.lockItem(initial.itemId());
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        if (job.status() != JobStatus.QUEUED && job.status() != JobStatus.PRECHECKING) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "仅排队中或预检中的任务可取消节点指派，当前状态为 " + job.status());
        }
        Project project = projectMapper.findByIdActive(job.projectId());
        WorkItem item = workItemMapper.findByIdIncludingDeleted(job.itemId());
        if (project == null || item == null) {
            throw jobNotFound(jobId);
        }
        if (project.isArchived()) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "项目已归档，无法取消节点指派");
        }
        if (item.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "工作项已删除，无法取消节点指派");
        }

        String previousTargetNode = normalizeTargetNode(job.targetNodeName());
        if (previousTargetNode == null) {
            previousTargetNode = normalizeTargetNode(job.payloadString("targetNode"));
        }
        if (previousTargetNode == null) {
            return jobViewService.toResponse(job, project, item, true);
        }

        String reason = sanitizer.maskAndTrim(rawReason, 500);
        Map<String, Object> payload = new LinkedHashMap<>(job.payload());
        payload.remove("targetNode");
        payload.remove("assignedBy");
        payload.remove("assignedAt");
        payload.remove("assignReason");
        repository.updateTargetNodePin(job.id(), TargetNodePin.none(), sanitizer.maskMap(payload));

        String message = "已取消执行节点指派（原节点：" + previousTargetNode + "），恢复自动调度"
                + (reason == null || reason.isBlank() ? "" : "；原因：" + reason);
        auditService.appendJobEvent(job, "NODE_UNASSIGNED", message,
                auditService.eventData(
                        "stage", stageName(job),
                        "jobId", job.id(),
                        "previousTargetNode", previousTargetNode,
                        "actorId", actorId,
                        "reason", reason));
        auditService.appendWorkItemEvent(item.getId(), "ai_job_node_unassigned",
                previousTargetNode, stageName(job) + " #" + job.id() + " -> AUTO", actorId);
        auditService.addComment(item.getId(), actorId,
                "已取消 AI " + stageLabel(job) + "任务 #" + job.id() + " 的执行节点指派（原节点 "
                        + previousTargetNode + "）"
                        + (reason == null || reason.isBlank() ? "" : "（原因：" + reason + "）")
                        + "，任务恢复自动调度。");
        log.info("ai job unassigned jobId={} itemKey={} previousTarget={} actorId={}",
                job.id(), item.getItemKey(), previousTargetNode, actorId);
        Job refreshed = repository.findJob(jobId).orElse(job);
        return jobViewService.toResponse(refreshed, project, item, true);
    }

    /**
     * 将运行中（或排队中）任务安全取消并原子转移至其他可用执行器节点，同步进度快照（STEADTRACK-83）。
     *
     * <p>事务内依次锁定工作项与原任务以保证并发互斥；在校验全部通过后，先取消原任务释放
     * 「单工作项单活跃任务」唯一约束及原节点活跃槽位，再创建定向至 {@code targetNode}
     * 且携带 {@code progressSnapshot} 的 {@code QUEUED} 接力任务，最后回填原任务转移记录
     * 并写入清晰审计时间线。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public AiJobResponse transfer(long jobId, TransferRequest request, long actorId) {
        configService.requireFeatureEnabled();
        Job initial = requireJobEntity(jobId);
        JobContext initialContext = loadContext(initial);
        configService.requireCanManage(initialContext.project());

        TransferRequest req = request == null ? new TransferRequest(null, null, null) : request;
        String targetNode = normalizeTargetNode(req.targetNode());
        if (targetNode == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "目标执行节点不能为空");
        }
        String requestedKey = normalizeIdempotencyKey(req.idempotencyKey());
        String reason = sanitizer.maskAndTrim(
                req.reason() == null || req.reason().isBlank()
                        ? "手动转移执行节点" : req.reason(), 500);

        repository.lockItem(initial.itemId());
        if (requestedKey != null) {
            Optional<Job> replay = repository.findJobByIdempotencyKey(requestedKey);
            if (replay.isPresent()) {
                Job existing = replay.get();
                Object transferredFrom = existing.payload().get("transferredFromJobId");
                boolean sameSourceTransfer = existing.itemId() == initial.itemId()
                        && transferredFrom != null
                        && String.valueOf(jobId).equals(String.valueOf(transferredFrom));
                if (!sameSourceTransfer) {
                    throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                            "幂等键已被其他任务使用，请更换 Idempotency-Key");
                }
                return jobViewService.toResponse(existing, initialContext.project(),
                        initialContext.item(), true);
            }
        }
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }

        Object existingTargetJob = job.payload().get("transferredToJobId");
        if (existingTargetJob != null) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "任务 #" + job.id() + " 已转移至任务 #" + existingTargetJob + "，请勿重复转移");
        }
        if (job.status() != JobStatus.RUNNING && job.status() != JobStatus.QUEUED) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "仅 RUNNING 或 QUEUED 任务支持节点转移，当前状态为 " + job.status());
        }
        if (job.stage() == null) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, "任务缺少阶段信息");
        }

        ExecutorNode target = repository.findNodeByName(targetNode)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "指定的目标执行节点不存在：" + targetNode));
        if ("DISABLED".equalsIgnoreCase(target.status())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "指定的目标执行节点已禁用：" + targetNode);
        }
        if (!executorRegistry.isOnline(target)) {
            throw new BusinessException(ErrorCode.AI_EXECUTOR_UNAVAILABLE,
                    "指定的目标执行节点当前不可用（离线）：" + targetNode);
        }

        String fromNode = job.status() == JobStatus.RUNNING
                ? AiTargetNodeResolver.firstNonBlank(job.leaseOwner(), job.targetNodeName())
                : job.targetNodeName();
        if (fromNode != null && targetNode.equals(fromNode)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "目标执行节点不能与原执行节点相同：" + targetNode);
        }

        Project project = projectMapper.findByIdActive(job.projectId());
        WorkItem item = workItemMapper.findByIdIncludingDeleted(job.itemId());
        if (project == null || item == null || item.getDeletedAt() != null) {
            throw jobNotFound(jobId);
        }

        String idempotencyKey = requestedKey == null ? "transfer-" + job.id() : requestedKey;
        Optional<Job> existingByKey = repository.findJobByIdempotencyKey(idempotencyKey);
        if (existingByKey.isPresent()) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "任务 #" + job.id() + " 已存在接力任务 #" + existingByKey.get().id()
                            + "，请勿重复转移");
        }

        Map<String, Object> progressSnapshot = buildProgressSnapshot(job, project, item,
                fromNode, targetNode, reason);
        String fromNodeDisplay = (fromNode == null || fromNode.isBlank())
                ? "未分配节点" : fromNode;
        String transferSummary = "已从节点 " + fromNodeDisplay + " 转移至节点 " + targetNode
                + "（原因：" + reason + "）";
        String transferredAt = OffsetDateTime.now(SHANGHAI).toString();

        // 1) 先原子结束原任务活跃态，释放 uk_ai_job_active_item 唯一索引与原节点租约
        Map<String, Object> oldResult = new LinkedHashMap<>(job.result());
        oldResult.put("canceled", true);
        oldResult.put("transferred", true);
        oldResult.put("fromNode", fromNode);
        oldResult.put("transferTargetNode", targetNode);
        oldResult.put("transferReason", reason);
        oldResult.put("transferredAt", transferredAt);
        repository.markCanceled(job.id(), sanitizer.maskMap(oldResult), transferSummary);

        Optional<Job> remainingActive = repository.findActiveJobForItem(item.getId());
        if (remainingActive.isPresent()) {
            throw new BusinessException(ErrorCode.AI_JOB_ACTIVE,
                    "当前需求仍有其他进行中的 AI 任务 #" + remainingActive.get().id()
                            + "，无法创建接力任务");
        }

        // 2) 创建指向新 targetNode 的 QUEUED 接力任务，携带完整 progressSnapshot
        int nextAttempt = job.attempt() + 1;
        Map<String, Object> newPayload = buildTransferPayload(job, project, item, fromNode,
                targetNode, reason, nextAttempt, progressSnapshot);
        String branch = stringValue(progressSnapshot.get("branch"));
        String commitSha = stringValue(progressSnapshot.get("commitSha"));
        StringBuilder comment = new StringBuilder();
        comment.append("已将 AI ").append(job.stage().label()).append("任务 #")
                .append(job.id()).append(" 从节点 ").append(fromNodeDisplay)
                .append(" 转移至节点 ").append(targetNode).append("（原因：").append(reason)
                .append("）；新接力任务已入队并同步进度快照（分支 ").append(branch);
        if (commitSha != null && !commitSha.isBlank()) {
            comment.append("，提交 ").append(commitSha.length() > 10
                    ? commitSha.substring(0, 10) : commitSha);
        }
        comment.append("）。");

        TriggerMode nextMode = job.triggerMode() == TriggerMode.SCHEDULED
                && job.configSource() != null ? TriggerMode.SCHEDULED : TriggerMode.MANUAL;
        ProjectConfigMode nextSource = nextMode == TriggerMode.SCHEDULED
                ? job.configSource() : null;
        TargetNodePin transferPin = buildManualPin(targetNode,
                TargetNodePinSource.MANUAL_TRANSFER, actorId, reason);
        Job newJob = orchestrator.enqueueJob(project, item, job.stage(), idempotencyKey,
                newPayload, "TRANSFER", actorId,
                transferSummary + "（原任务 #" + job.id() + "）",
                comment.toString(), false, nextMode, nextSource, false, transferPin);

        // 3) 回填原任务 payload / result 的转移目标与原因
        Map<String, Object> oldPayload = new LinkedHashMap<>(job.payload());
        oldPayload.put("transferredToJobId", newJob.id());
        oldPayload.put("transferTargetNode", targetNode);
        oldPayload.put("transferReason", reason);
        oldPayload.put("transferredAt", transferredAt);
        repository.updatePayload(job.id(), sanitizer.maskMap(oldPayload));

        oldResult.put("transferredToJobId", newJob.id());
        repository.updateResult(job.id(), sanitizer.maskMap(oldResult));

        // 4) 写原任务转移审计事件、取消事件、工作项事件与站内通知
        auditService.appendJobEvent(job, "JOB_TRANSFER_REQUESTED",
                transferSummary + "，接力任务 #" + newJob.id(),
                auditService.eventData(
                        "stage", stageName(job),
                        "fromNode", fromNode,
                        "targetNode", targetNode,
                        "reason", reason,
                        "transferredToJobId", newJob.id(),
                        "actorId", actorId,
                        "previousStatus", job.status().name(),
                        "branch", branch,
                        "commitSha", commitSha));
        auditService.appendJobEvent(job, "JOB_CANCELED",
                "原任务已因节点转移取消并释放租约：" + transferSummary + "（接力任务 #"
                        + newJob.id() + "）",
                auditService.eventData(
                        "stage", stageName(job),
                        "reason", transferSummary,
                        "fromNode", fromNode,
                        "targetNode", targetNode,
                        "transferredToJobId", newJob.id(),
                        "actorId", actorId,
                        "previousStatus", job.status().name()));
        auditService.appendWorkItemEvent(item.getId(), "ai_job_transferred",
                fromNodeDisplay + " #" + job.id(),
                targetNode + " #" + newJob.id() + "（" + reason + "）", actorId);
        auditService.notifyJobStakeholders(project, item, actorId,
                AiAuditService.dedupeKey("ai:job", job.id(), "transferred", newJob.id()),
                "AI 任务已转移节点：" + item.getItemKey() + " " + stageLabel(job),
                "任务 #" + job.id() + " " + transferSummary + "，接力任务 #"
                        + newJob.id() + " 已入队。");

        // 5) 释放原节点活跃槽位
        repository.recomputeActiveJobs();
        log.info("ai job transferred fromJobId={} toJobId={} fromNode={} targetNode={} actorId={}",
                job.id(), newJob.id(), fromNodeDisplay, targetNode, actorId);
        return jobViewService.toResponse(newJob, project, item, true);
    }

    private TargetNodePin buildManualPin(String targetNode, TargetNodePinSource source,
            long actorId, String reason) {
        OffsetDateTime pinnedAt = OffsetDateTime.now(SHANGHAI);
        long ttlSeconds = properties == null || properties.getPin() == null
                ? 86400L : properties.getPin().getDefaultTtlSeconds();
        OffsetDateTime expiresAt = ttlSeconds > 0 ? pinnedAt.plusSeconds(ttlSeconds) : null;
        return TargetNodePin.manual(targetNode, source, actorId, pinnedAt, expiresAt, reason);
    }

    /** 构造接力任务 payload，保留项目/需求白名单字段并注入进度快照与目标节点。 */
    private Map<String, Object> buildTransferPayload(Job job, Project project, WorkItem item,
            String fromNode, String targetNode, String reason, int nextAttempt,
            Map<String, Object> progressSnapshot) {
        Map<String, Object> payload = new LinkedHashMap<>(job.payload());
        payload.put("projectId", project.getId());
        payload.put("projectKey", project.getKey());
        payload.put("itemId", item.getId());
        payload.put("itemKey", item.getItemKey());
        payload.put("itemType", item.getType());
        payload.put("itemTitle", sanitizer.maskAndTrim(item.getTitle(), 256));
        payload.put("itemDescription", sanitizer.maskAndTrim(item.getDescription(), 20000));
        payload.put("stage", job.stage().name());
        payload.put("triggerType", "TRANSFER");
        payload.put("attempt", nextAttempt);
        payload.put("autoRetryCount", 0);
        payload.put("branch", progressSnapshot.get("branch"));
        payload.put("baseBranch", progressSnapshot.get("baseBranch"));
        payload.put("targetNode", targetNode);
        payload.put("transferredFromJobId", job.id());
        if (fromNode != null && !fromNode.isBlank()) {
            payload.put("transferredFromNode", fromNode);
        } else {
            payload.remove("transferredFromNode");
        }
        payload.put("transferReason", reason);
        payload.put("progressSnapshot", progressSnapshot);
        String workspacePath = configService.projectWorkspacePath(project.getId());
        if (workspacePath != null) {
            payload.put("workspacePath", workspacePath);
        }
        payload.remove("transferredToJobId");
        payload.remove("transferTargetNode");
        payload.remove("transferredAt");
        payload.remove("humanHandled");
        payload.remove("takenOverBy");
        payload.remove("takeoverReason");
        payload.remove("cancelRequestedBy");
        payload.remove("lastErrorCode");
        payload.remove("lastErrorMessage");
        // 接力创建新任务行（started_at 为空），不继承原任务行的审批等待计时；保留 mergeApproved/targetNode。
        AiJobTiming.clearApprovalTimingFields(payload);
        return payload;
    }

    /** 构造重新入队任务（指派重跑）的 payload，复用原分支与工作空间配置。 */
    private Map<String, Object> buildRequeuePayload(Job job, Project project, WorkItem item,
            EffectiveConfig effective, Stage stage, int newAttempt, String targetNode,
            String triggerType, long actorId, String timestamp, String reason) {
        PrecheckRules rules = effective.precheckRules() == null
                ? PrecheckRules.defaults() : effective.precheckRules();
        AiJobCommitResolver.InheritedMetadata inherited =
                AiJobCommitResolver.resolveInheritedMetadata(job, null, repository);
        String branch = job.payloadString("branch");
        if ((branch == null || branch.isBlank()) && inherited.branch() != null) {
            branch = inherited.branch();
        }
        if (branch == null || branch.isBlank()) {
            branch = "agent/" + item.getItemKey();
        }
        String existingBaseBranch = job.payloadString("baseBranch");
        String baseBranchFallback = existingBaseBranch == null || existingBaseBranch.isBlank()
                ? "main" : existingBaseBranch;
        String baseBranch = configService.projectBaseBranch(project.getId(), baseBranchFallback);

        Map<String, Object> payload = new LinkedHashMap<>(job.payload());
        payload.put("projectId", project.getId());
        payload.put("projectKey", project.getKey());
        payload.put("itemId", item.getId());
        payload.put("itemKey", item.getItemKey());
        payload.put("itemType", item.getType());
        payload.put("itemTitle", sanitizer.maskAndTrim(item.getTitle(), 256));
        payload.put("itemDescription", sanitizer.maskAndTrim(item.getDescription(), 20000));
        payload.put("stage", stage.name());
        payload.put("triggerType", triggerType);
        payload.put("attempt", newAttempt);
        payload.put("autoRetryCount", 0);
        payload.put("retryOfJobId", job.id());
        payload.put("targetNode", targetNode);
        payload.put("assignedBy", actorId);
        payload.put("assignedAt", timestamp);
        payload.put("assignedFromJobId", job.id());
        if (reason != null && !reason.isBlank()) {
            payload.put("assignReason", reason);
        } else {
            payload.remove("assignReason");
        }
        payload.put("itemFingerprint", fingerprint.itemFingerprint(item));
        payload.put("branch", branch);
        payload.put("baseBranch", baseBranch);
        if (inherited.commitSha() != null) {
            payload.put("commitSha", inherited.commitSha());
        }
        if (inherited.baseSha() != null
                && AiJobCommitResolver.extractBaseShaFromMap(payload) == null) {
            payload.put("baseSha", inherited.baseSha());
        }
        String workspacePath = configService.projectWorkspacePath(project.getId());
        if (workspacePath != null) {
            payload.put("workspacePath", workspacePath);
        } else {
            payload.remove("workspacePath");
        }
        payload.put("repositoryUrl", rules.repositoryUrl());
        payload.put("gitlabProjectId", rules.gitlabProjectId());
        payload.put("previewUrlTemplate", rules.previewUrlTemplate());
        payload.put("releaseRequireApproval", effective.releaseRequireApproval());
        payload.put("autoMerge", false);
        payload.remove("mergeApproved");
        payload.remove("humanHandled");
        payload.remove("takenOverBy");
        payload.remove("takeoverReason");
        payload.remove("cancelRequestedBy");
        payload.remove("lastErrorCode");
        payload.remove("lastErrorMessage");
        payload.remove("scheduledSlot");
        payload.remove("cronExpression");
        payload.remove("scheduleRunId");
        payload.remove("scheduledStart");
        payload.remove("configSource");
        // 重新入队/换节点重跑时必须清除旧审批 SHA，防止携带过期的 approvalSha 陷入 AI_APPROVAL_STALE 死循环
        payload.remove("approvalSha");
        AiJobTiming.clearApprovalTimingFields(payload);
        return payload;
    }

    /**
     * 采集原任务进度快照：汇总分支、基准分支、提交、推送状态、最近阶段事件日志/摘要、
     * 已完成步骤与验证信息，并继承链式转移的上游快照字段。
     */
    private Map<String, Object> buildProgressSnapshot(Job job, Project project, WorkItem item,
            String fromNode, String targetNode, String reason) {
        Map<String, Object> previousSnapshot = asMap(job.payload().get("progressSnapshot"));
        Map<String, Object> result = job.result();
        List<JobEvent> allEvents = repository.listEventsByJob(job.id(), 200);
        if (allEvents == null) {
            allEvents = List.of();
        }

        String branch = AiTargetNodeResolver.firstNonBlank(
                stringValue(result.get("branch")),
                job.payloadString("branch"),
                stringValue(previousSnapshot.get("branch")),
                "agent/" + item.getItemKey());
        String baseBranch = AiTargetNodeResolver.firstNonBlank(
                job.payloadString("baseBranch"),
                stringValue(previousSnapshot.get("baseBranch")),
                configService.projectBaseBranch(project.getId(), "main"),
                "main");

        String commitSha = AiTargetNodeResolver.firstNonBlank(
                stringValue(result.get("commitSha")),
                stringValue(result.get("commit")),
                stringValue(previousSnapshot.get("commitSha")),
                stringValue(previousSnapshot.get("commit")));
        Boolean pushed = boolValue(result.get("pushed"));
        if (pushed == null) {
            pushed = boolValue(previousSnapshot.get("pushed"));
        }

        String summary = AiTargetNodeResolver.firstNonBlank(
                stringValue(result.get("summary")),
                stringValue(previousSnapshot.get("summary")));
        String logTail = AiTargetNodeResolver.firstNonBlank(
                stringValue(result.get("logTail")),
                stringValue(previousSnapshot.get("logTail")));

        Set<String> completedSteps = new LinkedHashSet<>();
        addStringList(completedSteps, previousSnapshot.get("completedSteps"), MAX_SNAPSHOT_STEPS);
        addStringList(completedSteps, result.get("completedSteps"), MAX_SNAPSHOT_STEPS);

        Map<String, Object> verification = new LinkedHashMap<>(
                asMap(previousSnapshot.get("verification")));
        mergeVerification(verification, result);

        // 遍历原任务事件，提炼最新提交、推送状态、摘要、日志尾部、已完成步骤与验证信息
        String latestEventMessage = null;
        for (JobEvent event : allEvents) {
            if (event == null) {
                continue;
            }
            Map<String, Object> data = event.data() == null ? Map.of() : event.data();
            String eventCommit = AiTargetNodeResolver.firstNonBlank(
                    stringValue(data.get("commitSha")),
                    stringValue(data.get("commit")));
            if (eventCommit != null) {
                commitSha = eventCommit;
            }
            Boolean eventPushed = boolValue(data.get("pushed"));
            if (eventPushed != null) {
                pushed = eventPushed;
            }
            String eventSummary = stringValue(data.get("summary"));
            if (eventSummary != null) {
                summary = eventSummary;
            }
            String eventLog = stringValue(data.get("logTail"));
            if (eventLog != null) {
                logTail = eventLog;
            }
            String step = stringValue(data.get("step"));
            if (step != null && completedSteps.size() < MAX_SNAPSHOT_STEPS) {
                completedSteps.add(sanitizer.maskAndTrim(step, 300));
            }
            addStringList(completedSteps, data.get("completedSteps"), MAX_SNAPSHOT_STEPS);
            addStringList(completedSteps, data.get("steps"), MAX_SNAPSHOT_STEPS);
            mergeVerification(verification, asMap(data.get("verification")));
            mergeVerification(verification, data);

            if (event.message() != null && !event.message().isBlank()) {
                latestEventMessage = event.message();
                if ("PROGRESS".equalsIgnoreCase(event.eventType())
                        && completedSteps.size() < MAX_SNAPSHOT_STEPS) {
                    completedSteps.add(sanitizer.maskAndTrim(event.message(), 300));
                }
            }
        }

        // 若当前阶段尚无提交记录，尝试从同工作项前置已成功阶段补齐同分支的提交与推送状态
        if (commitSha == null) {
            Map<Stage, Job> latestByStage = repository.findLatestJobByStage(item.getId());
            if (latestByStage != null) {
                for (Stage candidate : Stage.ORDER) {
                    Job prev = latestByStage.get(candidate);
                    if (prev == null || prev.id() == job.id()
                            || prev.status() != JobStatus.SUCCEEDED) {
                        continue;
                    }
                    String prevBranch = AiTargetNodeResolver.firstNonBlank(
                            stringValue(prev.result().get("branch")),
                            prev.payloadString("branch"));
                    if (prevBranch != null && !prevBranch.equals(branch)) {
                        continue;
                    }
                    String prevCommit = AiTargetNodeResolver.firstNonBlank(
                            stringValue(prev.result().get("commitSha")),
                            stringValue(prev.result().get("commit")));
                    if (prevCommit != null) {
                        commitSha = prevCommit;
                        Boolean prevPushed = boolValue(prev.result().get("pushed"));
                        pushed = prevPushed != null ? prevPushed : Boolean.TRUE;
                    }
                }
            }
        }

        if (summary == null && latestEventMessage != null) {
            summary = latestEventMessage;
        }
        if (pushed == null) {
            pushed = commitSha != null && !commitSha.isBlank();
        }

        int startIdx = Math.max(0, allEvents.size() - MAX_SNAPSHOT_EVENTS);
        List<Map<String, Object>> recentEvents = new ArrayList<>();
        for (int i = startIdx; i < allEvents.size(); i++) {
            JobEvent event = allEvents.get(i);
            if (event == null) {
                continue;
            }
            Map<String, Object> itemMap = new LinkedHashMap<>();
            itemMap.put("seq", event.seq());
            itemMap.put("eventType", event.eventType());
            itemMap.put("message", sanitizer.maskAndTrim(event.message(), 500));
            itemMap.put("createdAt",
                    event.createdAt() == null ? null : event.createdAt().toString());
            recentEvents.add(itemMap);
        }

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("capturedAt", OffsetDateTime.now(SHANGHAI).toString());
        snapshot.put("fromJobId", job.id());
        snapshot.put("fromNode", fromNode);
        snapshot.put("targetNode", targetNode);
        snapshot.put("fromStatus", job.status().name());
        snapshot.put("stage", stageName(job));
        snapshot.put("attempt", job.attempt());
        snapshot.put("branch", branch);
        snapshot.put("baseBranch", baseBranch);
        snapshot.put("commitSha", commitSha);
        snapshot.put("pushed", pushed);
        snapshot.put("summary", sanitizer.maskAndTrim(summary, 2000));
        snapshot.put("logTail", sanitizer.maskAndTrim(logTail, 4000));
        snapshot.put("recentEvents", recentEvents);
        snapshot.put("completedSteps", new ArrayList<>(completedSteps));
        snapshot.put("verification", sanitizer.maskMap(verification));
        snapshot.put("transferReason", reason);
        return sanitizer.maskMap(snapshot);
    }

    // ------------------------------------------------------------------
    // 内部执行器接口
    // ------------------------------------------------------------------

    /** 执行器领取队列任务（事务内 SKIP LOCKED + 全局/项目/节点并发与执行时段控制）。 */
    @Transactional(rollbackFor = Exception.class)
    public Optional<ExecutorJobResponse> claim(ExecutorPrincipal principal) {
        return claimAt(principal, Instant.now());
    }

    /** 按指定时刻执行任务领取校验（供单测覆盖执行时间窗口与跨午夜边界）。 */
    @Transactional(rollbackFor = Exception.class)
    public Optional<ExecutorJobResponse> claimAt(ExecutorPrincipal principal, Instant now) {
        configService.requireFeatureEnabled();
        if (principal == null || principal.nodeName() == null
                || principal.nodeName().isBlank()) {
            throw new BusinessException(ErrorCode.AI_EXECUTOR_UNAVAILABLE, "执行器身份无效");
        }
        int nodeMaxConcurrency = 1;
        List<String> allowedStages = List.of();
        List<String> projectTags = List.of();
        com.steadtrack.ai.domain.AiModels.ExecutorNode currentNode = null;
        if (principal.nodeId() > 0) {
            currentNode = repository.findNodeById(principal.nodeId()).orElse(null);
        } else {
            currentNode = repository.findNodeByName(principal.nodeName()).orElse(null);
        }
        if (currentNode != null) {
            String manualOverride = currentNode.manualOverride();
            if ("DISABLED".equalsIgnoreCase(currentNode.status())
                    || "OFFLINE".equalsIgnoreCase(manualOverride)) {
                return Optional.empty();
            }
            if (currentNode.drainMode()) {
                return Optional.empty();
            }
            if (AiNodePolicySupport.isInboxQueueMode(currentNode.runtimeConfig())) {
                return Optional.empty();
            }
            if (!AiNodePolicySupport.isWithinWindow(currentNode.scheduleWindow(),
                    currentNode.scheduleTimezone(), now)) {
                return Optional.empty();
            }
            nodeMaxConcurrency = Math.max(1, currentNode.maxConcurrency());
            allowedStages = AiNodePolicySupport.allowedStages(currentNode.runtimeConfig());
            projectTags = AiNodePolicySupport.projectTags(currentNode.runtimeConfig());
        }
        repository.lockClaim();
        if (currentNode != null) {
            long runningOnNode = repository.countRunningJobsByOwner(principal.nodeName());
            if (runningOnNode >= nodeMaxConcurrency) {
                return Optional.empty();
            }
        }
        Optional<Job> claimable = repository.findClaimableJob(
                runtimeSettings.maxGlobalConcurrency(), principal.nodeName(),
                nodeMaxConcurrency, allowedStages, projectTags);
        if (claimable.isEmpty()) {
            return Optional.empty();
        }
        Job queuedJob = claimable.get();
        if (queuedJob.stage() == Stage.RELEASE) {
            return rejectDeprecatedReleaseOnClaim(queuedJob);
        }
        Job running = repository.markRunning(queuedJob.id(), principal.nodeName(),
                runtimeSettings.leaseSeconds());
        running = settleApprovalResumeIfNeeded(queuedJob, running);
        repository.recomputeActiveJobs();
        JobContext context = loadContextOrNull(running);
        if (context == null) {
            String message = "任务关联的项目或工作项不存在，无法执行";
            repository.markFailed(running.id(), Map.of("errorMessage", message),
                    "AI_CONTEXT_MISSING", message);
            auditService.appendJobEvent(running, "STAGE_FAILED", message,
                    auditService.eventData("stage", stageName(running)));
            repository.recomputeActiveJobs();
            log.warn("ai claim skipped: missing project/item jobId={}", running.id());
            return Optional.empty();
        }
        orchestrator.onStageStarted(running, context.project(), context.item(),
                principal.nodeName());
        return Optional.of(toExecutorJob(running, context));
    }

    // ------------------------------------------------------------------
    // REGENT 方言：claim / events / complete / fail / reconcile
    // ------------------------------------------------------------------

    /** REGENT claim：204 空队列由控制器处理；返回裸任务视图（jobId 字符串）。 */
    @Transactional(rollbackFor = Exception.class)
    public Optional<RegentDtos.ClaimedJob> claimRegent(ExecutorPrincipal principal, Instant now) {
        configService.requireFeatureEnabled();
        if (principal == null || principal.nodeName() == null || principal.nodeName().isBlank()) {
            throw new RegentException(RegentErrorCode.NODE_UNKNOWN,
                    AiExecutorRegistry.MSG_INVALID);
        }
        ExecutorNode node = repository.findNodeById(principal.nodeId()).orElse(null);
        if (node == null) {
            throw new RegentException(RegentErrorCode.NODE_UNKNOWN,
                    AiExecutorRegistry.deletedMessage(principal.nodeName()));
        }
        if ("DISABLED".equalsIgnoreCase(node.status())) {
            throw new RegentException(RegentErrorCode.NODE_UNKNOWN,
                    AiExecutorRegistry.disabledMessage(node.name()));
        }
        if (!executorRegistry.claimEnabled(node, now)) {
            return Optional.empty();
        }
        OffsetDateTime nowOd = OffsetDateTime.ofInstant(
                now == null ? Instant.now() : now, SHANGHAI);
        long minIntervalMs = properties.getExecutor().getClaimMinIntervalMs();
        if (minIntervalMs > 0 && node.lastClaimAt() != null) {
            long elapsedMs = java.time.Duration.between(node.lastClaimAt(), nowOd).toMillis();
            if (elapsedMs >= 0 && elapsedMs < minIntervalMs) {
                throw new RegentException(RegentErrorCode.RATE_LIMITED,
                        "claim 过于频繁：单节点最小间隔 " + minIntervalMs + "ms", 1);
            }
        }
        repository.touchNodeLastClaim(node.id(), nowOd.toInstant());

        List<ExecutorNodeAgent> agents = repository.listNodeAgents(node.id());
        Map<String, Object> caps = node.capabilities() == null ? Map.of() : node.capabilities();
        boolean aggregate = caps.get("agents") instanceof List<?> l && !l.isEmpty();
        String perAgentId = aggregate ? null : perAgentIdOf(node);
        int nodeMax = Math.max(1, node.maxConcurrency());
        Integer reportedMax = reportedMaxConcurrency(caps, agents, aggregate, perAgentId);
        int effectiveMax = reportedMax == null ? nodeMax : Math.min(nodeMax, reportedMax);
        List<String> platformAllowed = executorRegistry.allowedStagesFor(node);
        List<String> reportedStages = reportedStages(caps, agents, aggregate, perAgentId);
        List<String> effectiveStages = effectiveStages(platformAllowed, reportedStages);
        List<String> thinkingLevels = reportedThinkingLevels(caps, agents, aggregate, perAgentId);

        repository.lockClaim();
        long runningOnNode = repository.countRunningJobsByOwner(principal.nodeName());
        if (runningOnNode >= effectiveMax) {
            return Optional.empty();
        }
        ClaimCriteria criteria = new ClaimCriteria(
                runtimeSettings.maxGlobalConcurrency(), principal.nodeName(), effectiveMax,
                effectiveStages, AiNodePolicySupport.projectTags(node.runtimeConfig()),
                true, aggregate, perAgentId, thinkingLevels);
        Optional<Job> claimable = repository.findClaimableJob(criteria);
        if (claimable.isEmpty()) {
            return Optional.empty();
        }
        Job queuedJob = claimable.get();
        if (queuedJob.stage() == Stage.RELEASE) {
            rejectDeprecatedReleaseOnClaim(queuedJob);
            return Optional.empty();
        }
        // payload 大小守卫（返回前触发 413）
        guardRegentPayloadSize(queuedJob);

        Job running = repository.markRunning(queuedJob.id(), principal.nodeName(),
                runtimeSettings.leaseSeconds());
        running = settleApprovalResumeIfNeeded(queuedJob, running);
        repository.recomputeActiveJobs();
        JobContext context = loadContextOrNull(running);
        if (context == null) {
            String message = "任务关联的项目或工作项不存在，无法执行";
            repository.markFailed(running.id(), Map.of("errorMessage", message),
                    "AI_CONTEXT_MISSING", message);
            auditService.appendJobEvent(running, "STAGE_FAILED", message,
                    auditService.eventData("stage", stageName(running)));
            repository.recomputeActiveJobs();
            log.warn("ai claim skipped: missing project/item jobId={}", running.id());
            return Optional.empty();
        }
        orchestrator.onStageStarted(running, context.project(), context.item(),
                principal.nodeName());
        Map<String, Object> payload = sanitizer.maskMap(running.payload());
        String agentIdForPayload = aggregate ? running.targetAgent() : perAgentId;
        if (agentIdForPayload != null && !agentIdForPayload.isBlank()) {
            payload.put("agentId", agentIdForPayload);
        }
        if (running.targetAgent() != null && !running.targetAgent().isBlank()) {
            payload.put("targetAgent", running.targetAgent());
        }
        String resolvedThinking = resolveThinkingLevel(running.thinkingLevel(), caps, agents,
                aggregate, perAgentId);
        if (resolvedThinking != null) {
            payload.put("thinkingLevel", resolvedThinking);
        } else {
            payload.remove("thinkingLevel");
        }
        String workspace = firstNonEmptyStr(running.payload().get("workspace"),
                running.payload().get("workspacePath"));
        if (!workspace.isEmpty()) {
            payload.put("workspace", workspace);
            payload.put("workspaceHint", workspace);
        }
        payload.put("inputs", buildRegentInputs(payload));
        String prompt = renderPrompt(running.stage(), payload, null, false);
        if (!prompt.isBlank()) {
            payload.put("prompt", prompt);
        }
        return Optional.of(new RegentDtos.ClaimedJob(
                String.valueOf(running.id()),
                principal.nodeName(),
                running.attempt(),
                stageName(running),
                context.project().getKey(),
                context.item().getItemKey(),
                payload));
    }

    private void guardRegentPayloadSize(Job job) {
        int promptMax = properties.getExecutor().getPromptMaxBytes();
        int payloadMax = properties.getExecutor().getPayloadMaxBytes();
        Object prompt = job.payload().get("prompt");
        if (prompt != null && String.valueOf(prompt).getBytes(java.nio.charset.StandardCharsets.UTF_8)
                .length > promptMax) {
            throw new RegentException(RegentErrorCode.PAYLOAD_TOO_LARGE,
                    "payload.prompt 超过上限 " + promptMax + " 字节");
        }
        Object inputs = job.payload().get("inputs");
        if (inputs != null && repository.toJson(inputs)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8).length > payloadMax) {
            throw new RegentException(RegentErrorCode.PAYLOAD_TOO_LARGE,
                    "payload.inputs 超过上限 " + payloadMax + " 字节");
        }
    }

    private Integer reportedMaxConcurrency(Map<String, Object> caps,
            List<ExecutorNodeAgent> agents, boolean aggregate, String perAgentId) {
        if (caps.get("maxConcurrency") instanceof Number n && n.intValue() > 0) {
            return n.intValue();
        }
        if (aggregate) {
            Integer min = null;
            for (ExecutorNodeAgent agent : agents) {
                if (!"ACTIVE".equalsIgnoreCase(agent.status())
                        || agent.maxConcurrency() == null || agent.maxConcurrency() <= 0) {
                    continue;
                }
                min = min == null ? agent.maxConcurrency()
                        : Math.min(min, agent.maxConcurrency());
            }
            return min;
        }
        if (perAgentId != null) {
            for (ExecutorNodeAgent agent : agents) {
                if (perAgentId.equals(agent.agentId()) && agent.maxConcurrency() != null
                        && agent.maxConcurrency() > 0) {
                    return agent.maxConcurrency();
                }
            }
        }
        return null;
    }

    private List<String> reportedStages(Map<String, Object> caps, List<ExecutorNodeAgent> agents,
            boolean aggregate, String perAgentId) {
        if (caps.get("stages") instanceof List<?> list && !list.isEmpty()) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null) {
                    out.add(String.valueOf(item).trim().toUpperCase(Locale.ROOT));
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        List<String> union = new ArrayList<>();
        for (ExecutorNodeAgent agent : agents) {
            if (!"ACTIVE".equalsIgnoreCase(agent.status())) {
                continue;
            }
            if (!aggregate && perAgentId != null && !perAgentId.equals(agent.agentId())) {
                continue;
            }
            if (agent.stages() != null) {
                for (String stage : agent.stages()) {
                    if (stage != null && !union.contains(stage)) {
                        union.add(stage.toUpperCase(Locale.ROOT));
                    }
                }
            }
        }
        return union.isEmpty() ? null : union;
    }

    private List<String> effectiveStages(List<String> platformAllowed, List<String> reported) {
        if ((reported == null || reported.isEmpty())) {
            return platformAllowed;
        }
        if (platformAllowed == null || platformAllowed.isEmpty()) {
            return reported;
        }
        List<String> intersection = new ArrayList<>();
        for (String stage : platformAllowed) {
            if (reported.contains(stage)) {
                intersection.add(stage);
            }
        }
        return intersection;
    }

    private List<String> reportedThinkingLevels(Map<String, Object> caps,
            List<ExecutorNodeAgent> agents, boolean aggregate, String perAgentId) {
        if (caps.get("thinkingLevels") instanceof List<?> list && !list.isEmpty()) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                String level = item == null ? null
                        : AiExecutorCapabilityParser.normalizeThinkingLevel(String.valueOf(item));
                if (level != null) {
                    out.add(level);
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        for (ExecutorNodeAgent agent : agents) {
            if (!"ACTIVE".equalsIgnoreCase(agent.status())) {
                continue;
            }
            if (!aggregate && perAgentId != null && !perAgentId.equals(agent.agentId())) {
                continue;
            }
            if (agent.thinkingLevels() != null && !agent.thinkingLevels().isEmpty()) {
                return agent.thinkingLevels();
            }
        }
        // 未知/缺失不猜测：不支持任何指定思考等级
        return null;
    }

    private String resolveThinkingLevel(String taskThinking, Map<String, Object> caps,
            List<ExecutorNodeAgent> agents, boolean aggregate, String perAgentId) {
        if (taskThinking != null && !taskThinking.isBlank()) {
            List<String> supported = reportedThinkingLevels(caps, agents, aggregate, perAgentId);
            String normalized = AiExecutorCapabilityParser.normalizeThinkingLevel(taskThinking);
            if (normalized != null && supported != null && supported.contains(normalized)) {
                return normalized;
            }
            return normalized;
        }
        Object defaultTop = caps.get("defaultThinkingLevel");
        if (defaultTop != null) {
            String normalized = AiExecutorCapabilityParser.normalizeThinkingLevel(
                    String.valueOf(defaultTop));
            if (normalized != null) {
                return normalized;
            }
        }
        for (ExecutorNodeAgent agent : agents) {
            if (!"ACTIVE".equalsIgnoreCase(agent.status())) {
                continue;
            }
            if (!aggregate && perAgentId != null && !perAgentId.equals(agent.agentId())) {
                continue;
            }
            if (agent.defaultThinkingLevel() != null) {
                return agent.defaultThinkingLevel();
            }
        }
        return null;
    }

    /** REGENT 批量事件上报。 */
    @Transactional(rollbackFor = Exception.class)
    public RegentDtos.EventsResponse regentEvents(ExecutorPrincipal principal,
            RegentDtos.EventsRequest request) {
        configService.requireFeatureEnabled();
        if (request == null) {
            throw new RegentException(RegentErrorCode.INVALID_REQUEST, "请求体不能为空");
        }
        validateRegentNodeId(request.nodeId(), principal);
        long jobId = parseRegentJobId(request.jobId());
        List<RegentDtos.EventItem> events = request.events();
        if (events == null || events.isEmpty()) {
            throw new RegentException(RegentErrorCode.INVALID_REQUEST, "events 不能为空");
        }
        int maxBatch = properties.getExecutor().getEventMaxBatch();
        if (events.size() > maxBatch) {
            throw new RegentException(RegentErrorCode.BATCH_TOO_LARGE,
                    "单批事件数 " + events.size() + " 超过上限 " + maxBatch);
        }
        int lastSeq = 0;
        int maxChars = properties.getExecutor().getEventMaxChars();
        for (RegentDtos.EventItem event : events) {
            if (event == null || event.type() == null
                    || !REGENT_EVENT_TYPES.contains(event.type().trim().toUpperCase(Locale.ROOT))) {
                throw new RegentException(RegentErrorCode.INVALID_EVENT,
                        "事件类型不在枚举内：" + (event == null ? "null" : event.type()));
            }
            if (event.seq() == null || event.seq() <= 0 || event.seq() <= lastSeq) {
                throw new RegentException(RegentErrorCode.INVALID_REQUEST,
                        "事件 seq 必须为正整数且严格递增");
            }
            lastSeq = event.seq();
        }
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw new RegentException(RegentErrorCode.JOB_NOT_FOUND, "任务不存在：" + jobId);
        }
        if (job.status() != JobStatus.RUNNING
                || !principal.nodeName().equals(job.leaseOwner())) {
            throw new RegentException(RegentErrorCode.STALE_ATTEMPT,
                    "任务不在 RUNNING 或租约不属于该节点：" + jobId);
        }
        int accepted = 0;
        for (RegentDtos.EventItem event : events) {
            String type = event.type().trim().toUpperCase(Locale.ROOT);
            String rawMessage = event.message() == null || event.message().isBlank()
                    ? type : event.message();
            String message = sanitizer.maskAndTrim(rawMessage, maxChars);
            Map<String, Object> data = new LinkedHashMap<>();
            if (event.data() != null) {
                data.putAll(sanitizer.maskMap(event.data()));
            }
            if (event.ts() != null) {
                data.put("ts", event.ts());
            }
            data.put("executorSeq", event.seq());
            Optional<JobEvent> inserted = repository.appendExecutorEventIfAbsent(job.id(),
                    job.projectId(), type, message, data, event.seq());
            if (inserted.isPresent()) {
                accepted++;
            }
        }
        int leaseSeconds = runtimeSettings.leaseSeconds();
        repository.renewJobLease(job.id(), leaseSeconds);
        Job refreshed = repository.findJob(job.id()).orElse(job);
        return new RegentDtos.EventsResponse(accepted, refreshed.cancelRequested(), leaseSeconds);
    }

    /** REGENT 完成回执：attempt 围栏 + 终态幂等指纹 + 结果适配。 */
    @Transactional(rollbackFor = Exception.class)
    public RegentDtos.TerminalResponse regentComplete(ExecutorPrincipal principal,
            RegentDtos.CompleteRequest request) {
        configService.requireFeatureEnabled();
        if (request == null) {
            throw new RegentException(RegentErrorCode.INVALID_REQUEST, "请求体不能为空");
        }
        validateRegentNodeId(request.nodeId(), principal);
        long jobId = parseRegentJobId(request.jobId());
        String summary = truncateStr(request.summary(), properties.getExecutor().getSummaryMax());
        String logTail = truncateStr(request.logTail(), properties.getExecutor().getLogTailMax());
        Map<String, Object> rawResultInput = request.result() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(request.result());
        if (summary != null) {
            rawResultInput.put("summary", summary);
        }
        Map<String, Object> fpFields = new LinkedHashMap<>();
        fpFields.put("nodeId", principal.nodeId());
        fpFields.put("jobId", jobId);
        fpFields.put("attempt", request.attempt());
        fpFields.put("summary", summary);
        fpFields.put("logTail", logTail);
        fpFields.put("result", rawResultInput);
        String fingerprint = sha256Hex("COMPLETE|" + repository.toJson(canonicalize(fpFields)));

        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw new RegentException(RegentErrorCode.JOB_NOT_FOUND, "任务不存在：" + jobId);
        }
        requireJobVisibleToNode(job, principal);
        if (isTerminalForFence(job.status())) {
            return terminalReplay(job, fingerprint);
        }
        if (job.status() != JobStatus.RUNNING) {
            throw new RegentException(RegentErrorCode.STALE_ATTEMPT,
                    "任务当前状态为 " + job.status() + "，不可提交完成回执");
        }
        if (request.attempt() != null && request.attempt() != job.attempt()) {
            throw new RegentException(RegentErrorCode.STALE_ATTEMPT,
                    "attempt 已过期：请求 " + request.attempt() + "，当前 " + job.attempt());
        }
        if (job.leaseOwner() == null || !principal.nodeName().equals(job.leaseOwner())) {
            throw new RegentException(RegentErrorCode.STALE_ATTEMPT, "租约不属于该节点");
        }
        int resultMax = properties.getExecutor().getPayloadMaxBytes();
        if (repository.toJson(rawResultInput).getBytes(java.nio.charset.StandardCharsets.UTF_8)
                .length > resultMax) {
            throw new RegentException(RegentErrorCode.PAYLOAD_TOO_LARGE,
                    "result JSON 超过上限 " + resultMax + " 字节");
        }
        JobContext context = loadContext(job);
        RegentResultNormalizer.Normalized normalized = resultNormalizer.normalize(job,
                rawResultInput);
        if (!normalized.valid()) {
            Map<String, Object> failResult = new LinkedHashMap<>(normalized.result());
            failResult.put("errorCode", "AI_INVALID_OUTPUT");
            failResult.put("errorMessage", normalized.invalidMessage());
            orchestrator.onStageFail(job, context.project(), context.item(),
                    principal.nodeName(), "AI_INVALID_OUTPUT", normalized.invalidMessage(),
                    failResult, logTail, false, EffortReport.empty());
        } else {
            orchestrator.onStageComplete(job, context.project(), context.item(),
                    principal.nodeName(), normalized.result(), summary, logTail,
                    EffortReport.empty());
        }
        repository.recomputeActiveJobs();
        Job updated = repository.findJob(jobId).orElse(job);
        if (isTerminalForFence(updated.status())) {
            repository.updateTerminalFingerprint(jobId, "COMPLETE", fingerprint,
                    OffsetDateTime.now(SHANGHAI));
        }
        return new RegentDtos.TerminalResponse(true, "ACCEPTED");
    }

    /** REGENT 失败回执：attempt 围栏 + 终态幂等指纹 + 取消识别。 */
    @Transactional(rollbackFor = Exception.class)
    public RegentDtos.TerminalResponse regentFail(ExecutorPrincipal principal,
            RegentDtos.FailRequest request) {
        configService.requireFeatureEnabled();
        if (request == null) {
            throw new RegentException(RegentErrorCode.INVALID_REQUEST, "请求体不能为空");
        }
        validateRegentNodeId(request.nodeId(), principal);
        long jobId = parseRegentJobId(request.jobId());
        String errorCode = request.errorCode() == null ? "AI_STAGE_FAILED"
                : request.errorCode().trim();
        if (errorCode.length() > 64) {
            errorCode = errorCode.substring(0, 64);
        }
        String errorMessage = truncateStr(request.errorMessage(),
                properties.getExecutor().getErrmsgMax());
        String logTail = truncateStr(request.logTail(), properties.getExecutor().getLogTailMax());
        boolean retryable = request.retryable() == null || request.retryable();
        Map<String, Object> fpFields = new LinkedHashMap<>();
        fpFields.put("nodeId", principal.nodeId());
        fpFields.put("jobId", jobId);
        fpFields.put("attempt", request.attempt());
        fpFields.put("errorCode", errorCode);
        fpFields.put("errorMessage", errorMessage);
        fpFields.put("retryable", retryable);
        fpFields.put("logTail", logTail);
        String fingerprint = sha256Hex("FAIL|" + repository.toJson(canonicalize(fpFields)));

        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw new RegentException(RegentErrorCode.JOB_NOT_FOUND, "任务不存在：" + jobId);
        }
        requireJobVisibleToNode(job, principal);
        if (isTerminalForFence(job.status())) {
            return terminalReplay(job, fingerprint);
        }
        if (job.status() != JobStatus.RUNNING) {
            throw new RegentException(RegentErrorCode.STALE_ATTEMPT,
                    "任务当前状态为 " + job.status() + "，不可提交失败回执");
        }
        if (request.attempt() != null && request.attempt() != job.attempt()) {
            throw new RegentException(RegentErrorCode.STALE_ATTEMPT,
                    "attempt 已过期：请求 " + request.attempt() + "，当前 " + job.attempt());
        }
        if (job.leaseOwner() == null || !principal.nodeName().equals(job.leaseOwner())) {
            throw new RegentException(RegentErrorCode.STALE_ATTEMPT, "租约不属于该节点");
        }
        JobContext context = loadContext(job);
        String upperCode = errorCode.toUpperCase(Locale.ROOT);
        if (upperCode.startsWith("CANCELED") || upperCode.startsWith("CANCELLED")) {
            Map<String, Object> result = new LinkedHashMap<>(job.result());
            result.put("errorCode", errorCode);
            result.put("errorMessage", errorMessage == null ? "执行器已取消任务" : errorMessage);
            result.put("executorCancelAcked", true);
            result.put("summary", errorMessage == null ? "执行器已取消任务" : errorMessage);
            repository.markCanceled(job.id(), result,
                    errorMessage == null || errorMessage.isBlank()
                            ? "执行器回执 CANCELED" : errorMessage);
            auditService.appendJobEvent(job, "STAGE_CANCELED",
                    "执行器回执取消（" + errorCode + "）",
                    auditService.eventData("stage", job.stage().name(), "errorCode", errorCode,
                            "attempt", job.attempt()));
            auditService.appendWorkItemEvent(context.item().getId(), "ai_stage_canceled", null,
                    job.stage().name() + " #" + job.id() + " CANCELED", job.createdBy());
        } else {
            orchestrator.onStageFail(job, context.project(), context.item(),
                    principal.nodeName(), errorCode,
                    errorMessage == null || errorMessage.isBlank()
                            ? "AI 阶段执行失败" : errorMessage,
                    new LinkedHashMap<>(job.result()), logTail, retryable,
                    EffortReport.empty());
        }
        repository.recomputeActiveJobs();
        Job updated = repository.findJob(jobId).orElse(job);
        if (isTerminalForFence(updated.status())) {
            repository.updateTerminalFingerprint(jobId, "FAIL", fingerprint,
                    OffsetDateTime.now(SHANGHAI));
        }
        return new RegentDtos.TerminalResponse(true, "ACCEPTED");
    }

    /** REGENT 只读对账（不续租、不改状态）。 */
    @Transactional(readOnly = true)
    public RegentDtos.JobReconciliation regentReconcile(String rawJobId,
            ExecutorPrincipal principal) {
        long jobId = parseRegentJobId(rawJobId);
        Job job = repository.findJob(jobId)
                .orElseThrow(() -> new RegentException(RegentErrorCode.JOB_NOT_FOUND,
                        "任务不存在：" + jobId));
        requireJobVisibleToNode(job, principal);
        boolean terminal = isTerminalForFence(job.status());
        Object summary = job.result().get("summary");
        return new RegentDtos.JobReconciliation(
                String.valueOf(job.id()),
                job.status().name(),
                job.attempt(),
                job.leaseOwner(),
                terminal ? null : job.leaseExpiresAt(),
                job.heartbeatAt(),
                job.nextAttemptAt(),
                job.cancelRequested(),
                terminal,
                summary == null ? null : truncateStr(String.valueOf(summary), 2000));
    }

    private RegentDtos.TerminalResponse terminalReplay(Job job, String fingerprint) {
        String stored = job.terminalRequestHash();
        if (stored != null && stored.equals(fingerprint)) {
            return new RegentDtos.TerminalResponse(true, "ALREADY_TERMINAL");
        }
        throw new RegentException(RegentErrorCode.TERMINAL_CONFLICT,
                "任务已终态且本次回执内容与首次不一致");
    }

    private static boolean isTerminalForFence(JobStatus status) {
        return status == JobStatus.SUCCEEDED || status == JobStatus.FAILED
                || status == JobStatus.CANCELED || status == JobStatus.WAITING_HUMAN;
    }

    private void validateRegentNodeId(String requestNodeId, ExecutorPrincipal principal) {
        if (requestNodeId != null && !requestNodeId.isBlank()
                && !String.valueOf(principal.nodeId()).equals(requestNodeId.trim())) {
            throw new RegentException(RegentErrorCode.NODE_MISMATCH,
                    "请求 nodeId 与令牌所属节点不一致");
        }
    }

    private static long parseRegentJobId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new RegentException(RegentErrorCode.INVALID_REQUEST, "jobId 不能为空");
        }
        try {
            long id = Long.parseLong(raw.trim());
            if (id <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new RegentException(RegentErrorCode.INVALID_REQUEST, "jobId 非法：" + raw);
        }
    }

    private void requireJobVisibleToNode(Job job, ExecutorPrincipal principal) {
        String node = principal == null ? null : principal.nodeName();
        if (node == null) {
            throw new RegentException(RegentErrorCode.JOB_NOT_FOUND,
                    "任务不存在或不属于该节点：" + job.id());
        }
        if (node.equals(job.leaseOwner()) || node.equals(job.targetNodeName())
                || node.equals(job.assignedNodeName())
                || node.equals(job.payloadString("lastExecutorName"))) {
            return;
        }
        throw new RegentException(RegentErrorCode.JOB_NOT_FOUND,
                "任务不存在或不属于该节点：" + job.id());
    }

    private static String truncateStr(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            java.util.TreeMap<String, Object> sorted = new java.util.TreeMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                sorted.put(String.valueOf(e.getKey()), canonicalize(e.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(canonicalize(item));
            }
            return out;
        }
        return value;
    }

    private static String sha256Hex(String text) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    digest.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /** 执行器上报事件：校验 lease 持有者、续租并返回取消状态。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorEventResponse executorEvent(long jobId, ExecutorPrincipal principal,
            ExecutorEventRequest request) {
        configService.requireFeatureEnabled();
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        // 已因节点转移取消的原任务：向原执行器返回 cancelRequested=true 以尽快中止进程，不再续租或追加事件
        if (isTransferredCanceledForOwner(job, principal)) {
            return new ExecutorEventResponse(job.id(), 0, true, null);
        }
        requireRunningOwner(job, principal);
        String eventType = normalizeEventType(request == null ? null : request.eventType());
        String message = sanitizer.maskAndTrim(
                request == null || request.message() == null || request.message().isBlank()
                        ? eventType : request.message(), 4000);
        JobEvent event = auditService.appendJobEvent(job, eventType, message,
                request == null ? null : request.data());
        repository.renewJobLease(job.id(), runtimeSettings.leaseSeconds());
        Job refreshed = repository.findJob(job.id()).orElse(job);
        return new ExecutorEventResponse(job.id(), event.seq(), refreshed.cancelRequested(),
                refreshed.leaseExpiresAt());
    }

    /** 执行器完成回调：重复回调幂等返回当前状态。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorCompleteResponse executorComplete(long jobId, ExecutorPrincipal principal,
            ExecutorCompleteRequest request) {
        configService.requireFeatureEnabled();
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        if (job.status() != JobStatus.RUNNING) {
            if (job.status() == JobStatus.QUEUED || job.status() == JobStatus.PRECHECKING) {
                throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                        "任务当前状态为 " + job.status() + "，不在执行中，无法提交完成回调");
            }
            ackTransferredCancelIfNeeded(job, principal);
            return new ExecutorCompleteResponse(job.id(), job.status().name(), stageName(job),
                    null, job.status() == JobStatus.WAITING_HUMAN, true);
        }
        requireOwner(job, principal);
        JobContext context = loadContext(job);
        ExecutorCompleteRequest req = request == null
                ? new ExecutorCompleteRequest(null, null, null) : request;
        EffortReport effort = new EffortReport(req.actualSeconds(), req.baseEstimatedHours(),
                req.bufferHours(), req.attemptKey());
        CompletionOutcome outcome = orchestrator.onStageComplete(job, context.project(),
                context.item(), principal.nodeName(), req.result(), req.summary(), req.logTail(),
                effort);
        repository.recomputeActiveJobs();
        return new ExecutorCompleteResponse(job.id(), outcome.status().name(), stageName(job),
                outcome.nextJobId(), outcome.waitingHuman(), false);
    }

    /** 执行器失败回调：重复回调幂等返回当前状态。 */
    @Transactional(rollbackFor = Exception.class)
    public ExecutorFailResponse executorFail(long jobId, ExecutorPrincipal principal,
            ExecutorFailRequest request) {
        configService.requireFeatureEnabled();
        Job job = repository.lockJob(jobId);
        if (job == null) {
            throw jobNotFound(jobId);
        }
        if (job.status() != JobStatus.RUNNING) {
            if (job.status() == JobStatus.PRECHECKING) {
                throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                        "任务当前状态为 " + job.status() + "，无法提交失败回调");
            }
            ackTransferredCancelIfNeeded(job, principal);
            return new ExecutorFailResponse(job.id(), job.status().name(), stageName(job),
                    job.attempt(), job.nextAttemptAt(), true);
        }
        requireOwner(job, principal);
        JobContext context = loadContext(job);
        ExecutorFailRequest req = request == null
                ? new ExecutorFailRequest(null, null, null, null) : request;
        boolean retryable = req.retryable() == null || req.retryable();
        EffortReport effort = new EffortReport(req.actualSeconds(), req.baseEstimatedHours(),
                req.bufferHours(), req.attemptKey());
        FailureOutcome outcome = orchestrator.onStageFail(job, context.project(),
                context.item(), principal.nodeName(), req.errorCode(), req.errorMessage(), null,
                req.logTail(), retryable, effort);
        repository.recomputeActiveJobs();
        return new ExecutorFailResponse(job.id(), outcome.status().name(), stageName(job),
                outcome.attempt(), outcome.nextAttemptAt(), false);
    }

    // ------------------------------------------------------------------
    // 租约回收与超时扫描（由 AiJobLeaseManager 定时调用）
    // ------------------------------------------------------------------

    /** 回收租约过期的 RUNNING 任务：重新入队或标记失败。 */
    @Transactional(rollbackFor = Exception.class)
    public int reclaimExpiredLeases() {
        if (!properties.isEnabled()) {
            return 0;
        }
        List<Job> candidates = repository.findExpiredRunningLeases();
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        int processed = 0;
        for (Job candidate : candidates) {
            Job job = repository.lockJob(candidate.id());
            if (job == null || job.status() != JobStatus.RUNNING) {
                continue;
            }
            if (job.leaseExpiresAt() == null || !job.leaseExpiresAt().isBefore(now)) {
                continue;
            }
            JobContext context = loadContextOrNull(job);
            if (context == null) {
                String message = "任务关联的项目或工作项不存在，租约回收失败";
                repository.markFailed(job.id(), Map.of("errorMessage", message),
                        "AI_CONTEXT_MISSING", message);
                continue;
            }
            orchestrator.onLeaseExpired(job, context.project(), context.item());
            processed++;
        }
        if (processed > 0) {
            repository.recomputeActiveJobs();
        }
        return processed;
    }

    /** 释放原亲和节点已离线的任务亲和（T-23，由租约清扫调用）并记审计。 */
    @Transactional(rollbackFor = Exception.class)
    public int releaseOfflineRetryAffinity() {
        List<Long> released = repository.releaseRetryAffinityForOfflineNodes(
                runtimeSettings.executorHeartbeatTimeoutSeconds());
        for (Long id : released) {
            Job job = repository.findJob(id).orElse(null);
            if (job != null) {
                auditService.appendJobEvent(job, "RETRY_AFFINITY_RELEASED",
                        "原亲和节点已离线，任务重试亲和已释放，可由其他合格节点领取",
                        auditService.eventData("stage", job.stage().name(),
                                "retryAffinityNode", job.retryAffinityNode()));
            }
        }
        return released.size();
    }

    /** 扫描阶段超时：取消执行并标记失败。 */
    @Transactional(rollbackFor = Exception.class)
    public int enforceTimeouts() {
        if (!properties.isEnabled()) {
            return 0;
        }
        List<Job> candidates = repository.findTimedOutRunning();
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        int processed = 0;
        for (Job candidate : candidates) {
            Job job = repository.lockJob(candidate.id());
            if (job == null || job.status() != JobStatus.RUNNING || job.startedAt() == null) {
                continue;
            }
            EffectiveConfig effective = configService.effective(job.projectId(), job.itemId());
            int timeoutSeconds = Math.max(1, effective.stageTimeoutSeconds());
            if (!AiJobTiming.isTimedOut(job, timeoutSeconds, now)) {
                continue;
            }
            JobContext context = loadContextOrNull(job);
            if (context == null) {
                String message = "任务关联的项目或工作项不存在，超时回收失败";
                repository.markFailed(job.id(), Map.of("errorMessage", message),
                        "AI_CONTEXT_MISSING", message);
                continue;
            }
            if (job.cancelRequested()) {
                orchestrator.finalizeCancel(job, context.project(), context.item(),
                        job.cancellationReason(), job.createdBy(),
                        Boolean.TRUE.equals(boolValue(job.payload().get("humanHandled"))));
            } else {
                orchestrator.onStageTimeout(job, context.project(), context.item(), timeoutSeconds);
            }
            processed++;
        }
        if (processed > 0) {
            repository.recomputeActiveJobs();
        }
        return processed;
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 校验工作项当前不在活跃联合迭代集的冻结/排队/发布保护期内；处于这些状态时禁止覆盖源分支。 */
    private void requireNotInProtectedJointIteration(long itemId) {
        Optional<JointIteration> protectedJi = isInProtectedJointIteration(itemId);
        if (protectedJi.isPresent()) {
            JointIteration ji = protectedJi.get();
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "工作项正处于联合迭代集 " + ji.getJointIterationKey()
                            + " 的 " + ji.getStatus().name() + " 保护状态，禁止重跑或覆盖源分支",
                    Map.of("jointIterationId", ji.getId(),
                            "jointIterationKey", ji.getJointIterationKey(),
                            "status", ji.getStatus().name()));
        }
    }

    private Optional<JointIteration> isInProtectedJointIteration(long itemId) {
        if (jointIterationRepository == null) {
            return Optional.empty();
        }
        Optional<JointIterationMember> memberOpt =
                jointIterationRepository.findActiveMemberByWorkItemId(itemId);
        if (memberOpt.isEmpty()) {
            return Optional.empty();
        }
        Optional<JointIteration> jiOpt = jointIterationRepository.findJointIteration(
                memberOpt.get().getJointIterationId());
        if (jiOpt.isEmpty()) {
            return Optional.empty();
        }
        JointIterationStatus status = jiOpt.get().getStatus();
        if (status == JointIterationStatus.FROZEN
                || status == JointIterationStatus.QUEUED
                || status == JointIterationStatus.PUBLISHING) {
            return jiOpt;
        }
        return Optional.empty();
    }

    /**
     * 校验工作项是否曾被联合迭代整体回滚且分支仍停留在旧提交（或未基于最新基线重放）。
     *
     * <p>防止 Git revert-merge 后直接重跑/复用旧分支导致再次入集时共同祖先已包含旧提交而静默丢代码。</p>
     */
    private void requireReplayedAfterRollback(Project project, WorkItem item,
            String targetBranch, @Nullable Job contextJob) {
        if (jointIterationRepository == null || project == null || item == null) {
            return;
        }
        Optional<ReleaseSnapshot> latestSnapOpt =
                jointIterationRepository.findLatestPublishedSnapshotForWorkItem(item.getId());
        if (latestSnapOpt.isEmpty() || !latestSnapOpt.get().isRolledBack()) {
            return;
        }
        ReleaseSnapshot snap = latestSnapOpt.get();
        List<JointIterationMember> members =
                jointIterationRepository.listMembersByRevision(snap.getRevisionId());
        if (members == null || members.isEmpty()) {
            return;
        }
        Optional<JointIterationMember> matchedOpt = members.stream()
                .filter(m -> m.getWorkItemId() == item.getId())
                .findFirst();
        if (matchedOpt.isEmpty()) {
            return;
        }
        JointIterationMember oldMember = matchedOpt.get();
        String oldSourceSha = stringValue(oldMember.getSourceSha());
        String oldEffectiveSha = stringValue(oldMember.getEffectiveSha());
        String oldBranch = stringValue(oldMember.getSourceBranch());
        String normalizedBranch = stringValue(targetBranch);

        String remoteHead = resolveRemoteBranchHeadSha(project.getId(), normalizedBranch);
        if (remoteHead != null) {
            if (isSameSha(remoteHead, oldSourceSha) || isSameSha(remoteHead, oldEffectiveSha)) {
                throw buildRollbackReapplyConflictException(
                        snap, oldMember, item, normalizedBranch, remoteHead);
            }
            if (!isSameSha(remoteHead, snap.getRollbackCommitSha())
                    && !isSameSha(remoteHead, snap.getBaseShaBeforeRelease())) {
                return;
            }
            throw buildRollbackReapplyConflictException(
                    snap, oldMember, item, normalizedBranch, remoteHead);
        }

        OffsetDateTime rolledBackAt = snap.getRolledBackAt();
        Optional<DeliveryCandidate> candidateOpt =
                jointIterationRepository.findCandidateByWorkItemId(item.getId());
        if (candidateOpt.isPresent()) {
            DeliveryCandidate candidate = candidateOpt.get();
            String candidateSha = stringValue(candidate.getSourceSha());
            if (candidateSha != null
                    && !isSameSha(candidateSha, oldSourceSha)
                    && !isSameSha(candidateSha, oldEffectiveSha)
                    && (rolledBackAt == null || candidate.getUpdatedAt() == null
                            || candidate.getUpdatedAt().isAfter(rolledBackAt))) {
                return;
            }
        }

        Map<Stage, Job> latestByStage = repository.findLatestJobByStage(item.getId());
        Job latestCoding = latestByStage == null ? null : latestByStage.get(Stage.CODING);
        if (latestCoding != null && latestCoding.status() == JobStatus.SUCCEEDED) {
            String codingSha = AiTargetNodeResolver.firstNonBlank(
                    extractCommitSha(latestCoding.result()),
                    extractCommitSha(latestCoding.payload()));
            if (codingSha != null
                    && !isSameSha(codingSha, oldSourceSha)
                    && !isSameSha(codingSha, oldEffectiveSha)
                    && (rolledBackAt == null || latestCoding.finishedAt() == null
                            || latestCoding.finishedAt().isAfter(rolledBackAt))) {
                return;
            }
        }

        String currentSha = contextJob == null ? null : AiTargetNodeResolver.firstNonBlank(
                extractCommitSha(contextJob.result()),
                extractCommitSha(contextJob.payload()));
        if (currentSha == null) {
            currentSha = oldSourceSha != null ? oldSourceSha : oldEffectiveSha;
        }
        String displayBranch = normalizedBranch != null ? normalizedBranch : oldBranch;
        throw buildRollbackReapplyConflictException(
                snap, oldMember, item, displayBranch, currentSha);
    }

    /**
     * 通过「重试改分支」在 CODING 阶段创建干净新分支重放时，自动写入回滚后最新基线 SHA。
     */
    private void enrichPayloadForRollbackReplay(Project project, WorkItem item,
            Map<String, Object> payload) {
        if (jointIterationRepository == null || project == null || item == null) {
            return;
        }
        Optional<ReleaseSnapshot> latestSnapOpt =
                jointIterationRepository.findLatestPublishedSnapshotForWorkItem(item.getId());
        if (latestSnapOpt.isEmpty() || !latestSnapOpt.get().isRolledBack()) {
            return;
        }
        ReleaseSnapshot snap = latestSnapOpt.get();
        String latestBaseSha = resolveLatestBaseSha(snap);
        if (snap.getBaseRef() != null && !snap.getBaseRef().isBlank()) {
            payload.put("baseBranch", snap.getBaseRef());
        }
        if (latestBaseSha != null) {
            payload.put("baseSha", latestBaseSha);
            payload.put("reapplyFromBaseSha", latestBaseSha);
        }
        if (snap.getReleaseTag() != null) {
            payload.put("rolledBackReleaseTag", snap.getReleaseTag());
        }
        if (snap.getRollbackCommitSha() != null) {
            payload.put("rollbackCommitSha", snap.getRollbackCommitSha());
        }
    }

    private BusinessException buildRollbackReapplyConflictException(ReleaseSnapshot snap,
            JointIterationMember oldMember, WorkItem item, String branch, String currentSha) {
        String latestBaseRef = snap.getBaseRef() == null || snap.getBaseRef().isBlank()
                ? "main" : snap.getBaseRef();
        String latestBaseSha = resolveLatestBaseSha(snap);
        String baseTarget = latestBaseSha != null ? latestBaseSha : latestBaseRef;
        String baseShort = baseTarget.length() > 12 ? baseTarget.substring(0, 12) : baseTarget;
        String itemKey = item.getItemKey() == null ? "item-" + item.getId() : item.getItemKey();
        String recommendedBranch = "reapply/" + itemKey.toLowerCase(Locale.ROOT)
                + "-from-" + baseShort;
        String origSha = oldMember.getSourceSha();
        List<String> commands = origSha == null || origSha.isBlank()
                ? List.of(
                        "git fetch origin",
                        "git checkout -b " + recommendedBranch + " " + baseTarget,
                        "git push -u origin " + recommendedBranch)
                : List.of(
                        "git fetch origin",
                        "git checkout -b " + recommendedBranch + " " + baseTarget,
                        "git cherry-pick " + origSha
                                + "  # 如原分支含多笔提交请使用范围 "
                                + snap.getBaseShaBeforeRelease() + ".." + origSha,
                        "git push -u origin " + recommendedBranch);
        String shortCurrent = currentSha == null ? "未更新"
                : (currentSha.length() > 12 ? currentSha.substring(0, 12) : currentSha);
        String displayBranch = branch != null ? branch : oldMember.getSourceBranch();
        String message = "工作项 " + itemKey + " 关联的发布版本 "
                + (snap.getReleaseTag() == null ? "#" + snap.getId() : snap.getReleaseTag())
                + " 已整体回滚（" + (snap.getRollbackTag() == null ? "git revert" : snap.getRollbackTag())
                + "），当前分支 " + displayBranch + " 仍停留在旧提交（" + shortCurrent
                + "）或尚未基于回滚后最新基线 " + latestBaseRef + "（" + baseShort + "）重放。"
                + "禁止直接沿用旧分支触发/重试，以免再次合并时静默丢弃代码；"
                + "请先基于最新 base_sha 新建干净分支（如 " + recommendedBranch
                + "）重放提交，或对失败的 CODING 任务使用「重试改分支」基于最新基线重新开发。";

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requiresReplay", true);
        payload.put("rolledBackSnapshotId", snap.getId());
        payload.put("rolledBackReleaseTag", snap.getReleaseTag());
        payload.put("rollbackTag", snap.getRollbackTag());
        payload.put("rollbackCommitSha", snap.getRollbackCommitSha());
        payload.put("latestBaseRef", latestBaseRef);
        payload.put("latestBaseSha", latestBaseSha);
        payload.put("recommendedBranch", recommendedBranch);
        payload.put("originalBranch", oldMember.getSourceBranch());
        payload.put("originalCommitSha", origSha);
        payload.put("currentCommitSha", currentSha);
        payload.put("gitCommands", commands);
        return new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT, message, payload);
    }

    private String resolveLatestBaseSha(ReleaseSnapshot snap) {
        String latest = resolveRemoteBranchHeadSha(snap.getProjectId(), snap.getBaseRef());
        if (latest != null) {
            return latest;
        }
        return AiTargetNodeResolver.firstNonBlank(
                snap.getRollbackCommitSha(), snap.getBaseShaBeforeRelease());
    }

    private String resolveRemoteBranchHeadSha(long projectId, String branchName) {
        String branch = stringValue(branchName);
        if (branch == null) {
            return null;
        }
        if (releaseGitLabGateway != null) {
            try {
                String head = stringValue(releaseGitLabGateway.getBranchHeadSha(projectId, branch));
                if (head != null) {
                    return head;
                }
            } catch (RuntimeException ex) {
                log.warn("查询远端分支 HEAD 失败（ReleaseGitLabGateway）projectId={} branch={} err={}",
                        projectId, branch, ex.getMessage());
            }
        }
        return null;
    }

    private String resolveJobBranch(Job job, WorkItem item) {
        String branch = job.payloadString("branch");
        if (branch != null && !branch.isBlank()) {
            return branch;
        }
        AiJobCommitResolver.InheritedMetadata inherited =
                AiJobCommitResolver.resolveInheritedMetadata(job, null, repository);
        if (inherited != null && inherited.branch() != null && !inherited.branch().isBlank()) {
            return inherited.branch();
        }
        return "agent/" + item.getItemKey();
    }

    private static boolean isSameSha(String left, String right) {
        String a = stringValue(left);
        String b = stringValue(right);
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    private Optional<ExecutorJobResponse> rejectDeprecatedReleaseOnClaim(Job queuedJob) {
        String message = "单任务 AI 发布（RELEASE）阶段已停用，请前往项目「发布」台通过联合迭代发布";
        Map<String, Object> result = new LinkedHashMap<>(queuedJob.result());
        result.put("deprecated", true);
        repository.markFailed(queuedJob.id(), result, "AI_STAGE_DEPRECATED", message);
        auditService.appendJobEvent(queuedJob, "STAGE_FAILED", message,
                auditService.eventData("stage", "RELEASE", "jobId", queuedJob.id()));
        repository.recomputeActiveJobs();
        log.info("ai claim rejected deprecated release job jobId={}", queuedJob.id());
        return Optional.empty();
    }

    private void requireView(Project project) {
        workItemQueryService.requireMember(project);
        workItemQueryService.requirePermission(project, ProjectPermission.VIEW);
    }

    private Job requireJobEntity(long jobId) {
        return repository.findJob(jobId).orElseThrow(() -> jobNotFound(jobId));
    }

    private NotFoundException jobNotFound(long jobId) {
        return new NotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "AI 任务不存在：" + jobId);
    }

    private JobContext loadContext(Job job) {
        JobContext context = loadContextOrNull(job);
        if (context == null) {
            throw jobNotFound(job.id());
        }
        return context;
    }

    private JobContext loadContextOrNull(Job job) {
        Project project = projectMapper.findByIdActive(job.projectId());
        WorkItem item = workItemMapper.findByIdIncludingDeleted(job.itemId());
        if (project == null || item == null) {
            return null;
        }
        return new JobContext(project, item);
    }

    private void requireOwner(Job job, ExecutorPrincipal principal) {
        if (principal == null || principal.nodeName() == null
                || !principal.nodeName().equals(job.leaseOwner())) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "任务租约不属于当前执行器");
        }
    }

    private void requireRunningOwner(Job job, ExecutorPrincipal principal) {
        if (job.status() != JobStatus.RUNNING) {
            throw new BusinessException(ErrorCode.AI_JOB_STATE_CONFLICT,
                    "任务当前状态为 " + job.status() + "，不在执行中");
        }
        requireOwner(job, principal);
    }

    private String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (value.length() > MAX_IDEMPOTENCY_KEY) {
            throw new BadRequestException("幂等键不能超过 " + MAX_IDEMPOTENCY_KEY + " 字符");
        }
        return value;
    }

    private String normalizeEventType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "EXECUTOR_EVENT";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT)
                .replaceAll("[^A-Z0-9_]", "_");
        while (upper.startsWith("_")) {
            upper = upper.substring(1);
        }
        if (upper.isBlank()) {
            return "EXECUTOR_EVENT";
        }
        return upper.length() > 48 ? upper.substring(0, 48) : upper;
    }

    private ExecutorJobResponse toExecutorJob(Job job, JobContext context) {
        WorkItem item = context.item();
        return new ExecutorJobResponse(
                job.id(),
                job.projectId(),
                context.project().getKey(),
                job.itemId(),
                item.getItemKey(),
                item.getType(),
                item.getTitle(),
                item.getDescription(),
                stageName(job),
                job.attempt(),
                job.status().name(),
                sanitizer.maskMap(job.payload()),
                sanitizer.maskMap(job.result()),
                job.leaseOwner(),
                job.leaseExpiresAt(),
                job.heartbeatAt(),
                job.cancelRequested(),
                job.cancellationReason(),
                job.startedAt(),
                job.targetNodeName());
    }

    /**
     * 发布审批恢复重新领取时，结算审批等待时长并记录恢复执行时间，供超时判定与耗时统计扣除等待窗口。
     */
    private Job settleApprovalResumeIfNeeded(Job beforeClaim, Job running) {
        if (running == null || running.stage() != Stage.RELEASE
                || !Boolean.TRUE.equals(boolValue(running.payload().get("mergeApproved")))) {
            return running;
        }
        // 重试/租约回收/接力入队时已清空 started_at，领取后属于全新 attempt，不结算旧审批等待；
        // 审批恢复（同一 attempt 重新入队）保留原 started_at，继续走下方结算逻辑。
        if (beforeClaim != null && beforeClaim.startedAt() == null) {
            return running;
        }
        OffsetDateTime waitingSince = AiJobTiming.parseOffsetDateTime(
                running.payload().get(AiJobTiming.KEY_APPROVAL_WAITING_SINCE));
        OffsetDateTime existingResumedAt = AiJobTiming.parseOffsetDateTime(
                running.payload().get(AiJobTiming.KEY_RESUMED_AT));
        if (waitingSince == null && existingResumedAt != null) {
            return running;
        }
        OffsetDateTime resumedAt = running.heartbeatAt() != null
                ? running.heartbeatAt() : OffsetDateTime.now(SHANGHAI);
        if (waitingSince == null) {
            waitingSince = AiJobTiming.inferApprovalWaitingSince(
                    beforeClaim != null ? beforeClaim : running);
        }
        if (waitingSince != null && running.startedAt() != null
                && waitingSince.isBefore(running.startedAt())) {
            waitingSince = running.startedAt();
        }
        long waitedThisRound = waitingSince == null ? 0L
                : Math.max(0L, java.time.Duration.between(waitingSince, resumedAt).getSeconds());
        long totalWaited = AiJobTiming.accumulatedApprovalWaitedSeconds(running) + waitedThisRound;
        if (running.startedAt() != null && !resumedAt.isBefore(running.startedAt())) {
            long maxWaited = java.time.Duration.between(running.startedAt(), resumedAt)
                    .getSeconds();
            totalWaited = Math.min(totalWaited, Math.max(0L, maxWaited));
        }
        Map<String, Object> updatedPayload = new LinkedHashMap<>(running.payload());
        updatedPayload.put(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, totalWaited);
        updatedPayload.put(AiJobTiming.KEY_RESUMED_AT, resumedAt.toString());
        updatedPayload.remove(AiJobTiming.KEY_APPROVAL_WAITING_SINCE);
        Map<String, Object> safePayload = sanitizer.maskMap(updatedPayload);
        repository.updatePayload(running.id(), safePayload);
        return running.withPayload(safePayload);
    }

    private static String normalizeTargetNode(String targetNode) {
        if (targetNode == null) {
            return null;
        }
        String trimmed = targetNode.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private boolean isTransferredCanceledForOwner(Job job, ExecutorPrincipal principal) {
        return job.status() == JobStatus.CANCELED
                && job.cancelRequested()
                && job.payload().containsKey("transferredToJobId")
                && principal != null
                && principal.nodeName() != null
                && principal.nodeName().equals(job.leaseOwner());
    }

    /** 原执行器在收到转移取消信号后上报退出：记录确认标记并刷新节点活跃槽位。 */
    private void ackTransferredCancelIfNeeded(Job job, ExecutorPrincipal principal) {
        if (!isTransferredCanceledForOwner(job, principal)) {
            return;
        }
        if (!Boolean.TRUE.equals(boolValue(job.result().get("executorCancelAcked")))) {
            Map<String, Object> updatedResult = new LinkedHashMap<>(job.result());
            updatedResult.put("executorCancelAcked", true);
            updatedResult.put("executorCancelAckedAt", OffsetDateTime.now(SHANGHAI).toString());
            repository.updateResult(job.id(), sanitizer.maskMap(updatedResult));
        }
        repository.recomputeActiveJobs();
    }

    private static String stringValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private void addStringList(Set<String> target, Object raw, int limit) {
        if (!(raw instanceof List<?> list)) {
            return;
        }
        for (Object entry : list) {
            if (target.size() >= limit) {
                break;
            }
            String text = stringValue(entry);
            if (text != null) {
                target.add(sanitizer.maskAndTrim(text, 300));
            }
        }
    }

    private static void mergeVerification(Map<String, Object> target, Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return;
        }
        for (String key : List.of("commands", "testsRun", "passedCount", "failedCount",
                "skippedCount", "passed", "accepted", "pipelineStatus", "pipelineUrl",
                "previewUrl", "mrUrl", "criteria")) {
            if (source.containsKey(key) && source.get(key) != null) {
                target.put(key, source.get(key));
            }
        }
    }

    private static String extractCommitSha(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        for (String key : List.of("headSha", "commitSha", "commit", "sourceSha", "sourceHeadSha")) {
            Object raw = source.get(key);
            if (raw != null) {
                String text = String.valueOf(raw).trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        return null;
    }

    /** 校验人工指派目标节点是否满足该任务阶段、项目标签与执行模式策略，避免入队后永远无法领取。 */
    private void validateTargetNodePolicyForJob(ExecutorNode target, Job job, Project project) {
        Map<String, Object> runtimeCfg = target.runtimeConfig();
        if (AiNodePolicySupport.isInboxQueueMode(runtimeCfg)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "指定的执行节点 " + target.name() + " 处于 inbox-queue 模式，不会自动领取队列任务");
        }
        List<String> allowedStages = AiNodePolicySupport.allowedStages(runtimeCfg);
        if (!allowedStages.isEmpty() && job.stage() != null
                && !allowedStages.contains(job.stage().name())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "指定的执行节点 " + target.name() + " 仅允许执行阶段 "
                            + String.join("/", allowedStages) + "，无法领取当前阶段 "
                            + job.stage().name());
        }
        List<String> projectTags = AiNodePolicySupport.projectTags(runtimeCfg);
        if (!projectTags.isEmpty() && project != null && project.getKey() != null) {
            String projectKey = project.getKey().trim().toUpperCase(Locale.ROOT);
            if (!projectTags.contains(projectKey)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "指定的执行节点 " + target.name() + " 仅允许执行项目 "
                                + String.join("/", projectTags) + "，无法领取项目 " + projectKey);
            }
        }
    }

    private static String stageName(Job job) {
        return job.stage() == null ? null : job.stage().name();
    }

    private static String stageLabel(Job job) {
        return job.stage() == null ? "未知阶段" : job.stage().label();
    }

    private static Boolean boolValue(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value == null) {
            return null;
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

    private record JobContext(Project project, WorkItem item) {
    }
}
