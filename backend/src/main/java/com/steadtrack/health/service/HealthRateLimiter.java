// SPDX-License-Identifier: MIT
package com.steadtrack.health.service;

import com.steadtrack.health.config.HealthRateLimitProperties;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 健康查询接口的进程内固定窗口限流器（按 key 即客户端 IP 计数）。
 *
 * <p>单实例部署下的轻量方案：不引入外部依赖，窗口过期后计数自动重置。
 * 进程重启后计数清零；多实例部署时每个实例独立计数。</p>
 */
@Component
public class HealthRateLimiter {

    /** 超过该 key 数量后顺带清理已过期窗口，避免长期运行内存增长。 */
    private static final int PRUNE_THRESHOLD = 1024;

    private final int maxRequests;
    private final long windowMillis;
    private final Clock clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    @Autowired
    public HealthRateLimiter(HealthRateLimitProperties properties) {
        this(properties, Clock.systemUTC());
    }

    HealthRateLimiter(HealthRateLimitProperties properties, Clock clock) {
        this.maxRequests = properties.getMaxRequests();
        this.windowMillis = properties.getWindow().toMillis();
        this.clock = clock;
    }

    /**
     * 尝试为指定 key 获取一次调用额度。
     *
     * @param key 限流维度（客户端 IP）
     * @return 放行或拒绝；拒绝时携带建议等待秒数（至少 1）
     */
    public Decision tryAcquire(String key) {
        String bucketKey = key == null || key.isBlank() ? "unknown" : key;
        long now = clock.millis();
        Window updated = windows.compute(bucketKey, (ignored, existing) -> {
            if (existing == null || now - existing.startMillis() >= windowMillis) {
                return new Window(now, 1L);
            }
            return new Window(existing.startMillis(), existing.count() + 1L);
        });
        if (windows.size() > PRUNE_THRESHOLD) {
            pruneExpired(now);
        }
        if (updated.count() <= maxRequests) {
            return new Decision(true, 0L);
        }
        long remainingMillis = Math.max(1L, windowMillis - (now - updated.startMillis()));
        long retryAfterSeconds = Math.max(1L, (remainingMillis + 999L) / 1000L);
        return new Decision(false, retryAfterSeconds);
    }

    private void pruneExpired(long now) {
        windows.entrySet().removeIf(entry -> now - entry.getValue().startMillis() >= windowMillis);
    }

    private record Window(long startMillis, long count) {
    }

    /**
     * 限流判定结果。
     *
     * @param allowed           是否放行
     * @param retryAfterSeconds 拒绝时建议等待秒数；放行时为 0
     */
    public record Decision(boolean allowed, long retryAfterSeconds) {
    }
}
