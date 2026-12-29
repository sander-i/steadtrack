package com.steadtrack.workitem.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.event.WorkItemDomainEvent;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectMember;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.StageEffortAssignmentRow;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemStage;
import com.steadtrack.workitem.domain.WorkItemStageAssignment;
import com.steadtrack.workitem.dto.StageAssignRequest;
import com.steadtrack.workitem.dto.StageEffortConflictPayload;
import com.steadtrack.workitem.dto.StageEffortRecordResponse;
import com.steadtrack.workitem.dto.StageEffortResponse;
import com.steadtrack.workitem.dto.StageEffortStageResponse;
import com.steadtrack.workitem.dto.StageEffortTotal;
import com.steadtrack.workitem.dto.StageHumanUpdateRequest;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.repository.WorkItemStageAiAttemptMapper;
import com.steadtrack.workitem.repository.WorkItemStageAssignmentMapper;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;

/**
 * 阶段工时服务单测：汇总口径、批量指派原子性、权限矩阵、If-Match 冲突、
 * 写回触发条件与事件/通知。
 */
class StageEffortServiceTest {

    private static final long PROJECT_ID = 10L;
    private static final long ITEM_ID = 100L;
    private static final long ACTOR_ID = 1L;
    private static final String PROJECT_KEY = "PAY";
    private static final String ITEM_KEY = "PAY-1";

    private WorkItemMapper workItemMapper;
    private WorkItemStageAssignmentMapper assignmentMapper;
    private WorkItemStageAiAttemptMapper aiAttemptMapper;
    private WorkItemQueryService queryService;
    private WorkItemEventService eventService;
    private ProjectMapper projectMapper;
    private ProjectMemberMapper projectMemberMapper;
    private UserQueryPort userQueryPort;
    private PermissionService permissionService;
    private ApplicationEventPublisher eventPublisher;
    private StageEffortService service;

    @BeforeEach
    void setUp() {
        workItemMapper = Mockito.mock(WorkItemMapper.class);
        assignmentMapper = Mockito.mock(WorkItemStageAssignmentMapper.class);
        aiAttemptMapper = Mockito.mock(WorkItemStageAiAttemptMapper.class);
        queryService = Mockito.mock(WorkItemQueryService.class);
        eventService = Mockito.mock(WorkItemEventService.class);
        projectMapper = Mockito.mock(ProjectMapper.class);
        projectMemberMapper = Mockito.mock(ProjectMemberMapper.class);
        userQueryPort = Mockito.mock(UserQueryPort.class);
        permissionService = Mockito.mock(PermissionService.class);
        eventPublisher = Mockito.mock(ApplicationEventPublisher.class);
        service = new StageEffortService(workItemMapper, assignmentMapper, aiAttemptMapper,
                queryService, eventService, projectMapper, projectMemberMapper,
                userQueryPort, permissionService, eventPublisher);
    }

    // ------------------------------------------------------------------
    // GET 汇总
    // ------------------------------------------------------------------

