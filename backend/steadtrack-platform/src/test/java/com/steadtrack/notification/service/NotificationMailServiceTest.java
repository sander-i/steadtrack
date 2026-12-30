package com.steadtrack.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.steadtrack.notification.config.NotificationConfig;
import com.steadtrack.notification.config.NotificationMailProperties;
import com.steadtrack.notification.domain.MailDeliveryStatus;
import com.steadtrack.notification.domain.MailEventSnapshot;
import com.steadtrack.notification.domain.Notification;
import com.steadtrack.notification.domain.NotificationMailDelivery;
import com.steadtrack.notification.domain.NotificationType;
import com.steadtrack.notification.repository.NotificationMailDeliveryMapper;
import com.steadtrack.notification.repository.NotificationMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserPreferencePort;
import com.steadtrack.user.api.UserQueryPort;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 邮件通知服务单测（STEADTRACK-1）：覆盖偏好过滤、收件人解析、频率合并、异步降级与指数退避重试。
 */
class NotificationMailServiceTest {

    private NotificationMailProperties properties;
    private NotificationMailDeliveryMapper deliveryMapper;
    private UserQueryPort userQueryPort;
    private UserPreferencePort userPreferencePort;
    private NotificationMailTemplateRenderer templateRenderer;
    private MailTransport mailTransport;
    private ObjectMapper objectMapper;
    private Executor directExecutor;
    private NotificationMailService service;

    @BeforeEach
    void setUp() {
        properties = new NotificationMailProperties();
        properties.setEnabled(true);
        properties.setFrom("noreply@example.com");
        properties.setPublicBaseUrl("https://steadtrack.example.com");
        properties.setCoalesceWindowSeconds(30);
        properties.setMaxAttempts(3);
        properties.setRetryBackoffSeconds(30);

        deliveryMapper = mock(NotificationMailDeliveryMapper.class);
        userQueryPort = mock(UserQueryPort.class);
        userPreferencePort = mock(UserPreferencePort.class);
        mailTransport = mock(MailTransport.class);
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        templateRenderer = new NotificationMailTemplateRenderer(
                properties, ZoneId.of("Asia/Shanghai"));
        directExecutor = Runnable::run;

        service = new NotificationMailService(
                properties, deliveryMapper, userQueryPort, userPreferencePort,
                templateRenderer, mailTransport, objectMapper, directExecutor, "Asia/Shanghai");
    }

    @Test
    void disabledGlobalSwitchSkipsEverything() {
        properties.setEnabled(false);
        service.onNotificationCreated(sampleNotification(5L, NotificationType.ASSIGNED, 100L, "k1"));

        verify(userPreferencePort, never()).getExtra(anyLong());
        verify(deliveryMapper, never()).insertIgnore(any());
        verify(mailTransport, never()).send(any());
        assertThat(service.dispatchDueDeliveries()).isZero();
    }

    @Test
    void emailPreferenceMasterAndPerTypeSwitchesAreRespected() {
        // 默认无偏好配置 → 开启
        assertThat(service.isEmailPreferenceEnabled(5L, NotificationType.ASSIGNED)).isTrue();
        assertThat(service.isEmailPreferenceEnabled(5L, NotificationType.MENTIONED)).isTrue();

        // 关闭总开关 → 全部关闭
        ObjectNode masterOff = objectMapper.createObjectNode();
        masterOff.putObject("emailNotifications").put("enabled", false).put("ASSIGNED", true);
        when(userPreferencePort.getExtra(5L)).thenReturn(masterOff);
        assertThat(service.isEmailPreferenceEnabled(5L, NotificationType.ASSIGNED)).isFalse();
        assertThat(service.isEmailPreferenceEnabled(5L, NotificationType.MENTIONED)).isFalse();

        // 总开关开启，仅关闭 MENTIONED 邮件 → MENTIONED 关，ASSIGNED 开
        ObjectNode partialOff = objectMapper.createObjectNode();
        partialOff.putObject("emailNotifications")
                .put("enabled", true)
                .put("MENTIONED", false)
                .put("ASSIGNED", true);
        when(userPreferencePort.getExtra(5L)).thenReturn(partialOff);
        assertThat(service.isEmailPreferenceEnabled(5L, NotificationType.MENTIONED)).isFalse();
        assertThat(service.isEmailPreferenceEnabled(5L, NotificationType.ASSIGNED)).isTrue();
    }

