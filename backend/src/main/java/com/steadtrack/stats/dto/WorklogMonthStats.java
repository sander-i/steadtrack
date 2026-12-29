// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;

/**
 * 月度工时行（固定 12 个月，无记录补 0）。
 */
public record WorklogMonthStats(String month, BigDecimal hours,
        @JsonSerialize(using = RawLongSerializer.class) long worklogCount,
        @JsonSerialize(using = RawLongSerializer.class) long itemCount,
        @JsonSerialize(using = RawLongSerializer.class) long userCount) {
}
