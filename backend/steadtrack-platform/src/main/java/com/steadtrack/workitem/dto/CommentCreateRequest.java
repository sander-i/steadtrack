// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 创建评论请求（FR-ITEM-06）。
 *
 * @param body Markdown 正文，trim 后 1–10000 字
 */
public record CommentCreateRequest(String body) {
}