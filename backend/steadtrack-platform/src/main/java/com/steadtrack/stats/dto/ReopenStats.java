// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;

/**
 * 重开统计（FR-STAT-05）。
 *
 * @param count  窗口内 done 区间闭合且下一区间为 todo/doing 的次数
 * @param rate   count / 窗口内完成次数；分母 0 → null
 * @param redone 窗口内有 ≥2 个 done 区间且最后一次在窗口内的工作项数
 */
public record ReopenStats(@JsonSerialize(using = RawLongSerializer.class) long count,
        BigDecimal rate,
        @JsonSerialize(using = RawLongSerializer.class) long redone) {
}