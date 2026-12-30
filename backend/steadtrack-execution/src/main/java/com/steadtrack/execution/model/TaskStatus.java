package com.steadtrack.execution.model;

/**
 * 统一外部异步集成任务状态枚举（与 {@code V33__integration_execution.sql} 草案对齐）。
 */
public enum TaskStatus {
    /** 已创建，待入队。 */
    PENDING,
    /** 已入队，等待 Worker 抢占。 */
    QUEUED,
    /** Worker 已持租约，正在派发到外部系统。 */
    DISPATCHING,
    /** 遇到可重试瞬态或限流错误，等待退避后重入队。 */
    RETRY_WAIT,
    /** 远端已接受并正在执行。 */
    RUNNING,
    /** 等待 Webhook 回调或轮询兜底推进。 */
    WAITING_CALLBACK,
    /** 已向远端请求取消，等待取消确认。 */
    CANCELING,
    /** 执行成功（终态）。 */
    SUCCEEDED,
    /** 执行失败（终态）。 */
    FAILED,
    /** 等待超时（终态）。 */
    TIMED_OUT,
    /** 已取消（终态）。 */
    CANCELED;

    /**
     * 判断当前状态是否为终态。
     *
     * @return {@code true} 表示终态
     */
    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == TIMED_OUT || this == CANCELED;
    }
}
