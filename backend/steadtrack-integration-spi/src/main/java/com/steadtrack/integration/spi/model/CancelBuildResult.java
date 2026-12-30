package com.steadtrack.integration.spi.model;

/**
 * 取消构建操作结果。
 *
 * @param accepted 外部平台是否已受理取消请求
 * @param message 说明信息
 */
public record CancelBuildResult(
        boolean accepted,
        String message
) {
}
