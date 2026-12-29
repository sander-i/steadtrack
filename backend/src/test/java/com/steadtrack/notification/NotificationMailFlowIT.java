package com.steadtrack.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.notification.config.NotificationMailProperties;
import com.steadtrack.notification.service.MailTransport;
import com.steadtrack.notification.service.NotificationMailService;
import com.steadtrack.notification.service.RenderedMail;
import com.steadtrack.support.ApiTestSupport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 邮件通知端到端集成测试（STEADTRACK-1）：覆盖指派/@提醒发信、偏好过滤、失败退避重试与频率合并。
 */
@TestPropertySource(properties = {
        "steadtrack.notification.mail.enabled=true",
        "steadtrack.notification.mail.from=noreply@example.com",
        "steadtrack.notification.mail.public-base-url=https://steadtrack.example.com",
        "steadtrack.notification.mail.coalesce-window-seconds=0",
        "steadtrack.notification.mail.max-attempts=3",
        "steadtrack.notification.mail.retry-backoff-seconds=1",
        "steadtrack.notification.mail.poll-interval-ms=600000"
})
class NotificationMailFlowIT extends ApiTestSupport {

    private static final String PASSWORD = "Secret@12345";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @MockitoBean
    private MailTransport mailTransport;

    @Autowired
    private NotificationMailService notificationMailService;

    @Autowired
    private NotificationMailProperties mailProperties;

    private String cachedAdminToken;
    private final List<RenderedMail> sentMails = new CopyOnWriteArrayList<>();

    @BeforeEach
    void resetMailTransport() {
        sentMails.clear();
        reset(mailTransport);
        mailProperties.setEnabled(true);
        mailProperties.setCoalesceWindowSeconds(0);
        doAnswer(inv -> {
            sentMails.add(inv.getArgument(0));
            return null;
        }).when(mailTransport).send(any(RenderedMail.class));
    }

    @Test
    void assignAndMentionDeliverEmailsWithWorkItemLink() throws Exception {
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, "邮件联调任务").path("itemKey").asText();

