// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;

/**
 * 用户偏好响应（前端契约固定）：无记录时三个空对象、updatedAt 为 null。
 *
 * <p>{@code extra} 为扩展位，M3 起承载通知偏好；位置固定在 {@code boardSettings}
 * 之后、{@code updatedAt} 之前。</p>
 */
public record PreferenceResponse(
        JsonNode listColumns,
        JsonNode boardSettings,
        JsonNode extra,
        OffsetDateTime updatedAt) {
}
