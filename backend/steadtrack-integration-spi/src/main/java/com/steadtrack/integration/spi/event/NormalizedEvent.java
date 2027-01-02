package com.steadtrack.integration.spi.event;

import com.steadtrack.integration.spi.capability.ProviderDomain;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 归一化后的平台无关 Webhook 领域事件。
 *
 * @param eventType 归一化事件类型
 * @param domain 事件所属领域
 * @param vendor 来源厂商标识
 * @param connectionKey 关联连接标识
 * @param externalDeliveryId 外部投递去重标识
 * @param externalRef 外部对象引用（例如 MR/PR 编号或构建号）
 * @param branch 相关分支名称，可为 {@code null}
 * @param commitSha 相关提交 SHA，可为 {@code null}
 * @param workItemKeys 从事件中提取的工作项键列表，不可变拷贝
 * @param attributes 领域扩展属性映射，不可变拷贝
 * @param occurredAt 事件发生时间
 */
public record NormalizedEvent(
        WebhookEventType eventType,
        ProviderDomain domain,
        String vendor,
        String connectionKey,
        String externalDeliveryId,
        String externalRef,
        String branch,
        String commitSha,
        List<String> workItemKeys,
        Map<String, Object> attributes,
        Instant occurredAt
) {

    /**
     * 紧凑构造器：保证集合与映射不可变且不为 {@code null}。
     */
    public NormalizedEvent {
        workItemKeys = workItemKeys == null ? List.of() : List.copyOf(workItemKeys);
        attributes = attributes == null || attributes.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }
}