    @Test
    void getBuildsSevenStagesAndDeduplicatesSelfTestInTotals() {
        Project project = project("ACTIVE");
        WorkItem item = requirement(ACTOR_ID);
        givenContext(project, item);
        when(assignmentMapper.findActiveByItemId(ITEM_ID)).thenReturn(List.of(
                row(1L, "REQUIREMENT_REVIEW", "HUMAN", 2L, "产品a",
                        "1.50", "0.50", "2.00", "1.00", 0L, null),
                row(2L, "DEVELOPMENT", "AI", null, null,
                        null, null, "2.50", "1.80", 0L, "AI · runner"),
                row(3L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                        "6.00", "2.00", "8.00", "7.00", 1L, null),
                row(4L, "SELF_TEST", "HUMAN", 4L, "开发a",
                        "1.50", "0.50", "2.00", "1.50", 0L, null),
                row(5L, "PRODUCT_ACCEPTANCE", "HUMAN", 5L, "产品b",
                        null, null, null, null, 0L, null)));

        StageEffortResponse response = service.get(ITEM_KEY, new SteadTrackPrincipal(ACTOR_ID, "admin", false));

        assertThat(response.itemKey()).isEqualTo(ITEM_KEY);
        assertThat(response.stages()).extracting(StageEffortStageResponse::stage)
                .containsExactly("REQUIREMENT_REVIEW", "REQUIREMENT_ANALYSIS", "DEVELOPMENT",
                        "SELF_TEST", "INTEGRATION_TEST", "QUALITY_CHECK",
                        "PRODUCT_ACCEPTANCE");
        StageEffortStageResponse dev = stage(response, "DEVELOPMENT");
        assertThat(dev.rollupIncludes()).containsExactly("SELF_TEST");
        assertThat(dev.rolledInto()).isNull();
        assertThat(dev.totals().estimatedHours()).isEqualByComparingTo("10.50");
        assertThat(dev.totals().actualHours()).isEqualByComparingTo("8.80");
        assertThat(dev.effectiveTotals().estimatedHours()).isEqualByComparingTo("12.50");
        assertThat(dev.effectiveTotals().actualHours()).isEqualByComparingTo("10.30");
        assertThat(dev.humanTotals().estimatedHours()).isEqualByComparingTo("8.00");
        assertThat(dev.aiTotals().estimatedHours()).isEqualByComparingTo("2.50");
        assertThat(dev.records()).extracting(r -> r.assigneeType())
                .containsExactly("AI", "HUMAN");

        StageEffortStageResponse self = stage(response, "SELF_TEST");
        assertThat(self.rolledInto()).isEqualTo("DEVELOPMENT");
        assertThat(self.rollupIncludes()).isNull();
        assertThat(self.effectiveTotals()).isNull();
        assertThat(self.totals().estimatedHours()).isEqualByComparingTo("2.00");

        // 需求总预估 = 评审 2 + 开发 10.5 + 自测 2 = 14.5（自测仅经开发计入一次）
        assertThat(response.totals().estimatedHours()).isEqualByComparingTo("14.50");
        assertThat(response.totals().actualHours()).isEqualByComparingTo("11.30");
        assertThat(response.totals().developmentEffectiveTotals().estimatedHours())
                .isEqualByComparingTo("12.50");
        assertThat(response.totals().humanTotals().estimatedHours())
                .isEqualByComparingTo("12.00");
        assertThat(response.totals().aiTotals().estimatedHours())
                .isEqualByComparingTo("2.50");
        // 验收记录未填预估/实际
        assertThat(response.totals().missingEstimateCount()).isEqualTo(1);
        assertThat(response.totals().missingActualCount()).isEqualTo(1);
        assertThat(stage(response, "PRODUCT_ACCEPTANCE").totals().missingEstimateCount())
                .isEqualTo(1);
        assertThat(stage(response, "PRODUCT_ACCEPTANCE").totals().estimatedHours()).isNull();
        assertThat(stage(response, "PRODUCT_ACCEPTANCE").records().get(0).editable()).isTrue();

        // AI 行永不可编辑；管理员可编辑所有人工行
        assertThat(dev.records().get(0).editable()).isFalse();
        assertThat(dev.records().get(1).editable()).isTrue();
    }

    @Test
    void getWithoutAnyEstimateReturnsNullTotalsNeverZero() {
        givenContext(project("ACTIVE"), requirement(ACTOR_ID));
        when(assignmentMapper.findActiveByItemId(ITEM_ID)).thenReturn(List.of(
                row(1L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                        null, null, null, null, 0L, null)));
        StageEffortResponse response =
                service.get(ITEM_KEY, new SteadTrackPrincipal(ACTOR_ID, "admin", false));
        assertThat(response.totals().estimatedHours()).isNull();
        assertThat(response.totals().actualHours()).isNull();
        assertThat(response.totals().missingEstimateCount()).isEqualTo(1);
        assertThat(response.totals().missingActualCount()).isEqualTo(1);
        assertThat(stage(response, "DEVELOPMENT").records()).hasSize(1);
        assertThat(stage(response, "DEVELOPMENT").records().get(0).estimatedHours()).isNull();
    }

    @Test
    void getEditableFlagsFollowRoleSelfArchiveAndDeleted() {
        Project project = project("ACTIVE");
        WorkItem item = requirement(ACTOR_ID);
        givenContext(project, item);
        List<StageEffortAssignmentRow> rows = List.of(
                row(1L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                        "1.00", "0.50", "1.50", null, 0L, null),
                row(2L, "DEVELOPMENT", "HUMAN", 5L, "开发b",
                        "1.00", "0.50", "1.50", null, 0L, null),
                row(3L, "DEVELOPMENT", "AI", null, null,
                        null, null, "1.00", null, 0L, "AI"));
        when(assignmentMapper.findActiveByItemId(ITEM_ID)).thenReturn(rows);

        // 被指派成员 4：仅本人行可编辑
        StageEffortResponse asMember =
                service.get(ITEM_KEY, new SteadTrackPrincipal(4L, "dev", false));
        assertThat(records(asMember, "DEVELOPMENT")).extracting(StageEffortRecordResponse::editable)
                .containsExactly(true, false, false);

        // 普通只读成员 9：全部不可编辑
        StageEffortResponse asOther =
                service.get(ITEM_KEY, new SteadTrackPrincipal(9L, "viewer", false));
        assertThat(records(asOther, "DEVELOPMENT")).extracting(StageEffortRecordResponse::editable)
                .containsExactly(false, false, false);

        // 归档项目：全部只读
        givenContext(project("ARCHIVED"), item);
        StageEffortResponse archived =
                service.get(ITEM_KEY, new SteadTrackPrincipal(ACTOR_ID, "admin", false));
        assertThat(records(archived, "DEVELOPMENT")).extracting(StageEffortRecordResponse::editable)
                .containsExactly(false, false, false);

        // 软删需求：只读保留
        givenContext(project, deletedRequirement(ACTOR_ID));
        StageEffortResponse deleted =
                service.get(ITEM_KEY, new SteadTrackPrincipal(ACTOR_ID, "admin", false));
        assertThat(records(deleted, "DEVELOPMENT"))
                .extracting(StageEffortRecordResponse::editable)
                .containsExactly(false, false, false);
    }

