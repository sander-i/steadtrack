package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.StageEffortAssignmentRow;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemStageAssignment;
import com.steadtrack.workitem.domain.WorkItemStageAiAttempt;
import com.steadtrack.workitem.dto.StageEffortAiWritebackCommand;
import com.steadtrack.workitem.dto.StageEffortAiWritebackResult;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.repository.WorkItemStageAiAttemptMapper;
import com.steadtrack.workitem.repository.WorkItemStageAssignmentMapper;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/**
 * AI 生命周期回写单测：幂等、多次 attempt 累计与最新有效预估、无效预估不覆盖、
 * 超预估审计、阶段映射、仅实际不清写回、回写锁顺序。
 */
class StageEffortAiWritebackTest {

    private static final long ITEM_ID = 100L;
    private static final long PROJECT_ID = 10L;
    private static final String ITEM_KEY = "PAY-1";
    private static final OffsetDateTime T0 = OffsetDateTime.parse("2026-12-18T10:00:00Z");

    @Test
    void aiCodingWritesRowEstimateAndActualThenDuplicateCallbackIsIdempotent() {
        Harness h = new Harness();
        StageEffortAiWritebackCommand command = coding(501L, "a1", "4", "1.2", 7200L,
                "runner-a", T0);

        StageEffortAiWritebackResult first = h.service.writebackAi(command);

        assertThat(first.stage()).isEqualTo("DEVELOPMENT");
        assertThat(first.applied()).isTrue();
        assertThat(first.invalidEstimate()).isFalse();
        assertThat(first.overEstimate()).isFalse();
        assertThat(first.message()).isEqualTo("APPLIED");
        assertThat(h.attempts).hasSize(1);
        assertThat(h.attempts.get(0).getActualSeconds()).isEqualTo(7200L);
        assertThat(h.attempts.get(0).getBaseEstimatedHours()).isEqualByComparingTo("4");
        assertThat(h.attempts.get(0).getBufferHours()).isEqualByComparingTo("1.2");
        assertThat(h.attempts.get(0).getEstimatedHours()).isEqualByComparingTo("5.2");
        assertThat(h.aiRows).hasSize(1);
        StageEffortAssignmentRow ai = h.aiRows.get(0);
        assertThat(ai.getAssigneeType()).isEqualTo("AI");
        assertThat(ai.getUserId()).isNull();
        assertThat(ai.getSource()).isEqualTo("AI_AUTO");
        assertThat(ai.getAiJobId()).isEqualTo(501L);
        assertThat(ai.getExecutorName()).isEqualTo("runner-a");
        assertThat(ai.getEstimatedHours()).isEqualByComparingTo("5.2");
        assertThat(ai.getActualHours()).isEqualByComparingTo("2.00");
        assertThat(h.writebacks).containsExactly(new BigDecimal("5.2"));
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("5.2");
        // 系统事件：AI 记录变化 + 回写
        assertThat(h.events).extracting(Event::field)
                .containsExactly("stage_effort", "stage_effort_rollup");
        assertThat(h.events.get(0).newValue()).contains("aiJobId=501", "执行器=runner-a",
                "总预估=5.2", "实际=2");
        assertThat(h.events.get(0).actorId()).isZero();
        assertThat(h.events.get(1).oldValue()).isNull();
        assertThat(h.events.get(1).newValue()).isEqualTo("5.2");
        assertThat(h.events.get(1).actorId()).isZero();

        // 重复回调：不累计、不重复写事件、不回写
        StageEffortAiWritebackResult second = h.service.writebackAi(command);

        assertThat(second.applied()).isFalse();
        assertThat(second.message()).isEqualTo("UNCHANGED");
        assertThat(h.attempts).hasSize(1);
        assertThat(h.aiRows).hasSize(1);
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("2.00");
        assertThat(h.writebacks).hasSize(1);
        assertThat(h.events).hasSize(2);
    }

