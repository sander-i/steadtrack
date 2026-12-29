// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.steadtrack.common.api.RawLongSerializer;

/**
 * 筛选项候选值及其工作项数（模块 / 标签）。
 *
 * <p>{@code count} 为使用该取值的工作项数（标签按工作项去重计数）。</p>
 *
 * <p>全局 Jackson 把 {@code long} 序列化为字符串（防 JS 精度丢失），但这里是
 * 前端直接比较/展示的计数，必须输出 JSON 数字，故显式覆盖为
 * {@link RawLongSerializer}——与 {@code PageResult.total} 同一处理方式。</p>
 */
public record FacetValue(String value,
        @JsonSerialize(using = RawLongSerializer.class) long count) {
}
