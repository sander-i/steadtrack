// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 新建状态配置（FR-PROJ-03）。
 *
 * @param name     状态名，项目内唯一
 * @param category 类别，只能 todo / doing / done / canceled
 * @param sort     看板列顺序，可空（缺省 0）
 * @param verification 是否 BUG 验收状态（仅 doing 类别可标记，STEADTRACK-20）
 */
public record StateCreateRequest(
        @NotBlank(message = "状态名称不能为空")
        @Size(max = 32, message = "状态名称过长")
        String name,

        @NotBlank(message = "category 不能为空") String category,

        Integer sort,

        Boolean verification) {
}
