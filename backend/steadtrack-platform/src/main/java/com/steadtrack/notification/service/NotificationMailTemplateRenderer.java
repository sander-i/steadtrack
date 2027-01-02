// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import com.steadtrack.notification.config.NotificationMailProperties;
import com.steadtrack.notification.domain.MailEventSnapshot;
import com.steadtrack.notification.domain.NotificationType;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import org.springframework.web.util.HtmlUtils;

/**
 * 邮件通知模板渲染器（STEADTRACK-1）。
 *
 * <p>覆盖指派、状态变更、评论、@提醒、恢复、验收（及 AI 自动化兜底）全部通知类型，
 * 同时支持同一工作项短时间多条事件的合并摘要模板。输出 HTML 与纯文本双格式，
 * 所有用户输入字段均经 {@link HtmlUtils#htmlEscape(String)} 转义。</p>
 */
public class NotificationMailTemplateRenderer {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int SUBJECT_MAX = 256;

    private final NotificationMailProperties properties;
    private final ZoneId zoneId;

    public NotificationMailTemplateRenderer(NotificationMailProperties properties, ZoneId zoneId) {
        this.properties = properties;
        this.zoneId = zoneId;
    }

    /**
     * 计算单条通知事件的邮件主题。
     */
    public String buildSingleSubject(MailEventSnapshot event) {
        TypeMeta meta = resolveMeta(event.type());
        String title = safeText(event.title(), meta.label());
        return truncate("[SteadTrack] " + meta.subjectPrefix() + "：" + title, SUBJECT_MAX);
    }

    /**
     * 计算同一工作项合并事件的邮件主题。
     */
    public String buildMergedSubject(String itemKey, int count) {
        String key = safeText(itemKey, "工作项");
        return truncate("[SteadTrack] " + key + " 有 " + Math.max(2, count) + " 条新动态", SUBJECT_MAX);
    }

    /**
     * 渲染完整邮件（单条或合并）。
     */
    public RenderedMail render(String recipientEmail, String fallbackSubject,
            List<MailEventSnapshot> events) {
        if (events == null || events.isEmpty()) {
            String subject = safeText(fallbackSubject, "[SteadTrack] 通知提醒");
            return new RenderedMail(recipientEmail, subject,
                    wrapHtml("通知提醒", "#4f46e5", "<p>您有一条新的 SteadTrack 通知。</p>", null),
                    "您有一条新的 SteadTrack 通知。");
        }
        if (events.size() == 1) {
            return renderSingle(recipientEmail, events.get(0));
        }
        return renderMerged(recipientEmail, events);
    }

