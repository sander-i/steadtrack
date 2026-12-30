package com.steadtrack.integration.spi.exception;

/**
 * 集成提供方统一错误分类枚举。
 */
public enum ProviderErrorKind {

    /**
     * 认证失败（例如凭据无效或已过期）。
     */
    AUTH,

    /**
     * 权限或授权范围不足。
     */
    SCOPE_INSUFFICIENT,

    /**
     * 触发上游速率限制。
     */
    RATE_LIMITED,

    /**
     * 宿主熔断器处于开启状态。
     */
    CIRCUIT_OPEN,

    /**
     * 资源状态冲突（例如合并冲突或并发修改）。
     */
    CONFLICT,

    /**
     * 提交 SHA 与预期值不匹配。
     */
    SHA_MISMATCH,

    /**
     * 目标资源不存在。
     */
    NOT_FOUND,

    /**
     * 提供方不支持所请求的能力。
     */
    CAPABILITY_MISSING,

    /**
     * 可重试的瞬时故障（例如超时或网络抖动）。
     */
    TRANSIENT,

    /**
     * 上游服务异常或非预期响应。
     */
    UPSTREAM,

    /**
     * 连接或绑定配置非法。
     */
    INVALID_CONFIG
}
