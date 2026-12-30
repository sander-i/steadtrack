// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.time.OffsetDateTime;

/**
 * 阶段工时版本冲突上下文（8006 / 409）。
 *
 * <p>版本号按 JSON 数字输出，与 {@link VersionConflictPayload} 保持一致。</p>
 */
public record StageEffortConflictPayload(
        String itemKey,
        String stage,
        Long userId,
        @JsonSerialize(using = RawLongSerializer.class) long yourVersion,
        @JsonSerialize(using = RawLongSerializer.class) long currentVersion,
        OffsetDateTime lastModifiedAt) {
}
