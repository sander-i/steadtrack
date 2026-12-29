// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.util.List;

/**
 * 工作项筛选项候选（模块 / 标签），只统计项目内未删除工作项。
 *
 * <p>两个维度均按 {@code count DESC, value ASC} 排序，各自最多 100 个值。</p>
 */
public record WorkItemFacetsResponse(List<FacetValue> modules, List<FacetValue> labels) {
}