    @Test
    void skipsWhenEmailPreferenceDisabledOrNoRecipient() {
        ObjectNode off = objectMapper.createObjectNode();
        off.putObject("emailNotifications").put("ASSIGNED", false);
        when(userPreferencePort.getExtra(5L)).thenReturn(off);

        service.onNotificationCreated(sampleNotification(5L, NotificationType.ASSIGNED, 100L, "k1"));
        verify(deliveryMapper, never()).insertIgnore(any());

        // 开启偏好但用户无邮箱且 defaultTo 为空
        when(userPreferencePort.getExtra(6L)).thenReturn(objectMapper.createObjectNode());
        when(userQueryPort.findById(6L)).thenReturn(userSnapshot(6L, null));
        service.onNotificationCreated(sampleNotification(6L, NotificationType.ASSIGNED, 100L, "k2"));
        verify(deliveryMapper, never()).insertIgnore(any());
    }

    @Test
    void fallsBackToDefaultToWhenUserHasNoEmail() {
        properties.setDefaultTo("owner@example.com");
        when(userQueryPort.findById(6L)).thenReturn(userSnapshot(6L, "  "));

        assertThat(service.resolveRecipientEmail(6L)).isEqualTo("owner@example.com");

        when(userQueryPort.findById(5L)).thenReturn(userSnapshot(5L, "bob@example.com"));
        assertThat(service.resolveRecipientEmail(5L)).isEqualTo("bob@example.com");
    }

    @Test
    void coalescesMultipleEventsForSameItemWithinWindow() {
        when(userQueryPort.findById(5L)).thenReturn(userSnapshot(5L, "bob@example.com"));
        // 第一次无合并目标 → 建单；第二次命中合并窗口 → 追加。
        when(deliveryMapper.appendToPendingCoalesce(eq(5L), eq("item:100"), anyString(), any()))
                .thenReturn(0, 1);
        when(deliveryMapper.insertIgnore(any())).thenReturn(1);

        service.onNotificationCreated(sampleNotification(5L, NotificationType.ASSIGNED, 100L, "k1"));
        service.onNotificationCreated(
                sampleNotification(5L, NotificationType.STATE_CHANGED, 100L, "k2"));

        ArgumentCaptor<NotificationMailDelivery> captor =
                ArgumentCaptor.forClass(NotificationMailDelivery.class);
        verify(deliveryMapper, times(1)).insertIgnore(captor.capture());
        assertThat(captor.getValue().getCoalesceKey()).isEqualTo("item:100");
        assertThat(captor.getValue().getRecipientEmail()).isEqualTo("bob@example.com");
        assertThat(captor.getValue().getNextAttemptAt()).isAfter(captor.getValue().getCreatedAt());
        verify(deliveryMapper, times(2))
                .appendToPendingCoalesce(eq(5L), eq("item:100"), anyString(), any());
    }

