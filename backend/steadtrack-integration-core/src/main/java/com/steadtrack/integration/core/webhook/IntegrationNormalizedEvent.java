package com.steadtrack.integration.core.webhook;

import com.steadtrack.integration.spi.event.NormalizedEvent;

/**
 * Spring 应用内分发的归一化外部集成事件包装。
 *
 * @param connectionId 触发连接的数据库 ID
 * @param inboxId Webhook 收件箱 ID
 * @param event 归一化事件
 */
public record IntegrationNormalizedEvent(long connectionId, long inboxId, NormalizedEvent event) {
}
