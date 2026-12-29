// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.util.List;

/**
 * 全局搜索响应（M6 / 设计 §8.1）：工作项 + 项目两组结果。
 *
 * <p>只返回当前用户可见的数据：非系统管理员受项目成员关系约束；
 * 已归档项目与已删除工作项不参与搜索。</p>
 */
public record SearchResponse(List<WorkItemResponse> workItems, List<SearchProjectItem> projects) {

    public SearchResponse {
        workItems = workItems == null ? List.of() : List.copyOf(workItems);
        projects = projects == null ? List.of() : List.copyOf(projects);
    }
}
