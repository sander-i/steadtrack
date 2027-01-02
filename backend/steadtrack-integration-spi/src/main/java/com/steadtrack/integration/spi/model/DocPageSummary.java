package com.steadtrack.integration.spi.model;

import java.time.Instant;

/**
 * 知识库文档页面摘要。
 *
 * @param pageRef 页面引用标识
 * @param title 页面标题
 * @param url 页面访问地址
 * @param updatedAt 最近更新时间，可为 {@code null}
 */
public record DocPageSummary(
        String pageRef,
        String title,
        String url,
        Instant updatedAt
) {
}
