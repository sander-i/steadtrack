// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

/**
 * 渲染完成、可直接投递的邮件载荷。
 *
 * @param to       收件人邮箱
 * @param subject  邮件主题
 * @param htmlBody HTML 格式正文（所有动态内容均已转义）
 * @param textBody 纯文本降级正文
 */
public record RenderedMail(String to, String subject, String htmlBody, String textBody) {
}
