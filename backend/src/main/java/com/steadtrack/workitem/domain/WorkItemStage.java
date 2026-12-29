// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

/**
 * 需求阶段工时固定 7 阶段（STEADTRACK-32 §2.1）。
 *
 * <p>顺序即页面展示与汇总顺序；{@link #DEVELOPMENT} 在汇总时额外包含
 * {@link #SELF_TEST}，{@link #SELF_TEST} 不单独进入需求总工时。</p>
 */
public enum WorkItemStage {

    REQUIREMENT_REVIEW("需求评审"),
    REQUIREMENT_ANALYSIS("需求系分"),
    DEVELOPMENT("开发"),
    SELF_TEST("自测"),
    INTEGRATION_TEST("联调"),
    QUALITY_CHECK("质量检验"),
    PRODUCT_ACCEPTANCE("产品验收");

    private final String label;

    WorkItemStage(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /**
     * 按稳定英文枚举解析；非法返回 {@code null}。
     */
    public static WorkItemStage fromCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String normalized = code.trim();
        for (WorkItemStage stage : values()) {
            if (stage.name().equals(normalized)) {
                return stage;
            }
        }
        return null;
    }
}
