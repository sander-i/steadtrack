// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.time.LocalDate;
import java.util.List;
import lombok.Getter;
import lombok.Setter;

/**
 * 「我的工作项」/ 全局搜索查询参数（M6）。
 *
 * <p>与 {@link WorkItemQuery} 分开：跨项目查询不按 projectId 过滤，改用
 * assigneeId + 项目可见性（非系统管理员限定为项目成员）。</p>
 */
@Getter
@Setter
public class MyWorkQuery {

    /** 当前登录用户（assignee 过滤）。 */
    private Long userId;

    /** 非系统管理员传当前用户 ID，限定为项目成员；系统管理员传 null 表示不限。 */
    private Long memberUserId;

    /** 状态类别（todo/doing/done/canceled）；空 = 不限。 */
    private List<String> stateCategories;

    /** true = 仅未完成且已逾期。 */
    private boolean overdue;

    /** true = 仅今天到期（未完成）。 */
    private boolean dueToday;

    /** 项目 key 过滤；空 = 全部项目。 */
    private String projectKey;

    /** 关键字（title / item_key 的 ILIKE，已转义 LIKE 通配符）。 */
    private String q;

    /** updatedAt / priority / dueDate / itemKey。 */
    private String sortField;

    /** asc / desc。 */
    private String sortDirection;

    /** 计算「今天」用的业务日期（Asia/Shanghai）。 */
    private LocalDate today;

    private int limit;

    private long offset;
}
