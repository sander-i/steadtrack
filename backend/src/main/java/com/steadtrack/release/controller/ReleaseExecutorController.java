// SPDX-License-Identifier: MIT
package com.steadtrack.release.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ClaimReleaseRunRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ClaimReleaseRunResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunCompleteRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunCompleteResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunEventRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunFailRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunFailResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunHeartbeatRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunHeartbeatResponse;
import com.steadtrack.release.service.ReleaseRunService;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 联合迭代发布无状态执行器通信控制器。
 *
 * <p>挂载路径 {@code /api/v1/release/executor/runs/*}，仅接受执行器节点
 * Service Token（{@code Authorization: Bearer <nodeToken>}），严格校验节点
 * {@code allow_release_runs} 准入开关与租约所有权。</p>
 */
@RestController
@RequestMapping("/api/v1/release/executor/runs")
public class ReleaseExecutorController {

    private final ReleaseRunService releaseRunService;

    public ReleaseExecutorController(ReleaseRunService releaseRunService) {
        this.releaseRunService = releaseRunService;
    }

    /**
     * 领取可执行发布原子作业并获取租约。
     *
     * @param authorization Bearer 执行器节点令牌
     * @param request 可选的作业类型与项目过滤请求
     * @return 领取到的作业（无待执行作业时 {@code data} 为 {@code null}）
     */
    @PostMapping("/claim")
    public ApiResponse<ClaimReleaseRunResponse> claim(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
            String authorization,
            @RequestBody(required = false) ClaimReleaseRunRequest request) {
        return ApiResponse.ok(releaseRunService.claim(authorization, request).orElse(null));
    }

    /**
     * 心跳续租当前运行中的发布作业并查询是否收到取消信号。
     *
     * @param id 发布执行作业 ID
     * @param authorization Bearer 执行器节点令牌
     * @param request 心跳进度载荷
     * @return 续租与取消标志响应
     */
    @PostMapping("/{id}/heartbeat")
    public ApiResponse<ReleaseRunHeartbeatResponse> heartbeat(
            @PathVariable("id") long id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
            String authorization,
            @RequestBody(required = false) ReleaseRunHeartbeatRequest request) {
        return ApiResponse.ok(releaseRunService.heartbeat(id, authorization, request));
    }

    /**
     * 上报执行过程中的结构化审计事件并续租。
     *
     * @param id 发布执行作业 ID
     * @param authorization Bearer 执行器节点令牌
     * @param request 审计事件请求体
     * @return 续租与取消标志响应
     */
    @PostMapping("/{id}/events")
    public ApiResponse<ReleaseRunHeartbeatResponse> events(
            @PathVariable("id") long id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
            String authorization,
            @RequestBody(required = false) ReleaseRunEventRequest request) {
        return ApiResponse.ok(releaseRunService.event(id, authorization, request));
    }

    /**
     * 上报作业执行成功与结构化结果；重复终态回调返回幂等重放。
     *
     * @param id 发布执行作业 ID
     * @param authorization Bearer 执行器节点令牌
     * @param request 完成回调载荷
     * @return 完成结果响应
     */
    @PostMapping("/{id}/complete")
    public ApiResponse<ReleaseRunCompleteResponse> complete(
            @PathVariable("id") long id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
            String authorization,
            @RequestBody(required = false) ReleaseRunCompleteRequest request) {
        return ApiResponse.ok(releaseRunService.complete(id, authorization, request));
    }

    /**
     * 上报作业执行失败原因与不可重试标记；重复终态回调返回幂等重放。
     *
     * @param id 发布执行作业 ID
     * @param authorization Bearer 执行器节点令牌
     * @param request 失败回调载荷
     * @return 失败结果响应
     */
    @PostMapping("/{id}/fail")
    public ApiResponse<ReleaseRunFailResponse> fail(
            @PathVariable("id") long id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
            String authorization,
            @RequestBody(required = false) ReleaseRunFailRequest request) {
        return ApiResponse.ok(releaseRunService.fail(id, authorization, request));
    }
}
