// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;

/**
 * 成员工时汇总；{@code share} 为该成员工时占统计范围总工时的比例（4 位小数）。
 */
public record WorklogUserStats(
        @JsonSerialize(using = RawLongSerializer.class) long userId,
        String userName,
        BigDecimal hours,
        @JsonSerialize(using = RawLongSerializer.class) long worklogCount,
        @JsonSerialize(using = RawLongSerializer.class) long itemCount,
        BigDecimal share) {
}