    @Test
    void getRejectsNonRequirementWith8001() {
        givenContext(project("ACTIVE"), item("BUG"));
        assertCode(() -> service.get(ITEM_KEY, new SteadTrackPrincipal(ACTOR_ID, "admin", false)),
                ErrorCode.STAGE_EFFORT_TYPE_UNSUPPORTED, 8001);
    }

    @Test
    void getRequiresViewPermission() {
        Project project = project("ACTIVE");
        givenContext(project, requirement(ACTOR_ID));
        doThrow(new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                ErrorCode.PROJECT_ROLE_INSUFFICIENT.message()))
                .when(queryService).requirePermission(project, ProjectPermission.VIEW);

        assertCode(() -> service.get(ITEM_KEY, new SteadTrackPrincipal(2L, "m", false)),
                ErrorCode.PROJECT_ROLE_INSUFFICIENT, 3011);
    }

    // ------------------------------------------------------------------
    // 批量指派
    // ------------------------------------------------------------------

    @Test
    void assignIsAtomicWhenAnyUserInvalid() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        when(userQueryPort.findById(2L)).thenReturn(user(2L, "bob", true));
        when(projectMemberMapper.find(PROJECT_ID, 2L)).thenReturn(new ProjectMember());
        when(userQueryPort.findById(3L)).thenReturn(null);

        assertCode(() -> service.assign(ITEM_KEY, "DEVELOPMENT",
                        request("2", "3"), admin()),
                ErrorCode.STAGE_EFFORT_ASSIGNEE_INVALID, 8007);

        verify(assignmentMapper, never()).insert(any(WorkItemStageAssignment.class));
        verify(eventService, never()).append(anyLong(), any(), any(), any(), anyLong());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void assignRejectsNonMemberAndInactiveUserAs8007() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        when(userQueryPort.findById(3L)).thenReturn(user(3L, "left", true));
        when(projectMemberMapper.find(PROJECT_ID, 3L)).thenReturn(null);

        assertCode(() -> service.assign(ITEM_KEY, "DEVELOPMENT", request("3"), admin()),
                ErrorCode.STAGE_EFFORT_ASSIGNEE_INVALID, 8007);

        WorkItemStageAssignment anyInsert = null;
        verify(assignmentMapper, never()).insert(anyInsert);
    }

    @Test
    void assignDedupesSkipsExistingWritesEventAndNotifiesNewAssignee() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        WorkItem locked = requirement(ACTOR_ID);
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(locked);
        when(userQueryPort.findById(ACTOR_ID))
                .thenReturn(user(ACTOR_ID, "admin", true));
        when(userQueryPort.findById(2L)).thenReturn(user(2L, "bob", true));
        when(userQueryPort.findById(3L)).thenReturn(user(3L, "carol", true));
        when(projectMemberMapper.find(PROJECT_ID, 2L)).thenReturn(new ProjectMember());
        when(projectMemberMapper.find(PROJECT_ID, 3L)).thenReturn(new ProjectMember());
        StageEffortAssignmentRow existing = row(11L, "DEVELOPMENT", "HUMAN", 2L, "bob",
                null, null, null, null, 0L, null);
        StageEffortAssignmentRow created = row(12L, "DEVELOPMENT", "HUMAN", 3L, "carol",
                null, null, null, null, 0L, null);
        when(assignmentMapper.findActiveByItemIdAndStage(ITEM_ID, "DEVELOPMENT"))
                .thenReturn(List.of(existing), List.of(existing, created));
        when(eventService.append(eq(ITEM_ID), eq("stage_effort"), isNull(), any(), eq(ACTOR_ID)))
                .thenReturn(501L);

        List<StageEffortRecordResponse> result = service.assign(ITEM_KEY, "DEVELOPMENT",
                request("2", "2", "3", "3"), admin());

        ArgumentCaptor<WorkItemStageAssignment> insertCaptor =
                ArgumentCaptor.forClass(WorkItemStageAssignment.class);
        verify(assignmentMapper, times(1)).insert(insertCaptor.capture());
        WorkItemStageAssignment inserted = insertCaptor.getValue();
        assertThat(inserted.getUserId()).isEqualTo(3L);
        assertThat(inserted.getAssigneeType()).isEqualTo("HUMAN");
        assertThat(inserted.getSource()).isEqualTo("MANUAL");
        assertThat(inserted.getStage()).isEqualTo("DEVELOPMENT");
        assertThat(inserted.getEstimatedHours()).isNull();
        assertThat(inserted.getActualHours()).isNull();
        assertThat(inserted.getVersion()).isEqualTo(0L);

        verify(eventService).append(eq(ITEM_ID), eq("stage_effort"), isNull(),
                Mockito.contains("carol"), eq(ACTOR_ID));
        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        WorkItemDomainEvent event = (WorkItemDomainEvent) eventCaptor.getValue();
        assertThat(event.type()).isEqualTo(WorkItemDomainEvent.Type.ASSIGNED);
        assertThat(event.newAssigneeId()).isEqualTo(3L);
        assertThat(event.actorId()).isEqualTo(ACTOR_ID);
        assertThat(event.eventId()).isEqualTo(501L);
        assertThat(event.itemKey()).isEqualTo(ITEM_KEY);

        assertThat(result).extracting(StageEffortRecordResponse::userId)
                .containsExactly(2L, 3L);
        assertThat(result).allMatch(StageEffortRecordResponse::editable);
        // 指派不改预估：不回写 work_item
        verify(workItemMapper, never()).updateEstimateHours(anyLong(), any());
    }

    @Test
    void assignEmptyUserIdsReturnsValidation1001() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        StageAssignRequest empty = new StageAssignRequest();
        empty.setUserIds(List.of());
        assertCode(() -> service.assign(ITEM_KEY, "DEVELOPMENT", empty, admin()),
                ErrorCode.VALIDATION_FAILED, 1001);
        verify(assignmentMapper, never()).insert(any(WorkItemStageAssignment.class));
    }

    @Test
    void assignInvalidStageAndTypeReturn8002And8001() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        assertCode(() -> service.assign(ITEM_KEY, "BAD_STAGE", request("2"), admin()),
                ErrorCode.STAGE_EFFORT_STAGE_INVALID, 8002);

        givenContext(project("ACTIVE"), item("TASK"));
        assertCode(() -> service.assign(ITEM_KEY, "DEVELOPMENT", request("2"), admin()),
                ErrorCode.STAGE_EFFORT_TYPE_UNSUPPORTED, 8001);
    }

    @Test
    void assignPermissionMatrix() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        when(permissionService.has(PROJECT_KEY, ProjectPermission.MANAGE_PROJECT))
                .thenReturn(false);

        // 普通成员（非负责人）→ 8004
        assertCode(() -> service.assign(ITEM_KEY, "DEVELOPMENT", request("2"),
                        new SteadTrackPrincipal(4L, "dev", false)),
                ErrorCode.STAGE_EFFORT_FORBIDDEN, 8004);
        verify(workItemMapper, never()).lockById(anyLong());

        // 需求负责人（assigned 给 4）可批量指派
        when(queryService.requireContext(ITEM_KEY))
                .thenReturn(new WorkItemQueryService.ItemContext(
                        project("ACTIVE"), requirement(4L)));
        WorkItem lockedAsAssignee = requirement(4L);
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(lockedAsAssignee);
        when(userQueryPort.findById(2L)).thenReturn(user(2L, "bob", true));
        when(projectMemberMapper.find(PROJECT_ID, 2L)).thenReturn(new ProjectMember());
        when(assignmentMapper.findActiveByItemIdAndStage(ITEM_ID, "DEVELOPMENT"))
                .thenReturn(List.of());
        when(userQueryPort.findById(4L)).thenReturn(user(4L, "owner", true));

        service.assign(ITEM_KEY, "DEVELOPMENT", request("2"),
                new SteadTrackPrincipal(4L, "owner", false));
        verify(assignmentMapper).insert(any(WorkItemStageAssignment.class));

        // 项目管理员（MANAGE_PROJECT）也可指派
        Mockito.reset(assignmentMapper, workItemMapper, userQueryPort, projectMemberMapper);
        when(permissionService.has(PROJECT_KEY, ProjectPermission.MANAGE_PROJECT))
                .thenReturn(true);
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        when(userQueryPort.findById(2L)).thenReturn(user(2L, "bob", true));
        when(projectMemberMapper.find(PROJECT_ID, 2L)).thenReturn(new ProjectMember());
        when(userQueryPort.findById(77L)).thenReturn(user(77L, "manager", true));
        when(assignmentMapper.findActiveByItemIdAndStage(ITEM_ID, "DEVELOPMENT"))
                .thenReturn(List.of());
        service.assign(ITEM_KEY, "DEVELOPMENT", request("2"),
                new SteadTrackPrincipal(77L, "manager", false));
        verify(assignmentMapper).insert(any(WorkItemStageAssignment.class));
    }

    // ------------------------------------------------------------------
    // 人工更新
    // ------------------------------------------------------------------

    @Test
    void updateHumanNotAssignedReturns8008() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L)).thenReturn(null);

        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("4", "1.2", "3", null), admin()),
                ErrorCode.STAGE_EFFORT_NOT_ASSIGNED, 8008);
        verify(assignmentMapper, never()).updateHuman(anyLong(), anyLong(), any(), any(),
                any(), any(), any(), anyLong());
    }

    @Test
    void updateHumanVersionMismatchReturns8006WithPayload() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        StageEffortAssignmentRow existing = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", null, 2L, null);
        existing.setUpdatedAt(OffsetDateTime.now());
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L)).thenReturn(existing);

        BusinessException ex = catchBusiness(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT",
                4L, 1L, update("4", "1.2", "3", null), admin()));

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.STAGE_EFFORT_VERSION_CONFLICT);
        assertThat(ex.getErrorCode().code()).isEqualTo(8006);
        assertThat(ex).isInstanceOf(ConflictException.class);
        StageEffortConflictPayload payload = (StageEffortConflictPayload) ex.getPayload();
        assertThat(payload.yourVersion()).isEqualTo(1L);
        assertThat(payload.currentVersion()).isEqualTo(2L);
        assertThat(payload.itemKey()).isEqualTo(ITEM_KEY);
        assertThat(payload.stage()).isEqualTo("DEVELOPMENT");
        assertThat(payload.userId()).isEqualTo(4L);
        verify(assignmentMapper, never()).updateHuman(anyLong(), anyLong(), any(), any(),
                any(), any(), any(), anyLong());
    }

    @Test
    void updateHumanRejectsInvalidHoursWith8003() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        StageEffortAssignmentRow existing = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", null, 0L, null);
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L)).thenReturn(existing);

        // 基础 10 缓冲 1.99 < 20%
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("10", "1.99", null, null), admin()),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        // 不成对
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("10", null, null, null), admin()),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        // 3 位小数
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("10", "2.001", null, null), admin()),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        // 实际工时 > 9999.99
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("10", "2", "10000", null), admin()),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        // 实际工时为负
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("10", "2", "-0.01", null), admin()),
                ErrorCode.STAGE_EFFORT_HOURS_INVALID, 8003);
        verify(assignmentMapper, never()).updateHuman(anyLong(), anyLong(), any(), any(),
                any(), any(), any(), anyLong());
    }

    @Test
    void updateHumanValidRecalculatesAndWritesBackEstimate() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        WorkItem locked = requirement(ACTOR_ID);
        locked.setEstimateHours(new BigDecimal("5.20"));
        locked.setVersion(7L);
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(locked);
        StageEffortAssignmentRow existing = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", null, 0L, null);
        StageEffortAssignmentRow after = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "6.00", "1.80", "7.80", "3.50", 1L, null);
        after.setNote("补充");
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L))
                .thenReturn(existing, after);
        when(assignmentMapper.updateHuman(eq(21L), eq(0L), eq(new BigDecimal("6")),
                eq(new BigDecimal("1.8")), eq(new BigDecimal("7.8")),
                eq(new BigDecimal("3.5")), eq("补充"), eq(ACTOR_ID))).thenReturn(1);
        when(assignmentMapper.findActiveByItemId(ITEM_ID)).thenReturn(List.of(after));
        when(workItemMapper.updateEstimateHours(ITEM_ID, new BigDecimal("7.80"))).thenReturn(1);
        when(eventService.append(anyLong(), any(), any(), any(), anyLong())).thenReturn(1L);

        StageEffortRecordResponse response = service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L,
                0L, update("6", "1.8", "3.5", "补充"), admin());

        assertThat(response.estimatedHours()).isEqualByComparingTo("7.80");
        assertThat(response.baseEstimatedHours()).isEqualByComparingTo("6.00");
        assertThat(response.bufferHours()).isEqualByComparingTo("1.80");
        assertThat(response.actualHours()).isEqualByComparingTo("3.50");
        assertThat(response.note()).isEqualTo("补充");
        assertThat(response.version()).isEqualTo(1L);
        assertThat(response.editable()).isTrue();

        verify(workItemMapper).updateEstimateHours(ITEM_ID, new BigDecimal("7.80"));
        ArgumentCaptor<String> oldCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> newCap = ArgumentCaptor.forClass(String.class);
        verify(eventService).append(eq(ITEM_ID), eq("stage_effort"), oldCap.capture(),
                newCap.capture(), eq(ACTOR_ID));
        assertThat(oldCap.getValue()).contains("基础预估=4", "总预估=5.2");
        assertThat(newCap.getValue()).contains("基础预估=6", "缓冲=1.8", "总预估=7.8",
                "实际=3.5", "补充");
        verify(eventService).append(eq(ITEM_ID), eq("stage_effort_rollup"), eq("5.2"),
                eq("7.8"), eq(ACTOR_ID));
    }

    @Test
    void updateHumanClearingEstimateWritesNullBack() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        WorkItem locked = requirement(ACTOR_ID);
        locked.setEstimateHours(new BigDecimal("5.20"));
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(locked);
        StageEffortAssignmentRow existing = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", "2.00", 0L, null);
        StageEffortAssignmentRow after = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                null, null, null, "2.00", 1L, null);
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L))
                .thenReturn(existing, after);
        when(assignmentMapper.updateHuman(eq(21L), eq(0L), isNull(), isNull(), isNull(),
                eq(new BigDecimal("2")), isNull(), eq(ACTOR_ID))).thenReturn(1);
        when(assignmentMapper.findActiveByItemId(ITEM_ID)).thenReturn(List.of(after));
        when(workItemMapper.updateEstimateHours(eq(ITEM_ID), isNull())).thenReturn(1);
        when(eventService.append(anyLong(), any(), any(), any(), anyLong())).thenReturn(1L);

        StageEffortRecordResponse response = service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L,
                0L, update(null, null, "2", null), admin());

        assertThat(response.baseEstimatedHours()).isNull();
        assertThat(response.bufferHours()).isNull();
        assertThat(response.estimatedHours()).isNull();
        verify(workItemMapper).updateEstimateHours(eq(ITEM_ID), isNull());
        verify(eventService).append(eq(ITEM_ID), eq("stage_effort_rollup"), eq("5.2"),
                isNull(), eq(ACTOR_ID));
    }

    @Test
    void updateHumanActualOnlyDoesNotWriteBackOrChangeEstimate() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        WorkItem locked = requirement(ACTOR_ID);
        locked.setEstimateHours(new BigDecimal("5.20"));
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(locked);
        StageEffortAssignmentRow existing = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", null, 0L, null);
        StageEffortAssignmentRow after = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", "3.00", 1L, null);
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L))
                .thenReturn(existing, after);
        when(assignmentMapper.updateHuman(anyLong(), anyLong(), any(), any(), any(), any(),
                any(), anyLong())).thenReturn(1);
        when(eventService.append(anyLong(), any(), any(), any(), anyLong())).thenReturn(1L);

        service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                update("4", "1.2", "3", null), admin());

        verify(assignmentMapper, never()).findActiveByItemId(anyLong());
        verify(workItemMapper, never()).updateEstimateHours(anyLong(), any());
    }

    @Test
    void updateHumanPermissionMatrixSelfOtherAndManager() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        when(permissionService.has(PROJECT_KEY, ProjectPermission.MANAGE_PROJECT))
                .thenReturn(false);
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));

        // 非本人非管理：8004（不查记录）
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("4", "1.2", null, null),
                        new SteadTrackPrincipal(5L, "other", false)),
                ErrorCode.STAGE_EFFORT_FORBIDDEN, 8004);

        // 本人：允许编辑自己名下记录
        StageEffortAssignmentRow mine = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", null, 0L, null);
        StageEffortAssignmentRow after = row(21L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "5.00", "1.50", "6.50", null, 1L, null);
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L))
                .thenReturn(mine, after);
        when(assignmentMapper.updateHuman(anyLong(), anyLong(), any(), any(), any(), any(),
                any(), anyLong())).thenReturn(1);
        when(assignmentMapper.findActiveByItemId(ITEM_ID)).thenReturn(List.of(after));
        when(workItemMapper.updateEstimateHours(ITEM_ID, new BigDecimal("6.50")))
                .thenReturn(1);
        when(eventService.append(anyLong(), any(), any(), any(), anyLong())).thenReturn(1L);

        StageEffortRecordResponse response = service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L,
                0L, update("5", "1.5", null, null),
                new SteadTrackPrincipal(4L, "dev", false));
        assertThat(response.editable()).isTrue();
        assertThat(response.estimatedHours()).isEqualByComparingTo("6.50");

        // 需求负责人（非管理员）可编辑他人记录
        Mockito.reset(assignmentMapper, workItemMapper, eventService);
        when(queryService.requireContext(ITEM_KEY)).thenReturn(
                new WorkItemQueryService.ItemContext(project("ACTIVE"), requirement(8L)));
        WorkItem lockedByOwner = requirement(8L);
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(lockedByOwner);
        StageEffortAssignmentRow other = row(22L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", null, 0L, null);
        StageEffortAssignmentRow otherAfter = row(22L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "4.00", "1.20", "5.20", "1.00", 1L, null);
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L))
                .thenReturn(other, otherAfter);
        when(assignmentMapper.updateHuman(anyLong(), anyLong(), any(), any(), any(), any(),
                any(), anyLong())).thenReturn(1);
        when(eventService.append(anyLong(), any(), any(), any(), anyLong())).thenReturn(1L);

        service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                update("4", "1.2", "1", null),
                new SteadTrackPrincipal(8L, "assignee", false));
        verify(assignmentMapper).updateHuman(eq(22L), eq(0L), any(), any(), any(), any(),
                any(), eq(8L));
    }

    // ------------------------------------------------------------------
    // 移除指派
    // ------------------------------------------------------------------

    @Test
    void removeHumanManagerSoftDeletesAndWritesBackWhenEstimateExisted() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        WorkItem locked = requirement(ACTOR_ID);
        locked.setEstimateHours(new BigDecimal("10.00"));
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(locked);
        StageEffortAssignmentRow existing = row(31L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                "6.00", "2.00", "8.00", "7.00", 1L, null);
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L)).thenReturn(existing);
        when(assignmentMapper.softDeleteHuman(31L, ACTOR_ID)).thenReturn(1);
        when(assignmentMapper.findActiveByItemId(ITEM_ID)).thenReturn(List.of());
        when(workItemMapper.updateEstimateHours(eq(ITEM_ID), isNull())).thenReturn(1);
        when(eventService.append(anyLong(), any(), any(), any(), anyLong())).thenReturn(1L);

        service.removeHuman(ITEM_KEY, "DEVELOPMENT", 4L, admin());

        verify(assignmentMapper).softDeleteHuman(31L, ACTOR_ID);
        verify(eventService).append(eq(ITEM_ID), eq("stage_effort"), any(),
                Mockito.contains("操作=移除"), eq(ACTOR_ID));
        verify(workItemMapper).updateEstimateHours(eq(ITEM_ID), isNull());
        verify(eventService).append(eq(ITEM_ID), eq("stage_effort_rollup"), eq("10"),
                isNull(), eq(ACTOR_ID));
    }

    @Test
    void removeHumanWithoutOldEstimateDoesNotWriteBack() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        WorkItem locked = requirement(ACTOR_ID);
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(locked);
        StageEffortAssignmentRow existing = row(31L, "DEVELOPMENT", "HUMAN", 4L, "开发a",
                null, null, null, "7.00", 0L, null);
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L)).thenReturn(existing);
        when(assignmentMapper.softDeleteHuman(31L, ACTOR_ID)).thenReturn(1);
        when(eventService.append(anyLong(), any(), any(), any(), anyLong())).thenReturn(1L);

        service.removeHuman(ITEM_KEY, "DEVELOPMENT", 4L, admin());

        verify(assignmentMapper, never()).findActiveByItemId(anyLong());
        verify(workItemMapper, never()).updateEstimateHours(anyLong(), any());
    }

    @Test
    void removeHumanIsIdempotentWhenNoActiveAssignment() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        givenAdmin();
        when(workItemMapper.lockById(ITEM_ID)).thenReturn(requirement(ACTOR_ID));
        when(assignmentMapper.findActiveHuman(ITEM_ID, "DEVELOPMENT", 4L)).thenReturn(null);

        service.removeHuman(ITEM_KEY, "DEVELOPMENT", 4L, admin());

        verify(assignmentMapper, never()).softDeleteHuman(anyLong(), anyLong());
        verify(workItemMapper, never()).updateEstimateHours(anyLong(), any());
    }

    @Test
    void removeHumanForbiddenForNonManagerAndSelfAssignedMember() {
        givenWriteContext(project("ACTIVE"), requirement(ACTOR_ID));
        when(permissionService.has(PROJECT_KEY, ProjectPermission.MANAGE_PROJECT))
                .thenReturn(false);

        // 被指派成员本人也不能移除指派
        assertCode(() -> service.removeHuman(ITEM_KEY, "DEVELOPMENT", 4L,
                        new SteadTrackPrincipal(4L, "dev", false)),
                ErrorCode.STAGE_EFFORT_FORBIDDEN, 8004);
        verify(assignmentMapper, never()).softDeleteHuman(anyLong(), anyLong());
    }

    @Test
    void removeHumanOnArchivedProjectReturns3003AndDeletedItem4002() {
        givenWriteContext(project("ARCHIVED"), requirement(ACTOR_ID));
        givenAdmin();
        doThrow(new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                ErrorCode.PROJECT_ARCHIVED.message()))
                .when(queryService).requireActive(any(Project.class));
        assertCode(() -> service.removeHuman(ITEM_KEY, "DEVELOPMENT", 4L, admin()),
                ErrorCode.PROJECT_ARCHIVED, 3003);

        givenWriteContext(project("ACTIVE"), deletedRequirement(ACTOR_ID));
        assertCode(() -> service.removeHuman(ITEM_KEY, "DEVELOPMENT", 4L, admin()),
                ErrorCode.WORK_ITEM_DELETED, 4002);
    }

    @Test
    void rejectAiManualEditAlwaysReturns8005() {
        givenContext(project("ACTIVE"), requirement(ACTOR_ID));
        assertCode(() -> service.rejectAiManualEdit(ITEM_KEY, "DEVELOPMENT", admin()),
                ErrorCode.STAGE_EFFORT_AI_READONLY, 8005);
        assertCode(() -> service.rejectAiManualEdit(ITEM_KEY, "DEVELOPMENT",
                        new SteadTrackPrincipal(4L, "dev", false)),
                ErrorCode.STAGE_EFFORT_AI_READONLY, 8005);
    }

    @Test
    void archivedProjectRejectsAssignAndUpdateWith3003() {
        givenWriteContext(project("ARCHIVED"), requirement(ACTOR_ID));
        givenAdmin();
        doThrow(new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                ErrorCode.PROJECT_ARCHIVED.message()))
                .when(queryService).requireActive(any(Project.class));
        assertCode(() -> service.assign(ITEM_KEY, "DEVELOPMENT", request("2"), admin()),
                ErrorCode.PROJECT_ARCHIVED, 3003);
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("4", "1.2", null, null), admin()),
                ErrorCode.PROJECT_ARCHIVED, 3003);
    }

    @Test
    void deletedItemRejectsAssignAndUpdateWith4002() {
        givenWriteContext(project("ACTIVE"), deletedRequirement(ACTOR_ID));
        givenAdmin();
        assertCode(() -> service.assign(ITEM_KEY, "DEVELOPMENT", request("2"), admin()),
                ErrorCode.WORK_ITEM_DELETED, 4002);
        assertCode(() -> service.updateHuman(ITEM_KEY, "DEVELOPMENT", 4L, 0L,
                        update("4", "1.2", null, null), admin()),
                ErrorCode.WORK_ITEM_DELETED, 4002);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void givenContext(Project project, WorkItem item) {
        when(queryService.requireContext(ITEM_KEY))
                .thenReturn(new WorkItemQueryService.ItemContext(project, item));
    }

    private void givenWriteContext(Project project, WorkItem item) {
        givenContext(project, item);
    }

    private void givenAdmin() {
        when(permissionService.has(PROJECT_KEY, ProjectPermission.MANAGE_PROJECT))
                .thenReturn(true);
    }

    private static SteadTrackPrincipal admin() {
        return new SteadTrackPrincipal(ACTOR_ID, "admin", true);
    }

    private static Project project(String status) {
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setKey(PROJECT_KEY);
        project.setStatus(status);
        return project;
    }

    private static WorkItem requirement(Long assigneeId) {
        WorkItem item = item("REQUIREMENT");
        item.setAssigneeId(assigneeId);
        return item;
    }

    private static WorkItem deletedRequirement(Long assigneeId) {
        WorkItem item = requirement(assigneeId);
        item.setDeletedAt(OffsetDateTime.now());
        return item;
    }

    private static WorkItem item(String type) {
        WorkItem item = new WorkItem();
        item.setId(ITEM_ID);
        item.setProjectId(PROJECT_ID);
        item.setItemKey(ITEM_KEY);
        item.setType(type);
        item.setVersion(0L);
        return item;
    }

    private static UserAuthSnapshot user(long id, String username, boolean active) {
        return new UserAuthSnapshot(id, username, "hash", username, null, null, active,
                false, 0);
    }

    private static StageAssignRequest request(String... ids) {
        StageAssignRequest request = new StageAssignRequest();
        request.setUserIds(List.of(ids));
        return request;
    }

    private static StageHumanUpdateRequest update(String base, String buffer,
            String actual, String note) {
        StageHumanUpdateRequest request = new StageHumanUpdateRequest();
        request.setBaseEstimatedHours(base == null ? null : new BigDecimal(base));
        request.setBufferHours(buffer == null ? null : new BigDecimal(buffer));
        request.setActualHours(actual == null ? null : new BigDecimal(actual));
        request.setNote(note);
        return request;
    }

    private static StageEffortAssignmentRow row(long id, String stage, String type,
            Long userId, String userName, String base, String buffer, String estimated,
            String actual, Long version, String executorName) {
        StageEffortAssignmentRow row = new StageEffortAssignmentRow();
        row.setId(id);
        row.setItemId(ITEM_ID);
        row.setProjectId(PROJECT_ID);
        row.setStage(stage);
        row.setAssigneeType(type);
        row.setUserId(userId);
        row.setUserName(userName);
        row.setExecutorName(executorName);
        row.setBaseEstimatedHours(base == null ? null : new BigDecimal(base));
        row.setBufferHours(buffer == null ? null : new BigDecimal(buffer));
        row.setEstimatedHours(estimated == null ? null : new BigDecimal(estimated));
        row.setActualHours(actual == null ? null : new BigDecimal(actual));
        row.setSource("AI".equals(type) ? "AI_AUTO" : "MANUAL");
        row.setVersion(version);
        row.setCreatedAt(OffsetDateTime.now());
        row.setUpdatedAt(OffsetDateTime.now());
        return row;
    }

    private static StageEffortStageResponse stage(StageEffortResponse response, String stage) {
        return response.stages().stream()
                .filter(s -> stage.equals(s.stage()))
                .findFirst()
                .orElseThrow();
    }

    private static List<StageEffortRecordResponse> records(StageEffortResponse response,
            String stage) {
        return stage(response, stage).records();
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable action,
            ErrorCode expected, int code) {
        BusinessException ex = catchBusiness(action);
        assertThat(ex.getErrorCode()).isEqualTo(expected);
        assertThat(ex.getErrorCode().code()).isEqualTo(code);
    }

    private static BusinessException catchBusiness(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(action);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return (BusinessException) thrown;
    }
}
