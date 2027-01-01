// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.util.List;

/**
 * 更新项目级迭代阶段开关请求。
 *
 * <p>{@code stages} 可只包含需要修改的阶段；未出现的阶段保持原值。
 * 更新后必须至少有一个阶段处于启用状态。</p>
 *
 * @param stages 阶段开关变更列表
 */
public record UpdateIterationStageSettingsRequest(
        List<StageToggle> stages) {

    /**
     * 单个阶段开关变更。
     *
     * @param stageCode 阶段代码（七阶段之一）
     * @param enabled   是否启用
     */
    public record StageToggle(
            String stageCode,
            Boolean enabled) {
    }
}
