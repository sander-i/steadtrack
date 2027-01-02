package com.steadtrack.integration.spi.model;

/**
 * 单文件差异条目。
 *
 * @param oldPath 变更前文件路径
 * @param newPath 变更后文件路径
 * @param newFile 是否为新增文件
 * @param deletedFile 是否为删除文件
 * @param renamedFile 是否为重命名文件
 * @param diff 统一差异文本（unified diff），可能为 {@code null}
 */
public record FileDiffEntry(
        String oldPath,
        String newPath,
        boolean newFile,
        boolean deletedFile,
        boolean renamedFile,
        String diff
) {
}
