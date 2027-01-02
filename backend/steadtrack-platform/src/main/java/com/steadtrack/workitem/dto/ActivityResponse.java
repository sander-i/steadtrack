// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.time.OffsetDateTime;

/**
 * 动态条目（项目概览 / 工作台）。
 *
 * @param id        事件 ID（字符串）
 * @param itemKey   工作项编号
 * @param itemTitle 工作项标题快照（当前标题）
 * @param projectKey 项目 key
 * @param projectName 项目名称
 * @param field     变更字段
 * @param oldValue  旧值（文本）
 * @param newValue  新值（文本）
 * @param actorId   操作人 ID（字符串，可空）
 * @param actorName 操作人昵称
 * @param at        发生时间
 */
public record ActivityResponse(
        long id,
        String itemKey,
        String itemTitle,
        String projectKey,
        String projectName,
        String field,
        String oldValue,
        String newValue,
        Long actorId,
        String actorName,
        OffsetDateTime at) {
}