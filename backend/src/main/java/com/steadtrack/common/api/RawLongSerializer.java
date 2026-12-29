// SPDX-License-Identifier: MIT
package com.steadtrack.common.api;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import java.io.IOException;

/**
 * 把 {@code long} 原样输出为 JSON 数字。
 *
 * <p>全局配置把 {@code Long}/{@code long} 序列化成字符串（避免 JS 数字精度丢失，见
 * {@code JacksonConfig}），但分页的 {@code total} 必须是数字：前端 el-pagination、
 * 算术比较都按 number 使用。因此对该字段单独用本序列化器覆盖全局规则。</p>
 */
public class RawLongSerializer extends JsonSerializer<Long> {

    @Override
    public void serialize(Long value, JsonGenerator gen, SerializerProvider serializers)
            throws IOException {
        if (value == null) {
            gen.writeNull();
            return;
        }
        gen.writeNumber(value);
    }
}
