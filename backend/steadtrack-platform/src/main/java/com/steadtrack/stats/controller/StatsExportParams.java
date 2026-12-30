// SPDX-License-Identifier: MIT
package com.steadtrack.stats.controller;

import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/**
 * CSV 导出查询参数（FR-EXPORT-01）。
 *
 * <p>{@code type} 的第一个非空值选择导出类型（monthly/annual/items）；
 * 对 items 导出，额外的 {@code type} 值（重复 key）以及 {@code itemType}
 * 作为工作项类型筛选，从而兼容列表接口「重复 key / 逗号分隔」的用法。
 * 其余字段与 {@code WorkItemQueryParams} 同名，复用
 * {@code WorkItemFilterParser} 的校验与排序语义。</p>
 */
@Getter
@Setter
public class StatsExportParams {

    /** 导出类型 + （items 时）额外的工作项类型筛选。 */
    private List<String> type;

    /** 工作项类型筛选别名（items 导出）。 */
    private List<String> itemType;

    private String project;

    private String year;

    private String month;

    private List<String> state;

    private List<String> assignee;

    /** 迭代筛选（M3-2 §4.6），与列表参数同名同语义。 */
    private List<String> iteration;

    /** 里程碑筛选（M3-2 §4.6），与列表参数同名同语义。 */
    private List<String> milestone;

    private List<String> module;

    private List<String> priority;

    private List<String> label;

    private String q;

    private String createdFrom;

    private String createdTo;

    private String dueFrom;

    private String dueTo;

    private Boolean overdue;

    private String sort;

    /**
     * 导出类型：{@code type} 的第一个非空值（支持逗号分隔，取第一段）；缺失返回 {@code null}。
     */
    public String exportType() {
        if (type == null) {
            return null;
        }
        for (String value : type) {
            if (value != null && !value.isBlank()) {
                String trimmed = value.trim();
                int comma = trimmed.indexOf(',');
                String first = comma < 0 ? trimmed : trimmed.substring(0, comma).trim();
                if (!first.isEmpty()) {
                    return first;
                }
            }
        }
        return null;
    }

    /**
     * 转成工作项筛选参数：排除用于选择导出类型的第一个 {@code type} 段，
     * 其余段（含逗号分隔的剩余部分）作为工作项类型筛选。
     */
    public MultiValueMap<String, String> toItemFilterMap() {
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        boolean exportTypeConsumed = false;
        if (type != null) {
            for (String value : type) {
                if (value == null || value.isBlank()) {
                    continue;
                }
                for (String part : value.split(",")) {
                    String trimmed = part.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    if (!exportTypeConsumed) {
                        exportTypeConsumed = true;
                        continue;
                    }
                    params.add("type", trimmed);
                }
            }
        }
        addAll(params, "type", itemType);
        addAll(params, "state", state);
        addAll(params, "assignee", assignee);
        addAll(params, "iteration", iteration);
        addAll(params, "milestone", milestone);
        addAll(params, "module", module);
        addAll(params, "priority", priority);
        addAll(params, "label", label);
        add(params, "q", q);
        add(params, "createdFrom", createdFrom);
        add(params, "createdTo", createdTo);
        add(params, "dueFrom", dueFrom);
        add(params, "dueTo", dueTo);
        add(params, "overdue", overdue == null ? null : overdue.toString());
        add(params, "sort", sort);
        return params;
    }

    private static void add(MultiValueMap<String, String> params, String name, String value) {
        if (value != null && !value.isBlank()) {
            params.add(name, value);
        }
    }

    private static void addAll(MultiValueMap<String, String> params, String name,
            List<String> values) {
        if (values == null) {
            return;
        }
        for (String value : values) {
            add(params, name, value);
        }
    }
}