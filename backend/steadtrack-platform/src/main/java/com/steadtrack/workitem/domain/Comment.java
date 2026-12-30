// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 评论实体（表 {@code comment}，V1，FR-ITEM-06）。
 *
 * <p>软删除由显式 SQL 处理：列表包含已删除行（前端显示占位），
 * 正文在已删除时由服务层置空。时间列取数据库默认值。</p>
 */
@Getter
@Setter
@TableName("comment")
public class Comment {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long itemId;

    private Long authorId;

    private String body;

    /** 首次编辑时间；非空表示已编辑（后续编辑保留首次值）。 */
    private OffsetDateTime editedAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;

    private OffsetDateTime deletedAt;
}