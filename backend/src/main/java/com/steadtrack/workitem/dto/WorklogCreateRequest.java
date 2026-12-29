// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 登记工时请求（M3-2 W-01，设计 §4.4）。
 *
 * <p>校验在服务层：{@code 0 < hours <= 24} 且最多 2 位小数；{@code workDate}
 * 不能晚于今天（按 {@code steadtrack.timezone}）；{@code note} ≤512。</p>
 *
 * @param workDate 工时日期
 * @param hours    小时数
 * @param note     备注，可空
 */
public record WorklogCreateRequest(LocalDate workDate, BigDecimal hours, String note) {
}
