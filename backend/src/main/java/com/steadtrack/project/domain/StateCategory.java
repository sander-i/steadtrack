// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

/**
 * 状态类别（数据库 {@code ck_state_category}）。
 *
 * <p>只允许 4 类，取值小写（需求 §7 明确），创建后不可修改（ADR-09）。</p>
 */
public enum StateCategory {

    /** 待办。 */
    TODO("todo"),

    /** 进行中。 */
    DOING("doing"),

    /** 已完成（统计完成口径依赖此类别）。 */
    DONE("done"),

    /** 已取消。 */
    CANCELED("canceled");

    private final String value;

    StateCategory(String value) {
        this.value = value;
    }

    /**
     * 数据库/接口中的小写取值。
     */
    public String value() {
        return value;
    }

    /**
     * 按小写取值解析。
     *
     * @return 非法取值返回 {@code null}，由调用方转 3021
     */
    public static StateCategory from(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (StateCategory category : values()) {
            if (category.value.equals(normalized)) {
                return category;
            }
        }
        return null;
    }
}
