// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.PrecheckCheck;
import com.steadtrack.ai.domain.AiModels.PrecheckOutcome;
import com.steadtrack.ai.domain.AiModels.PrecheckResult;
import com.steadtrack.ai.dto.AiDtos.PrecheckRequest;
import com.steadtrack.ai.dto.AiDtos.PrecheckResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiPrecheckEvaluator.Evaluation;
import com.steadtrack.ai.service.AiPrecheckEvaluator.PrecheckInput;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.service.WorkItemQueryService;
import com.steadtrack.workitem.service.WorkItemQueryService.ItemContext;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 前置安全预检服务（STEADTRACK-31 §5）。
 *
 * <p>收集工作项/项目/配置/执行器实时上下文 → 确定性规则引擎 → 落库 {@code ai_precheck_record}
 * 并写审计事件。预检使用独立事务（REQUIRES_NEW），因此阻断时记录仍可保留供页面与审计查询。</p>
 */
@Service
public class AiPrecheckService {

    private static final Pattern ITEM_KEY_REF = Pattern.compile("\\b[A-Z]{2,10}-[0-9]+\\b");
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private final AiConfigService configService;
    private final AiPrecheckEvaluator evaluator;
    private final AiPrecheckFingerprint fingerprint;
    private final AiRepository repository;
    private final AiAuditService auditService;
    private final AiExecutorRegistry executorRegistry;
    private final WorkItemQueryService workItemQueryService;
    private final WorkflowStateMapper workflowStateMapper;

    public AiPrecheckService(AiConfigService configService, AiPrecheckEvaluator evaluator,
            AiPrecheckFingerprint fingerprint, AiRepository repository, AiAuditService auditService,
            AiExecutorRegistry executorRegistry, WorkItemQueryService workItemQueryService,
            WorkflowStateMapper workflowStateMapper) {
        this.configService = configService;
        this.evaluator = evaluator;
        this.fingerprint = fingerprint;
        this.repository = repository;
        this.auditService = auditService;
        this.executorRegistry = executorRegistry;
        this.workItemQueryService = workItemQueryService;
        this.workflowStateMapper = workflowStateMapper;
    }

