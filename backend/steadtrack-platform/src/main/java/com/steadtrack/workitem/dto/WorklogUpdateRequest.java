// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 编辑工时请求（M3-2 W-01，设计 §4.4）。
 *
 * <p>与新建相同的整体校验（设计明确「同 POST 校验」）：{@code workDate} 与
 * {@code hours} 必填，{@code note} 可空（空串按 null 存）。</p>
 *
 * @param workDate 工时日期
 * @param hours    小时数
 * @param note     备注，可空
 */
public record WorklogUpdateRequest(LocalDate workDate, BigDecimal hours, String note) {
}
