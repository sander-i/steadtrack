// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 项目级迭代阶段开关（表 {@code project_iteration_stage_setting}，V33）。
 */
@Getter
@Setter
@TableName("project_iteration_stage_setting")
public class ProjectIterationStageSetting {

    private Long projectId;

    /** {@code IterationStatus} 名称。 */
    private String stageCode;

    private Boolean enabled;

    private Long updatedBy;

    private OffsetDateTime updatedAt;

    /** 项目级统一乐观锁版本号。 */
    private Long version;
}
