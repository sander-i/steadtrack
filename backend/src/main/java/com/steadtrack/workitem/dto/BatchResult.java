// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.util.List;

/**
 * 批量操作结果（FR-ITEM-08）：成功与失败明细分离，HTTP 始终 200。
 *
 * @param success 成功条目（含操作后的新版本号）
 * @param failed  失败条目（业务错误码 + 消息）
 */
public record BatchResult(List<BatchSuccess> success, List<BatchFailure> failed) {

    /**
     * 成功条目：{@code version} 为 compare-and-swap 后的新版本，按全局
     * Long→String 规则序列化（与 {@code WorkItemResponse.version} 一致）。
     */
    public record BatchSuccess(String itemKey, long version) {
    }

    /**
     * 失败条目：{@code code} 为已登记的业务错误码。
     */
    public record BatchFailure(String itemKey, int code, String message) {
    }
}