package com.steadtrack.integration.spi.capability;

/**
 * 集成提供方声明支持的能力项枚举。
 */
public enum ProviderCapability {

    /**
     * 支持创建/删除分支或创建标签等引用写操作。
     */
    REF_WRITE,

    /**
     * 支持变更请求（MR/PR）查询、创建、关闭与合并。
     */
    CHANGE_REQUEST,

    /**
     * 支持查询提交对应的 Tree SHA。
     */
    COMMIT_TREE_SHA_QUERY,

    /**
     * 支持校验期望源头 SHA 的原子合并。
     */
    ATOMIC_HEAD_SHA_MERGE,

    /**
     * 支持在检查通过后自动合并。
     */
    MERGE_WHEN_CHECKS_PASS,

    /**
     * 支持回写提交状态检查结果。
     */
    COMMIT_STATUS,

    /**
     * 支持接收并校验 Webhook 事件。
     */
    WEBHOOK_EVENT_INGRESS,

    /**
     * 响应中包含标准速率限制响应头。
     */
    RATE_LIMIT_HEADERS,

    /**
     * 支持触发构建流水线。
     */
    PIPELINE_TRIGGER,

    /**
     * 支持按字节偏移量渐进式拉取构建日志。
     */
    PROGRESSIVE_LOG_STREAM,

    /**
     * 支持读取知识库文档页面摘要。
     */
    DOC_PAGE_READ,

    /**
     * 支持发送通知消息。
     */
    NOTIFICATION_SEND
}
