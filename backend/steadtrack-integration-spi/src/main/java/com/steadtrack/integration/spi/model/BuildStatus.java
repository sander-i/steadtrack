package com.steadtrack.integration.spi.model;

/**
 * CI/CD 构建执行状态枚举。
 */
public enum BuildStatus {

    /**
     * 排队等待执行。
     */
    QUEUED,

    /**
     * 正在执行中。
     */
    RUNNING,

    /**
     * 执行成功。
     */
    SUCCEEDED,

    /**
     * 执行失败。
     */
    FAILED,

    /**
     * 执行完成但存在不稳定结果（例如部分测试警告）。
     */
    UNSTABLE,

    /**
     * 已被中止或取消。
     */
    ABORTED,

    /**
     * 执行超时。
     */
    TIMED_OUT,

    /**
     * 无法识别的未知状态。
     */
    UNKNOWN
}
