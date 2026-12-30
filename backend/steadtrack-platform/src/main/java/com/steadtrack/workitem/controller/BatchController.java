// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.workitem.dto.BatchRequest;
import com.steadtrack.workitem.dto.BatchResult;
import com.steadtrack.workitem.service.BatchService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 批量操作接口（FR-ITEM-08）。
 *
 * <p>HTTP 始终 200：全部成功 {@code code=0}；存在失败条目时 {@code code=4031}，
 * 成功/失败明细都在 {@code data}。</p>
 */
@RestController
public class BatchController {

    private final BatchService batchService;

    public BatchController(BatchService batchService) {
        this.batchService = batchService;
    }

    @PostMapping("/api/v1/work-items/batch")
    public ApiResponse<BatchResult> batch(@RequestBody(required = false) BatchRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        BatchResult result = batchService.execute(request, principal);
        if (result.failed().isEmpty()) {
            return ApiResponse.ok(result);
        }
        return new ApiResponse<>(ErrorCode.BATCH_PARTIAL_FAILURE.code(),
                ErrorCode.BATCH_PARTIAL_FAILURE.message(), result, TraceIds.current());
    }
}