    @Test
    void aiInvalidEstimateDoesNotOverwriteValidEstimateButRecordsActualAndAudit() {
        Harness h = new Harness();
        h.service.writebackAi(coding(501L, "a1", "10", "2", 3600L, "runner-a", T0));
        assertThat(h.aiRows.get(0).getEstimatedHours()).isEqualByComparingTo("12");
        assertThat(h.writebacks).hasSize(1);

        // 缓冲 1 < 基础 10 的 20%，预估无效；实际 1800 秒仍记录
        StageEffortAiWritebackResult result = h.service.writebackAi(
                coding(501L, "a2", "10", "1", 1800L, "runner-a", T0.plusMinutes(1)));

        assertThat(result.invalidEstimate()).isTrue();
        assertThat(result.applied()).isTrue();
        assertThat(result.message()).isEqualTo("INVALID_ESTIMATE");
        assertThat(h.attempts).hasSize(2);
        WorkItemStageAiAttempt invalid = h.attempts.get(1);
        assertThat(invalid.getAttemptKey()).isEqualTo("a2");
        assertThat(invalid.getActualSeconds()).isEqualTo(1800L);
        assertThat(invalid.getEstimatedHours()).isNull();
        assertThat(invalid.getBaseEstimatedHours()).isNull();

        // 既有有效预估 12 保留，实际累计 3600+1800=5400 秒 = 1.50 小时
        StageEffortAssignmentRow ai = h.aiRows.get(0);
        assertThat(ai.getEstimatedHours()).isEqualByComparingTo("12");
        assertThat(ai.getBaseEstimatedHours()).isEqualByComparingTo("10");
        assertThat(ai.getBufferHours()).isEqualByComparingTo("2");
        assertThat(ai.getActualHours()).isEqualByComparingTo("1.50");
        // 预估未变化，不再回写
        assertThat(h.writebacks).hasSize(1);
        // 无效预估审计 + 记录更新事件
        assertThat(h.events).anySatisfy(e -> {
            assertThat(e.field()).isEqualTo("stage_effort");
            assertThat(e.newValue()).contains("aiJobId=501", "事件=预估无效", "20%");
            assertThat(e.actorId()).isZero();
        });
        assertThat(h.events).anySatisfy(e -> {
            assertThat(e.field()).isEqualTo("stage_effort");
            assertThat(e.newValue()).contains("总预估=12", "实际=1.5");
        });
    }

    @Test
    void aiInvalidEstimateWithoutPriorValidRecordsActualAndKeepsEstimateNull() {
        Harness h = new Harness();
        StageEffortAiWritebackResult result = h.service.writebackAi(
                coding(501L, "a1", "5", null, 1800L, "runner-a", T0));

        assertThat(result.invalidEstimate()).isTrue();
        assertThat(result.applied()).isTrue();
        assertThat(h.aiRows).hasSize(1);
        assertThat(h.aiRows.get(0).getEstimatedHours()).isNull();
        assertThat(h.aiRows.get(0).getBaseEstimatedHours()).isNull();
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("0.50");
        assertThat(h.writebacks).isEmpty();
        assertThat(h.events).extracting(Event::field)
                .containsExactly("stage_effort", "stage_effort");
        assertThat(h.events.get(0).newValue()).contains("事件=预估无效");
    }

