// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/**
 * 列表/看板查询参数（FR-ITEM-09/10、FR-BOARD）。
 *
 * <p>用显式 POJO 而非 {@code @RequestParam MultiValueMap}：后者会让 springdoc
 * 把 Spring 内部类型写进 OpenAPI，且无法为每个筛选参数生成文档。这里由 Spring
 * 绑定重复 query key 到 List，再转换成 {@link MultiValueMap} 交给
 * {@code WorkItemFilterParser}（保持逗号分隔与非法值校验的单一入口）。</p>
 */
@Getter
@Setter
public class WorkItemQueryParams {

    private List<String> type;

    private List<String> state;

    private List<String> assignee;

    /** 迭代筛选（M3-2 §4.6）：多值 OR，{@code none} 表示未归属迭代。 */
    private List<String> iteration;

    /** 里程碑筛选（M3-2 §4.6）：多值 OR，{@code none} 表示未关联里程碑。 */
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

    /** true = 只看待验证 BUG；false = 排除待验证（STEADTRACK-20）。 */
    private Boolean pendingVerification;

    private String sort;

    private Integer page;

    private Integer size;

    /** 仅看板使用：none / assignee / module。 */
    private String swimlane;

    /**
     * 转成解析器使用的多值 Map；空值不写入。
     */
    public MultiValueMap<String, String> toMultiValueMap() {
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        addAll(params, "type", type);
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
        add(params, "pendingVerification",
                pendingVerification == null ? null : pendingVerification.toString());
        add(params, "sort", sort);
        add(params, "page", page == null ? null : page.toString());
        add(params, "size", size == null ? null : size.toString());
        add(params, "swimlane", swimlane);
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