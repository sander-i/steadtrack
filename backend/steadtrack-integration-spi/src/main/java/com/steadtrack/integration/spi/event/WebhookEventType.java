package com.steadtrack.integration.spi.event;

/**
 * 归一化后的 Webhook 事件类型枚举。
 */
public enum WebhookEventType {

    /**
     * 代码推送事件。
     */
    SCM_PUSHED,

    /**
     * 变更请求已创建。
     */
    SCM_CHANGE_REQUEST_OPENED,

    /**
     * 变更请求已更新。
     */
    SCM_CHANGE_REQUEST_UPDATED,

    /**
     * 变更请求已合并。
     */
    SCM_CHANGE_REQUEST_MERGED,

    /**
     * 变更请求已关闭。
     */
    SCM_CHANGE_REQUEST_CLOSED,

    /**
     * 构建已开始。
     */
    CICD_BUILD_STARTED,

    /**
     * 构建进度更新。
     */
    CICD_BUILD_PROGRESS,

    /**
     * 构建已结束。
     */
    CICD_BUILD_FINISHED,

    /**
     * 未识别或暂不处理的事件类型。
     */
    UNKNOWN
}
