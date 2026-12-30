// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 编辑评论请求（FR-ITEM-06）：仅作者本人在创建后 5 分钟内可编辑。
 *
 * @param body Markdown 正文，trim 后 1–10000 字
 */
public record CommentUpdateRequest(String body) {
}