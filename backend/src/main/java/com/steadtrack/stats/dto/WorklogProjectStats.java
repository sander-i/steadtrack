// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;

/**
 * 项目工时汇总；{@code share} 为该项目工时占统计范围总工时的比例（4 位小数）。
 */
public record WorklogProjectStats(String projectKey, String projectName, BigDecimal hours,
        @JsonSerialize(using = RawLongSerializer.class) long worklogCount,
        @JsonSerialize(using = RawLongSerializer.class) long itemCount,
        @JsonSerialize(using = RawLongSerializer.class) long userCount,
        BigDecimal share) {
}
