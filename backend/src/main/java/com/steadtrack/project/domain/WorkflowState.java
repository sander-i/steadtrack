// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 状态配置实体（表 {@code workflow_state}，V1）。
 *
 * <p>没有 {@code version}/{@code deleted_at} 列；停用用 {@code active = false}，
 * 保护历史区间引用（数据库设计 §5.7）。</p>
 */
@Getter
@Setter
@TableName("workflow_state")
public class WorkflowState {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long projectId;

    private String name;

    /** {@link StateCategory#value()}：todo / doing / done / canceled。 */
    private String category;

    private Integer sort;

    private Boolean active;

    /**
     * 是否为 BUG 验收状态（「待验证」），仅 doing 类别可标记（V12 / STEADTRACK-20）。
     *
     * <p>每个项目最多一个启用中的验收状态；项目未配置时 BUG 走普通工作流。</p>
     */
    private Boolean verification;

    /**
     * 引用该状态的工作项数（含软删）。非数据库列，由
     * {@code WorkItemStatsPort} 在服务层填充。
     */
    @TableField(exist = false)
    private Integer itemCount;

    @TableField(fill = FieldFill.INSERT)
    private OffsetDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private OffsetDateTime updatedAt;
}
