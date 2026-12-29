package com.steadtrack.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.notification.service.NotificationCleanupJob;
import com.steadtrack.support.ApiTestSupport;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 通知保留期清理任务集成测试（设计 §4.9）。
 *
 * <p>不等待调度、不 sleep：用 {@link org.springframework.jdbc.core.JdbcTemplate}
 * 把 {@code created_at} / {@code read_at} 回拨到保留期两侧，再直接调用
 * {@link NotificationCleanupJob#purgeExpiredNotifications()}。所有边界时间都按
 * Asia/Shanghai 生成，与任务内部的 {@code ZoneId} 及 JDBC 会话时区一致。</p>
 *
 * <p>两条清理 SQL 都<b>不带用户条件</b>（保留期是全局策略），因此用例额外插入
 * 第二个用户的数据，验证过期通知对每个用户都会被回收、未过期通知都会保留。</p>
 */
class NotificationCleanupIT extends ApiTestSupport {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired
    private NotificationCleanupJob cleanupJob;

    // ------------------------------------------------------------------
    // 未读：created_at 超过 180 天（僵尸未读）
    // ------------------------------------------------------------------

    @Test
    void purgesUnreadNotificationsOlderThan180DaysForAllUsers() {
        OffsetDateTime now = OffsetDateTime.now(ZONE);
        long adminId = adminId();
        long otherUserId = insertUser("cleanup-" + UUID.randomUUID());

        // 任务默认 unread-keep-days=180；181 天必删，179 天必留。
        long adminExpired = insertNotification(adminId, "管理员 181 天未读");
        long adminRecent = insertNotification(adminId, "管理员 179 天未读");
        long otherExpired = insertNotification(otherUserId, "他人 181 天未读");
        long otherRecent = insertNotification(otherUserId, "他人 179 天未读");

        backdateCreatedAt(adminExpired, now.minusDays(181));
        backdateCreatedAt(adminRecent, now.minusDays(179));
        backdateCreatedAt(otherExpired, now.minusDays(181));
        backdateCreatedAt(otherRecent, now.minusDays(179));

        cleanupJob.purgeExpiredNotifications();

        assertThat(notificationExists(adminExpired)).as("181 天未读应删除").isFalse();
        assertThat(notificationExists(adminRecent)).as("179 天未读应保留").isTrue();
        assertThat(notificationExists(otherExpired)).as("他人 181 天未读也应删除").isFalse();
        assertThat(notificationExists(otherRecent)).as("他人 179 天未读应保留").isTrue();
    }

    // ------------------------------------------------------------------
    // 已读：read_at 超过 90 天（created_at 不是判据）
    // ------------------------------------------------------------------

    @Test
    void purgesReadNotificationsOnlyWhenReadAtOlderThan90Days() {
        OffsetDateTime now = OffsetDateTime.now(ZONE);
        long adminId = adminId();

        // 任务默认 read-keep-days=90；read_at 是唯一判据。
        long expiredRead = insertNotification(adminId, "已读 91 天");
        long recentRead = insertNotification(adminId, "已读 89 天");
        long oldButRecentlyRead = insertNotification(adminId, "创建很久但最近才读");

        // 前两条 created_at 相同（100 天前），只有 read_at 跨过 90 天边界，
        // 确保删除/保留只能由 read_at 判定，而不是 created_at。
        backdateCreatedAt(expiredRead, now.minusDays(100));
        backdateCreatedAt(recentRead, now.minusDays(100));
        backdateCreatedAt(oldButRecentlyRead, now.minusDays(365));
        setReadAt(expiredRead, now.minusDays(91));
        setReadAt(recentRead, now.minusDays(89));
        setReadAt(oldButRecentlyRead, now.minusDays(10));

        cleanupJob.purgeExpiredNotifications();

        assertThat(notificationExists(expiredRead)).as("read_at 91 天应删除").isFalse();
        assertThat(notificationExists(recentRead)).as("read_at 89 天应保留").isTrue();
        // created_at 超过 180 天但已读、read_at 很新：不是僵尸未读，必须保留。
        assertThat(notificationExists(oldButRecentlyRead))
                .as("最近已读的旧通知不应按 created_at 删除").isTrue();
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private long adminId() {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM app_user WHERE username_lower = 'admin'", Long.class);
        assertThat(id).isNotNull();
        return id;
    }

    /** 清理任务只需要 user_id 外键，直接插一行测试用户，不启动完整注册链路。 */
    private long insertUser(String username) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO app_user (username, username_lower, password_hash, display_name)
                VALUES (?, ?, '$2a$10$cleanup.it.only.not.a.real.hash', ?)
                RETURNING id
                """, Long.class, username, username, username);
        assertThat(id).isNotNull();
        return id;
    }

    private long insertNotification(long userId, String title) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO notification (user_id, type, title, link)
                VALUES (?, 'ASSIGNED', ?, '/projects/DEMO/items/DEMO-1')
                RETURNING id
                """, Long.class, userId, title);
        assertThat(id).isNotNull();
        return id;
    }

    private void backdateCreatedAt(long id, OffsetDateTime createdAt) {
        jdbcTemplate.update("UPDATE notification SET created_at = ?::timestamptz WHERE id = ?",
                createdAt.toString(), id);
    }

    private void setReadAt(long id, OffsetDateTime readAt) {
        jdbcTemplate.update("UPDATE notification SET read_at = ?::timestamptz WHERE id = ?",
                readAt.toString(), id);
    }

    private boolean notificationExists(long id) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM notification WHERE id = ?)", Boolean.class, id);
        return Boolean.TRUE.equals(exists);
    }
}
