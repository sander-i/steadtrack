// SPDX-License-Identifier: MIT
package com.steadtrack.user.api;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;

/**
 * 用户偏好端口（FR-LIST-01）：列表列配置、看板设置与扩展位。
 *
 * <p>接口放在 {@code user.api}，实现由 {@code user} 模块提供；存储表
 * {@code user_preference}（V1）归属用户模块。</p>
 *
 * <p>{@code extra} 为自由 JSON 对象（数据库 CHECK 限制为 object），M3 起用于
 * 站内通知偏好：{@code {"notifications": {"ASSIGNED": true, ...}}}。</p>
 */
public interface UserPreferencePort {

    /**
     * 读取偏好；无记录时返回三个空对象与 {@code updatedAt=null}。
     */
    UserPreferenceView get(long userId);

    /**
     * 只读 {@code extra}，避免调用方为了一个键去解析其余两列。
     * 无记录或 extra 非对象时返回空对象。
     */
    JsonNode getExtra(long userId);

    /**
     * 局部覆盖：只更新 present=true 的键，其余保持不变（upsert）。
     */
    UserPreferenceView update(long userId, PreferencePatch patch);

    /**
     * 偏好快照（JSON 值在服务层校验为 object）。
     */
    record UserPreferenceView(JsonNode listColumns, JsonNode boardSettings, JsonNode extra,
            OffsetDateTime updatedAt) {
    }

    /**
     * 更新参数：present 语义与 PATCH 一致（未出现 = 不改）。
     */
    record PreferencePatch(JsonNode listColumns, boolean listColumnsPresent,
            JsonNode boardSettings, boolean boardSettingsPresent,
            JsonNode extra, boolean extraPresent) {
    }
}
