// SPDX-License-Identifier: MIT
package com.steadtrack.stats.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.stats.dto.StatsRebuildRequest;
import com.steadtrack.stats.dto.StatsRebuildResponse;
import com.steadtrack.stats.service.StatsManualRebuildService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员统计运维接口（P5）。
 */
@RestController
@RequestMapping("/api/v1/admin/stats")
public class AdminStatsController {

    private final StatsManualRebuildService manualRebuildService;

    public AdminStatsController(StatsManualRebuildService manualRebuildService) {
        this.manualRebuildService = manualRebuildService;
    }

    /**
     * 同步手动重建：返回时已完成；HTTP 202 表示已受理。
     *
     * <p>未指定 {@code projectKey} → 全部 ACTIVE 项目；指定时允许归档项目。
     * 锁被占用 → 409 + 5020。单项目失败仍 202，status=FAILED 在明细中体现。</p>
     */
    @PostMapping("/rebuild")
    @PreAuthorize("hasRole('SYS_ADMIN')")
    public ResponseEntity<ApiResponse<StatsRebuildResponse>> rebuild(
            @RequestBody(required = false) StatsRebuildRequest request) {
        String projectKey = request == null ? null : request.projectKey();
        StatsRebuildResponse response = manualRebuildService.rebuild(projectKey);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(response));
    }
}