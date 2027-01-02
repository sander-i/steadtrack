// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 工时实体（表 {@code worklog}，V9，设计 §3.3）。
 *
 * <p>明细记录，<b>无软删除</b>：删除即物理删除。{@code hours} 为
 * {@code numeric(5,2)}，{@code 0 < x <= 24} 由数据库 CHECK 与 {@code WorklogService}
 * 双重约束。{@code item_id} 外键 {@code ON DELETE CASCADE}：工作项通常只软删，
 * 工时因此得以保留。</p>
 */
@Getter
@Setter
@TableName("worklog")
public class Worklog {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 所属工作项；工作项物理删除时级联清理。 */
    private Long itemId;

    /** 登记人。 */
    private Long userId;

    private LocalDate workDate;

    /** 小时数，0 < x <= 24，最多 2 位小数。 */
    private BigDecimal hours;

    /** 备注，可空，≤512 字符。 */
    private String note;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;
}
