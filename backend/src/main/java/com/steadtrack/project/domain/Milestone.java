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
 * 里程碑实体（表 {@code milestone}，V9）。
 *
 * <p>无状态枚举，只有 {@code reached} 布尔（设计 §2 D-5）。{@code reached_at} 与
 * {@code reached} 由数据库 {@code ck_milestone_reached} 强制同步，服务层负责写入。</p>
 */
@Getter
@Setter
@TableName("milestone")
public class Milestone {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long projectId;

    /** 项目内唯一，1–64 字符。 */
    private String name;

    private String description;

    private LocalDate dueDate;

    private Boolean reached;

    private OffsetDateTime reachedAt;

    private Integer sort;

    @TableField(fill = FieldFill.INSERT)
    private OffsetDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private OffsetDateTime updatedAt;
}
