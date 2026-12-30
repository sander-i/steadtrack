// SPDX-License-Identifier: MIT
package com.steadtrack.user.domain;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 用户实体（表 {@code app_user}，V1 + V6）。
 *
 * <p>注意：本表没有 {@code version} 列，因此不继承 {@code BaseEntity}。</p>
 */
@Getter
@Setter
@TableName("app_user")
public class AppUser {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String username;

    private String usernameLower;

    private String passwordHash;

    private String displayName;

    private String email;

    private String avatarUrl;

    /** {@link UserStatus} 名称：ACTIVE / DISABLED。 */
    private String status;

    private Boolean systemAdmin;

    /** 令牌纪元（V6，D-06）：递增使该用户全部 access token 失效。 */
    private Integer tokenEpoch;

    private OffsetDateTime lastLoginAt;

    @TableField(fill = FieldFill.INSERT)
    private OffsetDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private OffsetDateTime updatedAt;

    private OffsetDateTime deletedAt;

    public boolean isActive() {
        return UserStatus.ACTIVE.name().equals(status) && deletedAt == null;
    }

    public int epochOrZero() {
        return tokenEpoch == null ? 0 : tokenEpoch;
    }
}
