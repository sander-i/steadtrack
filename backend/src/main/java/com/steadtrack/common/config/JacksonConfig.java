// SPDX-License-Identifier: MIT
package com.steadtrack.common.config;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.util.TimeZone;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Jackson 统一配置：
 * <ul>
 *   <li>注册 JavaTimeModule，日期时间输出 ISO-8601（不使用时间戳）；</li>
 *   <li>时区固定 Asia/Shanghai；</li>
 *   <li>Long/long 序列化为字符串，避免前端 JS 精度丢失。</li>
 * </ul>
 */
@Configuration
public class JacksonConfig {

    public static final String TIME_ZONE = "Asia/Shanghai";

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer steadTrackJacksonCustomizer() {
        return builder -> builder
                .modules(new JavaTimeModule())
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .timeZone(TimeZone.getTimeZone(TIME_ZONE))
                .serializerByType(Long.class, ToStringSerializer.instance)
                .serializerByType(Long.TYPE, ToStringSerializer.instance);
    }
}