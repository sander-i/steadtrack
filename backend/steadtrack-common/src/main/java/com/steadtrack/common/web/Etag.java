// SPDX-License-Identifier: MIT
package com.steadtrack.common.web;

import com.steadtrack.common.api.ErrorCode;

/**
 * {@code If-Match} / {@code ETag} 版本解析与格式化（架构设计 §5.3.2）。
 *
 * <p>接受 {@code 3}、{@code "3"}、{@code W/"3"} 三种形式；负数、非数字、引号不闭合等
 * 一律视为格式非法。缺失（{@code null}/空白）与格式非法使用不同错误码：
 * 缺失 4004（HTTP 428），非法 4005（HTTP 400）。</p>
 */
public final class Etag {

    private Etag() {
    }

    /**
     * 解析 {@code If-Match} 头为版本号。
     *
     * @param header 原始请求头值，可为 {@code null}
     * @return 非负版本号
     * @throws BadRequestException 缺失 → 4004；格式非法 → 4005
     */
    public static long parse(String header) {
        if (header == null || header.isBlank()) {
            throw new BadRequestException(ErrorCode.IF_MATCH_REQUIRED,
                    ErrorCode.IF_MATCH_REQUIRED.message());
        }
        String value = header.trim();
        if (value.startsWith("W/")) {
            value = value.substring(2).trim();
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        try {
            long version = Long.parseLong(value);
            if (version < 0) {
                throw new NumberFormatException("negative version");
            }
            return version;
        } catch (NumberFormatException ex) {
            throw new BadRequestException(ErrorCode.IF_MATCH_INVALID,
                    ErrorCode.IF_MATCH_INVALID.message());
        }
    }

    /**
     * 格式化为带引号的 ETag 值（Spring 的 {@code ResponseEntity.eTag} 要求带引号）。
     */
    public static String format(long version) {
        return "\"" + version + "\"";
    }
}