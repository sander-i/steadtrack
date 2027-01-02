package com.steadtrack.integration.spi.model;

import java.util.List;

/**
 * CI/CD 流水线参数规格定义。
 *
 * @param name 参数名称
 * @param type 参数类型（例如 {@code "string"}、{@code "boolean"}、{@code "choice"}）
 * @param defaultValue 默认值，可为 {@code null}
 * @param choices 可选枚举值列表，不可变拷贝
 * @param required 是否必填
 * @param description 参数说明
 */
public record PipelineParameterSpec(
        String name,
        String type,
        String defaultValue,
        List<String> choices,
        boolean required,
        String description
) {

    /**
     * 紧凑构造器：保证选项列表不可变且不为 {@code null}。
     */
    public PipelineParameterSpec {
        choices = choices == null ? List.of() : List.copyOf(choices);
    }
}
