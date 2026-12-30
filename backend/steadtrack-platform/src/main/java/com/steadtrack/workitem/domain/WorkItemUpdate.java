// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.Getter;
import lombok.Setter;

/**
 * 工作项条件更新参数：PATCH 合并后的最终值 + 乐观锁条件。
 *
 * <p>用实体参数对象而非十几个 {@code @Param}，避免 Mapper 方法签名过长；
 * {@code closedAt} 不在此列，由 SQL 根据状态类别变化用 {@code now()} 维护。</p>
 */
@Getter
@Setter
public class WorkItemUpdate {

    private Long id;

    private Long expectedVersion;

    /** 本次 PATCH 是否改变了 state_id。 */
    private boolean stateChanged;

    /** 变更前状态类别是否为 done。 */
    private boolean oldStateDone;

    /** 合并后的状态类别是否为 done。 */
    private boolean newStateDone;

    private String title;

    private String description;

    private Long stateId;

    private Long parentId;

    private String priority;

    private String severity;

    private String affectedScope;

    private String fixVersion;

    private Long assigneeId;

    /** 所属迭代（M3-2 I-03），可空。 */
    private Long iterationId;

    /** 关联里程碑（M3-2 I-03），可空。 */
    private Long milestoneId;

    private String module;

    private String[] labels;

    private BigDecimal estimateHours;

    private LocalDate startDate;

    private LocalDate dueDate;
}