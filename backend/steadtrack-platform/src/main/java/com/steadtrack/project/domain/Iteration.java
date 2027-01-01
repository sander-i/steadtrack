// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 迭代实体（表 {@code iteration}，V9）。
 *
 * <p>配置类数据，与 {@link WorkflowState} 同构：没有 {@code version}，也没有
 * {@code deleted_at}（物理删除 + 引用保护，设计 §2 D-10）。</p>
 */
@Getter
@Setter
@TableName("iteration")
public class Iteration {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long projectId;

    /** 项目内唯一，1–64 字符。 */
    private String name;

    private String goal;

    /** {@link IterationStatus} 名称：七阶段之一，默认 DEV。 */
    private String status;

    /** 基线分支，可空；项目配置仓库时必填。 */
    private String baseBranch;

    /** 基线分支 HEAD 快照（40 位 SHA），可空。 */
    private String baseSha;

    private LocalDate startDate;

    private LocalDate endDate;

    private Integer sort;

    @TableField(fill = FieldFill.INSERT)
    private OffsetDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private OffsetDateTime updatedAt;
}
