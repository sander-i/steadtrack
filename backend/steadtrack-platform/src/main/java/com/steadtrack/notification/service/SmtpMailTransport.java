// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import com.steadtrack.notification.config.NotificationMailProperties;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * 基于 Spring {@link JavaMailSender} 的标准 SMTP 邮件传输实现（STEADTRACK-1）。
 *
 * <p>不绑定云厂商专有 SDK：通过 {@code SPRING_MAIL_*} 与 {@code STEADTRACK_MAIL_*}
 * 环境变量即可适配腾讯云 SES（SSL 465 / STARTTLS 587）及任意标准 SMTP 服务。</p>
 */
@Component
public class SmtpMailTransport implements MailTransport {

    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final NotificationMailProperties properties;
    private final String smtpHost;
    private final String smtpUsername;

    public SmtpMailTransport(ObjectProvider<JavaMailSender> mailSenderProvider,
            NotificationMailProperties properties,
            @Value("${spring.mail.host:}") String smtpHost,
            @Value("${spring.mail.username:}") String smtpUsername) {
        this.mailSenderProvider = mailSenderProvider;
        this.properties = properties;
        this.smtpHost = smtpHost;
        this.smtpUsername = smtpUsername;
    }

    @Override
    public void send(RenderedMail mail) {
        if (smtpHost == null || smtpHost.isBlank()) {
            throw new IllegalStateException("SMTP 主机未配置（SPRING_MAIL_HOST 为空）");
        }
        JavaMailSender sender = mailSenderProvider.getIfAvailable();
        if (sender == null) {
            throw new IllegalStateException("JavaMailSender 未初始化，无法发送邮件");
        }
        String fromAddress = resolveFromAddress();
        if (fromAddress == null) {
            throw new IllegalStateException("发件人地址未配置（STEADTRACK_MAIL_FROM 为空）");
        }

        try {
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(
                    message, true, StandardCharsets.UTF_8.name());
            String fromName = properties.getFromName();
            if (fromName != null && !fromName.isBlank()) {
                helper.setFrom(fromAddress, fromName.trim());
            } else {
                helper.setFrom(fromAddress);
            }
            helper.setTo(mail.to());
            helper.setSubject(mail.subject());
            helper.setText(mail.textBody(), mail.htmlBody());
            sender.send(message);
        } catch (MessagingException | UnsupportedEncodingException ex) {
            throw new IllegalStateException("构造 MIME 邮件失败: " + ex.getMessage(), ex);
        } catch (MailException ex) {
            throw new IllegalStateException("SMTP 发送失败: " + ex.getMessage(), ex);
        }
    }

    private String resolveFromAddress() {
        String configured = properties.getFrom();
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        if (smtpUsername != null && smtpUsername.contains("@")) {
            return smtpUsername.trim();
        }
        return null;
    }
}
