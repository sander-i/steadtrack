// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.notification.config.NotificationMailProperties;
import com.steadtrack.notification.domain.MailDeliveryStatus;
import com.steadtrack.notification.domain.MailEventSnapshot;
import com.steadtrack.notification.domain.Notification;
import com.steadtrack.notification.domain.NotificationMailDelivery;
import com.steadtrack.notification.domain.NotificationType;
import com.steadtrack.notification.repository.NotificationMailDeliveryMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserPreferencePort;
import com.steadtrack.user.api.UserQueryPort;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 邮件通知异步投递与重试编排服务（STEADTRACK-1）。
 *
 * <p>核心职责：</p>
 * <ol>
 *   <li>接收 {@link NotificationService} 在 {@code insertIgnore == 1} 后触发的新通知事件；</li>
 *   <li>全部网络 I/O 与入队在独立虚拟线程执行器上异步运行，绝不阻塞业务请求或站内通知监听；</li>
 *   <li>按用户邮件偏好（{@code user_preference.extra.emailNotifications}）独立过滤；</li>
 *   <li>同一工作项短时间多次事件通过 {@code coalesce_key} 合并为一封邮件发送；</li>
 *   <li>发送失败时吞掉异常、记录 warn 日志并按指数退避自动重试，完整记录投递状态。</li>
 * </ol>
 */
@Service
public class NotificationMailService {

    private static final Logger log = LoggerFactory.getLogger(NotificationMailService.class);
    private static final int ERROR_MAX = 512;
    private static final int DEDUPE_MAX = 128;
    private static final int COALESCE_MAX = 128;
    private static final TypeReference<List<MailEventSnapshot>> SNAPSHOT_LIST_TYPE =
            new TypeReference<>() {};

    private final NotificationMailProperties properties;
    private final NotificationMailDeliveryMapper deliveryMapper;
    private final UserQueryPort userQueryPort;
    private final UserPreferencePort userPreferencePort;
    private final NotificationMailTemplateRenderer templateRenderer;
    private final MailTransport mailTransport;
    private final ObjectMapper objectMapper;
    private final Executor mailExecutor;
    private final ZoneId zoneId;
    private final Semaphore concurrencyLimiter;

    public NotificationMailService(NotificationMailProperties properties,
            NotificationMailDeliveryMapper deliveryMapper,
            UserQueryPort userQueryPort,
            UserPreferencePort userPreferencePort,
            NotificationMailTemplateRenderer templateRenderer,
            MailTransport mailTransport,
            ObjectMapper objectMapper,
            @Qualifier("notificationMailExecutor") Executor mailExecutor,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.properties = properties;
        this.deliveryMapper = deliveryMapper;
        this.userQueryPort = userQueryPort;
        this.userPreferencePort = userPreferencePort;
        this.templateRenderer = templateRenderer;
        this.mailTransport = mailTransport;
        this.objectMapper = objectMapper;
        this.mailExecutor = mailExecutor;
        this.zoneId = ZoneId.of(timezone);
        this.concurrencyLimiter = new Semaphore(properties.effectiveMaxConcurrency());
    }

    /**
     * 站内通知成功新写入（{@code insertIgnore == 1}）后的异步入口。
     *
     * <p>总开关关闭时零开销直接返回；开启后交由独立虚拟线程执行，异常完全隔离。</p>
     */
    public void onNotificationCreated(Notification notification) {
        if (!properties.isEnabled() || notification == null || notification.getUserId() == null) {
            return;
        }
        try {
            mailExecutor.execute(() -> processNewNotificationSafely(notification));
        } catch (RejectedExecutionException ex) {
            log.warn("提交邮件通知异步任务被拒绝 userId={} type={} dedupeKey={}",
                    notification.getUserId(), notification.getType(), notification.getDedupeKey(), ex);
        }
    }

