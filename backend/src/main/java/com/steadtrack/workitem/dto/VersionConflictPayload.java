// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.time.OffsetDateTime;

/**
 * 版本冲突（409 / 4003）上下文，放入 {@code ApiResponse.data}。
 *
 * <p>版本号用 {@link RawLongSerializer} 输出为 JSON 数字，与架构设计 §5.3.4
 * 的示例一致（全局 Long→String 规则针对 ID，前端需要按数字比较版本）。</p>
 *
 * @param itemKey         工作项编号
 * @param yourVersion     请求 If-Match 携带的版本
 * @param currentVersion  数据库当前版本
 * @param lastModifiedAt  最后修改时间
 */
public record VersionConflictPayload(
        String itemKey,
        @JsonSerialize(using = RawLongSerializer.class) long yourVersion,
        @JsonSerialize(using = RawLongSerializer.class) long currentVersion,
        OffsetDateTime lastModifiedAt) {
}