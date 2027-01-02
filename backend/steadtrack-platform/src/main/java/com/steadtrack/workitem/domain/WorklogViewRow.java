// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 工时列表查询行：工时字段 + 登记人昵称（JOIN {@code app_user}）。
 *
 * <p>列表按 {@code work_date DESC, id DESC} 返回；{@code editable} 由服务层按
 * 「本人或 EDIT_ANY」计算，不在 SQL 里判断。</p>
 */
@Getter
@Setter
public class WorklogViewRow {

    private Long id;

    private Long itemId;

    private Long userId;

    private String userName;

    private LocalDate workDate;

    private BigDecimal hours;

    private String note;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;
}
