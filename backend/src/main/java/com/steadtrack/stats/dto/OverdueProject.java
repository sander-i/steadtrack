// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;

/**
 * 逾期分布（按项目）。
 */
public record OverdueProject(String projectKey, String projectName,
        @JsonSerialize(using = RawLongSerializer.class) long count,
        @JsonSerialize(using = RawLongSerializer.class) long openTotal, BigDecimal rate) {
}