    @Test
    void aiAttemptsAccumulateActualAndLatestValidEstimateWinsByReportTime() {
        Harness h = new Harness();
        h.service.writebackAi(coding(501L, "a1", "4", "1.2", 3600L, "runner-a", T0));
        assertThat(h.writebacks).containsExactly(new BigDecimal("5.2"));

        // 第二个 attempt 上报更晚、更大的有效预估
        StageEffortAiWritebackResult second = h.service.writebackAi(
                coding(501L, "a2", "6", "2", 5400L, "runner-a", T0.plusMinutes(2)));
        assertThat(second.applied()).isTrue();
        assertThat(h.aiRows.get(0).getEstimatedHours()).isEqualByComparingTo("8");
        assertThat(h.aiRows.get(0).getBaseEstimatedHours()).isEqualByComparingTo("6");
        assertThat(h.aiRows.get(0).getBufferHours()).isEqualByComparingTo("2");
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("2.50");
        assertThat(h.writebacks).containsExactly(new BigDecimal("5.2"), new BigDecimal("8"));
        assertThat(h.events).anySatisfy(e -> {
            assertThat(e.field()).isEqualTo("stage_effort_rollup");
            assertThat(e.oldValue()).isEqualTo("5.2");
            assertThat(e.newValue()).isEqualTo("8");
        });

        // 第三个 attempt 只有实际耗时（新任务重试），不改预估、不回写
        h.service.writebackAi(coding(502L, "retry", null, null, 1800L, "runner-b",
                T0.plusMinutes(3)));
        assertThat(h.aiRows.get(0).getEstimatedHours()).isEqualByComparingTo("8");
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("3.00");
        assertThat(h.aiRows.get(0).getAiJobId()).isEqualTo(502L);
        assertThat(h.writebacks).hasSize(2);

        // 乱序到达：上报时间更早的预估不能覆盖更新的有效预估
        h.service.writebackAi(coding(503L, "late-old", "99", "20", 0L, "runner-c",
                T0.minusMinutes(10)));
        assertThat(h.aiRows.get(0).getEstimatedHours()).isEqualByComparingTo("8");
        assertThat(h.aiRows.get(0).getBaseEstimatedHours()).isEqualByComparingTo("6");
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("3.00");
        assertThat(h.writebacks).hasSize(2);
    }

    @Test
    void aiOverEstimateIsPreservedAndAudited() {
        Harness h = new Harness();
        // 基础 1，缓冲 0.2（恰好 20%），总预估 1.2；实际 5400 秒 = 1.5
        StageEffortAiWritebackResult result = h.service.writebackAi(
                coding(501L, "a1", "1", "0.2", 5400L, "runner-a", T0));

        assertThat(result.applied()).isTrue();
        assertThat(result.overEstimate()).isTrue();
        assertThat(h.aiRows.get(0).getEstimatedHours()).isEqualByComparingTo("1.2");
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("1.50");
        assertThat(h.writebacks).containsExactly(new BigDecimal("1.2"));
        assertThat(h.events).anySatisfy(e -> {
            assertThat(e.field()).isEqualTo("stage_effort");
            assertThat(e.newValue()).contains("事件=超出预估", "总预估=1.2", "实际=1.5",
                    "超出=0.3");
            assertThat(e.actorId()).isZero();
        });
    }

    @Test
    void aiActualOnlyPreservesLegacyEstimateAndDoesNotWriteBack() {
        Harness h = new Harness();
        h.item.setEstimateHours(new BigDecimal("99.00"));

        StageEffortAiWritebackResult result = h.service.writebackAi(
                coding(501L, "a1", null, null, 3600L, "runner-a", T0));

        assertThat(result.applied()).isTrue();
        assertThat(result.invalidEstimate()).isFalse();
        assertThat(h.aiRows).hasSize(1);
        assertThat(h.aiRows.get(0).getEstimatedHours()).isNull();
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("1.00");
        assertThat(h.writebacks).isEmpty();
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("99.00");
        assertThat(h.events).extracting(Event::field).containsExactly("stage_effort");
    }

