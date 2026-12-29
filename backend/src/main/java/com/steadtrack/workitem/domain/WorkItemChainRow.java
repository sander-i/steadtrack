// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 父链批量查询行（STEADTRACK-18）：只取上溯需要的字段，避免加载整行。
 */
@Getter
@Setter
public class WorkItemChainRow {

    private Long id;

    private String itemKey;

    private String title;

    private String type;

    private Long parentId;
}