        // 1. 指派工作项给 bob
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));
        awaitCondition(() -> sentMails.size() >= 1, Duration.ofSeconds(5));

        RenderedMail assignMail = sentMails.get(0);
        assertThat(assignMail.to()).isEqualTo(f.bobEmail);
        assertThat(assignMail.subject()).contains("指派提醒").contains(itemKey);
        assertThat(assignMail.htmlBody())
                .contains("https://steadtrack.example.com/projects/" + f.key + "/items/" + itemKey);

        // 2. 评论 @bob
        ResponseEntity<String> commented = postComment(f.ownerToken, itemKey,
                "@" + f.bobName + " 请确认邮件内容");
        assertThat(commented.getStatusCode()).isEqualTo(HttpStatus.OK);
        awaitCondition(() -> sentMails.size() >= 2, Duration.ofSeconds(5));

        RenderedMail mentionMail = sentMails.get(1);
        assertThat(mentionMail.to()).isEqualTo(f.bobEmail);
        assertThat(mentionMail.subject()).contains("@提醒").contains(itemKey);
        assertThat(mentionMail.htmlBody()).contains("#comment-");

        // 投递表记录状态均为 SENT
        List<String> statuses = jdbcTemplate.queryForList(
                "SELECT status FROM notification_mail_delivery WHERE user_id = ? ORDER BY id",
                String.class, f.bobId);
        assertThat(statuses).containsExactly("SENT", "SENT");
    }

    @Test
    void disablingEmailPreferenceSuppressesEmailWithoutAffectingInAppNotification()
            throws Exception {
        Fixture f = fixture();
        ResponseEntity<String> put = exchange("/api/v1/me/preferences", HttpMethod.PUT,
                jsonEntity(Map.of("extra", Map.of(
                        "emailNotifications", Map.of("enabled", false))), f.bobToken));
        assertThat(put.getStatusCode()).as(put.getBody()).isEqualTo(HttpStatus.OK);

        String itemKey = createItem(f.ownerToken, f.key, "关闭邮件偏好测试").path("itemKey").asText();
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));

        // 站内通知正常生成
        assertThat(allNotifications(f.bobToken)).hasSize(1);
        // 异步等待一小段时间确认无投递记录与发信调用
        Thread.sleep(300);
        assertThat(sentMails).isEmpty();
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_mail_delivery WHERE user_id = ?",
                Integer.class, f.bobId);
        assertThat(count).isZero();
    }

    @Test
    void smtpFailureDoesNotBreakBusinessApiAndRetriesAsynchronously() throws Exception {
        Fixture f = fixture();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("SMTP unreachable");
            }
            sentMails.add(inv.getArgument(0));
            return null;
        }).when(mailTransport).send(any(RenderedMail.class));

        String itemKey = createItem(f.ownerToken, f.key, "SMTP 降级测试").path("itemKey").asText();
        // 业务接口照常成功返回 200
        ResponseEntity<String> patched = patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));
        assertThat(patched.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 等待首次投递失败并写回 PENDING（attempt_count = 1, last_error 非空）
        awaitCondition(() -> {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT status, attempt_count, last_error FROM notification_mail_delivery "
                            + "WHERE user_id = ?", f.bobId);
            return rows.size() == 1
                    && "PENDING".equals(rows.get(0).get("status"))
                    && Integer.valueOf(1).equals(rows.get(0).get("attempt_count"));
        }, Duration.ofSeconds(5));

        // 将下次重试时间拨到当前之前，模拟退避窗口到期，再触发派发重试
        jdbcTemplate.update(
                "UPDATE notification_mail_delivery SET next_attempt_at = now() - interval '1 second' "
                        + "WHERE user_id = ?", f.bobId);
        notificationMailService.dispatchDueDeliveries();

        awaitCondition(() -> sentMails.size() == 1, Duration.ofSeconds(5));
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempt_count, last_error FROM notification_mail_delivery "
                        + "WHERE user_id = ?", f.bobId);
        assertThat(row.get("status")).isEqualTo("SENT");
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(row.get("last_error")).isNull();
    }

    @Test
    void sameWorkItemEventsWithinWindowCoalesceIntoSingleEmail() throws Exception {
        mailProperties.setCoalesceWindowSeconds(60);
        Fixture f = fixture();
        String itemKey = createItem(f.ownerToken, f.key, "频率合并测试").path("itemKey").asText();

        // 连续触发 2 个针对同一工作项给 bob 的事件：指派 + 评论 @bob
        patch(f.ownerToken, itemKey, Map.of("assigneeId", f.bobId));
        postComment(f.ownerToken, itemKey, "@" + f.bobName + " 补充说明");

        awaitCondition(() -> {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT merged_count, status FROM notification_mail_delivery WHERE user_id = ?",
                    f.bobId);
            return rows.size() == 1
                    && Integer.valueOf(2).equals(rows.get(0).get("merged_count"));
        }, Duration.ofSeconds(5));

        // 合并窗口内尚未发出
        assertThat(sentMails).isEmpty();

        // 模拟合并窗口到期并派发 → 只发 1 封合并邮件，包含全部 2 条动态
        jdbcTemplate.update(
                "UPDATE notification_mail_delivery SET next_attempt_at = now() - interval '1 second' "
                        + "WHERE user_id = ?", f.bobId);
        notificationMailService.dispatchDueDeliveries();

        awaitCondition(() -> sentMails.size() == 1, Duration.ofSeconds(5));
        RenderedMail merged = sentMails.get(0);
        assertThat(merged.subject()).isEqualTo("[SteadTrack] " + itemKey + " 有 2 条新动态");
        assertThat(merged.htmlBody()).contains("指派").contains("补充说明");
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static void awaitCondition(BooleanSupplierWithException condition, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(40);
        }
        assertThat(condition.getAsBoolean()).as("等待异步条件超时").isTrue();
    }

    @FunctionalInterface
    private interface BooleanSupplierWithException {
        boolean getAsBoolean() throws Exception;
    }

    private Fixture fixture() {
        String token = adminToken();
        String key = nextKey();
        String ownerName = uniqueUsername();
        long ownerId = createUser(ownerName, ownerName + "@example.com");
        createProject(key, ownerId, token);
        String ownerToken = loginAccessToken(ownerName, PASSWORD);

        String bobName = uniqueUsername();
        String bobEmail = bobName + "@example.com";
        long bobId = createUser(bobName, bobEmail);
        invite(token, key, bobId, "MEMBER");
        String bobToken = loginAccessToken(bobName, PASSWORD);

        return new Fixture(key, ownerToken, bobId, bobName, bobEmail, bobToken);
    }

    private record Fixture(String key, String ownerToken, long bobId, String bobName,
            String bobEmail, String bobToken) {
    }

    private String adminToken() {
        if (cachedAdminToken == null) {
            cachedAdminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        }
        return cachedAdminToken;
    }

    private static String nextKey() {
        int n = SEQ.incrementAndGet();
        return "M" + (char) ('A' + n / 676 % 26) + (char) ('A' + n / 26 % 26)
                + (char) ('A' + n % 26);
    }

    private static String uniqueUsername() {
        return "m" + nextKey().toLowerCase(Locale.ROOT);
    }

    private long createUser(String username, String email) {
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "email", email,
                        "password", PASSWORD,
                        "systemAdmin", false), adminToken()));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }

    private void createProject(String key, long ownerId, String token) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("key", key);
        payload.put("name", "邮件项目 " + key);
        payload.put("ownerId", ownerId);
        ResponseEntity<String> response = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(payload, token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void invite(String token, String key, long userId, String role) {
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/members",
                HttpMethod.POST, jsonEntity(Map.of("userId", userId, "role", role), token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    }

    private JsonNode createItem(String token, String key, String title) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "TASK");
        payload.put("priority", "P2");
        payload.put("title", title);
        ResponseEntity<String> response = exchange("/api/v1/projects/" + key + "/work-items",
                HttpMethod.POST, itemEntity(payload, token, null));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return body(response).path("data");
    }

    private ResponseEntity<String> patch(String token, String itemKey, Object payload) {
        ResponseEntity<String> current = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.GET, emptyEntity(token));
        String version = body(current).path("data").path("version").asText();
        ResponseEntity<String> response = exchange("/api/v1/work-items/" + itemKey,
                HttpMethod.PATCH, itemEntity(payload, token, "\"" + version + "\""));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return response;
    }

    private ResponseEntity<String> postComment(String token, String itemKey, String commentBody) {
        return exchange("/api/v1/work-items/" + itemKey + "/comments", HttpMethod.POST,
                itemEntity(Map.of("body", commentBody), token, null));
    }

    private List<JsonNode> allNotifications(String token) {
        ResponseEntity<String> response = exchange("/api/v1/notifications?size=100",
                HttpMethod.GET, emptyEntity(token));
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        List<JsonNode> result = new ArrayList<>();
        body(response).path("data").path("list").forEach(result::add);
        return result;
    }

    private HttpEntity<String> itemEntity(Object payload, String token, String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
