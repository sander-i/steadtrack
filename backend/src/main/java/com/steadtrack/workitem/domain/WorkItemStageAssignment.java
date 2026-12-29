// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 阶段任务分配与阶段工时行（表 {@code work_item_stage_assignment}，V17）。
 *
 * <p>一行 = 某需求的某阶段下某执行人；{@code assignee_type=HUMAN} 为人工成员，
 * {@code assignee_type=AI} 为同一阶段全部 AI attempt 聚合出的唯一系统行。
 * 人工移除用 {@code removed_at/removed_by} 软删，AI 行不软删。</p>
 */
@Getter
@Setter
@TableName("work_item_stage_assignment")
public class WorkItemStageAssignment {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long itemId;

    private Long projectId;

    /** {@link WorkItemStage} 枚举名。 */
    private String stage;

    /** HUMAN / AI。 */
    private String assigneeType;

    /** 人工成员 ID；AI 行为空。 */
    private Long userId;

    /** AI 执行器/模型展示名；人工行可空。 */
    private String executorName;

    private BigDecimal baseEstimatedHours;

    private BigDecimal bufferHours;

    /** 总预估 = base + buffer；未估为空。 */
    private BigDecimal estimatedHours;

    /** 实际工时；未填为空。 */
    private BigDecimal actualHours;

    /** MANUAL / AI_AUTO。 */
    private String source;

    /** AI 最近关联任务 ID；无外键（ai_job 由 STEADTRACK-31 提供）。 */
    private Long aiJobId;

    private String note;

    private Long version;

    private Long createdBy;

    private Long updatedBy;

    private OffsetDateTime removedAt;

    private Long removedBy;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;
}
