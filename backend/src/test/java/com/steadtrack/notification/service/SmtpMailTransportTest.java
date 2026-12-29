package com.steadtrack.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.notification.config.NotificationMailProperties;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * 标准 SMTP 传输层单测（STEADTRACK-1）。
 */
class SmtpMailTransportTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<JavaMailSender> providerOf(JavaMailSender sender) {
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sender);
        return provider;
    }

    @Test
    void sendsMimeMessageWithFromNameAndRecipient() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);

        NotificationMailProperties props = new NotificationMailProperties();
        props.setFrom("noreply@example.com");
        props.setFromName("SteadTrack");

        SmtpMailTransport transport = new SmtpMailTransport(
                providerOf(sender), props, "smtp.qcloudmail.com", "smtp-user");
        transport.send(new RenderedMail(
                "bob@example.com", "[SteadTrack] 测试主题", "<p>正文</p>", "正文"));

        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender).send(captor.capture());
        MimeMessage sent = captor.getValue();
        assertThat(sent.getSubject()).isEqualTo("[SteadTrack] 测试主题");
        assertThat(sent.getAllRecipients()[0].toString()).contains("bob@example.com");
        assertThat(sent.getFrom()[0].toString()).contains("noreply@example.com");
    }

    @Test
    void fallsBackToSmtpUsernameWhenFromIsBlank() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);

        NotificationMailProperties props = new NotificationMailProperties();
        props.setFrom("");
        props.setFromName("");

        SmtpMailTransport transport = new SmtpMailTransport(
                providerOf(sender), props, "smtp.qcloudmail.com", "steadtrack@example.com");
        transport.send(new RenderedMail("bob@example.com", "主题", "<p>hi</p>", "hi"));

        verify(sender).send(any(MimeMessage.class));
        assertThat(mime.getFrom()[0].toString()).contains("steadtrack@example.com");
    }

    @Test
    void failsClearlyWhenHostSenderOrFromIsMissing() {
        NotificationMailProperties props = new NotificationMailProperties();
        RenderedMail mail = new RenderedMail("bob@example.com", "主题", "<p>hi</p>", "hi");

        SmtpMailTransport noHost = new SmtpMailTransport(providerOf(null), props, "", "");
        assertThatThrownBy(() -> noHost.send(mail))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPRING_MAIL_HOST");

        SmtpMailTransport noSender = new SmtpMailTransport(
                providerOf(null), props, "smtp.qcloudmail.com", "");
        assertThatThrownBy(() -> noSender.send(mail))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JavaMailSender");

        JavaMailSender sender = mock(JavaMailSender.class);
        SmtpMailTransport noFrom = new SmtpMailTransport(
                providerOf(sender), props, "smtp.qcloudmail.com", "plain-user");
        assertThatThrownBy(() -> noFrom.send(mail))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("STEADTRACK_MAIL_FROM");
    }

    @Test
    void wrapsMailExceptionIntoIllegalStateException() {
        JavaMailSender sender = mock(JavaMailSender.class);
        when(sender.createMimeMessage())
                .thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        doThrow(new MailSendException("SMTP timeout")).when(sender).send(any(MimeMessage.class));

        NotificationMailProperties props = new NotificationMailProperties();
        props.setFrom("noreply@example.com");
        SmtpMailTransport transport = new SmtpMailTransport(
                providerOf(sender), props, "smtp.qcloudmail.com", "user");

        assertThatThrownBy(() -> transport.send(
                new RenderedMail("bob@example.com", "主题", "<p>hi</p>", "hi")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SMTP 发送失败");
    }
}
