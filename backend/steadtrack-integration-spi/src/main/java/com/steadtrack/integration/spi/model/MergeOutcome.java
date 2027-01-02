package com.steadtrack.integration.spi.model;

import java.util.List;

/**
 * 变更请求合并操作结果。
 *
 * @param status 合并结果状态
 * @param conflictFiles 冲突文件路径列表，不可变拷贝
 * @param mergeCommitSha 合并提交 SHA，未合并时为 {@code null}
 * @param mergeTreeSha 合并提交 Tree SHA，可能为 {@code null}
 * @param rawStatus 外部平台原始状态文本
 * @param message 说明信息
 */
public record MergeOutcome(
        MergeStatus status,
        List<String> conflictFiles,
        String mergeCommitSha,
        String mergeTreeSha,
        String rawStatus,
        String message
) {

    /**
     * 紧凑构造器：保证冲突文件列表不可变且不为 {@code null}。
     */
    public MergeOutcome {
        conflictFiles = conflictFiles == null ? List.of() : List.copyOf(conflictFiles);
    }
}
