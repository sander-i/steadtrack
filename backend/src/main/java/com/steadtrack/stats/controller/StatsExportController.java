// SPDX-License-Identifier: MIT
package com.steadtrack.stats.controller;

import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.stats.service.StatsExportService;
import jakarta.servlet.http.HttpServletResponse;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * CSV 导出接口（FR-EXPORT-01）。
 *
 * <p>响应不是统一 JSON 信封，而是 {@code text/csv; charset=UTF-8} 文件流：
 * UTF-8 BOM + {@code #} 口径说明行 + 中文表头 + 数据。所有校验（类型、区间、
 * 项目/权限、0 行、超限）在写文件前完成，失败仍返回统一 JSON 错误信封。</p>
 */
@RestController
@RequestMapping("/api/v1/stats")
public class StatsExportController {

    private final StatsExportService exportService;

    public StatsExportController(StatsExportService exportService) {
        this.exportService = exportService;
    }

    /**
     * 导出月报 / 年报 / 工作项列表。
     *
     * <p>{@code type=monthly|annual|items}；{@code project} 可选（items 必填）；
     * items 其余参数与列表接口一致（重复 key 或逗号分隔），类型筛选用
     * {@code itemType} 或额外的 {@code type} 值。</p>
     */
    @GetMapping("/export")
    public void export(@ParameterObject StatsExportParams params,
            @AuthenticationPrincipal SteadTrackPrincipal principal,
            HttpServletResponse response) {
        exportService.export(params, response, principal);
    }
}