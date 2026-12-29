// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;

/**
 * 看板响应（FR-BOARD-01 ~ 03）。
 *
 * @param states 项目状态列（按 sort、id 升序）
 * @param lanes  泳道；{@code swimlane=none} 时为单个 {@code key=null, name="全部"} 的泳道
 */
public record BoardResponse(List<BoardState> states, List<BoardLane> lanes) {

    /**
     * 看板状态列。
     */
    public record BoardState(long id, String name, String category, int sort) {
    }

    /**
     * 泳道：负责人 / 模块 / 全部。
     *
     * @param key           负责人 ID 或模块名；未指派/未指派模块为 "none"；全部泳道为 null
     * @param name          展示名
     * @param avatarUrl     负责人头像（模块/全部泳道为 null）
     * @param total         泳道内未删除工作项总数（筛选后）
     * @param done          其中 done 类别数
     * @param estimateHours 预估工时合计（null 视为 0）
     * @param columns       每个状态一列
     */
    public record BoardLane(String key, String name, String avatarUrl, int total, int done,
            BigDecimal estimateHours, List<BoardColumn> columns) {
    }

    /**
     * 看板列。
     *
     * @param stateId   状态 ID（字符串输出）
     * @param items     列内工作项（按当前排序，最多 200 条）
     * @param truncated 超过 200 条被截断时为 true；未截断时字段不输出
     */
    public record BoardColumn(long stateId, List<WorkItemResponse> items,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean truncated) {
    }
}