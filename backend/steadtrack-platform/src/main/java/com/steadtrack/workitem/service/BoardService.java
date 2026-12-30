// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.workitem.domain.WorkItemQuery;
import com.steadtrack.workitem.domain.WorkItemViewRow;
import com.steadtrack.workitem.dto.BoardResponse;
import com.steadtrack.workitem.dto.WorkItemResponse;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 看板查询（FR-BOARD-01 ~ 03）：按状态分列、按负责人/模块分泳道、列内排序。
 *
 * <p>筛选参数与列表共用（{@link WorkItemFilterParser#parseBoard}）；归档项目可读。
 * 每列最多 200 条，超出截断并标记 {@code truncated=true}；泳道 total/done/estimateHours
 * 仍按筛选后的全量数据统计。</p>
 */
@Service
public class BoardService {

    private static final int MAX_COLUMN_ITEMS = 200;
    private static final String NONE_KEY = "none";

    private final WorkItemMapper workItemMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final WorkItemQueryService queryService;

    public BoardService(WorkItemMapper workItemMapper,
            WorkflowStateMapper workflowStateMapper,
            WorkItemQueryService queryService) {
        this.workItemMapper = workItemMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.queryService = queryService;
    }

    /**
     * 看板数据。
     *
     * @param swimlane none / assignee / module
     */
    public BoardResponse board(String projectKey, WorkItemQuery query, String swimlane) {
        Project project = queryService.requireProject(projectKey);
        queryService.requireMember(project);
        query.setProjectId(project.getId());

        List<WorkflowState> states = workflowStateMapper.findByProjectId(project.getId());
        if (query.getStateIds() != null && !query.getStateIds().isEmpty()) {
            // 状态筛选：只保留选中的状态列（列内数据已由 SQL 过滤）。
            Set<Long> selected = new HashSet<>(query.getStateIds());
            states = states.stream()
                    .filter(state -> selected.contains(state.getId()))
                    .toList();
        }
        List<WorkItemViewRow> rows = workItemMapper.listForBoard(query);

        List<BoardResponse.BoardState> stateViews = states.stream()
                .map(state -> new BoardResponse.BoardState(
                        state.getId(), state.getName(), state.getCategory(),
                        state.getSort() == null ? 0 : state.getSort()))
                .toList();

        Map<String, List<WorkItemViewRow>> groups = group(rows, swimlane);
        List<BoardResponse.BoardLane> lanes = new ArrayList<>();
        for (Map.Entry<String, List<WorkItemViewRow>> entry : groups.entrySet()) {
            lanes.add(toLane(entry.getKey(), entry.getValue(), states, swimlane));
        }
        sortLanes(lanes, swimlane);
        return new BoardResponse(stateViews, lanes);
    }

    // ------------------------------------------------------------------
    // 分组
    // ------------------------------------------------------------------

    private static Map<String, List<WorkItemViewRow>> group(List<WorkItemViewRow> rows,
            String swimlane) {
        Map<String, List<WorkItemViewRow>> groups = new LinkedHashMap<>();
        if ("assignee".equals(swimlane)) {
            for (WorkItemViewRow row : rows) {
                String key = row.getAssigneeId() == null
                        ? NONE_KEY : String.valueOf(row.getAssigneeId());
                groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
            }
        } else if ("module".equals(swimlane)) {
            for (WorkItemViewRow row : rows) {
                String key = row.getModule() == null || row.getModule().isBlank()
                        ? NONE_KEY : row.getModule();
                groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
            }
        } else {
            groups.put("", rows);
        }
        return groups;
    }

    private static void sortLanes(List<BoardResponse.BoardLane> lanes, String swimlane) {
        if ("none".equals(swimlane) || lanes.size() <= 1) {
            return;
        }
        Comparator<BoardResponse.BoardLane> comparator = Comparator
                .comparing((BoardResponse.BoardLane lane) -> NONE_KEY.equals(lane.key()))
                .thenComparing(lane -> lane.name() == null ? "" : lane.name(),
                        String.CASE_INSENSITIVE_ORDER)
                .thenComparing(lane -> lane.key() == null ? "" : lane.key());
        lanes.sort(comparator);
    }

    // ------------------------------------------------------------------
    // 泳道/列
    // ------------------------------------------------------------------

    private BoardResponse.BoardLane toLane(String groupKey, List<WorkItemViewRow> rows,
            List<WorkflowState> states, String swimlane) {
        String key;
        String name;
        String avatarUrl = null;
        if ("none".equals(swimlane)) {
            key = null;
            name = "全部";
        } else if ("assignee".equals(swimlane)) {
            key = groupKey;
            WorkItemViewRow first = rows.get(0);
            if (NONE_KEY.equals(groupKey)) {
                name = "未指派";
            } else {
                name = first.getAssigneeName() == null
                        ? "用户 " + groupKey : first.getAssigneeName();
                avatarUrl = first.getAssigneeAvatarUrl();
            }
        } else {
            key = groupKey;
            name = NONE_KEY.equals(groupKey) ? "未指派模块" : groupKey;
        }

        int total = rows.size();
        int done = (int) rows.stream()
                .filter(row -> "done".equals(row.getStateCategory()))
                .count();
        BigDecimal estimateHours = rows.stream()
                .map(WorkItemViewRow::getEstimateHours)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        List<BoardResponse.BoardColumn> columns = new ArrayList<>(states.size());
        for (WorkflowState state : states) {
            List<WorkItemViewRow> columnRows = rows.stream()
                    .filter(row -> Objects.equals(row.getStateId(), state.getId()))
                    .toList();
            boolean truncated = columnRows.size() > MAX_COLUMN_ITEMS;
            List<WorkItemViewRow> limited = columnRows.stream()
                    .limit(MAX_COLUMN_ITEMS)
                    .toList();
            // 父链批量填充（STEADTRACK-18），整列一次最多 maxDepth 次 IN 查询。
            List<WorkItemResponse> items = queryService.toResponses(limited);
            columns.add(new BoardResponse.BoardColumn(state.getId(), items,
                    truncated ? Boolean.TRUE : null));
        }
        return new BoardResponse.BoardLane(key, name, avatarUrl, total, done, estimateHours,
                columns);
    }
}