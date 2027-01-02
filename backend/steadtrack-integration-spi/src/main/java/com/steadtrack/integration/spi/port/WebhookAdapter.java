package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.event.NormalizedEvent;
import com.steadtrack.integration.spi.event.WebhookVerifyRequest;
import com.steadtrack.integration.spi.model.IntegrationCallContext;

import java.util.List;

/**
 * Webhook 入站验签与事件归一化适配器端口。
 */
public interface WebhookAdapter {

    /**
     * 校验入站 Webhook 请求签名是否合法。
     *
     * @param ctx 集成调用上下文
     * @param request Webhook 验签请求
     * @return 验签通过返回 {@code true}，否则返回 {@code false}
     */
    boolean verifySignature(IntegrationCallContext ctx, WebhookVerifyRequest request);

    /**
     * 将已验签的 Webhook 请求归一化为零个或多个领域事件。
     *
     * @param ctx 集成调用上下文
     * @param request Webhook 原始请求
     * @return 归一化事件列表
     */
    List<NormalizedEvent> normalize(IntegrationCallContext ctx, WebhookVerifyRequest request);
}
