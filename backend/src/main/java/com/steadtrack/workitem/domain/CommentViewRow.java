// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 评论列表查询行：评论字段 + 作者昵称/头像（JOIN {@code app_user}）。
 */
@Getter
@Setter
public class CommentViewRow {

    private Long id;

    private Long itemId;

    private Long authorId;

    private String authorName;

    private String authorAvatarUrl;

    private String body;

    private OffsetDateTime editedAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;

    private OffsetDateTime deletedAt;
}