package com.steadtrack.integration.spi.model;

/**
 * CI/CD 流水线定位坐标。
 *
 * @param pipelinePath 流水线完整路径
 * @param jobName 任务或作业名称
 */
public record PipelineCoordinates(
        String pipelinePath,
        String jobName
) {
}
