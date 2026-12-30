package com.steadtrack.integration.spi.port;

import com.steadtrack.integration.spi.model.ConnectionCheckResult;
import com.steadtrack.integration.spi.model.DeliveryReceipt;
import com.steadtrack.integration.spi.model.IntegrationCallContext;
import com.steadtrack.integration.spi.model.NotificationMessage;
import com.steadtrack.integration.spi.plugin.IntegrationProvider;

/**
 * 通知渠道集成提供方端口。
 */
public interface NotificationChannelProvider extends IntegrationProvider {

    /**
     * 探测通知渠道连接可用性。
     *
     * @param ctx 集成调用上下文
     * @return 连接健康检查结果
     */
    ConnectionCheckResult testConnection(IntegrationCallContext ctx);

    /**
     * 通过该渠道发送通知消息。
     *
     * @param ctx 集成调用上下文
     * @param message 通知消息
     * @return 投递回执
     */
    DeliveryReceipt send(IntegrationCallContext ctx, NotificationMessage message);
}
