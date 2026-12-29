// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 项目实体（表 {@code project}，V1）。
 *
 * <p>本表没有 {@code version} 列，因此不继承 {@code BaseEntity}；
 * {@code deleted_at} 软删除由业务 SQL 显式过滤。</p>
 */
@Getter
@Setter
@TableName("project")
public class Project {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 项目 key，2–10 位大写字母，全局唯一。 */
    private String key;

    private String name;

    private String description;

    private Long ownerId;

    /** {@link ProjectStatus} 名称：ACTIVE / ARCHIVED。 */
    private String status;

    /** 工作项取号计数器（P3 使用），创建时为 0。 */
    private Long seqCounter;

    /**
     * BUG 验收四眼原则（V12 / STEADTRACK-20）：true（默认）禁止修复人自验。
     */
    private Boolean bugVerificationFourEyes;

    private OffsetDateTime archivedAt;

    @TableField(fill = FieldFill.INSERT)
    private OffsetDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private OffsetDateTime updatedAt;

    private OffsetDateTime deletedAt;

    public boolean isArchived() {
        return ProjectStatus.ARCHIVED.name().equals(status);
    }
}
