// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.dto.AiDtos.AiJobEventResponse;
import com.steadtrack.ai.dto.AiDtos.AiJobResponse;
import com.steadtrack.ai.dto.AiDtos.AiMergeSetSummary;
import com.steadtrack.ai.dto.AiDtos.LinkedBugSummary;
import com.steadtrack.ai.domain.AiMergeModels.MergeSet;
import com.steadtrack.ai.repository.AiMergeSetRepository;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.LinkedBugRow;
import com.steadtrack.project.domain.Project;
import com.steadtrack.workitem.domain.WorkItem;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 任务响应组装（列表摘要 / 详情事件 / 关联 BUG 徽标 / 权限态按钮标记）。 */
@Service
public class AiJobViewService {

    private final AiRepository repository;
    private final AiAuditService auditService;
    private final AiMergeSetRepository mergeSetRepository;

    @Autowired
    public AiJobViewService(AiRepository repository, AiAuditService auditService,
            AiMergeSetRepository mergeSetRepository) {
        this.repository = repository;
        this.auditService = auditService;
        this.mergeSetRepository = mergeSetRepository;
    }

    /** 兼容旧测试/旧调用方的两参构造器（无合并集仓储时退化为无合并集状态）。 */
    public AiJobViewService(AiRepository repository, AiAuditService auditService) {
        this(repository, auditService, null);
    }

    public AiJobResponse toResponse(Job job, Project project, WorkItem item,
            boolean includeEvents) {
        List<LinkedBugSummary> linkedBugs = loadLinkedBugs(List.of(job.id()))
                .getOrDefault(job.id(), List.of());
        return buildResponse(job,
                project == null ? null : project.getKey(),
                project == null ? null : project.getName(),
                item == null ? null : item.getItemKey(),
                item == null ? null : item.getType(),
                item == null ? null : item.getTitle(),
                includeEvents,
                linkedBugs);
    }

    /** 批量组装单个工作项的任务列表，一次性预查关联 BUG，避免 N+1 查询。 */
    public List<AiJobResponse> toItemResponses(List<Job> jobs, Project project, WorkItem item) {
        if (jobs == null || jobs.isEmpty()) {
            return List.of();
        }
        Map<Long, List<LinkedBugSummary>> bugMap = loadLinkedBugs(
                jobs.stream().map(Job::id).toList());
        String projectKey = project == null ? null : project.getKey();
        String projectName = project == null ? null : project.getName();
        String itemKey = item == null ? null : item.getItemKey();
        String itemType = item == null ? null : item.getType();
        String itemTitle = item == null ? null : item.getTitle();
        return jobs.stream()
                .map(job -> buildResponse(job, projectKey, projectName, itemKey, itemType,
                        itemTitle, false, bugMap.getOrDefault(job.id(), List.of())))
                .toList();
    }

    /** 跨项目任务池行（单条兼容入口）。 */
    public AiJobResponse toPoolResponse(AiRepository.PoolJobRow row) {
        List<LinkedBugSummary> linkedBugs = loadLinkedBugs(List.of(row.job().id()))
                .getOrDefault(row.job().id(), List.of());
        return buildResponse(row.job(), row.projectKey(), row.projectName(), row.itemKey(),
                row.itemType(), row.itemTitle(), false, linkedBugs);
    }

    /** 批量组装跨项目任务池或 BUG 关联任务行，一次性预查关联 BUG。 */
    public List<AiJobResponse> toPoolResponses(List<AiRepository.PoolJobRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Map<Long, List<LinkedBugSummary>> bugMap = loadLinkedBugs(
                rows.stream().map(row -> row.job().id()).toList());
        return rows.stream()
                .map(row -> buildResponse(row.job(), row.projectKey(), row.projectName(),
                        row.itemKey(), row.itemType(), row.itemTitle(), false,
                        bugMap.getOrDefault(row.job().id(), List.of())))
                .toList();
    }

