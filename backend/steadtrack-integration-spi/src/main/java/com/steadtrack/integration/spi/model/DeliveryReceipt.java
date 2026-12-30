package com.steadtrack.integration.spi.model;

/**
 * 通知投递回执。
 *
 * @param accepted 渠道是否已受理投递
 * @param externalMessageId 外部渠道消息 ID，可为 {@code null}
 * @param retryable 失败时是否建议重试
 * @param errorCode 错误码，成功时为 {@code null}
 * @param message 回执说明信息
 */
public record DeliveryReceipt(
        boolean accepted,
        String externalMessageId,
        boolean retryable,
        String errorCode,
        String message
) {
}
