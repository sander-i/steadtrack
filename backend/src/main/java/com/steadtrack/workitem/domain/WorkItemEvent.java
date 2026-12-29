// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 工作项事件（表 {@code work_item_event}，V1）：只追加，唯一事实源。
 *
 * <p>{@code at} 由数据库默认值 {@code clock_timestamp()} 生成（微秒精度），
 * 插入时不传；排序统一 {@code ORDER BY at, id}。</p>
 */
@Getter
@Setter
@TableName("work_item_event")
public class WorkItemEvent {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long itemId;

    /** 字段名（数据库列名）或生命周期事件：created / deleted / restored。 */
    private String field;

    private String oldValue;

    private String newValue;

    private Long actorId;

    private OffsetDateTime at;
}