    @Test
    void dispatchesImmediatelyWhenCoalesceWindowIsZero() throws Exception {
        properties.setCoalesceWindowSeconds(0);
        when(userQueryPort.findById(5L)).thenReturn(userSnapshot(5L, "bob@example.com"));
        doAnswer(inv -> {
            NotificationMailDelivery d = inv.getArgument(0);
            d.setId(88L);
            return 1;
        }).when(deliveryMapper).insertIgnore(any());
        when(deliveryMapper.claimForSending(eq(88L), any())).thenReturn(1);

        NotificationMailDelivery stored = storedDelivery(88L, 1, 3,
                List.of(new MailEventSnapshot("MENTIONED", "STEADTRACK-1", "张三",
                        "提到了你 · STEADTRACK-1", "@bob 帮忙看下",
                        "/projects/STEADTRACK/items/STEADTRACK-1#comment-1", OffsetDateTime.now())));
        when(deliveryMapper.selectById(88L)).thenReturn(stored);

        service.onNotificationCreated(
                sampleNotification(5L, NotificationType.MENTIONED, 100L, "mention:1:5"));

        ArgumentCaptor<RenderedMail> mailCaptor = ArgumentCaptor.forClass(RenderedMail.class);
        verify(mailTransport, times(1)).send(mailCaptor.capture());
        assertThat(mailCaptor.getValue().to()).isEqualTo("bob@example.com");
        assertThat(mailCaptor.getValue().subject()).contains("@提醒");
        assertThat(mailCaptor.getValue().htmlBody())
                .contains("https://steadtrack.example.com/projects/STEADTRACK/items/STEADTRACK-1#comment-1");
        verify(deliveryMapper, times(1)).markSent(eq(88L), any());
    }

    @Test
    void retriesWithExponentialBackoffAndMarksFailedAtMaxAttempts() throws Exception {
        doThrow(new IllegalStateException("SMTP connection timed out"))
                .when(mailTransport).send(any());
        when(deliveryMapper.claimForSending(eq(9L), any())).thenReturn(1);

        // 第 1 次失败 → 30 秒后重试
        NotificationMailDelivery attempt1 = storedDelivery(9L, 1, 3, sampleEvents());
        when(deliveryMapper.selectById(9L)).thenReturn(attempt1);
        service.deliverById(9L);

        ArgumentCaptor<OffsetDateTime> next1 = ArgumentCaptor.forClass(OffsetDateTime.class);
        ArgumentCaptor<OffsetDateTime> now1 = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(deliveryMapper, times(1))
                .markRetryPending(eq(9L), next1.capture(), anyString(), now1.capture());
        assertThat(next1.getValue()).isEqualTo(now1.getValue().plusSeconds(30));

        // 第 2 次失败 → 60 秒后重试
        assertThat(service.computeBackoffSeconds(2)).isEqualTo(60L);

        // 第 3 次达到上限 → 标记 FAILED，不抛出异常
        NotificationMailDelivery attempt3 = storedDelivery(9L, 3, 3, sampleEvents());
        when(deliveryMapper.selectById(9L)).thenReturn(attempt3);
        service.deliverById(9L);
        verify(deliveryMapper, times(1))
                .markFailed(eq(9L), anyString(), any());
    }

    @Test
    void dispatchDueDeliveriesRecoversStuckAndSubmitsPending() throws Exception {
        when(deliveryMapper.recoverStuckSendingToPending(any(), any())).thenReturn(1);
        when(deliveryMapper.recoverStuckSendingToFailed(any(), any())).thenReturn(0);
        when(deliveryMapper.findDuePendingIds(any(), anyInt())).thenReturn(List.of(10L, 11L));
        when(deliveryMapper.claimForSending(eq(10L), any())).thenReturn(1);
        when(deliveryMapper.claimForSending(eq(11L), any())).thenReturn(0);
        when(deliveryMapper.selectById(10L)).thenReturn(storedDelivery(10L, 1, 3, sampleEvents()));

        int submitted = service.dispatchDueDeliveries();

        assertThat(submitted).isEqualTo(2);
        verify(mailTransport, times(1)).send(any());
        verify(deliveryMapper, times(1)).markSent(eq(10L), any());
    }

    @Test
    void swallowsRejectedExecutionAndEnqueueExceptions() {
        Executor rejecting = cmd -> {
            throw new RejectedExecutionException("shutdown");
        };
        NotificationMailService isolated = new NotificationMailService(
                properties, deliveryMapper, userQueryPort, userPreferencePort,
                templateRenderer, mailTransport, objectMapper, rejecting, "Asia/Shanghai");

        // 不抛出异常
        isolated.onNotificationCreated(sampleNotification(5L, NotificationType.ASSIGNED, 100L, "k1"));

        when(deliveryMapper.findDuePendingIds(any(), anyInt())).thenReturn(List.of(1L));
        assertThat(isolated.dispatchDueDeliveries()).isZero();

        // 清理方法正常代理到 Mapper
        when(deliveryMapper.deleteTerminalBefore(any())).thenReturn(4);
        assertThat(service.purgeExpiredDeliveries()).isEqualTo(4);
    }

