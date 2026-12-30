// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

/**
 * 迭代状态（数据库 {@code ck_iteration_status}）。
 *
 * <p>手动切换，不做按日期自动推进（设计 §2 D-4）。一个项目最多一个
 * {@link #ACTIVE}，由部分唯一索引 {@code uk_iteration_one_active} 兜底。</p>
 */
public enum IterationStatus {

    /** 计划中。 */
    PLANNED,

    /** 进行中；项目内唯一。 */
    ACTIVE,

    /** 已完成；允许回退到 ACTIVE 便于误操作恢复（设计 §10 Q-01）。 */
    COMPLETED;

    /**
     * 解析状态值（大小写不敏感）。
     *
     * @return 无法识别时返回 {@code null}，由调用方转 1001
     */
    public static IterationStatus from(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (IterationStatus status : values()) {
            if (status.name().equalsIgnoreCase(normalized)) {
                return status;
            }
        }
        return null;
    }
}
