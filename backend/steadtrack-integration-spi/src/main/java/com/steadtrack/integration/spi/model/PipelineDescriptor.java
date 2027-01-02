package com.steadtrack.integration.spi.model;

/**
 * CI/CD 流水线摘要描述符。
 *
 * @param pipelinePath 流水线完整路径
 * @param displayName 展示名称
 * @param url 流水线访问地址
 * @param parameterized 是否支持参数化触发
 */
public record PipelineDescriptor(
        String pipelinePath,
        String displayName,
        String url,
        boolean parameterized
) {
}
