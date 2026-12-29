// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * 工时响应（前端契约固定，设计 §4.4）。
 *
 * <p>{@code id / userId} 按全局 Jackson 规则序列化为字符串；{@code hours}
 * 用 {@link BigDecimal}，保持 JSON 数字。</p>
 *
 * @param id        工时 ID（字符串）
 * @param itemKey   所属工作项编号
 * @param userId    登记人 ID（字符串）
 * @param userName  登记人昵称
 * @param workDate  工时日期
 * @param hours     小时数
 * @param note      备注，可空
 * @param editable  当前用户是否可编辑本条（本人或 EDIT_ANY）
 * @param createdAt 创建时间
 * @param updatedAt 更新时间
 */
public record WorklogResponse(
        long id,
        String itemKey,
        long userId,
        String userName,
        LocalDate workDate,
        BigDecimal hours,
        String note,
        boolean editable,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
