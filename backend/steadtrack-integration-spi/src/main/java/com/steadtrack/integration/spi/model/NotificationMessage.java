package com.steadtrack.integration.spi.model;

import java.util.List;
import java.util.Map;

/**
 * 通知发送消息模型。
 *
 * @param recipients 接收方地址或标识列表，不可变拷贝
 * @param subject 消息主题
 * @param body 消息正文
 * @param html 正文是否为 HTML 格式
 * @param metadata 渠道扩展元数据，不可变拷贝
 */
public record NotificationMessage(
        List<String> recipients,
        String subject,
        String body,
        boolean html,
        Map<String, String> metadata
) {

    /**
     * 紧凑构造器：保证接收方列表与元数据映射不可变且不为 {@code null}。
     */
    public NotificationMessage {
        recipients = recipients == null ? List.of() : List.copyOf(recipients);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
