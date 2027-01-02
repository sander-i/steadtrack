package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ConfigSource;
import com.steadtrack.ai.domain.AiModels.EffectiveConfig;
import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import com.steadtrack.ai.domain.AiModels.PrecheckRules;
import com.steadtrack.ai.domain.AiModels.ProjectConfig;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.domain.AiModels.TriggerMode;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorCompleteResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorFailResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiExecutorRegistry.ExecutorPrincipal;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.CompletionOutcome;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.EffortReport;
import com.steadtrack.ai.service.AiWorkflowOrchestrator.FailureOutcome;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.StageEffortAssignmentRow;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemStageAiAttempt;
import com.steadtrack.workitem.domain.WorkItemStageAssignment;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.repository.WorkItemStageAiAttemptMapper;
import com.steadtrack.workitem.repository.WorkItemStageAssignmentMapper;
import com.steadtrack.workitem.service.StageEffortService;
import com.steadtrack.workitem.service.WorkItemEventService;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

/**
 * STEADTRACK-63 单元测试：覆盖 AI 阶段完成/失败回写阶段工时、实际执行区间计算（排除 WAITING_APPROVAL）、
 * 幂等重复回调、旧版执行器兼容、无效预估保留既有值、RELEASE 忽略及非 REQUIREMENT 安全跳过。
 */
class AiWorkflowOrchestratorStageEffortTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private static final long PROJECT_ID = 10L;
    private static final long ITEM_ID = 100L;
    private static final String ITEM_KEY = "STEADTRACK-63";
    private static final long ACTOR_ID = 7L;

    @Test
    void codingTestingAcceptanceCompleteWritebackEffortAndEstimateRollup() {
        Harness h = new Harness();

        // 1) CODING 完成并上报实际耗时 + 合规预估
        Job codingJob = h.runningJob(101L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(20));
        CompletionOutcome codingOutcome = h.orchestrator.onStageComplete(
                codingJob, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true, "commit", "c1"),
                "开发完成", "log",
                new EffortReport(3600L, new BigDecimal("4"), new BigDecimal("1"), "coding-1"));
        assertThat(codingOutcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);

        // 2) TESTING 完成并上报实际耗时 + 合规预估
        Job testingJob = h.runningJob(102L, Stage.TESTING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(10));
        h.orchestrator.onStageComplete(
                testingJob, h.project, h.item, "win-gemini",
                Map.of("passed", true, "passedCount", 15, "failedCount", 0),
                "测试通过", "log",
                new EffortReport(1800L, new BigDecimal("2"), new BigDecimal("0.5"), null));

        // 3) ACCEPTANCE 完成并上报实际耗时 + 合规预估
        Job acceptanceJob = h.runningJob(103L, Stage.ACCEPTANCE, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(5));
        h.orchestrator.onStageComplete(
                acceptanceJob, h.project, h.item, "win-gemini",
                Map.of("accepted", true),
                "验收通过", "log",
                new EffortReport(900L, new BigDecimal("1"), new BigDecimal("0.2"), null));

        // 验证 attempt 表落库 3 条
        assertThat(h.attempts).hasSize(3);
        assertThat(h.attempts).extracting(WorkItemStageAiAttempt::getStage)
                .containsExactly("DEVELOPMENT", "QUALITY_CHECK", "PRODUCT_ACCEPTANCE");
        assertThat(h.attempts).extracting(WorkItemStageAiAttempt::getAttemptKey)
                .containsExactly("coding-1", "attempt-1", "attempt-1");
        assertThat(h.attempts).extracting(WorkItemStageAiAttempt::getActualSeconds)
                .containsExactly(3600L, 1800L, 900L);

        // 验证 assignment 表 AI 聚合行落库 3 条
        assertThat(h.aiRows).hasSize(3);
        StageEffortAssignmentRow devRow = h.aiRow("DEVELOPMENT");
        assertThat(devRow.getAssigneeType()).isEqualTo("AI");
        assertThat(devRow.getSource()).isEqualTo("AI_AUTO");
        assertThat(devRow.getExecutorName()).isEqualTo("win-gemini");
        assertThat(devRow.getBaseEstimatedHours()).isEqualByComparingTo("4");
        assertThat(devRow.getBufferHours()).isEqualByComparingTo("1");
        assertThat(devRow.getEstimatedHours()).isEqualByComparingTo("5");
        assertThat(devRow.getActualHours()).isEqualByComparingTo("1.00");

        StageEffortAssignmentRow qaRow = h.aiRow("QUALITY_CHECK");
        assertThat(qaRow.getEstimatedHours()).isEqualByComparingTo("2.5");
        assertThat(qaRow.getActualHours()).isEqualByComparingTo("0.50");

        StageEffortAssignmentRow accRow = h.aiRow("PRODUCT_ACCEPTANCE");
        assertThat(accRow.getEstimatedHours()).isEqualByComparingTo("1.2");
        assertThat(accRow.getActualHours()).isEqualByComparingTo("0.25");

        // 需求总预估 = 5 + 2.5 + 1.2 = 8.7
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("8.7");
    }

    @Test
    void stageFailureAndAutoRetryWritebackActualEffortAndAccumulate() {
        Harness h = new Harness();

        // 第 1 次 CODING 失败触发自动重试（attempt=1 -> 2），上报 1800s
        Job attempt1 = h.runningJob(201L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(30));
        FailureOutcome fail1 = h.orchestrator.onStageFail(
                attempt1, h.project, h.item, "runner-1",
                "AI_CODING_FAILED", "编译失败", null, "tail", true,
                new EffortReport(1800L, null, null, null));
        assertThat(fail1.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(fail1.attempt()).isEqualTo(2);

        // 第 2 次尝试（attempt=2，不可重试直接 FAILED），上报 900s + 合规预估
        Job attempt2 = h.runningJob(201L, Stage.CODING, 2, OffsetDateTime.now(SHANGHAI).minusMinutes(15));
        FailureOutcome fail2 = h.orchestrator.onStageFail(
                attempt2, h.project, h.item, "runner-2",
                "AI_INVALID_INPUT", "配置异常", null, "tail", false,
                new EffortReport(900L, new BigDecimal("2"), new BigDecimal("0.4"), null));
        assertThat(fail2.status()).isEqualTo(JobStatus.FAILED);

        // TESTING 阶段通过 /complete 上报 passed=false（隐式失败分支），上报 900s
        Job testingFail = h.runningJob(202L, Stage.TESTING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(15));
        CompletionOutcome implicitFail = h.orchestrator.onStageComplete(
                testingFail, h.project, h.item, "runner-2",
                Map.of("passed", false, "failedCount", 1), "单测失败", "log",
                new EffortReport(900L, null, null, null));
        assertThat(implicitFail.status()).isEqualTo(JobStatus.QUEUED);

        // CODING 两次 attempt 合计 1800 + 900 = 2700s = 0.75h
        assertThat(h.attempts).hasSize(3);
        StageEffortAssignmentRow devRow = h.aiRow("DEVELOPMENT");
        assertThat(devRow.getActualHours()).isEqualByComparingTo("0.75");
        assertThat(devRow.getEstimatedHours()).isEqualByComparingTo("2.4");
        assertThat(devRow.getExecutorName()).isEqualTo("runner-2");

        StageEffortAssignmentRow qaRow = h.aiRow("QUALITY_CHECK");
        assertThat(qaRow.getActualHours()).isEqualByComparingTo("0.25");
        assertThat(qaRow.getEstimatedHours()).isNull();
    }

    @Test
    void duplicateCallbackIsIdempotentWithoutDuplicateAttemptOrDoubleCount() {
        Harness h = new Harness();
        Job job = h.runningJob(301L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(10));
        EffortReport report = new EffortReport(3600L, new BigDecimal("3"), new BigDecimal("0.6"), "k-1");

        h.orchestrator.onStageComplete(job, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "完成", "log", report);
        int eventsAfterFirst = h.effortEvents.size();

        // 同 (itemId, stage, aiJobId, attemptKey) 重复回调
        h.orchestrator.onStageComplete(job, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "完成", "log", report);

        assertThat(h.attempts).hasSize(1);
        assertThat(h.aiRows).hasSize(1);
        assertThat(h.aiRow("DEVELOPMENT").getActualHours()).isEqualByComparingTo("1.00");
        assertThat(h.aiRow("DEVELOPMENT").getEstimatedHours()).isEqualByComparingTo("3.6");
        assertThat(h.effortEvents).hasSize(eventsAfterFirst);
    }

    @Test
    void legacyExecutorWithoutEffortFieldsFallsBackToActiveDurationAndExcludesWaitingApproval() {
        Harness h = new Harness();
        h.item.setEstimateHours(new BigDecimal("12.00"));

        OffsetDateTime t0 = OffsetDateTime.parse("2026-12-23T10:00:00+08:00");
        OffsetDateTime tWaitStart = t0.plusSeconds(120);   // 第一段实际执行 120s
        OffsetDateTime tResumed = tWaitStart.plusSeconds(600); // WAITING_APPROVAL 等待 600s（必须排除）
        OffsetDateTime tEnd = tResumed.plusSeconds(180);   // 第二段实际执行 180s -> 合计 300s

        Job job = h.runningJob(401L, Stage.CODING, 1, t0);
        when(h.repository.listEventsByJob(eq(401L), anyInt())).thenReturn(List.of(
                new JobEvent(1L, 401L, PROJECT_ID, 1, "STAGE_STARTED", "start",
                        Map.of("attempt", 1), t0),
                new JobEvent(2L, 401L, PROJECT_ID, 2, "WAITING_APPROVAL", "wait",
                        Map.of(), tWaitStart),
                new JobEvent(3L, 401L, PROJECT_ID, 3, "APPROVAL_RESUMED", "resume",
                        Map.of("attempt", 1), tResumed)
        ));

        long resolved = h.orchestrator.resolveActualSeconds(job, null, tEnd);
        assertThat(resolved).isEqualTo(300L);

        // 重试场景（attempt=2）：忽略 attempt=1 与重试退避时间，仅计 attempt=2 运行区间
        OffsetDateTime tRetryStart = tEnd.plusSeconds(90);
        OffsetDateTime tRetryEnd = tRetryStart.plusSeconds(240);
        Job retryJob = h.runningJob(402L, Stage.CODING, 2, t0);
        when(h.repository.listEventsByJob(eq(402L), anyInt())).thenReturn(List.of(
                new JobEvent(10L, 402L, PROJECT_ID, 1, "STAGE_STARTED", "a1",
                        Map.of("attempt", 1), t0),
                new JobEvent(11L, 402L, PROJECT_ID, 2, "RETRY_SCHEDULED", "retry",
                        Map.of("attempt", 2), tEnd),
                new JobEvent(12L, 402L, PROJECT_ID, 3, "STAGE_STARTED", "a2",
                        Map.of("attempt", 2), tRetryStart)
        ));
        assertThat(h.orchestrator.resolveActualSeconds(retryJob, null, tRetryEnd)).isEqualTo(240L);

        // 旧版执行器走 7 参 onStageComplete（无工时字段）
        Job legacyJob = h.runningJob(403L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(30));
        when(h.repository.listEventsByJob(eq(403L), anyInt())).thenReturn(List.of());
        CompletionOutcome outcome = h.orchestrator.onStageComplete(
                legacyJob, h.project, h.item, "legacy-node",
                Map.of("success", true, "changed", true), "旧执行器完成", "log");
        assertThat(outcome.status()).isEqualTo(JobStatus.WAITING_HUMAN);

        assertThat(h.attempts).hasSize(1);
        assertThat(h.attempts.get(0).getActualSeconds()).isBetween(1795L, 1805L);
        StageEffortAssignmentRow devRow = h.aiRow("DEVELOPMENT");
        assertThat(devRow.getActualHours()).isEqualByComparingTo("0.50");
        assertThat(devRow.getEstimatedHours()).isNull();
        // 未上报预估时不覆盖工作项原有预估工时
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("12.00");
    }

    @Test
    void invalidEstimatePreservesExistingValidEstimateAndStillRecordsActual() {
        Harness h = new Harness();

        // 首次上报合规预估 10 + 2 = 12，实际 3600s
        Job job1 = h.runningJob(501L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusHours(1));
        h.orchestrator.onStageComplete(job1, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "首次完成", "log",
                new EffortReport(3600L, new BigDecimal("10"), new BigDecimal("2"), "a1"));
        assertThat(h.aiRow("DEVELOPMENT").getEstimatedHours()).isEqualByComparingTo("12");
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("12");

        // 二次上报无效预估（buffer 1 < 10 * 20%），实际 1800s
        Job job2 = h.runningJob(502L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(30));
        h.orchestrator.onStageFail(job2, h.project, h.item, "win-gemini",
                "AI_CODING_FAILED", "失败", null, "log", false,
                new EffortReport(1800L, new BigDecimal("10"), new BigDecimal("1"), "a2"));

        assertThat(h.attempts).hasSize(2);
        assertThat(h.attempts.get(1).getActualSeconds()).isEqualTo(1800L);
        assertThat(h.attempts.get(1).getEstimatedHours()).isNull();

        // 既有有效预估 12 保留，实际耗时累计为 (3600 + 1800) / 3600 = 1.50h
        StageEffortAssignmentRow devRow = h.aiRow("DEVELOPMENT");
        assertThat(devRow.getBaseEstimatedHours()).isEqualByComparingTo("10");
        assertThat(devRow.getBufferHours()).isEqualByComparingTo("2");
        assertThat(devRow.getEstimatedHours()).isEqualByComparingTo("12");
        assertThat(devRow.getActualHours()).isEqualByComparingTo("1.50");
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("12");
        assertThat(h.effortEvents).anyMatch(text -> text.contains("事件=预估无效") && text.contains("20%"));
    }

    @Test
    void releaseStageIgnoresStageEffortWriteback() {
        Harness h = new Harness();

        // RELEASE 阶段已停用（拒绝执行但仍严守契约忽略工时回写）
        Job waitingJob = h.runningJob(601L, Stage.RELEASE, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(10),
                Map.of("releaseRequireApproval", true, "mergeApproved", false));
        CompletionOutcome deprecatedComplete = h.orchestrator.onStageComplete(
                waitingJob, h.project, h.item, "win-gemini",
                Map.of("merged", false, "mrUrl", "https://gl.example.com/mr/1"), "MR 就绪", "log",
                new EffortReport(600L, new BigDecimal("2"), new BigDecimal("0.5"), null));
        assertThat(deprecatedComplete.status()).isEqualTo(JobStatus.FAILED);

        // RELEASE 失败
        Job failedRelease = h.runningJob(602L, Stage.RELEASE, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(5));
        h.orchestrator.onStageFail(failedRelease, h.project, h.item, "win-gemini",
                "AI_RELEASE_FAILED", "流水线失败", null, "log", false,
                new EffortReport(300L, null, null, null));

        assertThat(h.attempts).isEmpty();
        assertThat(h.aiRows).isEmpty();
    }

    @Test
    void autoRetryClearsApprovalTimingFieldsAndKeepsMergeApprovedAndTargetNode() {
        Harness h = new Harness();
        List<Map<String, Object>> retryPayloads = new ArrayList<>();
        when(h.repository.markQueuedForRetryWithPin(anyLong(), any(), anyInt(), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> retryPayload = inv.getArgument(1);
                    retryPayloads.add(new LinkedHashMap<>(retryPayload));
                    return 1;
                });
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("releaseRequireApproval", true);
        extra.put("mergeApproved", true);
        extra.put("targetNode", "win-gemini");
        extra.put(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, 28600L);
        extra.put(AiJobTiming.KEY_RESUMED_AT, now.minusHours(1).toString());
        extra.put(AiJobTiming.KEY_APPROVED_AT, now.minusHours(1).toString());
        extra.put("approvedBy", 1L);
        extra.put("approvalNote", "同意合并");
        extra.put(AiJobTiming.KEY_APPROVAL_REQUESTED_BY_NODE, "win-gemini");
        extra.put(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON, "旧提示");
        Job release = new Job(950L, PROJECT_ID, ITEM_ID, Stage.RELEASE, JobStatus.RUNNING, 1,
                "k-950", extra, Map.of(), null, null, "win-gemini", now.plusMinutes(5), now,
                null, false, null, now.minusMinutes(10), null, ACTOR_ID,
                now.minusMinutes(10), now, TriggerMode.MANUAL, null, false, "win-gemini", null,
                com.steadtrack.ai.domain.AiModels.TargetNodePinSource.MANUAL_ASSIGN.name(),
                ACTOR_ID, now.minusMinutes(15), now.plusHours(24), "人工测试指派");
        when(h.repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new com.steadtrack.ai.domain.AiModels.ExecutorNode(14L, "win-gemini", "ONLINE",
                        Map.of(), now.minusSeconds(5), 0, true)));

        FailureOutcome outcome = h.orchestrator.onStageFail(release, h.project, h.item,
                "win-gemini", "AI_RELEASE_FAILED", "合并失败", null, "log", true,
                new EffortReport(300L, null, null, null));

        assertThat(outcome.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(retryPayloads).hasSize(1);
        Map<String, Object> payload = retryPayloads.get(0);
        assertThat(payload).containsEntry("attempt", 2)
                .containsEntry("mergeApproved", true)
                .containsEntry("targetNode", "win-gemini");
        assertThat(payload).doesNotContainKeys(
                AiJobTiming.KEY_APPROVAL_WAITING_SINCE,
                AiJobTiming.KEY_APPROVAL_WAITED_SECONDS,
                AiJobTiming.KEY_RESUMED_AT,
                AiJobTiming.KEY_APPROVED_AT,
                "approvedBy",
                "approvalNote",
                AiJobTiming.KEY_APPROVAL_REQUESTED_BY_NODE,
                AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON);
    }

    @Test
    void leaseExpiredRequeueClearsApprovalTimingFieldsAndKeepsMergeApprovedAndTargetNode() {
        Harness h = new Harness();
        List<Map<String, Object>> retryPayloads = new ArrayList<>();
        when(h.repository.markQueuedForRetryWithPin(anyLong(), any(), anyInt(), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> retryPayload = inv.getArgument(1);
                    retryPayloads.add(new LinkedHashMap<>(retryPayload));
                    return 1;
                });
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("releaseRequireApproval", true);
        extra.put("mergeApproved", true);
        extra.put("targetNode", "win-gemini");
        extra.put(AiJobTiming.KEY_APPROVAL_WAITED_SECONDS, 28600L);
        extra.put(AiJobTiming.KEY_RESUMED_AT, now.minusHours(1).toString());
        extra.put(AiJobTiming.KEY_APPROVED_AT, now.minusHours(1).toString());
        extra.put(AiJobTiming.KEY_APPROVAL_REQUESTED_BY_NODE, "win-gemini");
        extra.put(AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON, "旧提示");
        Job release = new Job(951L, PROJECT_ID, ITEM_ID, Stage.RELEASE, JobStatus.RUNNING, 1,
                "k-951", extra, Map.of(), null, null, "win-gemini", now.minusSeconds(10),
                now.minusMinutes(2), null, false, null, now.minusMinutes(10), null, ACTOR_ID,
                now.minusMinutes(10), now, TriggerMode.MANUAL, null, false, "win-gemini", null,
                com.steadtrack.ai.domain.AiModels.TargetNodePinSource.MANUAL_ASSIGN.name(),
                ACTOR_ID, now.minusMinutes(15), now.plusHours(24), "人工测试指派");
        when(h.repository.findNodeByName("win-gemini")).thenReturn(Optional.of(
                new com.steadtrack.ai.domain.AiModels.ExecutorNode(14L, "win-gemini", "ONLINE",
                        Map.of(), now.minusSeconds(5), 0, true)));

        FailureOutcome outcome = h.orchestrator.onLeaseExpired(release, h.project, h.item);

        assertThat(outcome.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(retryPayloads).hasSize(1);
        Map<String, Object> payload = retryPayloads.get(0);
        assertThat(payload).containsEntry("attempt", 2)
                .containsEntry("mergeApproved", true)
                .containsEntry("targetNode", "win-gemini");
        assertThat(payload).doesNotContainKeys(
                AiJobTiming.KEY_APPROVAL_WAITING_SINCE,
                AiJobTiming.KEY_APPROVAL_WAITED_SECONDS,
                AiJobTiming.KEY_RESUMED_AT,
                AiJobTiming.KEY_APPROVED_AT,
                AiJobTiming.KEY_APPROVAL_REQUESTED_BY_NODE,
                AiJobTiming.KEY_TARGET_NODE_FALLBACK_REASON);
    }

    @Test
    void nonRequirementBugItemAndCodingNoChangesBehaveCorrectly() {
        Harness h = new Harness();

        // CODING 无改动分支也回写实际工时
        Job noChangeJob = h.runningJob(701L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(15));
        CompletionOutcome noChange = h.orchestrator.onStageComplete(
                noChangeJob, h.project, h.item, "win-gemini",
                Map.of("success", true, "noChanges", true), "无改动", "log",
                new EffortReport(900L, null, null, null));
        assertThat(noChange.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(h.attempts).hasSize(1);
        assertThat(h.aiRow("DEVELOPMENT").getActualHours()).isEqualByComparingTo("0.25");

        // BUG 工作项自动跳过阶段工时回写且不报错
        WorkItem bug = new WorkItem();
        bug.setId(200L);
        bug.setProjectId(PROJECT_ID);
        bug.setItemKey("STEADTRACK-99");
        bug.setType("BUG");
        bug.setTitle("修复页面报错");
        bug.setVersion(1L);
        Job bugJob = h.runningJob(702L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(10));
        CompletionOutcome bugOutcome = h.orchestrator.onStageComplete(
                bugJob, h.project, bug, "win-gemini",
                Map.of("success", true, "noChanges", true), "完成", "log",
                new EffortReport(600L, new BigDecimal("1"), new BigDecimal("0.2"), null));
        assertThat(bugOutcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        // 仍只有前面 REQUIREMENT 的 1 条 attempt，没有为 BUG 写入或抛错
        assertThat(h.attempts).hasSize(1);
    }

    @Test
    void autoAdvancePipelineWithEstimatesPreservesFingerprintAcrossStages() {
        Harness h = new Harness(true);
        List<Job> enqueued = new ArrayList<>();
        when(h.repository.insertJobWithPin(anyLong(), anyLong(), any(Stage.class), any(JobStatus.class),
                anyInt(), anyString(), any(), any(), anyLong(), any(TriggerMode.class),
                any(), any(Boolean.class), any())).thenAnswer(inv -> {
            Stage stage = inv.getArgument(2);
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = inv.getArgument(6);
            Job next = new Job(900L + enqueued.size(), PROJECT_ID, ITEM_ID, stage,
                    JobStatus.QUEUED, 1, inv.getArgument(5), payload, Map.of(), null, null,
                    null, null, null, null, false, null, null, null, ACTOR_ID,
                    OffsetDateTime.now(SHANGHAI), OffsetDateTime.now(SHANGHAI));
            enqueued.add(next);
            return next;
        });

        // CODING 携带初始指纹完成并上报预估 4 + 1 = 5 -> 自动推进到 TESTING 且 TESTING 携带更新后指纹
        String initialFp = h.realFingerprint.itemFingerprint(h.item);
        Job codingJob = h.runningJob(900L, Stage.CODING, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(20),
                Map.of("itemFingerprint", initialFp));
        CompletionOutcome codingOut = h.orchestrator.onStageComplete(
                codingJob, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "开发完成", "log",
                new EffortReport(1800L, new BigDecimal("4"), new BigDecimal("1"), null));
        assertThat(codingOut.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(codingOut.nextJobId()).isNotNull();
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("5");

        // TESTING 基于 CODING 构造的 payload 完成后不应触发 AI_RECHECK_REQUIRED，继续推进到 ACCEPTANCE
        Job queuedTesting = enqueued.get(0);
        assertThat(queuedTesting.stage()).isEqualTo(Stage.TESTING);
        assertThat(queuedTesting.payloadString("itemFingerprint"))
                .isEqualTo(h.realFingerprint.itemFingerprint(h.item));

        Job runningTesting = h.runningJob(queuedTesting.id(), Stage.TESTING, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(10), queuedTesting.payload());
        CompletionOutcome testingOut = h.orchestrator.onStageComplete(
                runningTesting, h.project, h.item, "win-gemini",
                Map.of("passed", true), "测试通过", "log",
                new EffortReport(900L, new BigDecimal("2"), new BigDecimal("0.5"), null));
        assertThat(testingOut.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(testingOut.nextJobId()).isNotNull();
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("7.5");
        assertThat(enqueued).hasSize(2);
        assertThat(enqueued.get(1).stage()).isEqualTo(Stage.ACCEPTANCE);
    }

    @Test
    void autoRetryWithValidEstimateRefreshesFingerprintAndAutoAdvancesOnRetryComplete() {
        Harness h = new Harness(true);
        List<Map<String, Object>> retryPayloads = new ArrayList<>();
        when(h.repository.markQueuedForRetryWithPin(anyLong(), any(), anyInt(), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> retryPayload = inv.getArgument(1);
                    retryPayloads.add(new LinkedHashMap<>(retryPayload));
                    return 1;
                });
        List<Job> enqueued = new ArrayList<>();
        when(h.repository.insertJobWithPin(anyLong(), anyLong(), any(Stage.class), any(JobStatus.class),
                anyInt(), anyString(), any(), any(), anyLong(), any(TriggerMode.class),
                any(), any(Boolean.class), any())).thenAnswer(inv -> {
            Stage stage = inv.getArgument(2);
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = inv.getArgument(6);
            Job next = new Job(920L + enqueued.size(), PROJECT_ID, ITEM_ID, stage,
                    JobStatus.QUEUED, 1, inv.getArgument(5), payload, Map.of(), null, null,
                    null, null, null, null, false, null, null, null, ACTOR_ID,
                    OffsetDateTime.now(SHANGHAI), OffsetDateTime.now(SHANGHAI));
            enqueued.add(next);
            return next;
        });

        // attempt=1 携带初始指纹失败并触发自动重试，同时上报合法预估 4 + 1 = 5
        String initialFp = h.realFingerprint.itemFingerprint(h.item);
        Job attempt1 = h.runningJob(910L, Stage.CODING, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(20),
                Map.of("itemFingerprint", initialFp));
        FailureOutcome failOut = h.orchestrator.onStageFail(
                attempt1, h.project, h.item, "win-gemini",
                "AI_CODING_FAILED", "首轮编译失败", null, "tail", true,
                new EffortReport(1800L, new BigDecimal("4"), new BigDecimal("1"), null));
        assertThat(failOut.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(failOut.attempt()).isEqualTo(2);
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("5");
        assertThat(retryPayloads).hasSize(1);
        String updatedFp = h.realFingerprint.itemFingerprint(h.item);
        assertThat(retryPayloads.get(0).get("itemFingerprint")).isEqualTo(updatedFp);

        // attempt=2 复用重试 payload 完成并上报无效预估（保留旧有效预估 5），应自动推进到 TESTING
        Job attempt2 = h.runningJob(910L, Stage.CODING, 2,
                OffsetDateTime.now(SHANGHAI).minusMinutes(10), retryPayloads.get(0));
        CompletionOutcome completeOut = h.orchestrator.onStageComplete(
                attempt2, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "二次开发完成", "log",
                new EffortReport(900L, new BigDecimal("10"), new BigDecimal("0.5"), null));
        assertThat(completeOut.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(completeOut.nextJobId()).isNotNull();
        assertThat(completeOut.waitingHuman()).isFalse();
        assertThat(enqueued).hasSize(1);
        assertThat(enqueued.get(0).stage()).isEqualTo(Stage.TESTING);
        assertThat(h.aiRow("DEVELOPMENT").getEstimatedHours()).isEqualByComparingTo("5");
        assertThat(h.aiRow("DEVELOPMENT").getActualHours()).isEqualByComparingTo("0.75");
    }

    @Test
    void autoRetryDoesNotMaskManualItemModificationWhenEstimateWritebackOccurs() {
        Harness h = new Harness(true);
        List<Map<String, Object>> retryPayloads = new ArrayList<>();
        when(h.repository.markQueuedForRetryWithPin(anyLong(), any(), anyInt(), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> retryPayload = inv.getArgument(1);
                    retryPayloads.add(new LinkedHashMap<>(retryPayload));
                    return 1;
                });

        // 触发时记录旧指纹，执行期间人工修改了需求标题导致指纹漂移
        String initialFp = h.realFingerprint.itemFingerprint(h.item);
        h.item.setTitle("人工已修改的需求标题");
        Job attempt1 = h.runningJob(911L, Stage.CODING, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(20),
                Map.of("itemFingerprint", initialFp));
        FailureOutcome failOut = h.orchestrator.onStageFail(
                attempt1, h.project, h.item, "win-gemini",
                "AI_CODING_FAILED", "首轮失败", null, "tail", true,
                new EffortReport(1800L, new BigDecimal("4"), new BigDecimal("1"), null));
        assertThat(failOut.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(retryPayloads).hasSize(1);
        // 既有指纹漂移未被掩盖，仍保留 initialFp
        assertThat(retryPayloads.get(0).get("itemFingerprint")).isEqualTo(initialFp);

        // attempt=2 完成后仍应检测出需求变更并转为 WAITING_HUMAN（AI_RECHECK_REQUIRED）
        Job attempt2 = h.runningJob(911L, Stage.CODING, 2,
                OffsetDateTime.now(SHANGHAI).minusMinutes(10), retryPayloads.get(0));
        CompletionOutcome completeOut = h.orchestrator.onStageComplete(
                attempt2, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "完成", "log",
                new EffortReport(900L, null, null, null));
        assertThat(completeOut.status()).isEqualTo(JobStatus.WAITING_HUMAN);
        assertThat(completeOut.waitingHuman()).isTrue();
        assertThat(completeOut.nextJobId()).isNull();
    }

    @Test
    void executorDtosSupportLegacyAndEffortPayloadsAndJobServiceForwardsEffort() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        // 旧版执行器 JSON（无工时字段）
        ExecutorCompleteRequest legacyComplete = mapper.readValue(
                "{\"result\":{\"success\":true},\"summary\":\"done\",\"logTail\":\"tail\"}",
                ExecutorCompleteRequest.class);
        assertThat(legacyComplete.summary()).isEqualTo("done");
        assertThat(legacyComplete.actualSeconds()).isNull();
        assertThat(legacyComplete.baseEstimatedHours()).isNull();
        assertThat(legacyComplete.bufferHours()).isNull();
        assertThat(legacyComplete.attemptKey()).isNull();

        ExecutorFailRequest legacyFail = mapper.readValue(
                "{\"errorCode\":\"AI_CODING_FAILED\",\"errorMessage\":\"err\",\"retryable\":false}",
                ExecutorFailRequest.class);
        assertThat(legacyFail.errorCode()).isEqualTo("AI_CODING_FAILED");
        assertThat(legacyFail.actualSeconds()).isNull();
        assertThat(legacyFail.baseEstimatedHours()).isNull();
        assertThat(legacyFail.bufferHours()).isNull();

        // 新版执行器 JSON（携带工时字段）
        ExecutorCompleteRequest withEffort = mapper.readValue(
                "{\"result\":{\"success\":true},\"summary\":\"ok\",\"actualSeconds\":2400,"
                        + "\"baseEstimatedHours\":3.5,\"bufferHours\":0.7,\"attemptKey\":\"run-1\"}",
                ExecutorCompleteRequest.class);
        assertThat(withEffort.actualSeconds()).isEqualTo(2400L);
        assertThat(withEffort.baseEstimatedHours()).isEqualByComparingTo("3.5");
        assertThat(withEffort.bufferHours()).isEqualByComparingTo("0.7");
        assertThat(withEffort.attemptKey()).isEqualTo("run-1");

        // 验证 AiJobService 透传 EffortReport，并在已完成状态下幂等重放不重复调用编排器
        AiRepository repo = mock(AiRepository.class);
        AiConfigService configService = mock(AiConfigService.class);
        AiWorkflowOrchestrator orch = mock(AiWorkflowOrchestrator.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        WorkItemMapper workItemMapper = mock(WorkItemMapper.class);
        AiJobService jobService = new AiJobService(
                new AiProperties(), repo, configService, mock(AiPrecheckService.class),
                mock(AiPrecheckFingerprint.class), orch, mock(AiJobViewService.class),
                mock(AiAuditService.class), new AiSanitizer(), mock(WorkItemQueryService.class),
                projectMapper, workItemMapper, mock(WorkflowStateMapper.class),
                mock(AiRuntimeSettings.class));

        Project project = activeProject();
        WorkItem item = requirement();
        Job running = new Job(801L, PROJECT_ID, ITEM_ID, Stage.CODING, JobStatus.RUNNING, 1,
                "k-801", Map.of(), Map.of(), null, null, "win-gemini",
                OffsetDateTime.now(SHANGHAI).plusMinutes(5), OffsetDateTime.now(SHANGHAI),
                null, false, null, OffsetDateTime.now(SHANGHAI).minusMinutes(5), null,
                ACTOR_ID, OffsetDateTime.now(SHANGHAI), OffsetDateTime.now(SHANGHAI));
        Job succeeded = new Job(801L, PROJECT_ID, ITEM_ID, Stage.CODING, JobStatus.SUCCEEDED, 1,
                "k-801", Map.of(), Map.of(), null, null, "win-gemini",
                null, OffsetDateTime.now(SHANGHAI),
                null, false, null, OffsetDateTime.now(SHANGHAI).minusMinutes(5),
                OffsetDateTime.now(SHANGHAI), ACTOR_ID, OffsetDateTime.now(SHANGHAI),
                OffsetDateTime.now(SHANGHAI));

        when(repo.lockJob(801L)).thenReturn(running, succeeded);
        when(projectMapper.findByIdActive(PROJECT_ID)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(ITEM_ID)).thenReturn(item);
        when(orch.onStageComplete(eq(running), eq(project), eq(item), eq("win-gemini"),
                any(), eq("ok"), any(), any(EffortReport.class)))
                .thenReturn(new CompletionOutcome(JobStatus.SUCCEEDED, null, false));

        ExecutorPrincipal principal = new ExecutorPrincipal(1L, "win-gemini", "NODE");
        ExecutorCompleteResponse first = jobService.executorComplete(801L, principal, withEffort);
        assertThat(first.idempotentReplay()).isFalse();
        assertThat(first.status()).isEqualTo("SUCCEEDED");

        ArgumentCaptor<EffortReport> captor = ArgumentCaptor.forClass(EffortReport.class);
        verify(orch, times(1)).onStageComplete(eq(running), eq(project), eq(item),
                eq("win-gemini"), any(), eq("ok"), any(), captor.capture());
        assertThat(captor.getValue().actualSeconds()).isEqualTo(2400L);
        assertThat(captor.getValue().baseEstimatedHours()).isEqualByComparingTo("3.5");
        assertThat(captor.getValue().bufferHours()).isEqualByComparingTo("0.7");
        assertThat(captor.getValue().attemptKey()).isEqualTo("run-1");

        // 重复回调：已 SUCCEEDED 直接幂等返回，不再触发编排器
        ExecutorCompleteResponse replay = jobService.executorComplete(801L, principal, withEffort);
        assertThat(replay.idempotentReplay()).isTrue();
        verify(orch, times(1)).onStageComplete(any(), any(), any(), anyString(),
                any(), any(), any(), any());

        // fail 回调透传工时
        Job runningForFail = new Job(802L, PROJECT_ID, ITEM_ID, Stage.TESTING, JobStatus.RUNNING, 1,
                "k-802", Map.of(), Map.of(), null, null, "win-gemini",
                OffsetDateTime.now(SHANGHAI).plusMinutes(5), OffsetDateTime.now(SHANGHAI),
                null, false, null, OffsetDateTime.now(SHANGHAI).minusMinutes(5), null,
                ACTOR_ID, OffsetDateTime.now(SHANGHAI), OffsetDateTime.now(SHANGHAI));
        when(repo.lockJob(802L)).thenReturn(runningForFail);
        when(orch.onStageFail(eq(runningForFail), eq(project), eq(item), eq("win-gemini"),
                eq("AI_TEST_FAILED"), eq("boom"), any(), eq("tail"), eq(false),
                any(EffortReport.class)))
                .thenReturn(new FailureOutcome(JobStatus.FAILED, 1, null));

        ExecutorFailRequest failReq = new ExecutorFailRequest("AI_TEST_FAILED", "boom", "tail",
                false, 1200L, new BigDecimal("2"), new BigDecimal("0.4"), "fail-1");
        ExecutorFailResponse failResp = jobService.executorFail(802L, principal, failReq);
        assertThat(failResp.idempotentReplay()).isFalse();
        assertThat(failResp.status()).isEqualTo("FAILED");

        ArgumentCaptor<EffortReport> failCaptor = ArgumentCaptor.forClass(EffortReport.class);
        verify(orch, times(1)).onStageFail(eq(runningForFail), eq(project), eq(item),
                eq("win-gemini"), eq("AI_TEST_FAILED"), eq("boom"), any(), eq("tail"), eq(false),
                failCaptor.capture());
        assertThat(failCaptor.getValue().actualSeconds()).isEqualTo(1200L);
        assertThat(failCaptor.getValue().baseEstimatedHours()).isEqualByComparingTo("2");
        assertThat(failCaptor.getValue().bufferHours()).isEqualByComparingTo("0.4");
        assertThat(failCaptor.getValue().attemptKey()).isEqualTo("fail-1");
        verify(orch, never()).onStageTimeout(any(), any(), any(), anyInt());
    }

    @Test
    void retryAttemptIgnoresUnmarkedApprovalResumedEventFromPreviousAttempt() {
        Harness h = new Harness();
        OffsetDateTime t0 = OffsetDateTime.parse("2026-12-23T10:00:00+08:00");
        OffsetDateTime tWait1 = t0.plusSeconds(100);
        OffsetDateTime tResume1 = tWait1.plusSeconds(300);
        OffsetDateTime tRetryScheduled = tResume1.plusSeconds(200);
        OffsetDateTime tStart2 = tRetryScheduled.plusSeconds(60);
        OffsetDateTime tWait2 = tStart2.plusSeconds(150);
        OffsetDateTime tResume2 = tWait2.plusSeconds(400);
        OffsetDateTime tEnd2 = tResume2.plusSeconds(90);

        // attempt=1 的 APPROVAL_RESUMED 未携带 attempt 字段，不应被误计入 attempt=2
        Job retryJob = h.runningJob(410L, Stage.CODING, 2, t0);
        when(h.repository.listEventsByJob(eq(410L), anyInt())).thenReturn(List.of(
                new JobEvent(1L, 410L, PROJECT_ID, 1, "STAGE_STARTED", "a1",
                        Map.of("attempt", 1), t0),
                new JobEvent(2L, 410L, PROJECT_ID, 2, "WAITING_APPROVAL", "w1",
                        Map.of(), tWait1),
                new JobEvent(3L, 410L, PROJECT_ID, 3, "APPROVAL_RESUMED", "r1",
                        Map.of(), tResume1),
                new JobEvent(4L, 410L, PROJECT_ID, 4, "RETRY_SCHEDULED", "retry",
                        Map.of("attempt", 2), tRetryScheduled),
                new JobEvent(5L, 410L, PROJECT_ID, 5, "STAGE_STARTED", "a2",
                        Map.of("attempt", 2), tStart2),
                new JobEvent(6L, 410L, PROJECT_ID, 6, "WAITING_APPROVAL", "w2",
                        Map.of(), tWait2),
                new JobEvent(7L, 410L, PROJECT_ID, 7, "APPROVAL_RESUMED", "r2",
                        Map.of(), tResume2)
        ));

        // 仅统计 attempt=2 两段运行区间：150 + 90 = 240s
        assertThat(h.orchestrator.resolveActualSeconds(retryJob, null, tEnd2)).isEqualTo(240L);

        // 负值 actualSeconds 安全回退至执行区间计算，不抛 8003
        assertThat(h.orchestrator.resolveActualSeconds(retryJob, -10L, tEnd2)).isEqualTo(240L);
    }

    @Test
    void stageTimeoutWritesBackActualEffortAndIgnoresReleaseTimeout() {
        Harness h = new Harness();
        Job testingTimeoutJob = h.runningJob(951L, Stage.TESTING, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(40));
        FailureOutcome testingOut = h.orchestrator.onStageTimeout(
                testingTimeoutJob, h.project, h.item, 1800);
        assertThat(testingOut.status()).isEqualTo(JobStatus.FAILED);

        assertThat(h.attempts).hasSize(1);
        assertThat(h.attempts.get(0).getStage()).isEqualTo("QUALITY_CHECK");
        assertThat(h.attempts.get(0).getActualSeconds()).isBetween(2395L, 2405L);
        assertThat(h.aiRow("QUALITY_CHECK").getActualHours()).isEqualByComparingTo("0.67");

        // RELEASE 超时不回写阶段工时
        Job releaseTimeoutJob = h.runningJob(952L, Stage.RELEASE, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(40));
        FailureOutcome releaseOut = h.orchestrator.onStageTimeout(
                releaseTimeoutJob, h.project, h.item, 1800);
        assertThat(releaseOut.status()).isEqualTo(JobStatus.FAILED);
        assertThat(h.attempts).hasSize(1);
    }

    @Test
    void resultMapEffortFallbackTopLevelPrecedenceAndAttemptKeyTruncation() {
        Harness h = new Harness();

        // 顶层工时为空时，从 rawResult 中兼容读取工时字段；超长 attemptKey 自动截断至 128 字符
        String longKey = "k".repeat(160);
        Job job1 = h.runningJob(961L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(10));
        Map<String, Object> rawResult = new LinkedHashMap<>();
        rawResult.put("success", true);
        rawResult.put("changed", true);
        rawResult.put("actualSeconds", 1800);
        rawResult.put("baseEstimatedHours", "2");
        rawResult.put("bufferHours", "0.5");
        rawResult.put("attemptKey", longKey);
        h.orchestrator.onStageComplete(job1, h.project, h.item, "win-gemini",
                rawResult, "完成", "log", EffortReport.empty());

        assertThat(h.attempts).hasSize(1);
        assertThat(h.attempts.get(0).getAttemptKey()).hasSize(128);
        assertThat(h.attempts.get(0).getActualSeconds()).isEqualTo(1800L);
        assertThat(h.aiRow("DEVELOPMENT").getEstimatedHours()).isEqualByComparingTo("2.5");
        assertThat(h.aiRow("DEVELOPMENT").getActualHours()).isEqualByComparingTo("0.50");

        // 顶层字段与 rawResult 同时存在时，顶层字段优先；且人工重试新 jobId 在同阶段累计实际工时
        Job job2 = h.runningJob(962L, Stage.CODING, 2, OffsetDateTime.now(SHANGHAI).minusMinutes(5));
        Map<String, Object> rawResult2 = new LinkedHashMap<>();
        rawResult2.put("success", true);
        rawResult2.put("changed", true);
        rawResult2.put("actualSeconds", 9999);
        rawResult2.put("baseEstimatedHours", "10");
        rawResult2.put("bufferHours", "2");
        rawResult2.put("attemptKey", "from-result");
        h.orchestrator.onStageComplete(job2, h.project, h.item, "win-gemini",
                rawResult2, "完成2", "log",
                new EffortReport(900L, new BigDecimal("3"), new BigDecimal("0.6"), "from-top"));

        assertThat(h.attempts).hasSize(2);
        assertThat(h.attempts.get(1).getAttemptKey()).isEqualTo("from-top");
        assertThat(h.attempts.get(1).getActualSeconds()).isEqualTo(900L);
        // 两次 job 实际耗时合计 1800 + 900 = 2700s = 0.75h，预估取最新有效值 3 + 0.6 = 3.6
        assertThat(h.aiRow("DEVELOPMENT").getActualHours()).isEqualByComparingTo("0.75");
        assertThat(h.aiRow("DEVELOPMENT").getEstimatedHours()).isEqualByComparingTo("3.6");
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("3.6");
    }

    @Test
    void deletedItemArchivedProjectAndCanceledJobSafelySkipWriteback() {
        Harness h = new Harness();

        // 1) cancelRequested=true 的任务收敛为 CANCELED，不回写阶段工时
        Job canceling = new Job(971L, PROJECT_ID, ITEM_ID, Stage.CODING, JobStatus.RUNNING, 1,
                "idem-cancel", Map.of("branch", "agent/" + ITEM_KEY), Map.of(), null, null,
                "win-gemini", OffsetDateTime.now(SHANGHAI).plusMinutes(5),
                OffsetDateTime.now(SHANGHAI), null, true, "用户取消",
                OffsetDateTime.now(SHANGHAI).minusMinutes(5), null, ACTOR_ID,
                OffsetDateTime.now(SHANGHAI).minusMinutes(5), OffsetDateTime.now(SHANGHAI));
        CompletionOutcome canceledOutcome = h.orchestrator.onStageComplete(
                canceling, h.project, h.item, "win-gemini",
                Map.of("success", true), "done", "log",
                new EffortReport(600L, new BigDecimal("2"), new BigDecimal("0.4"), null));
        assertThat(canceledOutcome.status()).isEqualTo(JobStatus.CANCELED);
        assertThat(h.attempts).isEmpty();

        // 2) 已软删工作项安全跳过，不抛 4002 阻断回调
        h.item.setDeletedAt(OffsetDateTime.now(SHANGHAI));
        Job deletedItemJob = h.runningJob(972L, Stage.CODING, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(5));
        CompletionOutcome deletedOutcome = h.orchestrator.onStageComplete(
                deletedItemJob, h.project, h.item, "win-gemini",
                Map.of("success", true, "noChanges", true), "无改动", "log",
                new EffortReport(600L, new BigDecimal("2"), new BigDecimal("0.4"), null));
        assertThat(deletedOutcome.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(h.attempts).isEmpty();

        // 3) 已归档项目安全跳过，不抛 3003 阻断回调
        h.item.setDeletedAt(null);
        h.project.setStatus("ARCHIVED");
        Job archivedProjectJob = h.runningJob(973L, Stage.TESTING, 1,
                OffsetDateTime.now(SHANGHAI).minusMinutes(5));
        FailureOutcome archivedOutcome = h.orchestrator.onStageFail(
                archivedProjectJob, h.project, h.item, "win-gemini",
                "AI_TEST_FAILED", "失败", null, "log", false,
                new EffortReport(600L, new BigDecimal("2"), new BigDecimal("0.4"), null));
        assertThat(archivedOutcome.status()).isEqualTo(JobStatus.FAILED);
        assertThat(h.attempts).isEmpty();
    }

    @Test
    void sameAttemptKeyInvalidEstimateReplayKeepsExistingValidEstimate() {
        Harness h = new Harness();
        Job job = h.runningJob(981L, Stage.CODING, 1, OffsetDateTime.now(SHANGHAI).minusMinutes(20));

        // 首次写入有效预估 5 + 1 = 6，实际 1800s
        h.orchestrator.onStageComplete(job, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "完成", "log",
                new EffortReport(1800L, new BigDecimal("5"), new BigDecimal("1"), "same-key"));
        assertThat(h.aiRow("DEVELOPMENT").getEstimatedHours()).isEqualByComparingTo("6");

        // 同 attemptKey 再次以单项缺失预估（base 非空 buffer 为空）回调，不得覆盖原有效预估
        h.orchestrator.onStageComplete(job, h.project, h.item, "win-gemini",
                Map.of("success", true, "changed", true), "完成", "log",
                new EffortReport(1800L, new BigDecimal("8"), null, "same-key"));

        assertThat(h.attempts).hasSize(1);
        assertThat(h.aiRow("DEVELOPMENT").getBaseEstimatedHours()).isEqualByComparingTo("5");
        assertThat(h.aiRow("DEVELOPMENT").getBufferHours()).isEqualByComparingTo("1");
        assertThat(h.aiRow("DEVELOPMENT").getEstimatedHours()).isEqualByComparingTo("6");
        assertThat(h.aiRow("DEVELOPMENT").getActualHours()).isEqualByComparingTo("0.50");
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("6");
        assertThat(h.effortEvents).anyMatch(text -> text.contains("事件=预估无效"));
    }

    // ------------------------------------------------------------------
    // 测试装配
    // ------------------------------------------------------------------

    private static Project activeProject() {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setKey("STEADTRACK");
        project.setName("SteadTrack");
        project.setStatus("ACTIVE");
        return project;
    }

    private static WorkItem requirement() {
        WorkItem item = new WorkItem();
        item.setId(ITEM_ID);
        item.setProjectId(PROJECT_ID);
        item.setItemKey(ITEM_KEY);
        item.setType("REQUIREMENT");
        item.setTitle("AI 自动化阶段工时回写");
        item.setStateId(1L);
        item.setAssigneeId(ACTOR_ID);
        item.setVersion(1L);
        return item;
    }

    private static final class Harness {

        final AiProperties properties = new AiProperties();
        final AiRepository repository = mock(AiRepository.class);
        final AiConfigService configService = mock(AiConfigService.class);
        final AiAuditService auditService = mock(AiAuditService.class);
        final AiSanitizer sanitizer = new AiSanitizer();
        final AiPrecheckFingerprint realFingerprint = new AiPrecheckFingerprint();
        final ProjectMapper projectMapper = mock(ProjectMapper.class);
        final WorkflowStateMapper workflowStateMapper = mock(WorkflowStateMapper.class);
        final WorkItemMapper workItemMapper = mock(WorkItemMapper.class);
        final WorkItemStageAssignmentMapper assignmentMapper =
                mock(WorkItemStageAssignmentMapper.class);
        final WorkItemStageAiAttemptMapper aiAttemptMapper =
                mock(WorkItemStageAiAttemptMapper.class);
        final WorkItemQueryService workItemQueryService = mock(WorkItemQueryService.class);
        final WorkItemEventService workItemEventService = mock(WorkItemEventService.class);

        final StageEffortService stageEffortService;
        final AiWorkflowOrchestrator orchestrator;

        final Project project = activeProject();
        final WorkItem item = requirement();
        final List<WorkItemStageAiAttempt> attempts = new ArrayList<>();
        final List<StageEffortAssignmentRow> aiRows = new ArrayList<>();
        final List<String> effortEvents = new ArrayList<>();
        long attemptSeq;
        long rowSeq = 100L;
        long childItemSeq = 1000L;

        Harness() {
            this(false);
        }

        Harness(boolean autoAdvance) {
            stageEffortService = new StageEffortService(
                    workItemMapper, assignmentMapper, aiAttemptMapper,
                    workItemQueryService, workItemEventService, projectMapper,
                    mock(com.steadtrack.project.repository.ProjectMemberMapper.class),
                    mock(UserQueryPort.class), mock(PermissionService.class),
                    mock(ApplicationEventPublisher.class));

            orchestrator = new AiWorkflowOrchestrator(
                    properties, repository, configService, auditService, sanitizer,
                    realFingerprint, projectMapper, workflowStateMapper, workItemMapper,
                    stageEffortService);

            EffectiveConfig effective = new EffectiveConfig(
                    PROJECT_ID, true, true, null, false,
                    ProjectConfig.DEFAULT_STAGES, ConfigSource.PROJECT_DEFAULT, Map.of(),
                    autoAdvance, true, 1, 7200, 2, PrecheckRules.defaults(),
                    ProjectConfig.defaults(PROJECT_ID), null);
            when(configService.effective(PROJECT_ID, ITEM_ID)).thenReturn(effective);
            when(configService.effective(eq(PROJECT_ID), anyLong())).thenReturn(effective);

            WorkflowState todoState = new WorkflowState();
            todoState.setId(1L);
            todoState.setCategory("todo");
            when(workflowStateMapper.findDefaultTodoState(PROJECT_ID)).thenReturn(todoState);
            when(projectMapper.nextSeq(PROJECT_ID)).thenReturn(901L, 902L, 903L, 904L);
            when(projectMapper.findByIdActive(PROJECT_ID)).thenReturn(project);
            when(repository.findOpenChildByLabel(anyLong(), anyString()))
                    .thenReturn(Optional.empty());
            when(repository.findPendingReleaseStateId(PROJECT_ID)).thenReturn(Optional.empty());
            when(repository.listEventsByJob(anyLong(), anyInt())).thenReturn(List.of());

            when(workItemMapper.findByIdIncludingDeleted(anyLong())).thenAnswer(inv -> {
                long id = inv.getArgument(0);
                return id == ITEM_ID ? item : null;
            });
            when(workItemMapper.findByItemKey(ITEM_KEY)).thenReturn(item);
            when(workItemMapper.lockById(ITEM_ID)).thenReturn(item);
            when(workItemMapper.insert(any(WorkItem.class))).thenAnswer(inv -> {
                WorkItem child = inv.getArgument(0);
                if (child.getId() == null) {
                    child.setId(++childItemSeq);
                }
                return 1;
            });
            when(workItemMapper.updateEstimateHours(eq(ITEM_ID), any())).thenAnswer(inv -> {
                item.setEstimateHours(inv.getArgument(1));
                item.setVersion((item.getVersion() == null ? 0L : item.getVersion()) + 1);
                return 1;
            });

            when(aiAttemptMapper.findByItemStage(anyLong(), anyString())).thenAnswer(inv -> {
                long itemId = inv.getArgument(0);
                String stage = inv.getArgument(1);
                return attempts.stream()
                        .filter(a -> a.getItemId() == itemId && stage.equals(a.getStage()))
                        .sorted((a, b) -> Long.compare(a.getId(), b.getId()))
                        .toList();
            });
            when(aiAttemptMapper.insert(any(WorkItemStageAiAttempt.class))).thenAnswer(inv -> {
                WorkItemStageAiAttempt attempt = inv.getArgument(0);
                attempt.setId(++attemptSeq);
                attempts.add(attempt);
                return 1;
            });
            when(aiAttemptMapper.updateAttempt(anyLong(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(1);

            when(assignmentMapper.findActiveAi(anyLong(), anyString())).thenAnswer(inv -> {
                String stage = inv.getArgument(1);
                return aiRows.stream()
                        .filter(r -> stage.equals(r.getStage()))
                        .findFirst()
                        .orElse(null);
            });
            when(assignmentMapper.insert(any(WorkItemStageAssignment.class))).thenAnswer(inv -> {
                WorkItemStageAssignment assignment = inv.getArgument(0);
                StageEffortAssignmentRow row = new StageEffortAssignmentRow();
                row.setId(++rowSeq);
                row.setItemId(assignment.getItemId());
                row.setProjectId(assignment.getProjectId());
                row.setStage(assignment.getStage());
                row.setAssigneeType(assignment.getAssigneeType());
                row.setUserId(assignment.getUserId());
                row.setExecutorName(assignment.getExecutorName());
                row.setBaseEstimatedHours(assignment.getBaseEstimatedHours());
                row.setBufferHours(assignment.getBufferHours());
                row.setEstimatedHours(assignment.getEstimatedHours());
                row.setActualHours(assignment.getActualHours());
                row.setSource(assignment.getSource());
                row.setAiJobId(assignment.getAiJobId());
                row.setVersion(assignment.getVersion());
                aiRows.add(row);
                return 1;
            });
            when(assignmentMapper.updateAi(anyLong(), any(), any(), any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        long id = inv.getArgument(0);
                        StageEffortAssignmentRow row = aiRows.stream()
                                .filter(r -> r.getId() == id)
                                .findFirst()
                                .orElseThrow();
                        row.setExecutorName(inv.getArgument(1));
                        row.setBaseEstimatedHours(inv.getArgument(2));
                        row.setBufferHours(inv.getArgument(3));
                        row.setEstimatedHours(inv.getArgument(4));
                        row.setActualHours(inv.getArgument(5));
                        row.setAiJobId(inv.getArgument(6));
                        return 1;
                    });
            when(assignmentMapper.findActiveByItemId(ITEM_ID))
                    .thenAnswer(inv -> new ArrayList<>(aiRows));

            when(workItemEventService.append(anyLong(), anyString(), any(), any(), anyLong()))
                    .thenAnswer(inv -> {
                        String newVal = inv.getArgument(3);
                        if (newVal != null) {
                            effortEvents.add(newVal);
                        }
                        return (long) effortEvents.size();
                    });
            when(auditService.eventData(any())).thenReturn(Map.of());
        }

        Job runningJob(long id, Stage stage, int attempt, OffsetDateTime startedAt) {
            return runningJob(id, stage, attempt, startedAt, Map.of());
        }

        Job runningJob(long id, Stage stage, int attempt, OffsetDateTime startedAt,
                Map<String, Object> extraPayload) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("branch", "agent/" + ITEM_KEY);
            payload.put("attempt", attempt);
            payload.put("autoRetryCount", Math.max(0, attempt - 1));
            payload.putAll(extraPayload);
            return new Job(id, PROJECT_ID, ITEM_ID, stage, JobStatus.RUNNING, attempt,
                    "idem-" + id + "-" + attempt, payload, Map.of(), null, null,
                    "win-gemini", OffsetDateTime.now(SHANGHAI).plusMinutes(5),
                    OffsetDateTime.now(SHANGHAI), null, false, null, startedAt, null,
                    ACTOR_ID, startedAt, OffsetDateTime.now(SHANGHAI));
        }

        StageEffortAssignmentRow aiRow(String stage) {
            return aiRows.stream()
                    .filter(r -> stage.equals(r.getStage()))
                    .findFirst()
                    .orElseThrow();
        }
    }
}
