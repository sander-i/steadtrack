// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.workitem.dto.BoardResponse;
import com.steadtrack.workitem.service.BoardService;
import com.steadtrack.workitem.service.WorkItemFilterParser;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 看板接口（FR-BOARD-01 ~ 03）：按状态分列，泳道按负责人/模块。
 *
 * <p>复用列表筛选参数（type/assignee/module/priority/label/q/overdue/日期区间）；
 * 归档项目可读（只读）。</p>
 */
@RestController
public class BoardController {

    private final BoardService boardService;

    public BoardController(BoardService boardService) {
        this.boardService = boardService;
    }

    @GetMapping("/api/v1/projects/{key}/board")
    @PreAuthorize("@perm.has(#key, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<BoardResponse> board(@PathVariable("key") String key,
            @ParameterObject WorkItemQueryParams params) {
        WorkItemFilterParser.BoardQuery query =
                WorkItemFilterParser.parseBoard(params.toMultiValueMap());
        return ApiResponse.ok(boardService.board(key, query.filter(), query.swimlane()));
    }
}