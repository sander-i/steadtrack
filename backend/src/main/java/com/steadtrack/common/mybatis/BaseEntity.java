// SPDX-License-Identifier: MIT
package com.steadtrack.common.mybatis;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.Version;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 业务实体公共字段：主键、审计时间、软删除时间、乐观锁版本。
 *
 * <p>时间列统一使用 {@link OffsetDateTime} 映射 PostgreSQL {@code timestamptz}，
 * createdAt/updatedAt 由 {@link MetaObjectHandlerImpl} 自动填充。</p>
 */
@Getter
@Setter
public abstract class BaseEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField(fill = FieldFill.INSERT)
    private OffsetDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private OffsetDateTime updatedAt;

    private OffsetDateTime deletedAt;

    @Version
    private Long version;
}