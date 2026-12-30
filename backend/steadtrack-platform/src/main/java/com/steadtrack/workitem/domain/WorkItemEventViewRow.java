// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 事件分页查询行：事件字段 + 操作人昵称（JOIN {@code app_user}）。
 */
@Getter
@Setter
public class WorkItemEventViewRow {

    private Long id;

    private String field;

    private String oldValue;

    private String newValue;

    private Long actorId;

    private String actorName;

    private OffsetDateTime at;
}