// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 项目 / 跨项目动态查询行（M6）：最近的工作项事件 + 项目与工作项展示字段。
 */
@Getter
@Setter
public class ActivityRow {

    private Long id;

    private String itemKey;

    private String itemTitle;

    private String projectKey;

    private String projectName;

    private String field;

    private String oldValue;

    private String newValue;

    private Long actorId;

    private String actorName;

    private OffsetDateTime at;
}