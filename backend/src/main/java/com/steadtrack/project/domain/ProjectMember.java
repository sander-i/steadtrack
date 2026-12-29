// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 项目成员实体（表 {@code project_member}，V1）。
 *
 * <p>复合主键 {@code (project_id, user_id)}：不使用 MyBatis-Plus {@code BaseMapper}
 * 的按 id 方法，读写全部走显式 SQL。</p>
 */
@Getter
@Setter
@TableName("project_member")
public class ProjectMember {

    private Long projectId;

    private Long userId;

    /** {@link com.steadtrack.common.security.ProjectRole} 名称：ADMIN / OWNER / MEMBER / VIEWER。 */
    private String role;

    @TableField(fill = FieldFill.INSERT)
    private OffsetDateTime createdAt;
}