    /**
     * 判断用户是否开启了指定类型的邮件通知偏好。
     *
     * <p>读取 {@code user_preference.extra.emailNotifications}：</p>
     * <ul>
     *   <li>{@code enabled == false} 时关闭全部邮件通知；</li>
     *   <li>{@code <TYPE> == false} 时关闭该类型邮件通知（含 {@code MENTIONED}，
     *       站内 @提醒仍强制保留，邮件渠道允许用户自主关闭）；</li>
     *   <li>缺省或未配置字段默认视为开启。</li>
     * </ul>
     */
    public boolean isEmailPreferenceEnabled(long userId, NotificationType type) {
        JsonNode extra = userPreferencePort.getExtra(userId);
        if (extra == null || extra.isMissingNode() || extra.isNull()) {
            return true;
        }
        JsonNode mailNode = extra.path("emailNotifications");
        if (mailNode.isMissingNode() || mailNode.isNull() || !mailNode.isObject()) {
            return true;
        }
        JsonNode enabledNode = mailNode.path("enabled");
        if (enabledNode.isBoolean() && !enabledNode.asBoolean()) {
            return false;
        }
        if (type == null) {
            return true;
        }
        JsonNode typeNode = mailNode.path(type.name());
        if (typeNode.isBoolean() && !typeNode.asBoolean()) {
            return false;
        }
        return true;
    }

    /**
     * 解析收件人邮箱：优先取用户个人邮箱，为空时回退 {@code STEADTRACK_MAIL_DEFAULT_TO}。
     */
    public String resolveRecipientEmail(long userId) {
        UserAuthSnapshot user = userQueryPort.findById(userId);
        if (user != null && isValidEmail(user.email())) {
            return user.email().trim();
        }
        String defaultTo = properties.getDefaultTo();
        if (isValidEmail(defaultTo)) {
            return defaultTo.trim();
        }
        return null;
    }

    /**
     * 将新通知入队或合并到同工作项待发窗口；合并窗口为 0 时立即在当前异步线程执行投递。
     */
    void enqueueAndMaybeDispatch(Notification notification) {
        if (!properties.isEnabled() || notification == null || notification.getUserId() == null) {
            return;
        }
        long userId = notification.getUserId();
        NotificationType type = parseTypeOrNull(notification.getType());
        if (!isEmailPreferenceEnabled(userId, type)) {
            log.debug("skip mail notification by preference userId={} type={}", userId, type);
            return;
        }
        String recipientEmail = resolveRecipientEmail(userId);
        if (recipientEmail == null) {
            log.debug("skip mail notification: no recipient email userId={} type={}", userId, type);
            return;
        }

        OffsetDateTime now = OffsetDateTime.now(zoneId);
        MailEventSnapshot snapshot = new MailEventSnapshot(
                notification.getType(),
                notification.getItemKey(),
                notification.getActorName(),
                notification.getTitle(),
                notification.getBody(),
                notification.getLink(),
                notification.getCreatedAt() == null ? now : notification.getCreatedAt());

        String dedupeKey = resolveDedupeKey(notification, now);
        String coalesceKey = resolveCoalesceKey(notification, dedupeKey);
        String eventArrayJson = serializeSnapshots(List.of(snapshot));

        // 1. 若合并窗口内已有待发记录，先尝试直接合并（频率控制）。
        long windowSeconds = properties.effectiveCoalesceWindowSeconds();
        if (windowSeconds > 0 && notification.getItemId() != null) {
            int merged = deliveryMapper.appendToPendingCoalesce(
                    userId, coalesceKey, eventArrayJson, now);
            if (merged > 0) {
                log.debug("mail notification coalesced userId={} coalesceKey={} itemKey={}",
                        userId, coalesceKey, notification.getItemKey());
                return;
            }
        }

        // 2. 新建待投递记录。
        NotificationMailDelivery delivery = new NotificationMailDelivery();
        delivery.setUserId(userId);
        delivery.setRecipientEmail(recipientEmail);
        delivery.setNotificationType(notification.getType());
        delivery.setProjectId(notification.getProjectId());
        delivery.setItemId(notification.getItemId());
        delivery.setItemKey(notification.getItemKey());
        delivery.setDedupeKey(dedupeKey);
        delivery.setCoalesceKey(coalesceKey);
        delivery.setSubject(templateRenderer.buildSingleSubject(snapshot));
        delivery.setPayloadEvents(eventArrayJson);
        delivery.setMergedCount(1);
        delivery.setStatus(MailDeliveryStatus.PENDING.name());
        delivery.setAttemptCount(0);
        delivery.setMaxAttempts(properties.effectiveMaxAttempts());
        delivery.setNextAttemptAt(windowSeconds > 0 ? now.plusSeconds(windowSeconds) : now);
        delivery.setCreatedAt(now);
        delivery.setUpdatedAt(now);

        int inserted = deliveryMapper.insertIgnore(delivery);
        if (inserted == 0) {
            // 并发场景下可能恰巧命中了同 coalesceKey 的待发窗口，再尝试合并一次。
            if (windowSeconds > 0 && notification.getItemId() != null) {
                int merged = deliveryMapper.appendToPendingCoalesce(
                        userId, coalesceKey, eventArrayJson, now);
                if (merged > 0) {
                    log.debug("mail notification coalesced after race userId={} coalesceKey={}",
                            userId, coalesceKey);
                    return;
                }
            }
            log.debug("mail notification deduped userId={} dedupeKey={}", userId, dedupeKey);
            return;
        }

        // 3. 合并窗口为 0 时直接异步投递，无需等待下次轮询。
        if (windowSeconds == 0 && delivery.getId() != null) {
            deliverById(delivery.getId());
        }
    }

