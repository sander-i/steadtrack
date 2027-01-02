package com.steadtrack.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.event.BatchWorkItemEvent;
import com.steadtrack.common.event.WorkItemDomainEvent;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.notification.domain.Notification;
import com.steadtrack.notification.repository.NotificationMapper;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectMember;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserPreferencePort;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * 通知收件人计算、偏好过滤与幂等落库单测（设计 §6.1）。
 *
 * <p>Mapper 全部 mock：本类只验证「谁应该收到、收到什么类型、dedupe 是否正确」，
 * SQL 行为由后续的 {@code NotificationFlowIT} 覆盖。</p>
 */
class NotificationServiceTest {

    private static final long PROJECT_ID = 10L;
    private static final long ITEM_ID = 100L;
    private static final String ITEM_KEY = "PAY-12";
    private static final long ACTOR_ID = 1L;

    private NotificationMapper notificationMapper;
    private WorkItemMapper workItemMapper;
    private ProjectMapper projectMapper;
    private ProjectMemberMapper projectMemberMapper;
    private WorkflowStateMapper workflowStateMapper;
    private UserQueryPort userQueryPort;
    private UserPreferencePort userPreferencePort;
    private NotificationService service;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        notificationMapper = Mockito.mock(NotificationMapper.class);
        workItemMapper = Mockito.mock(WorkItemMapper.class);
        projectMapper = Mockito.mock(ProjectMapper.class);
        projectMemberMapper = Mockito.mock(ProjectMemberMapper.class);
        workflowStateMapper = Mockito.mock(WorkflowStateMapper.class);
        userQueryPort = Mockito.mock(UserQueryPort.class);
        userPreferencePort = Mockito.mock(UserPreferencePort.class);
        objectMapper = new ObjectMapper();
        service = new NotificationService(notificationMapper, workItemMapper, projectMapper,
                projectMemberMapper, workflowStateMapper, userQueryPort, userPreferencePort,
                new MentionParser());
    }

    // ------------------------------------------------------------------
    // 指派
    // ------------------------------------------------------------------

    @Test
    void assignedNotifiesOnlyNewAssignee() {
        WorkItem item = item(ACTOR_ID, 7L);
        givenItemAndProject(item);
        givenMember(5L);
        givenMember(7L);
        givenActiveUser(5L, "bob");
        givenActiveUser(7L, "reporter");

        service.handle(event(WorkItemDomainEvent.Type.ASSIGNED, item, 5L, null, 88L));

        List<Notification> saved = captureInserts(1);
        assertThat(saved.get(0).getUserId()).isEqualTo(5L);
        assertThat(saved.get(0).getType()).isEqualTo("ASSIGNED");
        assertThat(saved.get(0).getTitle()).contains("PAY-12").contains("指派给你");
        assertThat(saved.get(0).getBody()).isEqualTo(item.getTitle());
        assertThat(saved.get(0).getDedupeKey()).isEqualTo("assign:100:5:5:88");
        assertThat(saved.get(0).getLink()).isEqualTo("/projects/PAY/items/PAY-12");
    }

    @Test
    void assignedToActorThemselvesProducesNothing() {
        WorkItem item = item(ACTOR_ID, 7L);
        givenItemAndProject(item);

        service.handle(event(WorkItemDomainEvent.Type.ASSIGNED, item, ACTOR_ID, null, 1L));

        verify(notificationMapper, never()).insertIgnore(any());
    }

    @Test
    void nonMemberIsExcluded() {
        WorkItem item = item(ACTOR_ID, 7L);
        givenItemAndProject(item);
        // 5 不是成员（find 返回 null）
        givenActiveUser(5L, "bob");

        service.handle(event(WorkItemDomainEvent.Type.ASSIGNED, item, 5L, null, 1L));

        verify(notificationMapper, never()).insertIgnore(any());
    }

    @Test
    void disabledAccountIsExcluded() {
        WorkItem item = item(ACTOR_ID, 7L);
        givenItemAndProject(item);
        givenMember(5L);
        when(userQueryPort.findById(5L)).thenReturn(snapshot(5L, "bob", false));

        service.handle(event(WorkItemDomainEvent.Type.ASSIGNED, item, 5L, null, 1L));

        verify(notificationMapper, never()).insertIgnore(any());
    }

    // ------------------------------------------------------------------
    // 状态变更
    // ------------------------------------------------------------------

    @Test
    void stateChangedNotifiesAssigneeAndReporterOnce() {
        WorkItem item = item(5L, 5L);
        givenItemAndProject(item);
        givenMember(5L);
        givenActiveUser(5L, "bob");
        WorkflowState state = new WorkflowState();
        state.setId(3L);
        state.setName("进行中");
        when(workflowStateMapper.findById(3L, PROJECT_ID)).thenReturn(state);

        service.handle(new WorkItemDomainEvent(WorkItemDomainEvent.Type.STATE_CHANGED, ITEM_ID,
                PROJECT_ID, ITEM_KEY, ACTOR_ID, "张三", null, 5L, 2L, 3L, null, null,
                null, null, 9L, OffsetDateTime.now()));

        List<Notification> saved = captureInserts(1);
        assertThat(saved.get(0).getUserId()).isEqualTo(5L);
        assertThat(saved.get(0).getType()).isEqualTo("STATE_CHANGED");
        assertThat(saved.get(0).getTitle()).contains("进行中");
        assertThat(saved.get(0).getDedupeKey()).isEqualTo("state:100:5:3:9");
    }

    // ------------------------------------------------------------------
    // 评论与 @
    // ------------------------------------------------------------------

    @Test
    void commentNotifiesResponsibleButNotAuthor() {
        WorkItem item = item(5L, 7L);
        givenItemAndProject(item);
        givenMember(5L);
        givenMember(7L);
        givenActiveUser(5L, "bob");
        givenActiveUser(7L, "reporter");

        service.handle(commentEvent(item, ACTOR_ID, 42L, "普通评论，没有提及"));

        List<Notification> saved = captureInserts(2);
        assertThat(saved).extracting(Notification::getUserId).containsExactlyInAnyOrder(5L, 7L);
        assertThat(saved).allSatisfy(n -> {
            assertThat(n.getType()).isEqualTo("COMMENTED");
            assertThat(n.getDedupeKey()).startsWith("comment:42:");
            assertThat(n.getLink()).endsWith("#comment-42");
        });
    }

    @Test
    void mentionIsAlwaysOnEvenWhenPreferenceDisabled() {
        WorkItem item = item(5L, 7L);
        givenItemAndProject(item);
        givenMember(8L);
        givenActiveUser(8L, "bob");
        // 即使 COMMENTED/MENTIONED 在偏好里被写成 false，@ 仍然送达（MENTIONED 恒开）。
        givenPreference(8L, "MENTIONED", false);
        when(userQueryPort.findByUsername("bob")).thenReturn(snapshot(8L, "bob", true));

        service.handle(commentEvent(item, ACTOR_ID, 42L, "@bob 请确认"));

        List<Notification> saved = captureInserts(1);
        assertThat(saved.get(0).getUserId()).isEqualTo(8L);
        assertThat(saved.get(0).getType()).isEqualTo("MENTIONED");
        assertThat(saved.get(0).getDedupeKey()).isEqualTo("mention:42:8");
    }

    @Test
    void mentionedRecipientDoesNotAlsoGetCommented() {
        WorkItem item = item(5L, 7L);
        givenItemAndProject(item);
        givenMember(5L);
        givenMember(7L);
        givenActiveUser(5L, "bob");
        givenActiveUser(7L, "reporter");
        when(userQueryPort.findByUsername("bob")).thenReturn(snapshot(5L, "bob", true));

        service.handle(commentEvent(item, ACTOR_ID, 42L, "@bob 请看"));

        List<Notification> saved = captureInserts(2);
        assertThat(saved).filteredOn(n -> n.getUserId() == 5L)
                .extracting(Notification::getType).containsExactly("MENTIONED");
        assertThat(saved).filteredOn(n -> n.getUserId() == 7L)
                .extracting(Notification::getType).containsExactly("COMMENTED");
    }

    @Test
    void mentionOfNonMemberIsIgnored() {
        WorkItem item = item(5L, 7L);
        givenItemAndProject(item);
        givenActiveUser(9L, "outsider");
        when(userQueryPort.findByUsername("outsider")).thenReturn(snapshot(9L, "outsider", true));

        service.handle(commentEvent(item, ACTOR_ID, 42L, "@outsider 看下"));

        verify(notificationMapper, never()).insertIgnore(any());
    }

    @Test
    void preferenceOffSkipsCommentNotification() {
        WorkItem item = item(5L, 7L);
        givenItemAndProject(item);
        givenMember(5L);
        givenActiveUser(5L, "bob");
        givenPreference(5L, "COMMENTED", false);

        service.handle(commentEvent(item, ACTOR_ID, 42L, "普通评论"));

        verify(notificationMapper, never()).insertIgnore(any());
    }

    @Test
    void defaultPreferenceIsEnabled() {
        WorkItem item = item(5L, null);
        givenItemAndProject(item);
        givenMember(5L);
        givenActiveUser(5L, "bob");
        // getExtra 返回空对象：缺省视为开启。

        service.handle(commentEvent(item, ACTOR_ID, 42L, "普通评论"));

        assertThat(captureInserts(1).get(0).getUserId()).isEqualTo(5L);
    }

    // ------------------------------------------------------------------
    // 幂等 / 批量
    // ------------------------------------------------------------------

    @Test
    void duplicateInsertDoesNotThrow() {
        WorkItem item = item(ACTOR_ID, 7L);
        givenItemAndProject(item);
        givenMember(5L);
        givenActiveUser(5L, "bob");
        when(notificationMapper.insertIgnore(any())).thenReturn(0);

        service.handle(event(WorkItemDomainEvent.Type.ASSIGNED, item, 5L, null, 1L));

        verify(notificationMapper, times(1)).insertIgnore(any());
    }

    @Test
    void mailChannelTriggeredOnlyWhenInsertIgnoreReturnsOne() {
        NotificationMailService mailService = Mockito.mock(NotificationMailService.class);
        NotificationService withMail = new NotificationService(
                notificationMapper, workItemMapper, projectMapper, projectMemberMapper,
                workflowStateMapper, userQueryPort, userPreferencePort,
                new MentionParser(), mailService);
        WorkItem item = item(ACTOR_ID, 7L);
        givenItemAndProject(item);
        givenMember(5L);
        givenActiveUser(5L, "bob");

        // 首次写入返回 1 → 触发异步邮件通知；重复触发返回 0 → 幂等跳过邮件。
        when(notificationMapper.insertIgnore(any())).thenReturn(1, 0);

        withMail.handle(event(WorkItemDomainEvent.Type.ASSIGNED, item, 5L, null, 88L));
        withMail.handle(event(WorkItemDomainEvent.Type.ASSIGNED, item, 5L, null, 88L));

        verify(mailService, times(1)).onNotificationCreated(any(Notification.class));
    }

    @Test
    void batchEventMergesPerRecipient() {
        givenMember(5L);
        givenMember(6L);
        givenActiveUser(5L, "bob");
        givenActiveUser(6L, "carol");

        service.handle(new BatchWorkItemEvent(BatchWorkItemEvent.Type.ASSIGNED, "uuid-1",
                PROJECT_ID, "PAY", ACTOR_ID, "张三",
                Map.of(5L, List.of("PAY-1", "PAY-2", "PAY-3"), 6L, List.of("PAY-4")),
                OffsetDateTime.now()));

        List<Notification> saved = captureInserts(2);
        Notification bob = saved.stream().filter(n -> n.getUserId() == 5L).findFirst()
                .orElseThrow();
        assertThat(bob.getTitle()).contains("3 个工作项");
        assertThat(bob.getBody()).contains("PAY-1").contains("PAY-3");
        assertThat(bob.getDedupeKey()).isEqualTo("batch:assign:10:5:uuid-1");
        Notification carol = saved.stream().filter(n -> n.getUserId() == 6L).findFirst()
                .orElseThrow();
        assertThat(carol.getTitle()).contains("PAY-4");
    }

    @Test
    void batchEventSkipsActor() {
        givenMember(ACTOR_ID);
        givenActiveUser(ACTOR_ID, "actor");

        service.handle(new BatchWorkItemEvent(BatchWorkItemEvent.Type.STATE_CHANGED, "uuid-2",
                PROJECT_ID, "PAY", ACTOR_ID, "张三",
                Map.of(ACTOR_ID, List.of("PAY-1")), OffsetDateTime.now()));

        verify(notificationMapper, never()).insertIgnore(any());
    }

    // ------------------------------------------------------------------
    // 已读 / 删除
    // ------------------------------------------------------------------

    @Test
    void markReadThrowsNotFoundWhenMissing() {
        when(notificationMapper.selectById(99L)).thenReturn(null);

        assertThatThrownBy(() -> service.markRead(99L, 5L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.NOTIFICATION_NOT_FOUND);
    }

    @Test
    void markReadThrowsForbiddenForOtherUser() {
        when(notificationMapper.selectById(1L)).thenReturn(notification(1L, 5L, null));

        assertThatThrownBy(() -> service.markRead(1L, 6L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.NOTIFICATION_NOT_OWNER);
        verify(notificationMapper, never()).markRead(anyLong(), anyLong());
    }

    @Test
    void markReadIsIdempotentForAlreadyRead() {
        OffsetDateTime readAt = OffsetDateTime.now();
        when(notificationMapper.selectById(1L)).thenReturn(notification(1L, 5L, readAt));

        service.markRead(1L, 5L);

        verify(notificationMapper, never()).markRead(anyLong(), anyLong());
    }

    @Test
    void deleteThrowsForbiddenForOtherUserAndIgnoresMissing() {
        when(notificationMapper.selectById(1L)).thenReturn(notification(1L, 5L, null));
        assertThatThrownBy(() -> service.delete(1L, 6L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.NOTIFICATION_NOT_OWNER);

        when(notificationMapper.selectById(2L)).thenReturn(null);
        service.delete(2L, 6L);
        verify(notificationMapper, never()).deleteByIdAndUser(eq(2L), anyLong());
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private List<Notification> captureInserts(int expected) {
        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(notificationMapper, times(expected)).insertIgnore(captor.capture());
        return captor.getAllValues();
    }

    private void givenItemAndProject(WorkItem item) {
        when(workItemMapper.findByIdIncludingDeleted(ITEM_ID)).thenReturn(item);
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setKey("PAY");
        project.setStatus("ACTIVE");
        when(projectMapper.findByIdActive(PROJECT_ID)).thenReturn(project);
    }

    private void givenMember(long userId) {
        ProjectMember member = new ProjectMember();
        member.setProjectId(PROJECT_ID);
        member.setUserId(userId);
        member.setRole("MEMBER");
        when(projectMemberMapper.find(PROJECT_ID, userId)).thenReturn(member);
    }

    private void givenActiveUser(long userId, String username) {
        when(userQueryPort.findById(userId)).thenReturn(snapshot(userId, username, true));
    }

    private void givenPreference(long userId, String type, boolean enabled) {
        ObjectNode extra = objectMapper.createObjectNode();
        extra.putObject("notifications").put(type, enabled);
        when(userPreferencePort.getExtra(userId)).thenReturn(extra);
    }

    private static UserAuthSnapshot snapshot(long id, String username, boolean active) {
        return new UserAuthSnapshot(id, username, "hash", username, null, null, active, false, 0);
    }

    private static WorkItem item(Long assigneeId, Long reporterId) {
        WorkItem item = new WorkItem();
        item.setId(ITEM_ID);
        item.setProjectId(PROJECT_ID);
        item.setItemKey(ITEM_KEY);
        item.setAssigneeId(assigneeId);
        item.setReporterId(reporterId);
        item.setStateId(2L);
        return item;
    }

    private static Notification notification(long id, long userId, OffsetDateTime readAt) {
        Notification n = new Notification();
        n.setId(id);
        n.setUserId(userId);
        n.setType("COMMENTED");
        n.setReadAt(readAt);
        n.setProjectId(PROJECT_ID);
        return n;
    }

    private static WorkItemDomainEvent event(WorkItemDomainEvent.Type type, WorkItem item,
            Long newAssigneeId, Long newStateId, long eventId) {
        return new WorkItemDomainEvent(type, item.getId(), item.getProjectId(), item.getItemKey(),
                ACTOR_ID, "张三", item.getAssigneeId(), newAssigneeId, item.getStateId(),
                newStateId, null, null, null, null, eventId, OffsetDateTime.now());
    }

    private static WorkItemDomainEvent commentEvent(WorkItem item, long actorId, long commentId,
            String body) {
        return new WorkItemDomainEvent(WorkItemDomainEvent.Type.COMMENTED, item.getId(),
                item.getProjectId(), item.getItemKey(), actorId, "张三", item.getAssigneeId(),
                item.getAssigneeId(), item.getStateId(), item.getStateId(), null, null,
                commentId, body, commentId, OffsetDateTime.now());
    }
}
