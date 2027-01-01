// SPDX-License-Identifier: MIT
package com.steadtrack.ai.protocol;

/**
 * REGENT 方言错误码（2026-12-31 协议约定 §3.3 / §3.10）。
 *
 * <p>HTTP 状态 + {@code error.code} 与 {@code error.message}，不经过平台
 * {@code ApiResponse} 信封。</p>
 */
public enum RegentErrorCode {

    NODE_UNKNOWN(401, "节点令牌无效"),
    NODE_MISMATCH(403, "请求 nodeId 与令牌所属节点不一致"),
    INVALID_REQUEST(400, "请求参数缺失或非法"),
    INVALID_EVENT(400, "事件类型不在枚举内"),
    BATCH_TOO_LARGE(400, "单批事件数量超过上限"),
    JOB_NOT_FOUND(404, "任务不存在或不属于该节点"),
    NODE_NAME_CONFLICT(409, "节点名称已被占用"),
    NODE_QUOTA_EXCEEDED(409, "节点池数量已达上限"),
    TARGET_CONFLICT(409, "目标任务冲突"),
    STALE_ATTEMPT(409, "attempt 已过期或任务不在执行中"),
    TERMINAL_CONFLICT(409, "任务已终态且回执内容不一致"),
    IDEMPOTENCY_CONFLICT(409, "相同 Idempotency-Key 对应不同请求体"),
    PAYLOAD_TOO_LARGE(413, "请求体或字段大小超过上限"),
    RATE_LIMITED(429, "请求过于频繁");

    private final int httpStatus;
    private final String defaultMessage;

    RegentErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
