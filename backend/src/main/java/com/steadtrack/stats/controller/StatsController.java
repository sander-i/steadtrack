// SPDX-License-Identifier: MIT
package com.steadtrack.stats.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.stats.dto.AnnualStatsResponse;
import com.steadtrack.stats.dto.CycleStatsResponse;
import com.steadtrack.stats.dto.MonthlyStatsResponse;
import com.steadtrack.stats.dto.OverdueStatsResponse;
import com.steadtrack.stats.dto.WorklogStatsResponse;
import com.steadtrack.stats.service.StatsQueryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 统计报表接口（FR-STAT-01 ~ 08）。
 *
 * <p>{@code project} 可选：指定时校验项目成员（系统管理员短路）；未指定时按
 * 「管理员全部 ACTIVE / 普通用户参与的 ACTIVE」聚合。参数错误 5001/5002。</p>
 */
@RestController
@RequestMapping("/api/v1/stats")
public class StatsController {

    private final StatsQueryService queryService;

    public StatsController(StatsQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping("/monthly")
    public ApiResponse<MonthlyStatsResponse> monthly(
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(queryService.monthly(project, from, to, principal));
    }

    @GetMapping("/annual")
    public ApiResponse<AnnualStatsResponse> annual(
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String year,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(queryService.annual(project, year, principal));
    }

    @GetMapping("/cycle")
    public ApiResponse<CycleStatsResponse> cycle(
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(queryService.cycle(project, from, to, principal));
    }

    @GetMapping("/overdue")
    public ApiResponse<OverdueStatsResponse> overdue(
            @RequestParam(required = false) String project,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(queryService.overdue(project, principal));
    }

    @GetMapping("/worklogs")
    public ApiResponse<WorklogStatsResponse> worklogs(
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String year,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(queryService.worklogs(project, year, principal));
    }
}