    @Test
    void aiDefaultsMapTaskTypesAndReleaseIsSkipped() {
        Harness h = new Harness();

        StageEffortAiWritebackResult testing = h.service.writebackAi(
                command(601L, "t1", "TESTING", null, "2", "0.5", 3600L, "runner", T0));
        assertThat(testing.stage()).isEqualTo("QUALITY_CHECK");

        StageEffortAiWritebackResult acceptance = h.service.writebackAi(
                command(602L, "p1", "ACCEPTANCE", null, "1", "0.2", 1800L, "runner", T0));
        assertThat(acceptance.stage()).isEqualTo("PRODUCT_ACCEPTANCE");

        int eventsBeforeSkip = h.events.size();
        int writebacksBeforeSkip = h.writebacks.size();
        StageEffortAiWritebackResult release = h.service.writebackAi(
                command(603L, "r1", "RELEASE", null, "1", "0.2", 1800L, "runner", T0));
        assertThat(release.stage()).isNull();
        assertThat(release.applied()).isFalse();
        assertThat(release.message()).startsWith("SKIPPED");
        assertThat(h.events).hasSize(eventsBeforeSkip);
        assertThat(h.writebacks).hasSize(writebacksBeforeSkip);
        assertThat(h.aiRows).hasSize(2);

        // effortStage 显式覆盖优先（即使 taskType 为 RELEASE）
        StageEffortAiWritebackResult override = h.service.writebackAi(
                command(604L, "o1", "RELEASE", "DEVELOPMENT", "3", "1", 3600L, "runner", T0));
        assertThat(override.stage()).isEqualTo("DEVELOPMENT");
        assertThat(override.applied()).isTrue();
        assertThat(h.attempts).extracting(WorkItemStageAiAttempt::getStage)
                .containsExactly("QUALITY_CHECK", "PRODUCT_ACCEPTANCE", "DEVELOPMENT");
        // 需求总预估 = 质检 2.5 + 验收 1.2 + 开发 4 = 7.7
        assertThat(h.item.getEstimateHours()).isEqualByComparingTo("7.7");
    }

    @Test
    void aiExplicitInvalidStageReturns8002() {
        Harness h = new Harness();
        assertCode(() -> h.service.writebackAi(
                        command(501L, "a1", "CODING", "NOT_A_STAGE", "4", "1.2", 3600L,
                                "runner", T0)),
                ErrorCode.STAGE_EFFORT_STAGE_INVALID, 8002);
        assertThat(h.attempts).isEmpty();
        assertThat(h.aiRows).isEmpty();
    }

