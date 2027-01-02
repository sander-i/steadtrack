// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.Etag;
import com.steadtrack.workitem.dto.VerificationCreateRequest;
import com.steadtrack.workitem.dto.VerificationResponse;
import com.steadtrack.workitem.dto.VerificationResultResponse;
import com.steadtrack.workitem.dto.VerificationStatsResponse;
import com.steadtrack.workitem.service.WorkItemFilterParser;
import com.steadtrack.workitem.service.WorkItemVerificationService;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * BUG 修复验收接口（STEADTRACK-20）。
 *
 * <ul>
 *   <li>{@code POST /work-items/{itemKey}/verification}：提交结论并流转状态，
 *       If-Match 必填（与 PATCH 一致）；</li>
 *   <li>{@code GET /work-items/{itemKey}/verifications}：验证记录分页；</li>
 *   <li>{@code GET /projects/{key}/verification-stats}：项目级通过率 / 平均时长。</li>
 * </ul>
 */
@RestController
public class VerificationController {

    private final WorkItemVerificationService verificationService;

    public VerificationController(WorkItemVerificationService verificationService) {
        this.verificationService = verificationService;
    }

    /**
     * 提交验收结论。通过 → 已完成；不通过 → 打回进行中。
     */
    @PostMapping("/api/v1/work-items/{itemKey}/verification")
    public ResponseEntity<ApiResponse<VerificationResultResponse>> submit(
            @PathVariable String itemKey,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody VerificationCreateRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long expectedVersion = Etag.parse(ifMatch);
        VerificationResultResponse response = verificationService.submit(itemKey,
                expectedVersion, request, principal);
        return ResponseEntity.ok()
                .eTag(Etag.format(response.item().version()))
                .body(ApiResponse.ok(response));
    }

    /**
     * 验证记录分页（at DESC, id DESC）。
     */
    @GetMapping("/api/v1/work-items/{itemKey}/verifications")
    public ApiResponse<PageResult<VerificationResponse>> list(
            @PathVariable String itemKey,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(verificationService.list(itemKey, page, size));
    }

    /**
     * 项目级验收统计；{@code from/to} 为 ISO 日期（含端点，Asia/Shanghai）。
     */
    @GetMapping("/api/v1/projects/{key}/verification-stats")
    public ApiResponse<VerificationStatsResponse> stats(
            @PathVariable("key") String key,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    "to 不能早于 from");
        }
        OffsetDateTime fromTime = from == null ? null
                : from.atStartOfDay(WorkItemFilterParser.ZONE).toOffsetDateTime();
        OffsetDateTime toExclusive = to == null ? null
                : to.plusDays(1).atStartOfDay(WorkItemFilterParser.ZONE).toOffsetDateTime();
        return ApiResponse.ok(verificationService.stats(key, fromTime, toExclusive));
    }
}
