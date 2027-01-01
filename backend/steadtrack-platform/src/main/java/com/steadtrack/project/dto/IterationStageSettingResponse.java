// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import java.util.List;

/**
 * 项目级迭代阶段开关响应（固定七阶段顺序）。
 *
 * @param version 乐观锁版本号（ETag）
 * @param stages  固定顺序的阶段列表
 */
public record IterationStageSettingResponse(
        long version,
        List<Stage> stages) {

    /**
     * 单个阶段开关。
     *
     * @param stageCode 阶段代码
     * @param label     中文标签
     * @param order     固定展示顺序（1 起始）
     * @param enabled   是否启用
     */
    public record Stage(
            String stageCode,
            String label,
            int order,
            boolean enabled) {
    }
}