    @Test
    void aiCommandValidationRejectsBadJobAndHours() {
        Harness h = new Harness();
        assertCode(() -> h.service.writebackAi(
                        command(null, "a1", "CODING", null, "4", "1.2", 3600L, "runner", T0)),
                ErrorCode.VALIDATION_FAILED, 1001);
        assertCode(() -> h.service.writebackAi(
                        command(0L, "a1", "CODING", null, "4", "1.2", 3600L, "runner", T0)),
                ErrorCode.VALIDATION_FAILED, 1001);
        assertCode(() -> h.service.writebackAi(
                        command(501L, "a1", "CODING", null, "4", "1.2", -1L, "runner", T0)),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        assertCode(() -> h.service.writebackAi(
                        command(501L, "a1", "CODING", null, "4", "1.2", 35_999_965L,
                                "runner", T0)),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        assertCode(() -> h.service.writebackAi(new StageEffortAiWritebackCommand(
                        ITEM_ID, null, 501L, "a1", "CODING", null, null, null, null,
                        new BigDecimal("1.234"), "runner", T0)),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        assertCode(() -> h.service.writebackAi(null),
                ErrorCode.VALIDATION_FAILED, 1001);
        assertThat(h.attempts).isEmpty();
        assertThat(h.aiRows).isEmpty();
    }

    @Test
    void aiActualHoursFallbackConvertsToSecondsAndAccumulatedActualOverflowRejected() {
        Harness h = new Harness();
        StageEffortAiWritebackResult first = h.service.writebackAi(new StageEffortAiWritebackCommand(
                ITEM_ID, null, 501L, "a1", "CODING", null, null, null, null,
                new BigDecimal("1.50"), "runner", T0));
        assertThat(first.applied()).isTrue();
        assertThat(h.attempts.get(0).getActualSeconds()).isEqualTo(5400L);
        assertThat(h.aiRows.get(0).getActualHours()).isEqualByComparingTo("1.50");

        // 另一个 attempt 使总秒数超过 35999964 → 8003
        assertCode(() -> h.service.writebackAi(
                        coding(502L, "overflow", null, null, 35_999_000L, "runner", T0)),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
    }

    @Test
    void duplicateInvalidCallbackIsIdempotentAndInvalidOnlyReportsAreAuditedOnce() {
        Harness h = new Harness();
        StageEffortAiWritebackResult first = h.service.writebackAi(
                coding(601L, "bad", "5", null, null, "runner-a", T0));
        assertThat(first.invalidEstimate()).isTrue();
        assertThat(first.applied()).isTrue();
        assertThat(first.message()).isEqualTo("INVALID_ESTIMATE");
        assertThat(h.attempts).hasSize(1);
        assertThat(h.attempts.get(0).getActualSeconds()).isNull();
        assertThat(h.attempts.get(0).getEstimatedHours()).isNull();
        assertThat(h.events).hasSize(1);
        assertThat(h.aiRows).isEmpty();

        StageEffortAiWritebackResult duplicate = h.service.writebackAi(
                coding(601L, "bad", "5", null, null, "runner-a", T0));
        assertThat(duplicate.invalidEstimate()).isTrue();
        assertThat(duplicate.applied()).isFalse();
        assertThat(duplicate.message()).isEqualTo("UNCHANGED");
        assertThat(h.attempts).hasSize(1);
        assertThat(h.events).hasSize(1);
        assertThat(h.aiRows).isEmpty();
    }

    @Test
    void aiWritebackRejectsNonRequirementDeletedAndArchived() {
        Harness h = new Harness();
        h.item.setType("BUG");
        assertCode(() -> h.service.writebackAi(
                        coding(501L, "a1", "4", "1.2", 3600L, "runner", T0)),
                ErrorCode.STAGE_EFFORT_TYPE_UNSUPPORTED, 8001);

        h.item.setType("REQUIREMENT");
        h.item.setDeletedAt(OffsetDateTime.now());
        assertCode(() -> h.service.writebackAi(
                        coding(501L, "a1", "4", "1.2", 3600L, "runner", T0)),
                ErrorCode.WORK_ITEM_DELETED, 4002);

        h.item.setDeletedAt(null);
        h.project.setStatus("ARCHIVED");
        assertCode(() -> h.service.writebackAi(
                        coding(501L, "a1", "4", "1.2", 3600L, "runner", T0)),
                ErrorCode.PROJECT_ARCHIVED, 3003);
    }

    @Test
    void aiWritebackLocksWorkItemBeforeReadingAttemptsAndWritingBack() {
        Harness h = new Harness();
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(
                h.workItemMapper, h.aiAttemptMapper, h.assignmentMapper);

        h.service.writebackAi(coding(501L, "a1", "4", "1.2", 3600L, "runner", T0));

        order.verify(h.workItemMapper).lockById(ITEM_ID);
        order.verify(h.aiAttemptMapper).findByItemStage(ITEM_ID, "DEVELOPMENT");
        order.verify(h.assignmentMapper).findActiveAi(ITEM_ID, "DEVELOPMENT");
        order.verify(h.assignmentMapper).findActiveByItemId(ITEM_ID);
        order.verify(h.workItemMapper).updateEstimateHours(ITEM_ID, new BigDecimal("5.2"));
    }

    // ------------------------------------------------------------------
    // harness
    // ------------------------------------------------------------------

    private static StageEffortAiWritebackCommand coding(long jobId, String attemptKey,
            String base, String buffer, Long actualSeconds, String executor,
            OffsetDateTime at) {
        return command(jobId, attemptKey, "CODING", null, base, buffer, actualSeconds,
                executor, at);
    }

    private static StageEffortAiWritebackCommand command(Long jobId, String attemptKey,
            String taskType, String effortStage, String base, String buffer,
            Long actualSeconds, String executor, OffsetDateTime at) {
        return new StageEffortAiWritebackCommand(
                ITEM_ID, null, jobId, attemptKey, taskType, effortStage,
                base == null ? null : new BigDecimal(base),
                buffer == null ? null : new BigDecimal(buffer),
                actualSeconds, null, executor, at);
    }

    private static Project activeProject() {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setKey("PAY");
        project.setStatus("ACTIVE");
        return project;
    }

    private static WorkItem requirement() {
        WorkItem item = new WorkItem();
        item.setId(ITEM_ID);
        item.setProjectId(PROJECT_ID);
        item.setItemKey(ITEM_KEY);
        item.setType("REQUIREMENT");
        item.setAssigneeId(1L);
        item.setVersion(3L);
        return item;
    }

    private record Event(String field, String oldValue, String newValue, long actorId) {
    }

    /**
     * 内存态依赖桩：attempt / AI 聚合行 / work_item 预估保持一致，便于断言幂等与聚合。
     */
    private static final class Harness {

        final WorkItemMapper workItemMapper = mock(WorkItemMapper.class);
        final WorkItemStageAssignmentMapper assignmentMapper =
                mock(WorkItemStageAssignmentMapper.class);
        final WorkItemStageAiAttemptMapper aiAttemptMapper =
                mock(WorkItemStageAiAttemptMapper.class);
        final WorkItemQueryService queryService = mock(WorkItemQueryService.class);
        final WorkItemEventService eventService = mock(WorkItemEventService.class);
        final ProjectMapper projectMapper = mock(ProjectMapper.class);
        final StageEffortService service;

        final WorkItem item = requirement();
        final Project project = activeProject();
        final List<WorkItemStageAiAttempt> attempts = new ArrayList<>();
        final List<StageEffortAssignmentRow> activeRows = new ArrayList<>();
        final List<StageEffortAssignmentRow> aiRows = new ArrayList<>();
        final List<Event> events = new ArrayList<>();
        final List<BigDecimal> writebacks = new ArrayList<>();
        long attemptSeq;
        long rowSeq = 100;

        Harness() {
            service = new StageEffortService(workItemMapper, assignmentMapper,
                    aiAttemptMapper, queryService, eventService, projectMapper,
                    mock(ProjectMemberMapper.class), mock(UserQueryPort.class),
                    mock(PermissionService.class), mock(ApplicationEventPublisher.class));

            when(workItemMapper.findByIdIncludingDeleted(anyLong()))
                    .thenAnswer(inv -> ((Long) inv.getArgument(0)) == ITEM_ID ? item : null);
            when(workItemMapper.findByItemKey(ITEM_KEY)).thenReturn(item);
            when(workItemMapper.lockById(ITEM_ID)).thenReturn(item);
            when(workItemMapper.updateEstimateHours(anyLong(), any())).thenAnswer(inv -> {
                BigDecimal value = inv.getArgument(1);
                writebacks.add(value);
                item.setEstimateHours(value);
                item.setVersion((item.getVersion() == null ? 0L : item.getVersion()) + 1);
                return 1;
            });
            when(projectMapper.findByIdActive(PROJECT_ID)).thenReturn(project);
            org.mockito.Mockito.doAnswer(inv -> {
                Project p = inv.getArgument(0);
                if (p != null && (p.isArchived() || "ARCHIVED".equals(p.getStatus()))) {
                    throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                            ErrorCode.PROJECT_ARCHIVED.message());
                }
                return null;
            }).when(queryService).requireActive(any(Project.class));

            when(aiAttemptMapper.findByItemStage(anyLong(), any())).thenAnswer(inv -> {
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
            when(aiAttemptMapper.updateAttempt(anyLong(), any(), any(), any(), any(), any(),
                    any())).thenReturn(1);

            when(assignmentMapper.findActiveAi(anyLong(), any())).thenAnswer(inv -> {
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
                row.setNote(assignment.getNote());
                row.setVersion(assignment.getVersion());
                activeRows.add(row);
                aiRows.add(row);
                return 1;
            });
            when(assignmentMapper.updateAi(anyLong(), any(), any(), any(), any(), any(),
                    any())).thenAnswer(inv -> {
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
                    .thenAnswer(inv -> new ArrayList<>(activeRows));

            when(eventService.append(anyLong(), any(), any(), any(), anyLong()))
                    .thenAnswer(inv -> {
                        events.add(new Event(inv.getArgument(1), inv.getArgument(2),
                                inv.getArgument(3), inv.getArgument(4)));
                        return (long) events.size();
                    });
        }
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable action,
            ErrorCode expected, int code) {
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(action);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        BusinessException ex = (BusinessException) thrown;
        assertThat(ex.getErrorCode()).isEqualTo(expected);
        assertThat(ex.getErrorCode().code()).isEqualTo(code);
    }
}