    @Test
    void dispatchJobSwallowsUnexpectedErrors() {
        NotificationMailService mockSvc = mock(NotificationMailService.class);
        when(mockSvc.dispatchDueDeliveries()).thenThrow(new RuntimeException("db down"));
        NotificationMailDispatchJob job = new NotificationMailDispatchJob(mockSvc);

        job.pollDueMailDeliveries();
        verify(mockSvc, times(1)).dispatchDueDeliveries();
    }

    @Test
    @SuppressWarnings("unchecked")
    void configAndCleanupJobWireMailComponents() {
        NotificationConfig config = new NotificationConfig();
        assertThat(config.mentionParser()).isNotNull();
        assertThat(config.notificationMailTemplateRenderer(properties, "Asia/Shanghai"))
                .isNotNull();
        try (ExecutorService executor = config.notificationMailExecutor()) {
            assertThat(executor).isNotNull();
        }

        NotificationMapper notifMapper = mock(NotificationMapper.class);
        when(notifMapper.deleteReadBefore(any())).thenReturn(2);
        when(notifMapper.deleteUnreadBefore(any())).thenReturn(1);
        NotificationMailService mockMailSvc = mock(NotificationMailService.class);
        when(mockMailSvc.purgeExpiredDeliveries()).thenReturn(3);
        ObjectProvider<NotificationMailService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mockMailSvc);

        NotificationCleanupJob cleanupJob =
                new NotificationCleanupJob(notifMapper, provider, "Asia/Shanghai", 90, 180);
        cleanupJob.purgeExpiredNotifications();

        verify(notifMapper).deleteReadBefore(any());
        verify(notifMapper).deleteUnreadBefore(any());
        verify(mockMailSvc).purgeExpiredDeliveries();
    }

    private NotificationMailDelivery storedDelivery(long id, int attemptCount, int maxAttempts,
            List<MailEventSnapshot> events) throws Exception {
        NotificationMailDelivery d = new NotificationMailDelivery();
        d.setId(id);
        d.setUserId(5L);
        d.setRecipientEmail("bob@example.com");
        d.setItemKey("STEADTRACK-1");
        d.setSubject("[SteadTrack] 通知");
        d.setPayloadEvents(objectMapper.writeValueAsString(events));
        d.setMergedCount(events.size());
        d.setStatus(MailDeliveryStatus.SENDING.name());
        d.setAttemptCount(attemptCount);
        d.setMaxAttempts(maxAttempts);
        return d;
    }

    private static List<MailEventSnapshot> sampleEvents() {
        return List.of(new MailEventSnapshot(
                "ASSIGNED", "STEADTRACK-1", "张三", "指派给你 · STEADTRACK-1",
                "补齐邮件通知", "/projects/STEADTRACK/items/STEADTRACK-1", OffsetDateTime.now()));
    }

    private static Notification sampleNotification(long userId, NotificationType type,
            Long itemId, String dedupeKey) {
        Notification n = new Notification();
        n.setUserId(userId);
        n.setType(type.name());
        n.setProjectId(10L);
        n.setItemId(itemId);
        n.setItemKey("STEADTRACK-1");
        n.setActorId(1L);
        n.setActorName("张三");
        n.setTitle("指派给你 · STEADTRACK-1");
        n.setBody("任务描述");
        n.setLink("/projects/STEADTRACK/items/STEADTRACK-1");
        n.setDedupeKey(dedupeKey);
        n.setCreatedAt(OffsetDateTime.now());
        return n;
    }

    private static UserAuthSnapshot userSnapshot(long id, String email) {
        return new UserAuthSnapshot(id, "bob", "hash", "Bob", email, null, true, false, 0);
    }
}
