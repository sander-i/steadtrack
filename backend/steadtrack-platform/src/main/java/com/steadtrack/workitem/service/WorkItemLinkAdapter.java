// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.project.api.WorkItemLinkPort;
import com.steadtrack.workitem.domain.WorkItemLinkRow;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.util.Collection;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * {@link WorkItemLinkPort} 的只读实现。
 */
@Service
public class WorkItemLinkAdapter implements WorkItemLinkPort {

    private final WorkItemMapper workItemMapper;

    public WorkItemLinkAdapter(WorkItemMapper workItemMapper) {
        this.workItemMapper = workItemMapper;
    }

    @Override
    public List<ItemSummary> findActiveItems(long projectId, Collection<Long> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) {
            return List.of();
        }
        return workItemMapper.findActiveLinkRows(projectId, itemIds).stream()
                .map(WorkItemLinkAdapter::toSummary)
                .toList();
    }

    @Override
    public List<ItemSummary> findMountedItems(long projectId, long iterationId) {
        return workItemMapper.findMountedLinkRows(projectId, iterationId).stream()
                .map(WorkItemLinkAdapter::toSummary)
                .toList();
    }

    private static ItemSummary toSummary(WorkItemLinkRow row) {
        return new ItemSummary(row.getId(), row.getItemKey(), row.getTitle(), row.getType());
    }
}
