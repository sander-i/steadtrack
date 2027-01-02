// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 阶段工时查询行：分配记录 + 人工成员昵称（LEFT JOIN {@code app_user}）。
 */
@Getter
@Setter
public class StageEffortAssignmentRow {

    private Long id;

    private Long itemId;

    private Long projectId;

    private String stage;

    private String assigneeType;

    private Long userId;

    private String userName;

    private String executorName;

    private BigDecimal baseEstimatedHours;

    private BigDecimal bufferHours;

    private BigDecimal estimatedHours;

    private BigDecimal actualHours;

    private String source;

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
