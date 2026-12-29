// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 项目工作项计数行（{@code group by project_id}，只统计未删除）。
 */
@Getter
@Setter
public class ProjectItemCountRow {

    private Long projectId;

    private Long itemCount;

    private Long doneItemCount;
}