// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.time.OffsetDateTime;

/**
 * 评论响应（前端契约固定）。
 *
 * @param id                评论 ID（字符串）
 * @param itemKey           所属工作项编号
 * @param authorId          作者 ID（字符串）
 * @param authorName        作者昵称
 * @param authorAvatarUrl   作者头像
 * @param body              正文；已删除时为空字符串
 * @param edited            是否已编辑（由 editedAt 非空推导）
 * @param editedAt          首次编辑时间
 * @param createdAt         创建时间
 * @param updatedAt         更新时间
 * @param deleted           是否已软删
 * @param deletedAt         软删时间
 * @param editable          当前用户「现在」是否可编辑（作者 + 未删 + 5 分钟内）
 */
public record CommentResponse(
        long id,
        String itemKey,
        long authorId,
        String authorName,
        String authorAvatarUrl,
        String body,
        boolean edited,
        OffsetDateTime editedAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        boolean deleted,
        OffsetDateTime deletedAt,
        boolean editable) {
}