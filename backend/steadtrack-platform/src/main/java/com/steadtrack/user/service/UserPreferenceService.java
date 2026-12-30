// SPDX-License-Identifier: MIT
package com.steadtrack.user.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.user.api.UserPreferencePort;
import com.steadtrack.user.domain.UserPreferenceRow;
import com.steadtrack.user.repository.UserPreferenceMapper;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用户偏好读写（FR-LIST-01）：{@code user_preference} 一用户一行。
 *
 * <p>PUT 语义：只覆盖请求中出现的键（未传的键保持原值）；每个值必须是
 * JSON object 且序列化后不超过 8KB，否则 1001。</p>
 *
 * <p>{@code extra} 是扩展位，M3 起存通知偏好；它与其他两列同等校验，
 * 未传时沿用当前值，避免「只改看板设置却把通知偏好清空」。</p>
 */
@Service
public class UserPreferenceService implements UserPreferencePort {

    private static final int MAX_OBJECT_BYTES = 8 * 1024;
    private static final String EMPTY_OBJECT = "{}";

    private final UserPreferenceMapper userPreferenceMapper;
    private final ObjectMapper objectMapper;

    public UserPreferenceService(UserPreferenceMapper userPreferenceMapper,
            ObjectMapper objectMapper) {
        this.userPreferenceMapper = userPreferenceMapper;
        this.objectMapper = objectMapper;
    }

    @Override
    public UserPreferenceView get(long userId) {
        UserPreferenceRow row = userPreferenceMapper.findByUserId(userId);
        if (row == null) {
            return new UserPreferenceView(emptyObject(), emptyObject(), emptyObject(), null);
        }
        return new UserPreferenceView(
                parseObject(row.getListColumns()),
                parseObject(row.getBoardSettings()),
                parseObject(row.getExtra()),
                row.getUpdatedAt());
    }

    @Override
    public JsonNode getExtra(long userId) {
        return get(userId).extra();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public UserPreferenceView update(long userId, PreferencePatch patch) {
        PreferencePatch effective = patch == null
                ? new PreferencePatch(null, false, null, false, null, false) : patch;

        if (effective.listColumnsPresent()) {
            validateObject(effective.listColumns(), "listColumns");
        }
        if (effective.boardSettingsPresent()) {
            validateObject(effective.boardSettings(), "boardSettings");
        }
        if (effective.extraPresent()) {
            validateObject(effective.extra(), "extra");
        }

        UserPreferenceRow existing = userPreferenceMapper.findByUserId(userId);
        String listColumns = effective.listColumnsPresent()
                ? serialize(effective.listColumns())
                : existing == null ? EMPTY_OBJECT : existing.getListColumns();
        String boardSettings = effective.boardSettingsPresent()
                ? serialize(effective.boardSettings())
                : existing == null ? EMPTY_OBJECT : existing.getBoardSettings();
        String extra = effective.extraPresent()
                ? serialize(effective.extra())
                : existing == null ? EMPTY_OBJECT : existing.getExtra();

        userPreferenceMapper.upsert(userId, listColumns, boardSettings, extra);
        return get(userId);
    }

    private void validateObject(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    field + " 必须是 JSON object");
        }
        int bytes = serialize(node).getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_OBJECT_BYTES) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                    field + " 不能超过 8KB");
        }
    }

    private JsonNode parseObject(String json) {
        if (json == null || json.isBlank()) {
            return emptyObject();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            return node != null && node.isObject() ? node : emptyObject();
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("user_preference JSON 解析失败", ex);
        }
    }

    private String serialize(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("user_preference JSON 序列化失败", ex);
        }
    }

    private JsonNode emptyObject() {
        return objectMapper.createObjectNode();
    }
}
