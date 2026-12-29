// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 项目列表/详情的轻量查询行：项目字段 + 三个计数。
 *
 * <p>{@code memberCount} 由 {@code ProjectMapper.search} 的聚合 SQL 带出；
 * {@code itemCount / doneItemCount} 由 {@code workitem} 模块的
 * {@code WorkItemStatsPort.countsByProjectIds} 批量填充（避免列表 N+1，且
 * {@code project} 不直接依赖 {@code work_item} 表）。计数口径：工作项数 = 未删除；
 * 完成数 = 未删除且 {@code workflow_state.category = 'done'}。</p>
 */
@Getter
@Setter
public class ProjectRow {

    private Long id;

    private String key;

    private String name;

    private String description;

    private Long ownerId;

    private String status;

    private OffsetDateTime archivedAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;

    /** BUG 验收四眼原则（V12 / STEADTRACK-20）。 */
    private Boolean bugVerificationFourEyes;

    private int memberCount;

    private int itemCount;

    private int doneItemCount;
}
