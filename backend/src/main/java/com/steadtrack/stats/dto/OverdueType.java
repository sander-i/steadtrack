// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;

/**
 * 逾期分布（按类型）。
 */
public record OverdueType(String type,
        @JsonSerialize(using = RawLongSerializer.class) long count) {
}