    /** 批量加载任务的关联 BUG 摘要列表。 */
    public Map<Long, List<LinkedBugSummary>> loadLinkedBugs(List<Long> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<LinkedBugRow>> rowsByJob = repository.findLinkedBugsByJobIds(jobIds);
        if (rowsByJob.isEmpty()) {
            return Map.of();
        }
        java.util.Map<Long, List<LinkedBugSummary>> result = new java.util.LinkedHashMap<>();
        for (Map.Entry<Long, List<LinkedBugRow>> entry : rowsByJob.entrySet()) {
            result.put(entry.getKey(), entry.getValue().stream()
                    .map(AiJobViewService::toLinkedBugSummary)
                    .toList());
        }
        return result;
    }

    /** 将数据库关联行转换为对外 BUG 摘要 DTO。 */
    public static LinkedBugSummary toLinkedBugSummary(LinkedBugRow row) {
        return new LinkedBugSummary(
                row.itemId(),
                row.itemKey(),
                row.projectKey(),
                row.title(),
                row.stateName(),
                row.stateCategory(),
                isClosedStateCategory(row.stateCategory()));
    }

    /** 判定工作项状态类别是否为已关闭终态（done / canceled）。 */
    public static boolean isClosedStateCategory(String stateCategory) {
        if (stateCategory == null || stateCategory.isBlank()) {
            return false;
        }
        String normalized = stateCategory.trim().toLowerCase(Locale.ROOT);
        return "done".equals(normalized) || "canceled".equals(normalized)
                || "cancelled".equals(normalized);
    }

    /** 覆写响应中的 {@code canRetry} 标记，供 BUG 关联列表结合工作项活动任务态精确返回可重试状态。 */
    public static AiJobResponse withCanRetry(AiJobResponse source, boolean canRetry) {
        if (source == null) {
            return null;
        }
        boolean effective = canRetry && !source.inMergeSet();
        if (source.canRetry() == effective) {
            return source;
        }
        return new AiJobResponse(
                source.id(),
                source.projectId(),
                source.projectKey(),
                source.itemId(),
                source.itemKey(),
                source.stage(),
                source.stageLabel(),
                source.status(),
                source.attempt(),
                source.retryCount(),
                source.idempotencyKey(),
                source.payload(),
                source.result(),
                source.errorCode(),
                source.errorMessage(),
                source.leaseOwner(),
                source.leaseExpiresAt(),
                source.heartbeatAt(),
                source.nextAttemptAt(),
                source.cancelRequested(),
                source.cancellationReason(),
                source.startedAt(),
                source.finishedAt(),
                source.elapsedSeconds(),
                source.createdBy(),
                source.createdByName(),
                source.createdAt(),
                source.updatedAt(),
                source.active(),
                source.canCancel(),
                effective,
                source.canTakeover(),
                source.canApproveRelease(),
                source.waitingHuman(),
                source.eventSummary(),
                source.eventCount(),
                source.events(),
                source.projectName(),
                source.itemType(),
                source.itemTitle(),
                source.triggerMode(),
                source.configSource(),
                source.targetNode(),
                source.canAssign(),
                source.linkedBugs(),
                source.mergeSetId(),
                source.mergeSet(),
                source.inMergeSet(),
                source.canMerge());
    }

    private AiMergeSetSummary toMergeSetSummary(MergeSet set) {
        if (set == null) {
            return null;
        }
        return new AiMergeSetSummary(
                set.getId(),
                set.getSetKey(),
                set.getStatus(),
                set.getBranchName(),
                set.getBaseBranch(),
                set.getMrUrl(),
                set.getSupersededBySetId());
    }

