// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 迭代关联工作项摘要查询行。
 */
@Getter
@Setter
public class WorkItemLinkRow {

    private Long id;

    private String itemKey;

    private String title;

    private String type;
}
