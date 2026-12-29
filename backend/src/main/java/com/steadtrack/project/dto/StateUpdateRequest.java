// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.Size;

/**
 * 更新状态配置（PATCH）。所有字段可空，null 表示不改。
 *
 * <p>{@code category} 仅为「不可修改」检测而保留：请求体若携带且与现值不同，
 * 返回 3024（ADR-09：类别变更会让历史区间类别漂移）。</p>
 *
 * @param name     新名称
 * @param sort     新排序
 * @param active   启用/停用（停用而非删除）
 * @param category 仅用于检测非法修改，不允许变更
 * @param verification 是否 BUG 验收状态（仅 doing 类别可标记，STEADTRACK-20）
 */
public record StateUpdateRequest(
        @Size(max = 32, message = "状态名称过长") String name,

        Integer sort,

        Boolean active,

        String category,

        Boolean verification) {
}