    private AiJobResponse buildResponse(Job job, String projectKey, String projectName,
            String itemKey, String itemType, String itemTitle, boolean includeEvents,
            List<LinkedBugSummary> linkedBugs) {
        List<AiJobEventResponse> events = includeEvents
                ? repository.listEventsByJob(job.id(), 500).stream().map(this::toEvent).toList()
                : List.of();
        int eventCount = repository.countEventsByJob(job.id());
        String summary = repository.latestEventByJob(job.id())
                .map(JobEvent::message).orElse(null);
        if (summary == null || summary.isBlank()) {
            summary = job.errorMessage();
        }
        Long elapsed = AiJobTiming.elapsedSeconds(job);
        JobStatus status = job.status();
        boolean active = status != null && status.isActive();
        Optional<Long> activeSetId = Optional.empty();
        if (mergeSetRepository != null) {
            activeSetId = mergeSetRepository.activeMergeSetIdForTask(job.itemId());
        }
        boolean inMergeSet = activeSetId.isPresent();
        Long mergeSetId = activeSetId.orElse(job.mergeSetId());
        MergeSet mergeSet = mergeSetId != null && mergeSetRepository != null
                ? mergeSetRepository.findSet(mergeSetId).orElse(null)
                : null;
        boolean canCancel = status == JobStatus.QUEUED || status == JobStatus.RUNNING
                || status == JobStatus.WAITING_APPROVAL;
        boolean canRetry = status == JobStatus.FAILED && !inMergeSet
                && job.stage() != Stage.RELEASE;
        boolean canTakeover = status == JobStatus.QUEUED || status == JobStatus.RUNNING
                || status == JobStatus.WAITING_APPROVAL || status == JobStatus.FAILED;
        // 单任务发布审批及直通合并已停用，统一迁往项目「发布」台联合迭代发布。
        boolean canApprove = false;
        boolean canMerge = false;
        boolean waitingHuman = status == JobStatus.WAITING_HUMAN;
        boolean canAssign = status != null && status.isAssignable();

        return new AiJobResponse(
                job.id(),
                job.projectId(),
                projectKey,
                job.itemId(),
                itemKey,
                job.stage() == null ? null : job.stage().name(),
                job.stage() == null ? null : job.stage().label(),
                status == null ? null : status.name(),
                job.attempt(),
                job.autoRetryCount(),
                job.idempotencyKey(),
                job.payload(),
                job.result(),
                job.errorCode(),
                job.errorMessage(),
                job.leaseOwner(),
                job.leaseExpiresAt(),
                job.heartbeatAt(),
                job.nextAttemptAt(),
                job.cancelRequested(),
                job.cancellationReason(),
                job.startedAt(),
                job.finishedAt(),
                elapsed,
                job.createdBy(),
                auditService.displayName(job.createdBy()),
                job.createdAt(),
                job.updatedAt(),
                active,
                canCancel,
                canRetry,
                canTakeover,
                canApprove,
                waitingHuman,
                summary,
                eventCount,
                events,
                projectName,
                itemType,
                itemTitle,
                job.triggerMode() == null ? "MANUAL" : job.triggerMode().name(),
                job.configSource() == null ? null : job.configSource().name(),
                job.targetNodeName(),
                canAssign,
                linkedBugs == null ? List.of() : linkedBugs,
                mergeSetId,
                toMergeSetSummary(mergeSet),
                inMergeSet,
                canMerge,
                job.targetAgent(),
                job.thinkingLevel(),
                regentResultView(job));
    }

    /** 任务详情 DTO 的 regent 结果视图（status/handoffHint/remaining/artifacts/checks）。 */
    private static Map<String, Object> regentResultView(Job job) {
        Map<String, Object> result = job.result();
        if (result == null || result.isEmpty()) {
            return null;
        }
        boolean hasRegent = result.containsKey("regent") || result.containsKey("regentStatus")
                || result.containsKey("handoffHint") || result.containsKey("remaining");
        if (!hasRegent) {
            return null;
        }
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        if (result.get("regentStatus") != null) {
            view.put("status", result.get("regentStatus"));
        }
        if (result.get("handoffHint") != null) {
            view.put("handoffHint", result.get("handoffHint"));
        }
        if (result.get("remaining") != null) {
            view.put("remaining", result.get("remaining"));
        }
        Object regent = result.get("regent");
        if (regent instanceof Map<?, ?> m) {
            if (m.get("artifacts") != null) {
                view.put("artifacts", m.get("artifacts"));
            }
            if (m.get("checks") != null) {
                view.put("checks", m.get("checks"));
            }
        } else {
            if (result.get("artifacts") != null) {
                view.put("artifacts", result.get("artifacts"));
            }
            if (result.get("checks") != null) {
                view.put("checks", result.get("checks"));
            }
        }
        return view;
    }

    public AiJobEventResponse toEvent(JobEvent event) {
        return new AiJobEventResponse(
                event.id(),
                event.jobId(),
                event.projectId(),
                event.seq(),
                event.eventType(),
                event.message(),
                event.data() == null ? Map.of() : event.data(),
                event.createdAt(),
                event.source(),
                event.executorSeq());
    }
}
