// SPDX-License-Identifier: MIT
package com.steadtrack.project.api;

import java.util.Collection;
import java.util.List;

/**
 * 迭代关联工作项查询/校验端口：由 workitem 模块提供只读实现，
 * 避免 project 模块直接依赖 workitem 模块实现类（架构设计 §4.1）。
 */
public interface WorkItemLinkPort {

    /**
     * 查询当前项目下指定 ID 的未删除工作项摘要（用于挂载校验）。
     */
    List<ItemSummary> findActiveItems(long projectId, Collection<Long> itemIds);

    /**
     * 查询迭代已挂载的未删除工作项摘要。
     */
    List<ItemSummary> findMountedItems(long projectId, long iterationId);

    /**
     * 工作项摘要。
     */
    record ItemSummary(long id, String itemKey, String title, String type) {
    }
}
