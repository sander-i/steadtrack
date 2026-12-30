// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Paging;
import com.steadtrack.workitem.dto.SearchResponse;
import com.steadtrack.workitem.service.WorkItemQueryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 全局搜索（M6 / 设计 §8.1）：工作项 + 项目，供命令面板与顶栏搜索使用。
 */
@RestController
public class SearchController {

    private static final int MAX_RESULTS_PER_GROUP = 50;

    private final WorkItemQueryService queryService;

    public SearchController(WorkItemQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping("/api/v1/search")
    public ApiResponse<SearchResponse> search(
            @RequestParam("q") String q,
            @RequestParam(defaultValue = "8") int limit,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        int safeLimit = Paging.size(limit, MAX_RESULTS_PER_GROUP);
        return ApiResponse.ok(queryService.search(q, safeLimit, principal));
    }
}
