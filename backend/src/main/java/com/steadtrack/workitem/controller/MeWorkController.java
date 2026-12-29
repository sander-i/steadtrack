// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Paging;
import com.steadtrack.workitem.dto.ActivityResponse;
import com.steadtrack.workitem.dto.MyWorkSummaryResponse;
import com.steadtrack.workitem.dto.WorkItemResponse;
import com.steadtrack.workitem.service.MyWorkFilterParser;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 「我的工作」跨项目接口（M6 / 设计 §7.1、§7.2、§11）。
 *
 * <p>只依赖登录身份，不做项目级 {@code @PreAuthorize}：可见范围在 SQL 中
 * 按项目成员关系（系统管理员例外）收敛。</p>
 */
@RestController
public class MeWorkController {

    private final WorkItemQueryService queryService;

    public MeWorkController(WorkItemQueryService queryService) {
        this.queryService = queryService;
    }

    /**
     * 跨项目工作项列表：默认「指派给我」，支持状态类别 / 逾期 / 今日到期 /
     * 项目 / 关键字 / 排序 / 分页。
     */
    @GetMapping("/api/v1/me/work-items")
    public ApiResponse<PageResult<WorkItemResponse>> myWork(
            @RequestParam(required = false) List<String> stateCategory,
            @RequestParam(required = false) Boolean overdue,
            @RequestParam(required = false) Boolean due,
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        MyWorkFilterParser.ListQuery parsed = MyWorkFilterParser.parse(
                stateCategory, overdue, due, project, q, sort, page, size);
        return ApiResponse.ok(queryService.myWork(principal, parsed));
    }

    /**
     * 工作台摘要：待处理 / 逾期 / 今日到期。
     */
    @GetMapping("/api/v1/me/summary")
    public ApiResponse<MyWorkSummaryResponse> summary(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(queryService.summary(principal));
    }

    /**
     * 跨项目动态：最近工作项事件，按项目成员关系过滤。
     */
    @GetMapping("/api/v1/me/activity")
    public ApiResponse<List<ActivityResponse>> activity(
            @RequestParam(defaultValue = "10") int limit,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        int safeLimit = Paging.size(limit, 50);
        return ApiResponse.ok(queryService.myActivity(safeLimit, principal));
    }
}
