package com.steadtrack.integration.spi.model;

/**
 * 构建产物引用。
 *
 * @param name 产物文件名
 * @param relativePath 相对路径
 * @param url 产物下载地址
 * @param sizeBytes 产物字节大小
 */
public record ArtifactRef(
        String name,
        String relativePath,
        String url,
        long sizeBytes
) {
}
