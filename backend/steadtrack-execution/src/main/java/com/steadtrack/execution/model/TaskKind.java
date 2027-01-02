package com.steadtrack.execution.model;

/**
 * 异步集成任务类型枚举。
 */
public enum TaskKind {
    /** CI/CD 流水线或 Jenkins 构建触发与跟踪。 */
    CICD_BUILD,
    /** 大仓库镜像或分支状态同步。 */
    SCM_REPO_SYNC,
    /** 异步 Webhook 事件重放。 */
    WEBHOOK_REPLAY
}
