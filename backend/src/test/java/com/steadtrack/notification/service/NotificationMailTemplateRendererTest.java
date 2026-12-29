package com.steadtrack.notification.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.notification.config.NotificationMailProperties;
import com.steadtrack.notification.domain.MailEventSnapshot;
import com.steadtrack.notification.domain.NotificationType;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * 邮件通知模板渲染单测（STEADTRACK-1）：覆盖全类型模板、链接拼装、HTML 转义与多事件合并。
 */
class NotificationMailTemplateRendererTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final OffsetDateTime FIXED_TIME =
            OffsetDateTime.of(2026, 12, 22, 10, 30, 0, 0, ZoneOffset.ofHours(8));

    @ParameterizedTest
    @EnumSource(NotificationType.class)
    void rendersAllNotificationTypesWithWorkItemLink(NotificationType type) {
        NotificationMailProperties props = new NotificationMailProperties();
        props.setPublicBaseUrl("https://steadtrack.example.com/");
        NotificationMailTemplateRenderer renderer =
                new NotificationMailTemplateRenderer(props, SHANGHAI);

        MailEventSnapshot event = new MailEventSnapshot(
                type.name(),
                "STEADTRACK-1",
                "张三",
                "测试标题 · STEADTRACK-1",
                "详情摘要内容",
                "/projects/STEADTRACK/items/STEADTRACK-1#comment-9",
                FIXED_TIME);

        RenderedMail mail = renderer.render("bob@example.com", null, List.of(event));

        assertThat(mail.to()).isEqualTo("bob@example.com");
        assertThat(mail.subject()).startsWith("[SteadTrack] ").contains("STEADTRACK-1");
        assertThat(mail.htmlBody())
                .contains("https://steadtrack.example.com/projects/STEADTRACK/items/STEADTRACK-1#comment-9")
                .contains("张三")
                .contains("详情摘要内容")
                .contains("2026-12-22 10:30:00");
        assertThat(mail.textBody())
                .contains("https://steadtrack.example.com/projects/STEADTRACK/items/STEADTRACK-1#comment-9")
                .contains("STEADTRACK-1")
                .contains("详情摘要内容");
    }

    @Test
    void escapesHtmlCharactersInTitleBodyAndActorName() {
        NotificationMailProperties props = new NotificationMailProperties();
        props.setPublicBaseUrl("https://steadtrack.example.com");
        NotificationMailTemplateRenderer renderer =
                new NotificationMailTemplateRenderer(props, SHANGHAI);

        MailEventSnapshot event = new MailEventSnapshot(
                NotificationType.MENTIONED.name(),
                "PAY-12",
                "<script>alert(1)</script>",
                "提到了你 · <b>PAY-12</b>",
                "检查 <img src=x onerror=alert(2)>",
                "/projects/PAY/items/PAY-12",
                FIXED_TIME);

        RenderedMail mail = renderer.render("bob@example.com", null, List.of(event));

        assertThat(mail.htmlBody())
                .doesNotContain("<script>")
                .doesNotContain("<img src=x")
                .contains("&lt;script&gt;alert(1)&lt;/script&gt;")
                .contains("&lt;img src=x onerror=alert(2)&gt;");
    }

    @Test
    void rendersMergedTemplateForMultipleEventsOnSameItem() {
        NotificationMailProperties props = new NotificationMailProperties();
        props.setPublicBaseUrl("https://steadtrack.example.com");
        NotificationMailTemplateRenderer renderer =
                new NotificationMailTemplateRenderer(props, SHANGHAI);

        MailEventSnapshot e1 = new MailEventSnapshot(
                NotificationType.ASSIGNED.name(), "PAY-12", "张三",
                "指派给你 · PAY-12", "修复结算超时",
                "/projects/PAY/items/PAY-12", FIXED_TIME);
        MailEventSnapshot e2 = new MailEventSnapshot(
                NotificationType.STATE_CHANGED.name(), "PAY-12", "李四",
                "状态改为「进行中」 · PAY-12", "修复结算超时",
                "/projects/PAY/items/PAY-12", FIXED_TIME.plusSeconds(10));
        MailEventSnapshot e3 = new MailEventSnapshot(
                NotificationType.MENTIONED.name(), "PAY-12", "王五",
                "提到了你 · PAY-12", "@bob 请优先处理",
                "/projects/PAY/items/PAY-12#comment-88", FIXED_TIME.plusSeconds(20));

        RenderedMail mail = renderer.render("bob@example.com", null, List.of(e1, e2, e3));

        assertThat(mail.subject()).isEqualTo("[SteadTrack] PAY-12 有 3 条新动态");
        assertThat(mail.htmlBody())
                .contains("PAY-12")
                .contains("指派给你")
                .contains("进行中")
                .contains("@bob 请优先处理")
                .contains("https://steadtrack.example.com/projects/PAY/items/PAY-12#comment-88");
        assertThat(mail.textBody())
                .contains("PAY-12 有 3 条新动态")
                .contains("1. [指派提醒]")
                .contains("2. [状态变更]")
                .contains("3. [@提醒]")
                .contains("https://steadtrack.example.com/projects/PAY/items/PAY-12#comment-88");
    }

    @Test
    void handlesRelativeAndAbsoluteLinksAndEmptyFallback() {
        NotificationMailProperties props = new NotificationMailProperties();
        props.setPublicBaseUrl("");
        NotificationMailTemplateRenderer renderer =
                new NotificationMailTemplateRenderer(props, SHANGHAI);

        assertThat(renderer.resolveFullLink("/projects/PAY/items/PAY-1"))
                .isEqualTo("/projects/PAY/items/PAY-1");
        assertThat(renderer.resolveFullLink("https://external.example.com/a"))
                .isEqualTo("https://external.example.com/a");
        assertThat(renderer.resolveFullLink("  ")).isEmpty();

        RenderedMail fallback = renderer.render("bob@example.com", "自定义主题", List.of());
        assertThat(fallback.subject()).isEqualTo("自定义主题");
        assertThat(fallback.textBody()).contains("新的 SteadTrack 通知");
    }
}
