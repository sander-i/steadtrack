// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 迭代-工作项关联实体（表 {@code iteration_work_item}，V33）。
 */
@Getter
@Setter
@TableName("iteration_work_item")
public class IterationWorkItem {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long projectId;

    private Long iterationId;

    private Long workItemId;

    private Long mountedBy;

    private OffsetDateTime mountedAt;
}
