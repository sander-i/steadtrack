package com.steadtrack.integration.spi.model;

/**
 * 变更请求合并结果状态枚举。
 */
public enum MergeStatus {

    /**
     * 已成功合并。
     */
    MERGED,

    /**
     * 存在代码冲突无法合并。
     */
    CONFLICT,

    /**
     * 正在等待检查通过后自动合并。
     */
    CHECKS_PENDING,

    /**
     * 源分支当前头提交 SHA 与预期值不一致。
     */
    SHA_MISMATCH,

    /**
     * 被分支保护规则或审批策略阻塞。
     */
    BLOCKED,

    /**
     * 合并因其他原因失败。
     */
    FAILED
}
