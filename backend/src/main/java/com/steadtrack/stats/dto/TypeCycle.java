// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;
import java.math.BigDecimal;

/**
 * 单类型周期统计；无样本时 medianHours/p90Hours 为 null、count = 0。
 */
public record TypeCycle(String type, BigDecimal medianHours, BigDecimal p90Hours,
        @JsonSerialize(using = RawLongSerializer.class) long count) {
}