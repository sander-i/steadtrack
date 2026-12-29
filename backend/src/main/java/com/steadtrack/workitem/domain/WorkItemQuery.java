// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import lombok.Getter;
import lombok.Setter;

/**
 * 工作项筛选/排序/分页参数（FR-ITEM-09 / FR-ITEM-10，P4）。
 *
 * <p>由 {@code WorkItemFilterParser} 解析并校验后填充；Mapper 的动态 SQL
 * 直接引用本对象（{@code #{q.xxx}}）。所有集合字段已去重，空集合表示不过滤。</p>
 */
@Getter
@Setter
public class WorkItemQuery {

    private Long projectId;

    private List<String> types;

    private List<Long> stateIds;

    private List<Long> assigneeIds;

    /** 是否包含「未指派」（{@code assignee=none}）；与 assigneeIds 是 OR 关系。 */
    private boolean assigneeNone;

    /** 迭代筛选 ID 列表（M3-2 §4.6）；与 iterationNone 是 OR 关系。 */
    private List<Long> iterationIds;

    /** 是否包含「未归属迭代」（{@code iteration=none}）。 */
    private boolean iterationNone;

    /** 里程碑筛选 ID 列表（M3-2 §4.6）；与 milestoneNone 是 OR 关系。 */
    private List<Long> milestoneIds;

    /** 是否包含「未关联里程碑」（{@code milestone=none}）。 */
    private boolean milestoneNone;

    private List<String> modules;

    /** 是否包含「空模块」（{@code module=none}）；与 modules 是 OR 关系。 */
    private boolean moduleNone;

    private List<String> priorities;

    private List<String> labels;

    /** 关键字（title/description/item_key 的 ILIKE，已转义 LIKE 通配符）。 */
    private String q;

    /** {@code createdFrom} 当天 00:00:00 Asia/Shanghai。 */
    private OffsetDateTime createdFrom;

    /** {@code createdTo} 次日 00:00:00 Asia/Shanghai（左闭右开）。 */
    private OffsetDateTime createdToExclusive;

    private LocalDate dueFrom;

    private LocalDate dueTo;

    /** true = 未完成且已逾期；false = 其余。 */
    private Boolean overdue;

    /** true = 当前处于 BUG 验收状态（「待验证」）；false = 排除待验证（STEADTRACK-20）。 */
    private Boolean pendingVerification;

    /** 计算逾期用的「今天」（Asia/Shanghai），由解析器固定，避免 SQL 时区依赖。 */
    private LocalDate today;

    /** updatedAt / createdAt / priority / dueDate。 */
    private String sortField;

    /** asc / desc。 */
    private String sortDirection;

    private int limit;

    private long offset;
}