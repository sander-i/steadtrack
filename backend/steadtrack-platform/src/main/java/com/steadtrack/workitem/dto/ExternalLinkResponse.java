// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 工作项外链响应（STEADTRACK-33）。
 *
 * <p>{@code title} 始终非空；未解析成功时为回退名称。不返回 Token 或 Docmost
 * 内部错误详情。{@code id} 为 Long，按全局 Jackson 配置序列化为字符串。</p>
 */
public record ExternalLinkResponse(
        long id,
        String system,
        String linkType,
        String externalId,
        String title,
        String url,
        String source,
        String resolveStatus) {
}
