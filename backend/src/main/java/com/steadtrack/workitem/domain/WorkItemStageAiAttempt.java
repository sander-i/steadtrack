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
 * AI 阶段工时 attempt 幂等明细（表 {@code work_item_stage_ai_attempt}，V17）。
 *
 * <p>唯一键 {@code (item_id, stage, ai_job_id, attempt_key)}：同一 attempt 的重复回调
 * 不会重复累加实际耗时；多个 attempt 的实际耗时求和后换算为 AI 行实际工时，预估取
 * {@code estimate_reported_at} 最新的有效记录。</p>
 */
@Getter
@Setter
@TableName("work_item_stage_ai_attempt")
public class WorkItemStageAiAttempt {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long itemId;

    private String stage;

    private Long aiJobId;

    private String attemptKey;

    /** 该 attempt 上报的实际耗时秒数；未上报为空。 */
    private Long actualSeconds;

    private BigDecimal baseEstimatedHours;

    private BigDecimal bufferHours;

    private BigDecimal estimatedHours;

    private OffsetDateTime estimateReportedAt;

    private OffsetDateTime actualReportedAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;
}
