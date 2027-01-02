// SPDX-License-Identifier: MIT
package com.steadtrack.common.api;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.util.List;

/**
 * 统一分页响应：{@code {list, total, page, size}}。
 *
 * <p>{@code page} 从 1 开始；{@code total} 为满足条件的总行数。</p>
 *
 * <p>{@code total} 用 {@link RawLongSerializer} 强制输出 JSON 数字：全局 Long→String
 * 规则是为避免前端精度丢失，但分页总数必须能被前端当 number 使用。</p>
 *
 * @param <T> 列表元素类型
 */
public record PageResult<T>(
        List<T> list,
        @JsonSerialize(using = RawLongSerializer.class) long total,
        int page,
        int size) {

    public PageResult {
        list = list == null ? List.of() : List.copyOf(list);
    }

    public static <T> PageResult<T> empty(int page, int size) {
        return new PageResult<>(List.of(), 0L, page, size);
    }
}
