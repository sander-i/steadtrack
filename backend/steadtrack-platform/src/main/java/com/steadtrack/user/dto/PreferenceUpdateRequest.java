// SPDX-License-Identifier: MIT
package com.steadtrack.user.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Getter;

/**
 * 用户偏好更新请求（FR-LIST-01）。
 *
 * <p>部分覆盖语义：字段未出现 = 该键保持不变；出现则必须是 JSON object
 * （显式 null 视为非法，1001）。</p>
 */
@Getter
@JsonIgnoreProperties({"listColumnsPresent", "boardSettingsPresent", "extraPresent"})
public class PreferenceUpdateRequest {

    private JsonNode listColumns;

    private boolean listColumnsPresent;

    private JsonNode boardSettings;

    private boolean boardSettingsPresent;

    /** 扩展位；M3 起前端提交 {@code {"notifications": {...}}}。 */
    private JsonNode extra;

    private boolean extraPresent;

    public void setListColumns(JsonNode listColumns) {
        this.listColumns = listColumns;
        this.listColumnsPresent = true;
    }

    public void setBoardSettings(JsonNode boardSettings) {
        this.boardSettings = boardSettings;
        this.boardSettingsPresent = true;
    }

    public void setExtra(JsonNode extra) {
        this.extra = extra;
        this.extraPresent = true;
    }
}
