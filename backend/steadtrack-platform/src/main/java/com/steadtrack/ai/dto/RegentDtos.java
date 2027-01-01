// SPDX-License-Identifier: MIT
package com.steadtrack.ai.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * REGENT 方言请求/响应 DTO（2026-12-31 协议约定 §3.2）。
 *
 * <p>字段名使用 camelCase；nodeId/jobId 对外一律为字符串。</p>
 */
public final class RegentDtos {

    private RegentDtos() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EnrollResponse(
            String nodeId,
            String nodeName,
            String token,
            OffsetDateTime issuedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HeartbeatRequest(
            String nodeId,
            String status,
            Map<String, Object> capabilities,
            Long appliedConfigVersion,
            Map<String, Object> appliedConfig) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ClaimRequest(String nodeId) {
    }

    /** claim 成功返回的 REGENT 任务视图。 */
    public record ClaimedJob(
            String jobId,
            String targetNode,
            int attempt,
            String stage,
            String projectKey,
            String itemKey,
            Map<String, Object> payload) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EventItem(
            Integer seq,
            String type,
            String ts,
            String message,
            Map<String, Object> data) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EventsRequest(
            String nodeId,
            String jobId,
            List<EventItem> events) {
    }

    public record EventsResponse(
            int accepted,
            boolean cancelRequested,
            int leaseSeconds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CompleteRequest(
            String nodeId,
            String jobId,
            Integer attempt,
            String summary,
            String logTail,
            Map<String, Object> result) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FailRequest(
            String nodeId,
            String jobId,
            Integer attempt,
            String errorCode,
            String errorMessage,
            Boolean retryable,
            String logTail) {
    }

    public record TerminalResponse(boolean ok, String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JobReconciliation(
            String jobId,
            String status,
            int attempt,
            String leaseOwner,
            OffsetDateTime leaseExpiresAt,
            OffsetDateTime heartbeatAt,
            OffsetDateTime nextAttemptAt,
            boolean cancelRequested,
            boolean terminal,
            String resultSummary) {
    }
}
