package com.steadtrack.integration.spi.capability;

/**
 * 外部集成提供方所属领域枚举。
 */
public enum ProviderDomain {

    /**
     * 源码托管平台（Source Code Management）。
     */
    SCM,

    /**
     * 持续集成与持续交付平台（CI/CD）。
     */
    CICD,

    /**
     * 知识库与文档平台。
     */
    KNOWLEDGE_DOC,

    /**
     * 通知渠道。
     */
    NOTIFICATION
}