    /** 页面/接口直接触发预检：写审计事件 + 评论。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public PrecheckResponse runPrecheck(String itemKey, PrecheckRequest request, long actorId) {
        EvaluationBundle bundle = doEvaluate(itemKey, request, actorId, true, true);
        return AiConfigService.toPrecheckResponse(bundle.outcome(), false);
    }

    /** 触发任务时在事务内重新预检（独立事务落库，禁止信任前端参数）。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public PrecheckOutcome evaluateForTrigger(String itemKey, PrecheckRequest request,
            long actorId) {
        return doEvaluate(itemKey, request, actorId, false, true).outcome();
    }

    /**
     * 定时调度内部预检：由调度器以项目负责人为操作者调用，无登录态，跳过交互权限校验；
     * 仍执行全部预检规则、落库并写审计。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public PrecheckOutcome evaluateForScheduled(String itemKey, PrecheckRequest request,
            long actorId) {
        return doEvaluate(itemKey, request, actorId, false, false).outcome();
    }

    private EvaluationBundle doEvaluate(String itemKey, PrecheckRequest request, long actorId,
            boolean addComment, boolean verifyPermission) {
        configService.requireFeatureEnabled();
        ItemContext context = workItemQueryService.requireContext(itemKey);
        Project project = context.project();
        WorkItem item = context.item();
        if (verifyPermission) {
            workItemQueryService.requireMember(project);
            configService.requireCanManage(project);
        }

        PrecheckRequest req = request == null ? new PrecheckRequest(null, null, null) : request;
        EffectiveConfig effective = configService.effective(project.getId(), item.getId());
        WorkflowState state = item.getStateId() == null ? null
                : workflowStateMapper.findById(item.getStateId(), project.getId());
        List<Long> relatedProjects = new ArrayList<>();
        relatedProjects.addAll(repository.findAncestorProjectIds(item.getId()));
        relatedProjects.addAll(repository.findDescendantProjectIds(item.getId()));
        List<String> labels = labelList(item);
        List<String> crossRefs = findCrossProjectRefs(item, project);
        long childCount = workItemMapperCountChildren(item.getId());
        boolean activeJob = repository.findActiveJobForItem(item.getId()).isPresent();
        boolean executorAvailable = executorRegistry.availableForPrecheck();

        PrecheckInput input = new PrecheckInput(
                item.getType(),
                item.getTitle(),
                item.getDescription(),
                item.getDeletedAt() != null,
                state == null ? null : state.getCategory(),
                item.getId(),
                project.getId(),
                project.getKey(),
                project.getStatus(),
                project.isArchived(),
                relatedProjects,
                labels,
                item.getModule(),
                item.getEstimateHours(),
                (int) Math.min(Integer.MAX_VALUE, childCount),
                crossRefs,
                effective,
                req.stage(),
                req.changeCategory(),
                req.bugSafeConfirmed(),
                executorAvailable,
                activeJob);

        Evaluation evaluation = evaluator.evaluate(input);
        String normalizedCategory = normalizeCategory(req.changeCategory());
        String storedStage = evaluation.resolvedStage() != null
                ? evaluation.resolvedStage().name()
                : (req.stage() == null || req.stage().isBlank()
                        ? null : req.stage().trim().toUpperCase(Locale.ROOT));

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("itemFingerprint", fingerprint.itemFingerprint(item));
        snapshot.put("projectId", project.getId());
        snapshot.put("projectKey", project.getKey());
        snapshot.put("itemId", item.getId());
        snapshot.put("itemKey", item.getItemKey());
        snapshot.put("itemType", item.getType());
        snapshot.put("itemTitle", auditServiceSafe(item.getTitle()));
        snapshot.put("descriptionLength",
                item.getDescription() == null ? 0 : item.getDescription().length());
        snapshot.put("estimateHours", item.getEstimateHours());
        snapshot.put("childCount", childCount);
        snapshot.put("labels", labels);
        snapshot.put("module", auditServiceSafe(item.getModule()));
        snapshot.put("requestedStage", req.stage());
        snapshot.put("stage", storedStage);
        snapshot.put("changeCategory", normalizedCategory);
        snapshot.put("bugSafeConfirmed", req.bugSafeConfirmed());
        snapshot.put("configVersion", effective.projectConfig().version());
        snapshot.put("projectEnabled", effective.projectEnabled());
        snapshot.put("itemEnabledOverride", effective.itemEnabledOverride());
        snapshot.put("enabled", effective.enabled());
        snapshot.put("effectiveStages", effective.stages().stream().map(Enum::name).toList());
        snapshot.put("itemOverridden", effective.itemOverridden());
        snapshot.put("precheckRules", effective.precheckRules().toMap());
        snapshot.put("executorAvailable", executorAvailable);
        snapshot.put("activeJobExists", activeJob);
        snapshot.put("relatedProjectIds", relatedProjects);
        snapshot.put("crossProjectRefs", crossRefs);
        snapshot.put("ruleVersion", AiPrecheckEvaluator.RULE_VERSION);
        snapshot.put("inputFingerprint", fingerprint.sha256(repository.toJson(snapshot)));

        long recordId = repository.insertPrecheck(item.getId(), project.getId(),
                evaluation.result(), AiPrecheckEvaluator.RULE_VERSION, evaluation.checks(),
                snapshot, actorId);
        PrecheckOutcome outcome = new PrecheckOutcome(
                recordId,
                evaluation.result(),
                evaluation.checks(),
                AiPrecheckEvaluator.RULE_VERSION,
                snapshot,
                storedStage,
                normalizedCategory,
                req.bugSafeConfirmed(),
                OffsetDateTime.now(SHANGHAI));

        String blocksSummary = evaluation.blocks().stream()
                .map(PrecheckCheck::message).reduce((a, b) -> a + "；" + b).orElse("无阻断项");
        String eventType = evaluation.result() == PrecheckResult.PASS
                ? "PRECHECK_PASSED" : "PRECHECK_BLOCKED";
        String message = "前置安全预检" + (evaluation.result() == PrecheckResult.PASS ? "通过" : "阻断")
                + "：" + blocksSummary;
        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("precheckId", recordId);
        eventData.put("itemId", item.getId());
        eventData.put("itemKey", item.getItemKey());
        eventData.put("result", evaluation.result().name());
        eventData.put("stage", storedStage);
        eventData.put("changeCategory", normalizedCategory);
        eventData.put("bugSafeConfirmed", req.bugSafeConfirmed());
        eventData.put("ruleVersion", AiPrecheckEvaluator.RULE_VERSION);
        eventData.put("actorId", actorId);
        eventData.put("checks", evaluation.checks());
        auditService.appendConfigEvent(project.getId(), eventType, message, eventData);
        auditService.appendWorkItemEvent(item.getId(), "ai_precheck", null,
                evaluation.result().name() + " #" + recordId + "：" + blocksSummary, actorId);
        if (addComment) {
            auditService.addComment(item.getId(), actorId,
                    "前置安全预检" + (evaluation.result() == PrecheckResult.PASS ? "通过" : "阻断")
                            + "（记录 #" + recordId + "，规则 " + AiPrecheckEvaluator.RULE_VERSION
                            + "）：" + blocksSummary);
        }
        return new EvaluationBundle(outcome);
    }

    private long workItemMapperCountChildren(long itemId) {
        return repository.countChildren(itemId);
    }

    private List<String> findCrossProjectRefs(WorkItem item, Project project) {
        String text = (item.getTitle() == null ? "" : item.getTitle()) + "\n"
                + (item.getDescription() == null ? "" : item.getDescription());
        Matcher matcher = ITEM_KEY_REF.matcher(text);
        Set<String> candidates = new LinkedHashSet<>();
        while (matcher.find()) {
            String ref = matcher.group();
            if (!ref.equalsIgnoreCase(item.getItemKey())) {
                candidates.add(ref);
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        Map<String, Long> resolved = repository.findProjectIdsByItemKeys(candidates);
        List<String> refs = new ArrayList<>();
        for (String candidate : candidates) {
            Long projectId = resolved.get(candidate);
            if (projectId != null && projectId != project.getId()) {
                refs.add(candidate);
            }
        }
        return refs;
    }

    private String auditServiceSafe(String value) {
        return value == null ? null : AiAuditService.truncate(value, 500);
    }

    private static String normalizeCategory(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    public static List<String> labelList(WorkItem item) {
        List<String> labels = new ArrayList<>();
        if (item.getLabels() != null) {
            for (String label : item.getLabels()) {
                if (label != null) {
                    labels.add(label);
                }
            }
        }
        return labels;
    }

    private record EvaluationBundle(PrecheckOutcome outcome) {
    }
}
