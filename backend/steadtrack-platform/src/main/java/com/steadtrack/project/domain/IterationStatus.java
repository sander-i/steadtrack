// SPDX-License-Identifier: MIT
package com.steadtrack.project.domain;

import java.util.Locale;

/**
 * 迭代阶段（数据库 {@code ck_iteration_status}）。
 *
 * <p>手动切换，不做按日期自动推进（设计 §2 D-4）。固定七阶段，项目可通过
 * {@code project_iteration_stage_setting} 启停可用阶段；一个项目不再限制只能有一个迭代。</p>
 */
public enum IterationStatus {

    /** 开发。 */
    DEV("开发", 1),

    /** 自测。 */
    SELF_TEST("自测", 2),

    /** 集成测试。 */
    INTEGRATION_TEST("集成测试", 3),

    /** 用户/产品验收。 */
    PRODUCT_ACCEPTANCE("用户/产品验收", 4),

    /** 预发验证。 */
    PRE_RELEASE_VERIFY("预发验证", 5),

    /** 灰度。 */
    GRAY("灰度", 6),

    /** 上线。 */
    RELEASED("上线", 7);

    private final String label;
    private final int stageOrder;

    IterationStatus(String label, int stageOrder) {
        this.label = label;
        this.stageOrder = stageOrder;
    }

    /** 中文阶段名称。 */
    public String label() {
        return label;
    }

    /** 固定展示顺序（1 起始）。 */
    public int stageOrder() {
        return stageOrder;
    }

    /**
     * 解析阶段值（大小写不敏感）。
     *
     * @return 无法识别时返回 {@code null}，由调用方转 1001
     */
    public static IterationStatus from(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (IterationStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        return null;
    }

    /** 默认阶段。 */
    public static IterationStatus defaultStatus() {
        return DEV;
    }
}
