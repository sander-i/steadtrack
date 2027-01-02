package com.steadtrack.integration.spi.model;

/**
 * 渐进式构建日志分片。
 *
 * @param content 本次读取的日志内容
 * @param nextByteOffset 下一次读取应使用的字节偏移量
 * @param hasMore 是否仍有更多日志待输出
 */
public record BuildLogChunk(
        String content,
        long nextByteOffset,
        boolean hasMore
) {
}
