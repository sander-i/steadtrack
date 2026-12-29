// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.math.BigDecimal;
import lombok.Getter;
import lombok.Setter;

/**
 * 项目级验收统计聚合行（STEADTRACK-20）：总数 / 通过数 / 平均验收时长（秒）。
 */
@Getter
@Setter
public class VerificationStatsRow {

    private Long total;

    private Long passed;

    private BigDecimal avgDurationSeconds;
}
