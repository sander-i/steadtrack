package com.steadtrack.integration.spi.model;

/**
 * 构建触发受理回执。
 *
 * @param externalRunRef 外部运行实例引用，可为 {@code null}（例如仍在队列中）
 * @param queueRef 队列条目引用，可为 {@code null}
 * @param externalUrl 外部访问地址
 * @param initialStatus 初始构建状态
 */
public record BuildDispatchReceipt(
        String externalRunRef,
        String queueRef,
        String externalUrl,
        BuildStatus initialStatus
) {
}
