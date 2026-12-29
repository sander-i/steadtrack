// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.time.OffsetDateTime;

/**
 * 工作项事件响应（前端事件时间线用）。
 *
 * @param id       事件 ID（字符串）
 * @param field    字段名/事件类型
 * @param oldValue 旧值（文本化，可空）
 * @param newValue 新值（文本化，可空）
 * @param actorId  操作人 ID（字符串）
 * @param actorName 操作人昵称
 * @param at       发生时间
 */
public record WorkItemEventResponse(
        long id,
        String field,
        String oldValue,
        String newValue,
        long actorId,
        String actorName,
        OffsetDateTime at) {
}