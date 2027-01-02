// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;
import java.util.List;

/**
 * 逾期报表响应（FR-STAT-06）：当前时点快照，不随月份变化。
 */
public record OverdueStatsResponse(String projectKey, int calcVersion,
        @JsonSerialize(using = RawLongSerializer.class) long count,
        @JsonSerialize(using = RawLongSerializer.class) long openTotal,
        BigDecimal rate, BigDecimal avgDays, List<OverdueType> byType,
        List<OverdueProject> byProject) {
}