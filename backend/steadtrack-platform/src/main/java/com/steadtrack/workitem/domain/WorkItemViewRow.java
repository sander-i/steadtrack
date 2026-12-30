// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 工作项详情/列表查询行：工作项字段 + 一次 JOIN 带出的项目/状态/人员展示字段。
 *
 * <p>用于避免 N+1：列表与详情都走同一条 JOIN SQL。{@code labels} 的
 * 类型处理器在 Mapper 的 {@code @Results} 中显式指定。</p>
 */
@Getter
@Setter
public class WorkItemViewRow {

    private Long id;

    private String itemKey;

    private String projectKey;

    /** 项目名称（跨项目列表 / 全局搜索展示用）。 */
    private String projectName;

    private Long seq;

    /** 父项 ID / 编号 / 标题（P4，FR-ITEM-05）。 */
    private Long parentId;

    private String parentKey;

    private String parentTitle;

    private String type;

    private String title;

    private String description;

    private Long stateId;

    private String stateName;

    private String stateCategory;

    /** 当前状态是否为 BUG 验收状态（「待验证」，STEADTRACK-20）。 */
    private Boolean stateVerification;

    private String priority;

    private String severity;

    private Long assigneeId;

    private String assigneeName;

    private String assigneeAvatarUrl;

    /** 所属迭代 ID / 名称（M3-2 I-03，LEFT JOIN iteration）。 */
    private Long iterationId;

    private String iterationName;

    /** 关联里程碑 ID / 名称（M3-2 I-03，LEFT JOIN milestone）。 */
    private Long milestoneId;

    private String milestoneName;

    private Long reporterId;

    private String reporterName;

    private String module;

    private String[] labels;

    private BigDecimal estimateHours;

    private LocalDate startDate;

    private LocalDate dueDate;

    private String affectedScope;

    private String fixVersion;

    private Long version;

    private OffsetDateTime closedAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;

    private OffsetDateTime deletedAt;

    /** 未删除子项总数 / 其中 done 类别数（LEFT JOIN LATERAL 聚合）。 */
    private Integer childTotal;

    private Integer childDone;

    /** 未删除评论数（LEFT JOIN LATERAL 聚合）。 */
    private Integer commentCount;

    /** 工时合计（LEFT JOIN LATERAL 聚合；无记录时 COALESCE 为 0）。 */
    private BigDecimal worklogHours;
}