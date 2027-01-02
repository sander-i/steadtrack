// SPDX-License-Identifier: MIT
package com.steadtrack.project.dto;

/**
 * 迭代关联工作项摘要。
 */
public record IterationWorkItemSummary(
        long id,
        String itemKey,
        String title,
        String type) {
}
