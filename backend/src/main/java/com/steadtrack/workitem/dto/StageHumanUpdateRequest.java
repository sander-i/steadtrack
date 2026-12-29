// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import lombok.Getter;
import lombok.Setter;

/**
 * 更新人工阶段工时请求（PUT .../{stage}/human/{userId}，整体覆盖语义）。
 *
 * <p>字段为 {@code null} 表示清空；预估两项必须同时填写或同时为空，总预估由服务端
 * 计算，客户端不传也不接受覆盖。</p>
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class StageHumanUpdateRequest {

    private BigDecimal baseEstimatedHours;

    private BigDecimal bufferHours;

    private BigDecimal actualHours;

    private String note;
}
