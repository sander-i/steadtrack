package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.model.ConnectionCheckResult;
import com.steadtrack.integration.spi.model.DocPageSummary;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.plugin.IntegrationProvider;

import java.util.Optional;

/**
 * 知识库文档平台集成提供方端口。
 */
public interface KnowledgeDocProvider extends IntegrationProvider {

    /**
     * 探测文档平台连接可用性。
     *
     * @param ctx 集成调用上下文
     * @return 连接健康检查结果
     */
    ConnectionCheckResult testConnection(IntegrationCallContext ctx);

    /**
     * 从文档 URL 中提取平台侧页面引用标识。
     *
     * @param url 文档页面 URL
     * @return 提取出的页面引用标识，不匹配时返回 {@link Optional#empty()}
     */
    Optional<String> extractPageRef(String url);

    /**
     * 按页面引用拉取文档摘要信息。
     *
     * @param ctx 集成调用上下文
     * @param pageRef 页面引用标识
     * @return 文档页面摘要
     */
    DocPageSummary fetchPageSummary(IntegrationCallContext ctx, String pageRef);
}
