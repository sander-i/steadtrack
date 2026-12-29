// SPDX-License-Identifier: MIT
package com.steadtrack.stats.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;

/**
 * 手动重建的单项目明细；status 为 OK / FAILED（FAILED 仍返回 202）。
 */
public record RebuildProjectResult(String projectKey, String projectName,
        @JsonSerialize(using = RawLongSerializer.class) long intervalRows,
        @JsonSerialize(using = RawLongSerializer.class) long durationMs, String status) {
}