    /**
     * 扫描到期（含合并窗口到期与退避重试到期）的待发邮件，并提交虚拟线程并行投递。
     *
     * @return 本次提交投递的记录条数
     */
    public int dispatchDueDeliveries() {
        if (!properties.isEnabled()) {
            return 0;
        }
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        recoverStuckDeliveries(now);

        List<Long> dueIds = deliveryMapper.findDuePendingIds(now, properties.effectiveBatchSize());
        int submitted = 0;
        for (Long id : dueIds) {
            if (id == null) {
                continue;
            }
            try {
                mailExecutor.execute(() -> deliverById(id));
                submitted++;
            } catch (RejectedExecutionException ex) {
                log.warn("提交到期邮件投递任务被拒绝 deliveryId={}", id, ex);
                break;
            }
        }
        return submitted;
    }

    /**
     * 原子认领并投递单条邮件记录；任何异常都会被吞掉并记录状态与日志。
     */
    public void deliverById(long deliveryId) {
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        if (deliveryMapper.claimForSending(deliveryId, now) == 0) {
            return;
        }
        NotificationMailDelivery delivery = deliveryMapper.selectById(deliveryId);
        if (delivery == null) {
            return;
        }

        boolean acquired = false;
        try {
            concurrencyLimiter.acquire();
            acquired = true;

            List<MailEventSnapshot> events = deserializeSnapshots(delivery.getPayloadEvents());
            RenderedMail rendered = templateRenderer.render(
                    delivery.getRecipientEmail(), delivery.getSubject(), events);
            mailTransport.send(rendered);

            OffsetDateTime sentAt = OffsetDateTime.now(zoneId);
            deliveryMapper.markSent(deliveryId, sentAt);
            log.info("邮件通知发送成功 deliveryId={} userId={} itemKey={} mergedCount={} attempt={}",
                    deliveryId, delivery.getUserId(), delivery.getItemKey(),
                    delivery.getMergedCount(), delivery.getAttemptCount());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            handleDeliveryFailure(delivery, "发送线程被中断");
        } catch (Exception ex) {
            handleDeliveryFailure(delivery, summarizeError(ex));
        } finally {
            if (acquired) {
                concurrencyLimiter.release();
            }
        }
    }

    /**
     * 清理超过保留期的终态投递记录（由 {@link NotificationCleanupJob} 每日调用）。
     */
    public int purgeExpiredDeliveries() {
        OffsetDateTime cutoff = OffsetDateTime.now(zoneId).minusDays(properties.effectiveKeepDays());
        return deliveryMapper.deleteTerminalBefore(cutoff);
    }

    private void processNewNotificationSafely(Notification notification) {
        try {
            enqueueAndMaybeDispatch(notification);
        } catch (Exception ex) {
            log.warn("邮件通知异步入队失败 userId={} type={} dedupeKey={}",
                    notification.getUserId(), notification.getType(),
                    notification.getDedupeKey(), ex);
        }
    }

