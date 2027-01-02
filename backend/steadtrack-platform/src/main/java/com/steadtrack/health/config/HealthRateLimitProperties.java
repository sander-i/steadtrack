// SPDX-License-Identifier: MIT
package com.steadtrack.health.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 健康查询接口限流配置：{@code steadtrack.health.rate-limit.*}。
 *
 * <p>按客户端 IP 做固定窗口计数：单个窗口内最多 {@code maxRequests} 次，超过返回 429。</p>
 */
@Component
@ConfigurationProperties(prefix = "steadtrack.health.rate-limit")
public class HealthRateLimitProperties {

    /** 单窗口最大请求数（每个客户端 IP），默认 60。 */
    private int maxRequests = 60;

    /** 固定窗口时长（ISO-8601 Duration），默认 1 分钟。 */
    private Duration window = Duration.ofMinutes(1);

    public int getMaxRequests() {
        return maxRequests;
    }

    public void setMaxRequests(int maxRequests) {
        this.maxRequests = Math.max(1, maxRequests);
    }

    public Duration getWindow() {
        return window;
    }

    public void setWindow(Duration window) {
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("steadtrack.health.rate-limit.window 必须为正时长");
        }
        this.window = window;
    }
}
