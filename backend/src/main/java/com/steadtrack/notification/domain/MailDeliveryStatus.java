// SPDX-License-Identifier: MIT
package com.steadtrack.notification.domain;

/**
 * 邮件通知投递状态（表 {@code notification_mail_delivery.status}）。
 */
public enum MailDeliveryStatus {

    /** 待投递（处于合并窗口或等待指数退避重试）。 */
    PENDING,

    /** 正在通过 SMTP 投递中。 */
    SENDING,

    /** 已成功投递。 */
    SENT,

    /** 已达最大尝试次数仍失败，不再自动重试。 */
    FAILED
}
