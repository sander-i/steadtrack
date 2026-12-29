// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 模块 / 标签取值计数行（facets 查询，{@code value} + {@code item_count}）。
 */
@Getter
@Setter
public class FacetCountRow {

    private String value;

    private Long itemCount;
}
