// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

/**
 * 邮件传输抽象（STEADTRACK-1）：隔离底层 SMTP 发送细节，便于测试替身验证。
 */
public interface MailTransport {

    /**
     * 发送一封已渲染好的邮件；失败时抛出运行时异常，由调用方记录状态与退避重试。
     *
     * @param mail 渲染后的邮件内容
     */
    void send(RenderedMail mail);
}
