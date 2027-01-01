// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;

/**
 * 新建迭代（设计 §4.4）。
 *
 * @param name       迭代名称，项目内唯一，1–64 字符
 * @param goal       迭代目标，可空，≤512 字符
 * @param status     阶段状态，可空（缺省 DEV 或首个启用阶段）
 * @param baseBranch 基线分支，可空；项目绑定仓库时必填且必须存在
 * @param itemIds    关联工作项 ID，可空；可包含需求本身或任务/子需求
 * @param startDate  开始日期，可空
 * @param endDate    结束日期，可空；与开始日期同时存在时不得早于开始日期
 * @param sort       排序，可空（缺省 0）
 */
public record IterationCreateRequest(
        @NotBlank(message = "迭代名称不能为空")
        @Size(max = 64, message = "迭代名称过长")
        String name,

        @Size(max = 512, message = "迭代目标过长") String goal,

        String status,

        @Size(max = 255, message = "基线分支名称过长") String baseBranch,

        List<Long> itemIds,

        LocalDate startDate,

        LocalDate endDate,

        Integer sort) {
}
