// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;

/**
 * 工时总览。预估对比口径：所选年份内登记过工时的去重工作项的
 * {@code estimate_hours} 之和（仅统计已填写预估的工作项）。
 */
public record WorklogTotals(BigDecimal totalHours,
        @JsonSerialize(using = RawLongSerializer.class) long worklogCount,
        @JsonSerialize(using = RawLongSerializer.class) long itemCount,
        @JsonSerialize(using = RawLongSerializer.class) long userCount,
        @JsonSerialize(using = RawLongSerializer.class) long estimatedItemCount,
        BigDecimal estimateHours,
        BigDecimal estimateVarianceHours,
        BigDecimal estimateVarianceRate) {
}
