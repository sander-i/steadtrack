// SPDX-License-Identifier: MIT
package com.steadtrack.common.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 文档元信息；接口路径与模型由 springdoc 自动生成。
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI steadTrackOpenApi() {
        return new OpenAPI().info(new Info()
                .title("SteadTrack API")
                .version("v1")
                .description("SteadTrack 项目管理服务 API。统一路径基准：/api/v1 前缀、"
                        + "按服务/资源分层、资源名复数、动作用 HTTP 方法表达；"
                        + "健康查询：GET /api/v1/steadtrack/health。"));
    }
}