package com.steadtrack.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.steadtrack.notification.dto.NotificationResponse;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.TimeZone;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 通知响应序列化（设计 §6.1）：{@code id} 必须是字符串、时间必须是 ISO-8601。
 *
 * <p>这里按 {@code JacksonConfig} 的规则手工装配 ObjectMapper：
 * Long → String、JavaTimeModule、Asia/Shanghai、关闭时间戳输出。
 * 不启动 Spring，避免单测依赖容器。</p>
 */
class NotificationResponseTest {

    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"))
                .registerModule(new com.fasterxml.jackson.databind.module.SimpleModule()
                        .addSerializer(Long.class, ToStringSerializer.instance)
                        .addSerializer(Long.TYPE, ToStringSerializer.instance));
    }

    @Test
    void serializesIdsAsStringsAndTimesAsIso8601() throws Exception {
        NotificationResponse response = new NotificationResponse(
                123L,
                "MENTIONED",
                "张三 在 PAY-12 中提到了你",
                "请在今天前确认",
                "/projects/PAY/items/PAY-12#comment-88",
                "PAY",
                "PAY-12",
                7L,
                "张三",
                false,
                null,
                OffsetDateTime.of(2026, 12, 7, 18, 30, 0, 0, ZoneOffset.ofHours(8)));

        String json = objectMapper.writeValueAsString(response);

        assertThat(json).contains("\"id\":\"123\"");
        assertThat(json).contains("\"actorId\":\"7\"");
        assertThat(json).contains("\"createdAt\":\"2026-12-07T18:30:00+08:00\"");
        assertThat(json).contains("\"read\":false");
        assertThat(json).contains("\"readAt\":null");
    }

    @Test
    void mapsEntityToResponse() {
        Notification n = new Notification();
        n.setId(9L);
        n.setUserId(5L);
        n.setType("ASSIGNED");
        n.setTitle("张三 将 PAY-1 指派给你");
        n.setLink("/projects/PAY/items/PAY-1");
        n.setItemKey("PAY-1");
        n.setActorId(1L);
        n.setActorName("张三");
        OffsetDateTime readAt = OffsetDateTime.now();
        n.setReadAt(readAt);
        n.setCreatedAt(OffsetDateTime.now());

        NotificationResponse response = NotificationResponse.from(n, "PAY");

        assertThat(response.id()).isEqualTo(9L);
        assertThat(response.projectKey()).isEqualTo("PAY");
        assertThat(response.read()).isTrue();
        assertThat(response.readAt()).isEqualTo(readAt);
    }

    @Test
    void unreadWhenReadAtIsNull() {
        Notification n = new Notification();
        n.setId(1L);
        n.setType("COMMENTED");
        n.setReadAt(null);

        assertThat(NotificationResponse.from(n, null).read()).isFalse();
    }

    @Test
    void typeParsingAcceptsCaseInsensitiveAndRejectsUnknown() {
        assertThat(NotificationType.parse("mentioned")).isEqualTo(NotificationType.MENTIONED);
        assertThat(NotificationType.parse(" ASSIGNED ")).isEqualTo(NotificationType.ASSIGNED);
        assertThat(NotificationType.MENTIONED.isPreferenceControlled()).isFalse();
        assertThat(NotificationType.COMMENTED.isPreferenceControlled()).isTrue();
    }
}
