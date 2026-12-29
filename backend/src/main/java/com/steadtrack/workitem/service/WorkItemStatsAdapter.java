// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.project.api.WorkItemStatsPort;
import com.steadtrack.workitem.domain.GroupItemCountRow;
import com.steadtrack.workitem.domain.ProjectItemCountRow;
import com.steadtrack.workitem.domain.StateItemCountRow;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * {@link WorkItemStatsPort} 的只读实现：替代 P2 在 {@code project} 模块内直接查询
 * {@code work_item} 的临时做法（架构设计 §4.1 模块依赖方向）。
 */
@Service
public class WorkItemStatsAdapter implements WorkItemStatsPort {

    private final WorkItemMapper workItemMapper;

    public WorkItemStatsAdapter(WorkItemMapper workItemMapper) {
        this.workItemMapper = workItemMapper;
    }

    @Override
    public long countByStateId(long stateId) {
        return workItemMapper.countByStateId(stateId);
    }

    @Override
    public Map<Long, Long> stateItemCounts(long projectId) {
        Map<Long, Long> result = new HashMap<>();
        for (StateItemCountRow row : workItemMapper.stateItemCounts(projectId)) {
            result.put(row.getStateId(), row.getItemCount() == null ? 0L : row.getItemCount());
        }
        return result;
    }

    @Override
    public Map<Long, ProjectItemCounts> countsByProjectIds(Collection<Long> projectIds) {
        if (projectIds == null || projectIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, ProjectItemCounts> result = new HashMap<>();
        for (ProjectItemCountRow row : workItemMapper.countsByProjectIds(projectIds)) {
            result.put(row.getProjectId(), new ProjectItemCounts(
                    row.getItemCount() == null ? 0 : row.getItemCount().intValue(),
                    row.getDoneItemCount() == null ? 0 : row.getDoneItemCount().intValue()));
        }
        return result;
    }

    @Override
    public Map<Long, ProjectItemCounts> countsByIterationIds(Collection<Long> iterationIds) {
        if (iterationIds == null || iterationIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, ProjectItemCounts> result = new HashMap<>();
        for (GroupItemCountRow row : workItemMapper.countsByIterationIds(iterationIds)) {
            result.put(row.getIterationId(), toCounts(row));
        }
        return result;
    }

    @Override
    public Map<Long, ProjectItemCounts> countsByMilestoneIds(Collection<Long> milestoneIds) {
        if (milestoneIds == null || milestoneIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, ProjectItemCounts> result = new HashMap<>();
        for (GroupItemCountRow row : workItemMapper.countsByMilestoneIds(milestoneIds)) {
            result.put(row.getMilestoneId(), toCounts(row));
        }
        return result;
    }

    private static ProjectItemCounts toCounts(GroupItemCountRow row) {
        return new ProjectItemCounts(
                row.getItemCount() == null ? 0 : row.getItemCount().intValue(),
                row.getDoneItemCount() == null ? 0 : row.getDoneItemCount().intValue());
    }
}