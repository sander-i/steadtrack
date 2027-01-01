// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 工作项关联迭代摘要。
 */
public record IterationRefResponse(
        long id,
        String name,
        String status,
        String baseBranch) {
}
