// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.time.OffsetDateTime;

/**
 * 项目响应（前端已确认契约）。
 *
 * <p>{@code id} / {@code ownerId} 为 {@code long}，按全局 Jackson 规则序列化为字符串；
 * 三个计数字段用 {@code int}，序列化为 JSON 数字。</p>
 *
 * @param id            项目 ID（字符串）
 * @param key           项目 key
 * @param name          项目名称
 * @param description   项目描述
 * @param ownerId       负责人用户 ID（字符串）
 * @param ownerName     负责人昵称（displayName）
 * @param ownerAvatarUrl 负责人头像，可空
 * @param status        ACTIVE / ARCHIVED
 * @param bugVerificationFourEyes BUG 验收四眼原则（STEADTRACK-20）
 * @param archivedAt    归档时间，未归档为 null
 * @param createdAt     创建时间
 * @param updatedAt     更新时间
 * @param memberCount   项目成员数（JSON 数字）
 * @param itemCount     未删除工作项数（JSON 数字）
 * @param doneItemCount 未删除且处于 done 类别的工作项数（JSON 数字）
 */
public record ProjectResponse(
        long id,
        String key,
        String name,
        String description,
        long ownerId,
        String ownerName,
        String ownerAvatarUrl,
        String status,
        boolean bugVerificationFourEyes,
        OffsetDateTime archivedAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        int memberCount,
        int itemCount,
        int doneItemCount) {
}
