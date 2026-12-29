// SPDX-License-Identifier: MIT
package com.steadtrack.notification.dto;

/**
 * 全部已读响应（设计 §4.6）：{@code { "updated": 5 }}。
 *
 * <p>用 record 而不是裸 {@code Map<String, Integer>}：字段名是前端契约的一部分，
 * 编译期就能锁定，避免手写字符串拼错导致前端读不到值。</p>
 */
public record MarkAllReadResponse(int updated) {
}
