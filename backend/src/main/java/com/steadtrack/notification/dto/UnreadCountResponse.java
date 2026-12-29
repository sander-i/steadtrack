// SPDX-License-Identifier: MIT
package com.steadtrack.notification.dto;

/**
 * 未读数响应（设计 §4.6）：{@code { "unread": 5 }}。
 *
 * <p>用 {@code int} 而非 {@code long}：全局 Jackson 把 {@code Long/long} 序列化为
 * 字符串（防 JS 精度丢失），但未读数是前端直接比较的计数，必须是 JSON 数字。
 * 单用户通知数不会超过 {@code int} 上限，无精度风险。</p>
 */
public record UnreadCountResponse(int unread) {
}
