// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.time.OffsetDateTime;

/**
 * 状态配置响应。
 *
 * @param id        状态 ID（序列化为字符串）
 * @param name      状态名
 * @param category  todo / doing / done / canceled
 * @param sort      看板列顺序（JSON 数字）
 * @param active    是否启用
 * @param verification 是否 BUG 验收状态（「待验证」，STEADTRACK-20）
 * @param itemCount 引用该状态的工作项数（含软删，与 3023 校验口径一致；JSON 数字）
 * @param createdAt 创建时间
 * @param updatedAt 更新时间
 */
public record StateResponse(
        long id,
        String name,
        String category,
        int sort,
        boolean active,
        boolean verification,
        int itemCount,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
