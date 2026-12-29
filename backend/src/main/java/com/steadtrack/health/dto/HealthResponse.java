// SPDX-License-Identifier: MIT
package com.steadtrack.health.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * 健康查询响应数据（置于统一响应信封 {@code data} 字段内）。
 *
 * <p>不含任何连接串、环境变量、密钥或内部路径等敏感配置。</p>
 *
 * @param service      服务名，固定 {@code steadtrack}
 * @param status       总体状态：{@code UP} 或 {@code DOWN}
 * @param version      构建版本号；无法取得时为 {@code null}（序列化时省略）
 * @param serverTime   服务器时间（ISO-8601，含项目时区偏移）
 * @param dependencies 关键依赖状态
 */
public record HealthResponse(
        String service,
        String status,
        @JsonInclude(JsonInclude.Include.NON_NULL) String version,
        OffsetDateTime serverTime,
        Map<String, DependencyStatus> dependencies) {
}
