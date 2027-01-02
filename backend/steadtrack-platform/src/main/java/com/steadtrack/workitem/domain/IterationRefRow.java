// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 工作项（含后代）关联的去重迭代摘要查询行。
 */
@Getter
@Setter
public class IterationRefRow {

    private Long id;

    private String name;

    private String status;

    private String baseBranch;
}