    /**
     * 拼装可访问的工作项链接；配置了 {@code publicBaseUrl} 时输出绝对地址。
     */
    public String resolveFullLink(String link) {
        if (link == null || link.isBlank()) {
            return "";
        }
        String trimmed = link.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return trimmed;
        }
        String base = properties.getPublicBaseUrl();
        if (base == null || base.isBlank()) {
            return trimmed;
        }
        String cleanBase = base.trim();
        while (cleanBase.endsWith("/")) {
            cleanBase = cleanBase.substring(0, cleanBase.length() - 1);
        }
        String cleanPath = trimmed.startsWith("/") ? trimmed : "/" + trimmed;
        return cleanBase + cleanPath;
    }

    private RenderedMail renderSingle(String to, MailEventSnapshot event) {
        TypeMeta meta = resolveMeta(event.type());
        String subject = buildSingleSubject(event);
        String actor = safeText(event.actorName(), "系统");
        String itemKey = event.itemKey();
        String title = safeText(event.title(), meta.label());
        String body = event.body() == null ? "" : event.body().trim();
        String fullLink = resolveFullLink(event.link());
        String timeText = formatTime(event.createdAt());

        StringBuilder html = new StringBuilder();
        html.append("<p style=\"margin:0 0 12px;color:#374151;font-size:14px;\">")
                .append("<strong>").append(esc(actor)).append("</strong> ")
                .append(esc(meta.summaryLead()));
        if (itemKey != null && !itemKey.isBlank()) {
            html.append(" <code style=\"background:#f3f4f6;padding:2px 6px;border-radius:4px;")
                    .append("font-size:13px;color:#111827;\">")
                    .append(esc(itemKey)).append("</code>");
        }
        html.append("</p>");

        html.append("<div style=\"background:#f9fafb;border:1px solid #e5e7eb;border-radius:8px;")
                .append("padding:14px 16px;margin:0 0 16px;\">")
                .append("<div style=\"font-size:15px;font-weight:600;color:#111827;margin-bottom:6px;\">")
                .append(esc(title)).append("</div>");
        if (!body.isEmpty()) {
            html.append("<div style=\"font-size:13.5px;color:#4b5563;line-height:1.6;")
                    .append("white-space:pre-wrap;\">").append(esc(body)).append("</div>");
        }
        html.append("<div style=\"margin-top:10px;font-size:12px;color:#6b7280;\">时间：")
                .append(esc(timeText)).append("</div></div>");

        StringBuilder text = new StringBuilder();
        text.append("[").append(meta.label()).append("] ").append(title).append('\n');
        text.append("操作人：").append(actor).append('\n');
        if (itemKey != null && !itemKey.isBlank()) {
            text.append("工作项：").append(itemKey).append('\n');
        }
        if (!body.isEmpty()) {
            text.append("内容：").append(body).append('\n');
        }
        text.append("时间：").append(timeText).append('\n');
        if (!fullLink.isEmpty()) {
            text.append("查看详情：").append(fullLink).append('\n');
        }
        text.append("\n可在 SteadTrack「个人资料 → 通知设置」中关闭邮件通知。");

        return new RenderedMail(to, subject,
                wrapHtml(meta.label(), meta.badgeColor(), html.toString(), fullLink),
                text.toString());
    }

    private RenderedMail renderMerged(String to, List<MailEventSnapshot> events) {
        MailEventSnapshot first = events.get(0);
        MailEventSnapshot last = events.get(events.size() - 1);
        String itemKey = safeText(first.itemKey(), "工作项");
        String subject = buildMergedSubject(itemKey, events.size());
        // 优先使用最后一条事件的链接（通常是最新的评论锚点或工作项主链接）。
        String fullLink = resolveFullLink(
                last.link() != null && !last.link().isBlank() ? last.link() : first.link());

        StringBuilder html = new StringBuilder();
        html.append("<p style=\"margin:0 0 12px;color:#374151;font-size:14px;\">")
                .append("工作项 <code style=\"background:#f3f4f6;padding:2px 6px;border-radius:4px;")
                .append("font-size:13px;color:#111827;\">").append(esc(itemKey))
                .append("</code> 在短时间内产生 <strong>").append(events.size())
                .append("</strong> 条通知动态，已为您合并展示：</p>");

        html.append("<ol style=\"margin:0 0 16px;padding-left:18px;color:#111827;\">");
        StringBuilder text = new StringBuilder();
        text.append("[动态合并] ").append(itemKey).append(" 有 ").append(events.size())
                .append(" 条新动态：\n");

        for (int i = 0; i < events.size(); i++) {
            MailEventSnapshot e = events.get(i);
            TypeMeta meta = resolveMeta(e.type());
            String actor = safeText(e.actorName(), "系统");
            String title = safeText(e.title(), meta.label());
            String body = e.body() == null ? "" : e.body().trim();
            String timeText = formatTime(e.createdAt());

            html.append("<li style=\"margin:0 0 10px;padding:10px 12px;background:#f9fafb;")
                    .append("border:1px solid #e5e7eb;border-radius:6px;list-style-position:inside;\">")
                    .append("<span style=\"display:inline-block;padding:1px 6px;border-radius:4px;")
                    .append("font-size:11px;color:#ffffff;background:").append(meta.badgeColor())
                    .append(";margin-right:6px;\">").append(esc(meta.label())).append("</span>")
                    .append("<strong style=\"font-size:13.5px;\">").append(esc(title))
                    .append("</strong>")
                    .append("<div style=\"font-size:12px;color:#6b7280;margin-top:4px;\">")
                    .append(esc(actor)).append(" · ").append(esc(timeText)).append("</div>");
            if (!body.isEmpty()) {
                html.append("<div style=\"font-size:13px;color:#4b5563;margin-top:6px;")
                        .append("white-space:pre-wrap;\">").append(esc(body)).append("</div>");
            }
            html.append("</li>");

            text.append(i + 1).append(". [").append(meta.label()).append("] ")
                    .append(title).append("（").append(actor).append("，").append(timeText)
                    .append("）");
            if (!body.isEmpty()) {
                text.append("\n   ").append(body);
            }
            text.append('\n');
        }
        html.append("</ol>");

        if (!fullLink.isEmpty()) {
            text.append("查看工作项：").append(fullLink).append('\n');
        }
        text.append("\n可在 SteadTrack「个人资料 → 通知设置」中关闭邮件通知。");

        return new RenderedMail(to, subject,
                wrapHtml("动态汇总", "#4f46e5", html.toString(), fullLink),
                text.toString());
    }

    private String wrapHtml(String badgeLabel, String badgeColor, String contentHtml,
            String fullLink) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\"></head>")
                .append("<body style=\"margin:0;padding:24px;background:#f3f4f6;")
                .append("font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,'PingFang SC',")
                .append("'Microsoft YaHei',sans-serif;\">")
                .append("<div style=\"max-width:600px;margin:0 auto;background:#ffffff;")
                .append("border:1px solid #e5e7eb;border-radius:10px;overflow:hidden;\">")
                .append("<div style=\"padding:16px 20px;border-bottom:1px solid #e5e7eb;")
                .append("display:flex;align-items:center;justify-content:space-between;\">")
                .append("<span style=\"font-size:15px;font-weight:700;color:#111827;\">SteadTrack</span>")
                .append("<span style=\"display:inline-block;padding:2px 8px;border-radius:999px;")
                .append("font-size:12px;font-weight:600;color:#ffffff;background:")
                .append(badgeColor).append(";\">").append(esc(badgeLabel)).append("</span>")
                .append("</div>")
                .append("<div style=\"padding:20px;\">")
                .append(contentHtml);

        if (fullLink != null && !fullLink.isBlank()) {
            boolean absolute = fullLink.startsWith("http://") || fullLink.startsWith("https://");
            if (absolute) {
                sb.append("<div style=\"margin-top:8px;\">")
                        .append("<a href=\"").append(esc(fullLink))
                        .append("\" style=\"display:inline-block;padding:9px 16px;background:#4f46e5;")
                        .append("color:#ffffff;text-decoration:none;border-radius:6px;font-size:13.5px;")
                        .append("font-weight:500;\">查看工作项详情</a>")
                        .append("</div>");
            }
            sb.append("<p style=\"margin:12px 0 0;font-size:12px;color:#6b7280;word-break:break-all;\">")
                    .append("工作项链接：").append(esc(fullLink)).append("</p>");
        }

        sb.append("</div>")
                .append("<div style=\"padding:12px 20px;background:#f9fafb;")
                .append("border-top:1px solid #e5e7eb;font-size:12px;color:#9ca3af;\">")
                .append("此邮件由 SteadTrack自动发送，请勿直接回复。可在「个人资料 → 通知设置」中管理邮件偏好。")
                .append("</div></div></body></html>");
        return sb.toString();
    }

    private TypeMeta resolveMeta(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return new TypeMeta("通知提醒", "通知", "触发了一条通知", "#4f46e5");
        }
        try {
            NotificationType type = NotificationType.valueOf(rawType.trim().toUpperCase(Locale.ROOT));
            return switch (type) {
                case ASSIGNED -> new TypeMeta("指派提醒", "指派提醒", "向您指派了工作项", "#2563eb");
                case STATE_CHANGED -> new TypeMeta("状态变更", "状态变更", "更新了工作项状态", "#0891b2");
                case COMMENTED -> new TypeMeta("新评论", "评论提醒", "发表了新的评论", "#059669");
                case MENTIONED -> new TypeMeta("@提醒", "@提醒", "在评论中提到了您", "#d97706");
                case RESTORED -> new TypeMeta("工作项恢复", "恢复提醒", "恢复了工作项", "#7c3aed");
                case VERIFICATION -> new TypeMeta("BUG 验收", "验收提醒", "提交了 BUG 验收结论", "#dc2626");
                case AI_AUTOMATION -> new TypeMeta("AI 自动化", "AI 通知", "触发了 AI 自动化通知", "#4f46e5");
            };
        } catch (IllegalArgumentException ex) {
            return new TypeMeta("通知提醒", "通知", "触发了一条通知", "#4f46e5");
        }
    }

    private String formatTime(OffsetDateTime time) {
        OffsetDateTime effective = time == null ? OffsetDateTime.now(zoneId) : time;
        return effective.atZoneSameInstant(zoneId).format(TIME_FMT);
    }

    private static String esc(String raw) {
        return raw == null ? "" : HtmlUtils.htmlEscape(raw);
    }

    private static String safeText(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : raw.trim();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private record TypeMeta(String label, String subjectPrefix, String summaryLead,
            String badgeColor) {
    }
}
