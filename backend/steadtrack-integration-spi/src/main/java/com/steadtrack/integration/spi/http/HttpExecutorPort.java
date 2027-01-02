package com.steadtrack.integration.spi.http;

import com.steadtrack.integration.spi.model.IntegrationCallContext;

/**
 * 宿主提供的受治理 HTTP 执行端口。
 */
public interface HttpExecutorPort {

    /**
     * 在给定集成调用上下文中执行受治理的出站 HTTP 请求。
     *
     * @param context 集成调用上下文
     * @param request 受治理的 HTTP 请求
     * @return HTTP 响应结果
     */
    GovernedHttpResponse execute(IntegrationCallContext context, GovernedHttpRequest request);
}
