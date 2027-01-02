// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;

/**
 * 更新迭代（PATCH）。所有字段可空，null 表示不改。
 *
 * <p>与 {@code StateUpdateRequest} 保持同一语义：PATCH 只改出现的字段。
 * 清空 {@code goal} 请传空字符串（服务层 trim 后存 NULL）。
 * {@code itemIds} 出现时替换该迭代的关联工作项集合。</p>
 *
 * @param name       新名称
 * @param goal       新目标
 * @param status     新阶段；只能选择已启用阶段（当前所在禁用阶段可停留或迁出）
 * @param baseBranch 新基线分支；项目绑定仓库时必填且必须存在
 * @param itemIds    新关联工作项 ID 列表
 * @param startDate  新开始日期
 * @param endDate    新结束日期
 * @param sort       新排序
 */
public record IterationUpdateRequest(
        @Size(max = 64, message = "迭代名称过长") String name,

        @Size(max = 512, message = "迭代目标过长") String goal,

        String status,

        @Size(max = 255, message = "基线分支名称过长") String baseBranch,

        List<Long> itemIds,

        LocalDate startDate,

        LocalDate endDate,

        Integer sort) {
}
