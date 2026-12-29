// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.Size;

/**
 * 更新项目基本信息（PATCH）。所有字段可空，null 表示不改。
 *
 * <p>{@code ownerId} 变更时服务层同步成员角色：新负责人设为 OWNER，
 * 旧负责人若原本是 OWNER 则降为 MEMBER。</p>
 *
 * @param name        项目名称
 * @param description 项目描述；空串表示清空
 * @param ownerId     新负责人用户 ID
 * @param bugVerificationFourEyes BUG 验收四眼原则；false 允许修复人自验（STEADTRACK-20）
 */
public record ProjectUpdateRequest(
        @Size(max = 128, message = "项目名称过长") String name,

        String description,

        Long ownerId,

        Boolean bugVerificationFourEyes) {
}
