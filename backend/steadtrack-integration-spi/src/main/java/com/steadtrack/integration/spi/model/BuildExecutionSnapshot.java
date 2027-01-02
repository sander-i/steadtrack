package com.steadtrack.integration.spi.model;

import java.time.Instant;
import java.util.List;

/**
 * 构建执行状态快照。
 *
 * @param status 归一化构建状态
 * @param queueRef 队列引用，可为 {@code null}
 * @param buildNumber 构建编号，可为 {@code null}
 * @param commitSha 实际构建的提交 SHA，可为 {@code null}
 * @param externalUrl 构建详情页面地址
 * @param startedAt 开始时间，可为 {@code null}
 * @param finishedAt 结束时间，可为 {@code null}
 * @param durationMs 执行耗时（毫秒），可为 {@code null}
 * @param artifacts 构建产物引用列表，不可变拷贝
 * @param rawStatus 外部平台原始状态文本
 */
public record BuildExecutionSnapshot(
        BuildStatus status,
        String queueRef,
        String buildNumber,
        String commitSha,
        String externalUrl,
        Instant startedAt,
        Instant finishedAt,
        Long durationMs,
        List<ArtifactRef> artifacts,
        String rawStatus
) {

    /**
     * 紧凑构造器：保证产物列表不可变且不为 {@code null}。
     */
    public BuildExecutionSnapshot {
        artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
    }
}
