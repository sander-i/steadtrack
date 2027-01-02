// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import java.util.Locale;

/**
 * 项目状态（数据库 {@code ck_project_status}：ACTIVE / ARCHIVED）。
 */
public enum ProjectStatus {

    /** 进行中。 */
    ACTIVE,

    /** 已归档（只读，默认列表不出现，仍可查询与导出）。 */
    ARCHIVED;

    /**
     * 解析状态值（大小写不敏感）。
     *
     * @return 无法识别时返回 {@code null}，由调用方转 400
     */
    public static ProjectStatus from(String raw) {
        if (raw == null) {
            return null;
        }
        for (ProjectStatus status : values()) {
            if (status.name().equals(raw.trim().toUpperCase(Locale.ROOT))) {
                return status;
            }
        }
        return null;
    }
}
