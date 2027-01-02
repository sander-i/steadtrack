package com.steadtrack.integration.spi.model;

import java.time.Instant;
import java.util.List;

/**
 * 提交对象快照信息。
 *
 * @param sha 提交 SHA
 * @param treeSha 对应的 Tree SHA，可能为 {@code null}
 * @param parentShas 父提交 SHA 列表，不可变拷贝
 * @param authorName 作者名称
 * @param message 提交说明
 * @param committedAt 提交时间
 */
public record CommitSnapshot(
        String sha,
        String treeSha,
        List<String> parentShas,
        String authorName,
        String message,
        Instant committedAt
) {

    /**
     * 紧凑构造器：保证父提交列表不可变且不为 {@code null}。
     */
    public CommitSnapshot {
        parentShas = parentShas == null ? List.of() : List.copyOf(parentShas);
    }
}