    private void handleDeliveryFailure(NotificationMailDelivery delivery, String errorSummary) {
        OffsetDateTime now = OffsetDateTime.now(zoneId);
        int attempts = delivery.getAttemptCount() == null ? 1 : delivery.getAttemptCount();
        int maxAttempts = delivery.getMaxAttempts() == null
                ? properties.effectiveMaxAttempts() : delivery.getMaxAttempts();

        if (attempts < maxAttempts) {
            long delaySeconds = computeBackoffSeconds(attempts);
            OffsetDateTime nextAttempt = now.plusSeconds(delaySeconds);
            deliveryMapper.markRetryPending(delivery.getId(), nextAttempt, errorSummary, now);
            log.warn("邮件通知发送失败，将于 {} 秒后重试 deliveryId={} userId={} attempt={}/{} reason={}",
                    delaySeconds, delivery.getId(), delivery.getUserId(),
                    attempts, maxAttempts, errorSummary);
        } else {
            deliveryMapper.markFailed(delivery.getId(), errorSummary, now);
            log.warn("邮件通知发送失败且已达最大重试次数 deliveryId={} userId={} attempt={}/{} reason={}",
                    delivery.getId(), delivery.getUserId(), attempts, maxAttempts, errorSummary);
        }
    }

    /**
     * 指数退避计算：第 1 次失败等待 {@code base} 秒，第 2 次等待 {@code 2*base} 秒，以此类推。
     */
    long computeBackoffSeconds(int attemptCount) {
        long base = properties.effectiveRetryBackoffSeconds();
        int shift = Math.min(Math.max(0, attemptCount - 1), 10);
        return base * (1L << shift);
    }

    private void recoverStuckDeliveries(OffsetDateTime now) {
        OffsetDateTime before = now.minusSeconds(properties.effectiveSendingTimeoutSeconds());
        int recoveredPending = deliveryMapper.recoverStuckSendingToPending(before, now);
        int recoveredFailed = deliveryMapper.recoverStuckSendingToFailed(before, now);
        if (recoveredPending > 0 || recoveredFailed > 0) {
            log.warn("回收超时邮件投递记录：重试 {} 条，失败 {} 条", recoveredPending, recoveredFailed);
        }
    }

    private String serializeSnapshots(List<MailEventSnapshot> snapshots) {
        try {
            return objectMapper.writeValueAsString(snapshots);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化邮件事件快照失败", ex);
        }
    }

    private List<MailEventSnapshot> deserializeSnapshots(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, SNAPSHOT_LIST_TYPE);
        } catch (JsonProcessingException ex) {
            log.warn("反序列化邮件事件快照失败，退回空事件列表: {}", ex.getMessage());
            return List.of();
        }
    }

    private static String resolveDedupeKey(Notification n, OffsetDateTime now) {
        String raw = n.getDedupeKey();
        if (raw == null || raw.isBlank()) {
            raw = "mail:" + n.getUserId() + ":" + n.getType() + ":" + now.toInstant().toEpochMilli();
        }
        return truncate(raw.trim(), DEDUPE_MAX);
    }

    private static String resolveCoalesceKey(Notification n, String dedupeKey) {
        String raw = n.getItemId() != null ? "item:" + n.getItemId() : "dedupe:" + dedupeKey;
        return truncate(raw, COALESCE_MAX);
    }

    private static NotificationType parseTypeOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return NotificationType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean isValidEmail(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String trimmed = raw.trim();
        int at = trimmed.indexOf('@');
        return at > 0 && at < trimmed.length() - 1 && !trimmed.contains(" ");
    }

    private static String summarizeError(Throwable ex) {
        if (ex == null) {
            return "未知错误";
        }
        String msg = ex.getMessage();
        String summary = (msg == null || msg.isBlank())
                ? ex.getClass().getSimpleName()
                : ex.getClass().getSimpleName() + ": " + msg;
        return truncate(summary.replace('\r', ' ').replace('\n', ' '), ERROR_MAX);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
